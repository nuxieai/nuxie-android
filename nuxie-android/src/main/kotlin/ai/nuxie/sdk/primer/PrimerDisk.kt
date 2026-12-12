package ai.nuxie.sdk.primer

import ai.nuxie.sdk.sync.SyncUuid
import android.annotation.SuppressLint
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Durable per-person, per-Experience, per-plan bytes persisted by a Nux device
 * (`nux_machine_disk`), written atomically beside an `.about` descriptor so
 * pruning can reopen a leaving session and drain its tracks first.
 *
 * Mirrors iOS `PrimerDisk`.
 */
internal class PrimerDisk(
    private val directory: File,
    private val renameAtomically: (File, File) -> Boolean = ::defaultRenameAtomically,
) {
    /** Identity of one persisted disk file: local person key, Experience ID, and plan SHA-256. */
    data class Kept(
        val person: Long,
        val experience: String,
        val plan: String,
    ) {
        val name: String
            get() = "${prefix(person)}${sha256Hex(experience)}-$plan"
    }

    /** Metadata written beside a disk file before the disk bytes are persisted. */
    data class About(
        val experience: String,
        val plan: String,
        val views: String,
        val sessionId: String? = null,
        val installId: UUID? = null,
    )

    /** A file about to be pruned, paired with its validated descriptor and bytes. */
    class Leaving(
        val kept: Kept,
        val about: About,
        bytes: ByteArray,
    ) {
        val bytes: ByteArray = bytes.copyOf()
    }

    /** Atomically writes the `.about` descriptor for [kept] naming [views] SHA-256 and optional Sync session/install IDs. */
    @Throws(IOException::class)
    fun describe(
        kept: Kept,
        views: String,
        sessionId: String? = null,
        installId: UUID? = null,
    ) {
        val payload = buildJsonObject {
            put("experience", JsonPrimitive(kept.experience))
            put("plan", JsonPrimitive(kept.plan))
            put("views", JsonPrimitive(views))
            if (sessionId != null) {
                put("sessionId", JsonPrimitive(sessionId))
            }
            if (installId != null) {
                put("installId", JsonPrimitive(SyncUuid.wire(installId)))
            }
        }.toString().encodeToByteArray()
        writeAtomically(File(directory, kept.name + ABOUT_SUFFIX), payload)
    }

    /** Reads the `.about` descriptor beside [kept], or `null` when absent or malformed. */
    fun readAbout(kept: Kept): About? = parseAbout(File(directory, kept.name + ABOUT_SUFFIX))

    /**
     * Returns every persisted disk file for [person] not in [kept] that has a
     * matching `.about` descriptor, sorted by filename.
     */
    fun leaving(kept: List<Kept>, person: Long): List<Leaving> {
        val keptNames = kept.mapTo(HashSet(kept.size)) { it.name }
        val personPrefix = prefix(person)
        val entries = directory.list() ?: return emptyList()
        return entries
            .filter {
                it.startsWith(personPrefix) &&
                    !it.endsWith(ABOUT_SUFFIX) &&
                    !it.endsWith(TEMP_SUFFIX) &&
                    it !in keptNames
            }
            .sorted()
            .mapNotNull { name ->
                val aboutFile = File(directory, name + ABOUT_SUFFIX)
                val about = parseAbout(aboutFile) ?: return@mapNotNull null
                val fileKey = Kept(person = person, experience = about.experience, plan = about.plan)
                if (fileKey.name != name) return@mapNotNull null
                val dataFile = File(directory, name)
                val bytes = runCatching {
                    if (dataFile.isFile) dataFile.readBytes() else null
                }.getOrNull() ?: return@mapNotNull null
                Leaving(kept = fileKey, about = about, bytes = bytes)
            }
    }

    /** Reads the bytes kept for [kept], or `null` if absent. */
    fun read(kept: Kept): ByteArray? {
        val file = File(directory, kept.name)
        return runCatching { if (file.isFile) file.readBytes() else null }.getOrNull()
    }

    /** Atomically writes [bytes] under [kept]. */
    @Throws(IOException::class)
    fun write(bytes: ByteArray, asKept: Kept) {
        writeAtomically(File(directory, asKept.name), bytes)
    }

    /** Removes [kept]'s persisted session bytes and `.about` metadata if present. */
    fun remove(kept: Kept) {
        val dataFile = File(directory, kept.name)
        if (dataFile.exists()) dataFile.delete()
        val aboutFile = File(directory, kept.name + ABOUT_SUFFIX)
        if (aboutFile.exists()) aboutFile.delete()
    }

    /** Removes every file and `.about` descriptor not in [kept], including other persons'. */
    fun keep(kept: List<Kept>) {
        val keepNames = HashSet<String>(kept.size * 2)
        for (item in kept) {
            keepNames.add(item.name)
            keepNames.add(item.name + ABOUT_SUFFIX)
        }
        val entries = directory.list() ?: return
        for (name in entries) {
            if (name !in keepNames) {
                File(directory, name).delete()
            }
        }
    }

    /** Removes every file kept for anyone other than [person]. */
    fun keepPerson(person: Long) {
        val personPrefix = prefix(person)
        val entries = directory.list() ?: return
        for (name in entries) {
            if (!name.startsWith(personPrefix)) {
                File(directory, name).delete()
            }
        }
    }

    private fun parseAbout(file: File): About? = runCatching {
        if (!file.isFile) return null
        val obj = Json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject
        val experience = (obj["experience"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        val plan = (obj["plan"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        val views = (obj["views"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        val sessionId = (obj["sessionId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val installId = (obj["installId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.let(SyncUuid::parseOrNull)
        About(
            experience = experience,
            plan = plan,
            views = views,
            sessionId = sessionId,
            installId = installId,
        )
    }.getOrNull()

    private fun writeAtomically(target: File, bytes: ByteArray) {
        if (!directory.exists() && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("Failed to create Nux disk directory: ${directory.path}")
        }
        val temp = File(directory, "${target.name}.${UUID.randomUUID()}$TEMP_SUFFIX")
        try {
            FileOutputStream(temp).use { stream ->
                stream.write(bytes)
                stream.fd.sync()
            }
            if (!renameAtomically(temp, target)) {
                throw IOException("Failed to atomically replace Nux disk file: ${target.path}")
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    companion object {
        const val ABOUT_SUFFIX = ".about"
        private const val TEMP_SUFFIX = ".tmp"

        fun prefix(person: Long): String = "${java.lang.Long.toUnsignedString(person)}-"

        fun sha256Hex(text: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray())
            val out = StringBuilder(digest.size * 2)
            for (b in digest) {
                val v = b.toInt() and 0xFF
                out.append(HEX_CHARS[v ushr 4])
                out.append(HEX_CHARS[v and 0x0F])
            }
            return out.toString()
        }

        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        internal fun defaultRenameAtomically(source: File, dest: File): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O || Build.VERSION.SDK_INT == 0) {
                try {
                    if (NioAtomicMove.tryMove(source, dest)) return true
                } catch (_: LinkageError) {
                    // Defensive fallback if java.nio.file is unavailable.
                }
            }
            return source.renameTo(dest)
        }
    }

    @SuppressLint("NewApi")
    private object NioAtomicMove {
        fun tryMove(source: File, dest: File): Boolean = try {
            Files.move(
                source.toPath(),
                dest.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
            true
        } catch (_: AtomicMoveNotSupportedException) {
            false
        }
    }
}
