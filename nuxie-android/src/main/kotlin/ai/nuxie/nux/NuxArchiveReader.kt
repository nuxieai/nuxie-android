package ai.nuxie.nux

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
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
 * Supports both file-backed random access (avoiding full-archive heap buffering
 * on large bundles) and in-memory byte arrays. Defends against Zip Slip (`..`,
 * leading `/`, `\`, NUL), parser differentials (LFH vs CD cross-checks,
 * contiguous non-overlapping local records, zero trailing garbage past EOCD),
 * symlinks / special POSIX modes, encrypted / data-descriptor entries, duplicate
 * paths, zip bombs (entry count, per-entry size, total size, compression ratio,
 * and streaming raw-DEFLATE output cap), and CRC-32 corruption.
 */
internal class NuxArchiveReader private constructor(
    private val source: ArchiveByteSource,
    private val limits: NuxArchiveLimits,
) {
    constructor(
        bytes: ByteArray,
        limits: NuxArchiveLimits = NuxArchiveLimits.DEFAULT,
    ) : this(ByteArrayArchiveSource(bytes), limits)

    constructor(
        file: File,
        limits: NuxArchiveLimits = NuxArchiveLimits.DEFAULT,
    ) : this(FileArchiveSource(file), limits)

    private interface ArchiveByteSource {
        val sizeLong: Long
        fun readSlice(offset: Int, length: Int): ByteArray
        fun streamRange(offset: Int, length: Int, consumer: (ByteArray, Int) -> Unit)
    }

    private class ByteArrayArchiveSource(private val bytes: ByteArray) : ArchiveByteSource {
        override val sizeLong: Long
            get() = bytes.size.toLong()

        override fun readSlice(offset: Int, length: Int): ByteArray =
            bytes.copyOfRange(offset, offset + length)

        override fun streamRange(offset: Int, length: Int, consumer: (ByteArray, Int) -> Unit) {
            if (length == 0) return
            val chunk = ByteArray(minOf(length, STREAM_CHUNK_BYTES))
            var remaining = length
            var cursor = offset
            while (remaining > 0) {
                val n = minOf(remaining, chunk.size)
                System.arraycopy(bytes, cursor, chunk, 0, n)
                consumer(chunk, n)
                cursor += n
                remaining -= n
            }
        }
    }

    private class FileArchiveSource(private val file: File) : ArchiveByteSource {
        private val lock = Any()

        override val sizeLong: Long = file.length()

        override fun readSlice(offset: Int, length: Int): ByteArray {
            if (length == 0) return ByteArray(0)
            return synchronized(lock) {
                try {
                    RandomAccessFile(file, "r").use { raf ->
                        raf.seek(offset.toLong())
                        val out = ByteArray(length)
                        raf.readFully(out)
                        out
                    }
                } catch (error: Throwable) {
                    throw NuxError.IoError("Failed to read archive slice from '${file.name}': ${error.message}")
                }
            }
        }

        override fun streamRange(offset: Int, length: Int, consumer: (ByteArray, Int) -> Unit) {
            if (length == 0) return
            synchronized(lock) {
                try {
                    RandomAccessFile(file, "r").use { raf ->
                        raf.seek(offset.toLong())
                        val buf = ByteArray(minOf(length, STREAM_CHUNK_BYTES))
                        var remaining = length
                        while (remaining > 0) {
                            val toRead = minOf(remaining, buf.size)
                            val n = raf.read(buf, 0, toRead)
                            if (n <= 0) {
                                throw NuxError.InvalidArchive("unexpected EOF reading archive '${file.name}'")
                            }
                            consumer(buf, n)
                            remaining -= n
                        }
                    }
                } catch (error: NuxError) {
                    throw error
                } catch (error: Throwable) {
                    throw NuxError.IoError("Failed to stream archive '${file.name}': ${error.message}")
                }
            }
        }
    }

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
        val archiveSizeLong = source.sizeLong
        if (archiveSizeLong > limits.maxArchiveFileBytes.toLong()) {
            throw NuxError.LimitExceeded(
                what = "archive file size",
                limit = limits.maxArchiveFileBytes.toLong(),
                actual = archiveSizeLong,
            )
        }
        if (archiveSizeLong < 22L) {
            throw NuxError.InvalidArchive("archive too small to contain ZIP End of Central Directory")
        }
        val archiveSize = archiveSizeLong.toInt()
        val eocdAt = archiveSize - 22
        val eocd = source.readSlice(eocdAt, 22)
        if (readU32(eocd, 0) != EOCD_SIG) {
            throw NuxError.InvalidArchive(
                "missing ZIP EOCD at end of archive (comments or trailing garbage are rejected)",
            )
        }
        val diskNum = readU16(eocd, 4)
        val cdDisk = readU16(eocd, 6)
        val entriesDisk = readU16(eocd, 8)
        val entriesTotal = readU16(eocd, 10)
        val cdSizeLong = readU32(eocd, 12)
        val cdOffsetLong = readU32(eocd, 16)
        val commentLen = readU16(eocd, 20)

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
        if (cdSizeLong > MAX_CENTRAL_DIR_BYTES.toLong()) {
            throw NuxError.LimitExceeded(
                what = "archive central directory",
                limit = MAX_CENTRAL_DIR_BYTES.toLong(),
                actual = cdSizeLong,
            )
        }
        val cdOffset = cdOffsetLong.toInt()
        val cdSize = cdSizeLong.toInt()
        val cdBytes = source.readSlice(cdOffset, cdSize)

        val indexed = LinkedHashMap<String, IndexedEntry>(entriesTotal)
        val localRanges = ArrayList<Pair<Int, Int>>(entriesTotal)
        var cursor = 0
        var totalUncompressed = 0L

        for (i in 0 until entriesTotal) {
            if (cursor + 46 > cdSize) {
                throw NuxError.InvalidArchive("truncated central directory header")
            }
            if (readU32(cdBytes, cursor) != CENTRAL_DIR_HEADER_SIG) {
                throw NuxError.InvalidArchive("invalid central directory entry signature")
            }

            val versionMadeBy = readU16(cdBytes, cursor + 4)
            val flags = readU16(cdBytes, cursor + 8)
            val method = readU16(cdBytes, cursor + 10)
            val crc = readU32(cdBytes, cursor + 16)
            val compressedLenLong = readU32(cdBytes, cursor + 20)
            val uncompressedLenLong = readU32(cdBytes, cursor + 24)
            val nameLen = readU16(cdBytes, cursor + 28)
            val extraLen = readU16(cdBytes, cursor + 30)
            val entryCommentLen = readU16(cdBytes, cursor + 32)
            val externalAttrs = readU32(cdBytes, cursor + 38)
            val localOffsetLong = readU32(cdBytes, cursor + 42)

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
            if (nameEnd > cdSize || nextCursor > cdSize) {
                throw NuxError.InvalidArchive("central directory entry extends past central directory")
            }

            val path = decodeStrictUtf8(cdBytes, nameStart, nameLen)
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
            val lfhHeader = source.readSlice(localOffset, 30)
            if (readU32(lfhHeader, 0) != LOCAL_FILE_HEADER_SIG) {
                throw NuxError.InvalidArchive("invalid local file header signature for '$path'")
            }
            val lfhFlags = readU16(lfhHeader, 6)
            val lfhMethod = readU16(lfhHeader, 8)
            val lfhCrc = readU32(lfhHeader, 14)
            val lfhCompLen = readU32(lfhHeader, 18)
            val lfhUncompLen = readU32(lfhHeader, 22)
            val lfhNameLen = readU16(lfhHeader, 26)
            val lfhExtraLen = readU16(lfhHeader, 28)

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
            val lfhNameBytes = source.readSlice(lfhNameStart, lfhNameLen)
            for (k in 0 until nameLen) {
                if (lfhNameBytes[k] != cdBytes[nameStart + k]) {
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
        if (cursor != cdSize) {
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

    /**
     * Reads, inflates (bounded by [maxBytes] BEFORE allocation), and CRC-32-verifies
     * the entry at normalized relative [path].
     */
    fun readEntry(path: String, maxBytes: Int = limits.maxEntryBytes): ByteArray {
        val entry = entries[path] ?: throw NuxError.AssetNotFound(path)
        val effectiveLimit = minOf(maxBytes, limits.maxEntryBytes)
        if (entry.uncompressedLength > effectiveLimit) {
            throw NuxError.LimitExceeded(
                what = "archive entry '$path'",
                limit = effectiveLimit.toLong(),
                actual = entry.uncompressedLength.toLong(),
            )
        }
        val out = ByteArrayOutputStream(minOf(entry.uncompressedLength, 65_536))
        streamEntryVerified(path = path, maxBytes = effectiveLimit) { chunk, len ->
            out.write(chunk, 0, len)
        }
        return out.toByteArray()
    }

    /**
     * Streams, inflates, CRC-32-checks, and SHA-256-verifies [path] in constant
     * memory (without buffering the entire asset on the heap).
     */
    fun verifyEntrySha256(
        path: String,
        expectedSize: Long,
        expectedSha256: String,
        maxBytes: Int = limits.maxEntryBytes,
    ) {
        val entry = entries[path] ?: throw NuxError.AssetNotFound(path)
        if (entry.uncompressedLength.toLong() != expectedSize) {
            throw NuxError.IntegrityMismatch(path)
        }
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        streamEntryVerified(path = path, maxBytes = maxBytes) { chunk, len ->
            total += len
            digest.update(chunk, 0, len)
        }
        if (total != expectedSize) {
            throw NuxError.IntegrityMismatch(path)
        }
        val actualHex = digest.digest().joinToString("") { "%02x".format(it) }
        if (actualHex != expectedSha256) {
            throw NuxError.IntegrityMismatch(path)
        }
    }

    /**
     * Streams, inflates, CRC-32-checks, and SHA-256-verifies [path] directly into
     * [destination] without buffering the uncompressed asset in memory.
     */
    fun extractEntryToFile(
        path: String,
        destination: File,
        expectedSize: Long,
        expectedSha256: String,
        maxBytes: Int = limits.maxEntryBytes,
    ) {
        val entry = entries[path] ?: throw NuxError.AssetNotFound(path)
        if (entry.uncompressedLength.toLong() != expectedSize) {
            throw NuxError.IntegrityMismatch(path)
        }
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        FileOutputStream(destination).use { fos ->
            streamEntryVerified(path = path, maxBytes = maxBytes) { chunk, len ->
                total += len
                digest.update(chunk, 0, len)
                fos.write(chunk, 0, len)
            }
            fos.fd.sync()
        }
        if (total != expectedSize) {
            throw NuxError.IntegrityMismatch(path)
        }
        val actualHex = digest.digest().joinToString("") { "%02x".format(it) }
        if (actualHex != expectedSha256) {
            throw NuxError.IntegrityMismatch(path)
        }
    }

    private fun streamEntryVerified(
        path: String,
        maxBytes: Int,
        sink: (ByteArray, Int) -> Unit,
    ) {
        val entry = entries[path] ?: throw NuxError.AssetNotFound(path)
        val effectiveLimit = minOf(maxBytes, limits.maxEntryBytes)
        if (entry.uncompressedLength > effectiveLimit) {
            throw NuxError.LimitExceeded(
                what = "archive entry '$path'",
                limit = effectiveLimit.toLong(),
                actual = entry.uncompressedLength.toLong(),
            )
        }
        val crc = CRC32()
        var total = 0
        when (entry.method) {
            METHOD_STORED -> {
                source.streamRange(entry.dataOffset, entry.compressedLength) { chunk, len ->
                    total += len
                    if (total > effectiveLimit || total > entry.uncompressedLength) {
                        throw NuxError.LimitExceeded(
                            what = "archive entry '$path' size",
                            limit = minOf(effectiveLimit, entry.uncompressedLength).toLong(),
                            actual = total.toLong(),
                        )
                    }
                    crc.update(chunk, 0, len)
                    sink(chunk, len)
                }
            }
            METHOD_DEFLATE -> {
                val maxAllowed = minOf(entry.uncompressedLength, effectiveLimit)
                val inflater = Inflater(true) // raw DEFLATE (nowrap = true)
                try {
                    val outChunk = ByteArray(STREAM_CHUNK_BYTES)
                    var fedAny = false
                    var finishedWithTrailing = false

                    fun drainInflater() {
                        while (!inflater.finished()) {
                            val n = try {
                                inflater.inflate(outChunk)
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
                                crc.update(outChunk, 0, n)
                                sink(outChunk, n)
                            } else if (inflater.finished()) {
                                break
                            } else if (inflater.needsDictionary()) {
                                throw NuxError.InvalidArchive("preset dictionary unsupported in DEFLATE stream for '$path'")
                            } else if (inflater.needsInput()) {
                                break
                            }
                        }
                    }

                    source.streamRange(entry.dataOffset, entry.compressedLength) { inChunk, len ->
                        if (inflater.finished()) {
                            if (len > 0) finishedWithTrailing = true
                            return@streamRange
                        }
                        fedAny = true
                        inflater.setInput(inChunk, 0, len)
                        drainInflater()
                        if (inflater.finished() && inflater.remaining != 0) {
                            finishedWithTrailing = true
                        }
                    }
                    if (!fedAny) {
                        drainInflater()
                    }
                    if (!inflater.finished()) {
                        throw NuxError.InvalidArchive("truncated DEFLATE stream for '$path'")
                    }
                    if (finishedWithTrailing || inflater.remaining != 0) {
                        throw NuxError.InvalidArchive("trailing compressed bytes after DEFLATE end for '$path'")
                    }
                } finally {
                    inflater.end()
                }
            }
            else -> throw NuxError.InvalidArchive("unsupported ZIP compression method ${entry.method}")
        }
        if (total != entry.uncompressedLength) {
            throw NuxError.InvalidArchive(
                "archive entry '$path' inflated to $total bytes, expected ${entry.uncompressedLength}",
            )
        }
        if (crc.value != entry.crc) {
            throw NuxError.InvalidArchive("CRC-32 mismatch for archive entry '$path'")
        }
    }

    companion object {
        private const val LOCAL_FILE_HEADER_SIG = 0x0403_4B50L
        private const val CENTRAL_DIR_HEADER_SIG = 0x0201_4B50L
        private const val EOCD_SIG = 0x0605_4B50L
        private const val METHOD_STORED = 0
        private const val METHOD_DEFLATE = 8
        private const val STREAM_CHUNK_BYTES = 16 * 1024
        private const val MAX_CENTRAL_DIR_BYTES = 4 * 1024 * 1024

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
