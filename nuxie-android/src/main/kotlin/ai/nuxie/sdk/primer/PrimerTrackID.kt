package ai.nuxie.sdk.primer

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/**
 * Deterministic event ID of a track a Nux Experience emitted on this device:
 * UUID version 5 (RFC 9562, SHA-1) in namespace `96cbb7c6-a032-5e95-abe8-982bc54823ed`
 * (the v5 UUID of `https://nuxie.io/ns/nux-track` in the RFC 9562 URL namespace).
 *
 * Matches iOS `PrimerTrackID` byte-for-byte.
 */
internal object PrimerTrackID {
    val namespace: UUID = UUID.fromString("96cbb7c6-a032-5e95-abe8-982bc54823ed")

    private val namespaceBytes: ByteArray = ByteBuffer.allocate(16)
        .putLong(namespace.mostSignificantBits)
        .putLong(namespace.leastSignificantBits)
        .array()

    fun name(
        install: UUID,
        experience: String,
        event: String,
        properties: String,
        record: Long,
        generation: Long,
        counter: Long,
        atMillis: Long,
    ): String {
        val experienceLen = experience.encodeToByteArray().size
        val eventLen = event.encodeToByteArray().size
        return "nux-track:v1:${install.toString().lowercase(Locale.ROOT)}:$record:$generation:$counter:$atMillis:" +
            "$experienceLen:$experience:$eventLen:$event:$properties"
    }

    fun make(
        install: UUID,
        experience: String,
        event: String,
        properties: String,
        record: Long,
        generation: Long,
        counter: Long,
        atMillis: Long,
    ): UUID = version5(
        name(
            install = install,
            experience = experience,
            event = event,
            properties = properties,
            record = record,
            generation = generation,
            counter = counter,
            atMillis = atMillis,
        ),
    )

    internal fun version5(name: String): UUID {
        val digest = MessageDigest.getInstance("SHA-1")
        digest.update(namespaceBytes)
        digest.update(name.encodeToByteArray())
        val bytes = digest.digest()
        bytes[6] = ((bytes[6].toInt() and 0x0F) or 0x50).toByte()
        bytes[8] = ((bytes[8].toInt() and 0x3F) or 0x80).toByte()
        val buffer = ByteBuffer.wrap(bytes, 0, 16)
        return UUID(buffer.long, buffer.long)
    }
}
