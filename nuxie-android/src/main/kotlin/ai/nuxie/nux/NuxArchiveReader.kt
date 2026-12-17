package ai.nuxie.nux

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.zip.CRC32
import java.util.zip.Inflater

/** Security limits enforced by [NuxArchiveReader] on `.nux` / `.nuxbundle` ZIP archives. */
internal data class NuxArchiveLimits(
    val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    val maxEntryBytes: Int = DEFAULT_MAX_ENTRY_BYTES,
    val maxTotalBytes: Int = DEFAULT_MAX_TOTAL_BYTES,
    val maxArchiveFileBytes: Int = DEFAULT_MAX_ARCHIVE_FILE_BYTES,
    val maxCompressionRatio: Long = DEFAULT_MAX_COMPRESSION_RATIO,
) {
    companion object {
        const val DEFAULT_MAX_ENTRIES = 512
        const val DEFAULT_MAX_ENTRY_BYTES = 32 * 1024 * 1024
        const val DEFAULT_MAX_TOTAL_BYTES = 128 * 1024 * 1024
        const val DEFAULT_MAX_ARCHIVE_FILE_BYTES = (128 + 4) * 1024 * 1024
        const val DEFAULT_MAX_COMPRESSION_RATIO = 100L
        const val RATIO_GUARD_MIN_UNCOMPRESSED = 64L * 1024L

        val DEFAULT = NuxArchiveLimits()
    }
}

/**
 * Hardened, bounded `.nux` ZIP archive reader with 1-for-1 security parity with
 * `nux-bundle-verify/src/archive.rs` and iOS `NuxArchiveReader`.
 *
 * Defends against Zip Slip (`..`, leading `/`, `\`, NUL), parser differentials
 * (LFH vs CD cross-checks, contiguous non-overlapping local records, zero trailing
 * garbage past EOCD), symlinks / special POSIX modes, encrypted / data-descriptor
 * entries, duplicate paths, zip bombs (entry count, per-entry size, total size,
 * compression ratio, and streaming raw-DEFLATE output cap), and CRC-32 corruption.
 */
