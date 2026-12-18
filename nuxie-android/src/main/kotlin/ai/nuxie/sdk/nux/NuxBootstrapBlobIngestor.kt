package ai.nuxie.sdk.nux

import ai.nuxie.sdk.logging.NuxieLog
import ai.nuxie.sdk.sync.SyncInlineBlob
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/**
 * Fail-closed validator and ingester for inline `POST /v1/sync` bootstrap `blobs`.
 *
 * Every inline blob must satisfy ALL checks before any byte is written to [NuxFiles]:
 * 1. Its key is a valid lowercase 64-hex SHA-256 referenced by at least one
 *    Ed25519-verified [NuxPublication]'s `plan.sha256` or declared `asset.sha256`
 *    (with consistent declared byte size across publications).
 * 2. Its `encoding` is `"gzip"`.
 * 3. Its declared `rawSizeBytes` matches the Ed25519-signed manifest's `sizeBytes`
 *    and sits within [maxDecompressedBlobBytes].
 * 4. Its Base64 payload decodes strictly within [maxCompressedBlobBytes].
 * 5. Bounded gzip decompression produces exact `decodedBytes.size == rawSizeBytes`
 *    (aborting immediately if a zip bomb exceeds the expected byte count or hard cap).
 * 6. `SHA-256(decodedBytes)` equals the blob key (and manifest digest).
 *
 * Plans are persisted with `durable = true` (`fd.sync()`) while replaceable code/media
 * blobs use `durable = false`. Any invalid, tampered, oversized, or unreferenced entry
 * is silently dropped (logged) so [NuxFiles] falls back cleanly to normal CDN fetches.
 */
internal object NuxBootstrapBlobIngestor {
    private const val LOG_TAG = "NuxBootstrapBlobs"
    private val SHA256_REGEX = Regex("^[a-f0-9]{64}$")

    /** Hard ceiling on any single compressed inline blob payload (1 MiB; server cap is 512 KiB). */
    const val DEFAULT_MAX_COMPRESSED_BLOB_BYTES: Int = 1_048_576

    /** Hard ceiling on any single decompressed inline blob payload (4 MiB). */
    const val DEFAULT_MAX_DECOMPRESSED_BLOB_BYTES: Long = 4L * 1024L * 1024L

    data class Result(
        val ingestedHashes: Set<String>,
        val rejectedHashes: Set<String>,
    )

    private data class ExpectedBlob(
        val sizeBytes: Long,
        val durable: Boolean,
        val conflicted: Boolean = false,
    )

    fun ingest(
        blobs: Map<String, SyncInlineBlob>,
        verifiedPublications: List<NuxPublication>,
        files: NuxFiles,
        maxCompressedBlobBytes: Int = DEFAULT_MAX_COMPRESSED_BLOB_BYTES,
        maxDecompressedBlobBytes: Long = DEFAULT_MAX_DECOMPRESSED_BLOB_BYTES,
    ): Result {
        if (blobs.isEmpty() || verifiedPublications.isEmpty()) {
            return Result(
                ingestedHashes = emptySet(),
                rejectedHashes = blobs.keys.toSet(),
            )
        }

        val expectedBySha = buildExpectedMap(verifiedPublications)
        val ingested = LinkedHashSet<String>()
        val rejected = LinkedHashSet<String>()

        for ((sha256, blob) in blobs) {
            val expected = expectedBySha[sha256]
            if (!SHA256_REGEX.matches(sha256) || expected == null || expected.conflicted) {
                NuxieLog.w(
                    LOG_TAG,
                    "Rejected unreferenced or conflicting inline bootstrap blob",
                    null,
                    NuxieLog.sensitive("sha256", sha256),
                )
                rejected.add(sha256)
                continue
            }
            val decoded = decodeAndVerifyBlob(
                sha256 = sha256,
                blob = blob,
                expectedSizeBytes = expected.sizeBytes,
                maxCompressedBlobBytes = maxCompressedBlobBytes,
                maxDecompressedBlobBytes = maxDecompressedBlobBytes,
            )
            if (decoded == null) {
                rejected.add(sha256)
                continue
            }
            val written = runCatching {
                files.ingestVerifiedBlob(
                    sha256 = sha256,
                    bytes = decoded,
                    expectedSize = expected.sizeBytes,
                    durable = expected.durable,
                )
            }.getOrNull()
            if (written != null) {
                ingested.add(sha256)
            } else {
                rejected.add(sha256)
            }
        }
        return Result(ingestedHashes = ingested, rejectedHashes = rejected)
    }

    private fun buildExpectedMap(verifiedPublications: List<NuxPublication>): Map<String, ExpectedBlob> {
        val expected = LinkedHashMap<String, ExpectedBlob>()

        fun record(sha256: String, sizeBytes: Long, durable: Boolean) {
            if (!SHA256_REGEX.matches(sha256) || sizeBytes < 0L) return
            val existing = expected[sha256]
            if (existing == null) {
                expected[sha256] = ExpectedBlob(sizeBytes = sizeBytes, durable = durable)
            } else if (existing.sizeBytes != sizeBytes) {
                expected[sha256] = existing.copy(conflicted = true)
            } else if (durable && !existing.durable) {
                expected[sha256] = existing.copy(durable = true)
            }
        }

        for (pub in verifiedPublications) {
            record(pub.plan.sha256, pub.plan.sizeBytes, durable = true)
            for (asset in pub.assets) {
                record(asset.sha256, asset.sizeBytes, durable = false)
            }
        }
        return expected
    }

    private fun decodeAndVerifyBlob(
        sha256: String,
        blob: SyncInlineBlob,
        expectedSizeBytes: Long,
        maxCompressedBlobBytes: Int,
        maxDecompressedBlobBytes: Long,
    ): ByteArray? {
        if (blob.encoding != "gzip") {
            NuxieLog.w(
                LOG_TAG,
                "Rejected inline bootstrap blob with unsupported encoding",
                null,
                NuxieLog.sensitive("encoding", blob.encoding),
            )
            return null
        }
        if (blob.rawSizeBytes != expectedSizeBytes ||
            blob.rawSizeBytes < 0L ||
            blob.rawSizeBytes > maxDecompressedBlobBytes ||
            blob.rawSizeBytes > Int.MAX_VALUE.toLong()
        ) {
            NuxieLog.w(
                LOG_TAG,
                "Rejected inline bootstrap blob with unexpected or oversized raw_size_bytes",
                null,
                NuxieLog.sensitive("sha256", sha256),
            )
            return null
        }
        val compressed = NuxBundleSignatureVerifier.decodeBase64Strict(
            value = blob.dataBase64,
            maxDecodedBytes = maxCompressedBlobBytes,
        ) ?: run {
            NuxieLog.w(
                LOG_TAG,
                "Rejected inline bootstrap blob with invalid or oversized base64 payload",
                null,
                NuxieLog.sensitive("sha256", sha256),
            )
            return null
        }

        val decoded = gunzipBounded(
            compressed = compressed,
            exactExpectedSize = expectedSizeBytes,
            hardCapBytes = minOf(expectedSizeBytes, maxDecompressedBlobBytes),
        ) ?: run {
            NuxieLog.w(
                LOG_TAG,
                "Rejected inline bootstrap blob after bounded gunzip failure or size mismatch",
                null,
                NuxieLog.sensitive("sha256", sha256),
            )
            return null
        }

        val actualSha = NuxDisk.bytesToHex(MessageDigest.getInstance("SHA-256").digest(decoded))
        if (actualSha != sha256) {
            NuxieLog.w(
                LOG_TAG,
                "Rejected inline bootstrap blob with SHA-256 digest mismatch",
                null,
                NuxieLog.sensitive("sha256", sha256),
            )
            return null
        }
        return decoded
    }

    private fun gunzipBounded(
        compressed: ByteArray,
        exactExpectedSize: Long,
        hardCapBytes: Long,
    ): ByteArray? {
        if (exactExpectedSize < 0L || exactExpectedSize > hardCapBytes) return null
        val initialCapacity = exactExpectedSize.coerceIn(0L, 64L * 1024L).toInt()
        val output = ByteArrayOutputStream(initialCapacity)
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        return try {
            GZIPInputStream(ByteArrayInputStream(compressed)).use { gzip ->
                while (true) {
                    val remaining = hardCapBytes - total
                    // Read up to remaining + 1 so any single extra decompressed byte triggers immediate rejection.
                    val maxToRead = if (remaining >= buffer.size.toLong()) {
                        buffer.size
                    } else {
                        minOf(buffer.size, remaining.toInt() + 1)
                    }
                    val read = gzip.read(buffer, 0, maxToRead)
                    if (read < 0) break
                    total += read
                    if (total > hardCapBytes) {
                        return null
                    }
                    output.write(buffer, 0, read)
                }
            }
            if (total != exactExpectedSize) return null
            val bytes = output.toByteArray()
            if (bytes.size.toLong() != exactExpectedSize) return null
            bytes
        } catch (_: Throwable) {
            null
        }
    }
}