internal class NuxArchiveReader(
    private val bytes: ByteArray,
    private val limits: NuxArchiveLimits = NuxArchiveLimits.DEFAULT,
) {
    private data class IndexedEntry(
        val method: Int,
        val crc: Long,
        val compressedLength: Int,
        val uncompressedLength: Int,
        val dataOffset: Int,
    )

    private val entries: Map<String, IndexedEntry>

    val entryPaths: List<String>
        get() = entries.keys.sorted()

    fun contains(path: String): Boolean = entries.containsKey(path)

    init {
        if (bytes.size > limits.maxArchiveFileBytes) {
            throw NuxError.LimitExceeded(
                what = "archive file size",
                limit = limits.maxArchiveFileBytes.toLong(),
                actual = bytes.size.toLong(),
            )
        }
        if (bytes.size < 22) {
            throw NuxError.InvalidArchive("archive too small to contain ZIP End of Central Directory")
        }
        val eocdAt = bytes.size - 22
        if (readU32(bytes, eocdAt) != EOCD_SIG) {
            throw NuxError.InvalidArchive(
                "missing ZIP EOCD at end of archive (comments or trailing garbage are rejected)",
            )
        }
        val diskNum = readU16(bytes, eocdAt + 4)
        val cdDisk = readU16(bytes, eocdAt + 6)
        val entriesDisk = readU16(bytes, eocdAt + 8)
        val entriesTotal = readU16(bytes, eocdAt + 10)
        val cdSizeLong = readU32(bytes, eocdAt + 12)
        val cdOffsetLong = readU32(bytes, eocdAt + 16)
        val commentLen = readU16(bytes, eocdAt + 20)

        if (diskNum != 0 || cdDisk != 0 || entriesDisk != entriesTotal || commentLen != 0) {
            throw NuxError.InvalidArchive("multi-disk archives and EOCD comments are rejected")
        }
        if (entriesTotal > limits.maxEntries) {
            throw NuxError.LimitExceeded(
                what = "archive entries",
                limit = limits.maxEntries.toLong(),
                actual = entriesTotal.toLong(),
            )
        }
        if (cdOffsetLong + cdSizeLong != eocdAt.toLong()) {
            throw NuxError.InvalidArchive("central directory does not end immediately before EOCD")
        }
        val cdOffset = cdOffsetLong.toInt()
        val cdEnd = eocdAt

        val indexed = LinkedHashMap<String, IndexedEntry>(entriesTotal)
        val localRanges = ArrayList<Pair<Int, Int>>(entriesTotal)
        var cursor = cdOffset
        var totalUncompressed = 0L

        for (i in 0 until entriesTotal) {
            if (cursor + 46 > cdEnd) {
                throw NuxError.InvalidArchive("truncated central directory header")
            }
            if (readU32(bytes, cursor) != CENTRAL_DIR_HEADER_SIG) {
                throw NuxError.InvalidArchive("invalid central directory entry signature")
            }

            val versionMadeBy = readU16(bytes, cursor + 4)
            val flags = readU16(bytes, cursor + 8)
            val method = readU16(bytes, cursor + 10)
            val crc = readU32(bytes, cursor + 16)
            val compressedLenLong = readU32(bytes, cursor + 20)
            val uncompressedLenLong = readU32(bytes, cursor + 24)
            val nameLen = readU16(bytes, cursor + 28)
            val extraLen = readU16(bytes, cursor + 30)
            val entryCommentLen = readU16(bytes, cursor + 32)
            val externalAttrs = readU32(bytes, cursor + 38)
            val localOffsetLong = readU32(bytes, cursor + 42)

            if ((flags and 0x0001) != 0) {
                throw NuxError.InvalidArchive("encrypted archive entries are rejected")
            }
            if ((flags and 0x0008) != 0) {
                throw NuxError.InvalidArchive("data-descriptor archive entries are rejected")
            }
            if (method != METHOD_STORED && method != METHOD_DEFLATE) {
                throw NuxError.InvalidArchive("unsupported ZIP compression method $method")
            }
            if ((versionMadeBy ushr 8) == 3) {
                val fileType = ((externalAttrs ushr 16) and 0xF000L).toInt()
                if (fileType != 0 && fileType != 0x8000) {
                    throw NuxError.InvalidArchive("non-regular POSIX file mode 0x${fileType.toString(16)} is rejected")
                }
            }

            val nameStart = cursor + 46
            val nameEnd = nameStart + nameLen
            val nextCursor = nameEnd + extraLen + entryCommentLen
            if (nameEnd > cdEnd || nextCursor > cdEnd) {
                throw NuxError.InvalidArchive("central directory entry extends past central directory")
            }

            val path = decodeStrictUtf8(bytes, nameStart, nameLen)
                ?: throw NuxError.InvalidArchive("non-UTF-8 archive entry path")
            try {
                NuxBundleManifest.validateRelativePath(path, label = "archive entry")
            } catch (_: NuxError) {
                throw NuxError.InvalidArchive("unsafe archive path '$path'")
            }
            if (indexed.containsKey(path)) {
                throw NuxError.InvalidArchive("duplicate archive entry '$path'")
            }
            if (uncompressedLenLong > limits.maxEntryBytes.toLong()) {
                throw NuxError.LimitExceeded(
                    what = "archive entry size",
                    limit = limits.maxEntryBytes.toLong(),
                    actual = uncompressedLenLong,
                )
            }
            totalUncompressed += uncompressedLenLong
            if (totalUncompressed > limits.maxTotalBytes.toLong()) {
                throw NuxError.LimitExceeded(
                    what = "archive total size",
                    limit = limits.maxTotalBytes.toLong(),
                    actual = totalUncompressed,
                )
            }
            if (method == METHOD_STORED && compressedLenLong != uncompressedLenLong) {
                throw NuxError.InvalidArchive("stored entry '$path' has mismatched compressed/uncompressed lengths")
            }
            if (method == METHOD_DEFLATE && uncompressedLenLong > NuxArchiveLimits.RATIO_GUARD_MIN_UNCOMPRESSED) {
                if (compressedLenLong == 0L) {
                    throw NuxError.InvalidArchive("compressed entry '$path' has zero compressed bytes")
                }
                val ratio = uncompressedLenLong / compressedLenLong
                if (ratio > limits.maxCompressionRatio) {
                    throw NuxError.LimitExceeded(
                        what = "archive compression ratio",
                        limit = limits.maxCompressionRatio,
                        actual = ratio,
                    )
                }
            }

            // Cross-check Local File Header against Central Directory.
            if (localOffsetLong + 30L > cdOffset.toLong()) {
                throw NuxError.InvalidArchive("local file header out of bounds for '$path'")
            }
            val localOffset = localOffsetLong.toInt()
            if (readU32(bytes, localOffset) != LOCAL_FILE_HEADER_SIG) {
                throw NuxError.InvalidArchive("invalid local file header signature for '$path'")
            }
            val lfhFlags = readU16(bytes, localOffset + 6)
            val lfhMethod = readU16(bytes, localOffset + 8)
            val lfhCrc = readU32(bytes, localOffset + 14)
            val lfhCompLen = readU32(bytes, localOffset + 18)
            val lfhUncompLen = readU32(bytes, localOffset + 22)
            val lfhNameLen = readU16(bytes, localOffset + 26)
            val lfhExtraLen = readU16(bytes, localOffset + 28)

            if (lfhFlags != flags ||
                lfhMethod != method ||
                lfhCrc != crc ||
                lfhCompLen != compressedLenLong ||
                lfhUncompLen != uncompressedLenLong ||
                lfhNameLen != nameLen
            ) {
                throw NuxError.InvalidArchive("local file header mismatch for '$path'")
            }
            val lfhNameStart = localOffset + 30
            val lfhDataStart = lfhNameStart + lfhNameLen + lfhExtraLen
            val lfhDataEndLong = lfhDataStart.toLong() + compressedLenLong
            if (lfhDataStart > cdOffset || lfhDataEndLong > cdOffset.toLong()) {
                throw NuxError.InvalidArchive("local file payload out of bounds for '$path'")
            }
            for (k in 0 until nameLen) {
                if (bytes[lfhNameStart + k] != bytes[nameStart + k]) {
                    throw NuxError.InvalidArchive("local file header filename differs from central directory for '$path'")
                }
            }
            val lfhDataEnd = lfhDataEndLong.toInt()
            localRanges.add(localOffset to lfhDataEnd)
            indexed[path] = IndexedEntry(
                method = method,
                crc = crc,
                compressedLength = compressedLenLong.toInt(),
                uncompressedLength = uncompressedLenLong.toInt(),
                dataOffset = lfhDataStart,
            )
            cursor = nextCursor
        }
        if (cursor != cdEnd) {
            throw NuxError.InvalidArchive("trailing bytes inside central directory")
        }

        // Enforce contiguous, non-overlapping local records spanning [0, cdOffset).
        localRanges.sortBy { it.first }
        var expectedStart = 0
        for ((start, end) in localRanges) {
            if (start != expectedStart) {
                throw NuxError.InvalidArchive("non-contiguous or overlapping local file headers in archive")
            }
            expectedStart = end
        }
        if (expectedStart != cdOffset) {
            throw NuxError.InvalidArchive("gap between last local entry and central directory")
        }

        entries = indexed
    }

    /** Reads, inflates (bounded), and CRC-32-verifies the entry at normalized relative [path]. */
    fun readEntry(path: String): ByteArray {
        val entry = entries[path] ?: throw NuxError.AssetNotFound(path)
        val out = when (entry.method) {
            METHOD_STORED -> bytes.copyOfRange(entry.dataOffset, entry.dataOffset + entry.compressedLength)
            METHOD_DEFLATE -> inflateBounded(
                data = bytes,
                offset = entry.dataOffset,
                length = entry.compressedLength,
                expectedLength = entry.uncompressedLength,
                path = path,
            )
            else -> throw NuxError.InvalidArchive("unsupported ZIP compression method ${entry.method}")
        }
        if (out.size != entry.uncompressedLength) {
            throw NuxError.InvalidArchive(
                "archive entry '$path' inflated to ${out.size} bytes, expected ${entry.uncompressedLength}",
            )
        }
        val crc = CRC32()
        crc.update(out)
        if (crc.value != entry.crc) {
            throw NuxError.InvalidArchive("CRC-32 mismatch for archive entry '$path'")
        }
        return out
    }

    private fun inflateBounded(
        data: ByteArray,
        offset: Int,
        length: Int,
        expectedLength: Int,
        path: String,
    ): ByteArray {
        val maxAllowed = minOf(expectedLength, limits.maxEntryBytes)
        val inflater = Inflater(true) // raw DEFLATE (nowrap = true)
        try {
            inflater.setInput(data, offset, length)
            val output = ByteArrayOutputStream(minOf(maxAllowed, 65_536))
            val chunk = ByteArray(16 * 1024)
            var total = 0
            while (!inflater.finished()) {
                val n = try {
                    inflater.inflate(chunk)
                } catch (error: Throwable) {
                    throw NuxError.InvalidArchive("DEFLATE error for '$path': ${error.message}")
                }
                if (n > 0) {
                    total += n
                    if (total > maxAllowed) {
                        throw NuxError.LimitExceeded(
                            what = "archive entry '$path' inflated size",
                            limit = maxAllowed.toLong(),
                            actual = total.toLong(),
                        )
                    }
                    output.write(chunk, 0, n)
                } else if (inflater.needsDictionary() || inflater.needsInput()) {
                    throw NuxError.InvalidArchive("truncated DEFLATE stream for '$path'")
                }
            }
            if (inflater.remaining != 0) {
                throw NuxError.InvalidArchive("trailing compressed bytes after DEFLATE end for '$path'")
            }
            return output.toByteArray()
        } finally {
            inflater.end()
        }
    }

    companion object {
        private const val LOCAL_FILE_HEADER_SIG = 0x0403_4B50L
        private const val CENTRAL_DIR_HEADER_SIG = 0x0201_4B50L
        private const val EOCD_SIG = 0x0605_4B50L
        private const val METHOD_STORED = 0
        private const val METHOD_DEFLATE = 8

        internal fun looksLikeZip(bytes: ByteArray): Boolean =
            bytes.size >= 4 && readU32(bytes, 0) == LOCAL_FILE_HEADER_SIG

        private fun readU16(bytes: ByteArray, offset: Int): Int =
            (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

        private fun readU32(bytes: ByteArray, offset: Int): Long =
            (bytes[offset].toLong() and 0xFFL) or
                ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
                ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
                ((bytes[offset + 3].toLong() and 0xFFL) shl 24)

        private fun decodeStrictUtf8(bytes: ByteArray, offset: Int, length: Int): String? = runCatching {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, offset, length))
                .toString()
        }.getOrNull()
    }
}
