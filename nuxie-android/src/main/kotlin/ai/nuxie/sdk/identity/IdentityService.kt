package ai.nuxie.sdk.identity

import ai.nuxie.sdk.events.JsonValueConverter
import ai.nuxie.sdk.events.TimeBasedEpochGenerator
import android.content.Context
import ai.nuxie.sdk.logging.NuxieLog as Log
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.security.SecureRandom
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.buildJsonObject

/**
 * Thread-safe, synchronous identity store persisted as JSON under
 * `files/nuxie/identity.json`, ported from the iOS `IdentityService`:
 * an in-memory snapshot guarded by a lock, per-user property maps, and
 * anonymous -> identified property migration on the first identify.
 */
internal class IdentityService(
    context: Context,
) : IdentityProvider {
    private val decisionLock = Mutex()
    // True on the thread whose synchronous bridge currently holds decisionLock.
    private val decisionHeldByThisThread = ThreadLocal<Boolean>()
    private val lock = Any()
    private val file: File

    // In-memory snapshot (guarded by lock)
    private var identifiedId: String? = null
    private var anonymousIdValue: String? = null
    private var personValue: Long = 0L
    private var userPropertiesById: MutableMap<String, JsonObject> = linkedMapOf()
    private var identityRevision = 0L

    init {
        val baseDir = File((context.applicationContext ?: context).filesDir, "nuxie")
        baseDir.mkdirs()
        file = File(baseDir, "identity.json")
        synchronized(lock) {
            loadLocked()
            var changed = false
            if (anonymousIdValue == null) {
                anonymousIdValue = TimeBasedEpochGenerator.shared.next()
                changed = true
            }
            if (personValue == 0L) {
                personValue = newPerson(after = null)
                changed = true
            }
            if (changed) {
                persistLocked()
            }
        }
    }

    override fun distinctId(): String = synchronized(lock) { effectiveIdLocked() }

    override fun anonymousId(): String = synchronized(lock) { anonymousIdLocked() }

    override fun rawDistinctId(): String? = synchronized(lock) { identifiedId }

    override val isIdentified: Boolean
        get() = synchronized(lock) { identifiedId != null }

    override fun customerKind(distinctId: String): CustomerKind = synchronized(lock) {
        when (distinctId) {
            effectiveIdLocked() ->
                if (identifiedId != null) CustomerKind.IDENTIFIED else CustomerKind.ANONYMOUS
            anonymousIdLocked() -> CustomerKind.ANONYMOUS
            // An earlier customer this device no longer knows: the server merges only owners declared anonymous.
            else -> CustomerKind.IDENTIFIED
        }
    }

    /** Identify. Migrates anonymous properties on the anon -> identified edge. */
    fun setDistinctId(distinctId: String) = withDecision {
        synchronized(lock) {
            val oldEffectiveId = effectiveIdLocked()
            val wasIdentified = identifiedId != null
            identifiedId = distinctId

            if (!wasIdentified && oldEffectiveId != distinctId) {
                val oldProperties = userPropertiesById[oldEffectiveId] ?: JsonObject(emptyMap())
                val existingNew = userPropertiesById[distinctId] ?: JsonObject(emptyMap())
                // Explicit properties already on the new id win.
                val merged = buildJsonObject {
                    oldProperties.forEach { (key, value) -> put(key, value) }
                    existingNew.forEach { (key, value) -> put(key, value) }
                }
                userPropertiesById[distinctId] = merged
                userPropertiesById.remove(oldEffectiveId)
            }
            // An anonymous person signing in stays the same person; switching
            // from one identified user to another creates a new person key.
            if (wasIdentified && oldEffectiveId != distinctId) {
                personValue = newPerson(after = personValue)
            }
            persistLocked()
            if (!wasIdentified || effectiveIdLocked() != oldEffectiveId) identityRevision += 1
        }
    }

    /** Reset to anonymous. Clears the previous identity's property bag. */
    fun reset(keepAnonymousId: Boolean) = withDecision {
        synchronized(lock) {
            val previousEffectiveId = effectiveIdLocked()
            val wasIdentified = identifiedId != null
            userPropertiesById.remove(previousEffectiveId)
            identifiedId = null
            if (!keepAnonymousId) anonymousIdValue = null
            if (anonymousIdValue == null) {
                anonymousIdValue = TimeBasedEpochGenerator.shared.next()
            }
            // The device lets go of the previous person on every reset.
            personValue = newPerson(after = personValue)
            persistLocked()
            if (wasIdentified || effectiveIdLocked() != previousEffectiveId) identityRevision += 1
        }
    }

    override fun person(ifCurrentDistinctId: String): Long? = synchronized(lock) {
        if (effectiveIdLocked() == ifCurrentDistinctId) personValue else null
    }

    override fun distinctIdAndPerson(): Pair<String, Long?> = synchronized(lock) {
        effectiveIdLocked() to personValue
    }

    override fun captureScope(): IdentityScope = synchronized(lock) {
        IdentityScope(distinctId(), identityRevision, personValue)
    }

    override fun isCurrentScope(scope: IdentityScope): Boolean = synchronized(lock) {
        identityRevision == scope.revision &&
            distinctId() == scope.distinctId &&
            (scope.person == null || personValue == scope.person)
    }

    override fun <T> withCurrentScope(scope: IdentityScope, block: () -> T): T? =
        withDecision {
            if (isCurrentScope(scope)) block() else null
        }

    override suspend fun <T> withCurrentScopeSuspending(scope: IdentityScope, block: suspend () -> T): T? =
        decisionLock.withLock {
            if (isCurrentScope(scope)) block() else null
        }

    // The public identity API remains synchronous and shares the coroutine
    // fence used by suspendable profile admission. A synchronous decision
    // re-enters on the thread that already holds the fence, as the JVM monitor
    // it replaced did and as iOS's NSRecursiveLock does: a host App Action
    // callback runs inside withCurrentScope and may call identify or reset.
    // The suspending admission runs no host code under the fence, so it takes
    // the Mutex without the thread flag and never re-enters.
    // The facade also uses this one fence for the entire identity transition,
    // including session rotation, event capture and Feature staging. A separate
    // facade lock would invert the order when an admitted App Action re-enters.
    fun <T> withDecision(block: () -> T): T {
        if (decisionHeldByThisThread.get() == true) return block()
        return runBlocking {
            decisionLock.withLock {
                decisionHeldByThisThread.set(true)
                try {
                    block()
                } finally {
                    decisionHeldByThisThread.remove()
                }
            }
        }
    }

    fun setUserProperties(properties: Map<String, Any?>) {
        if (properties.isEmpty()) return
        synchronized(lock) {
            val key = effectiveIdLocked()
            val current = userPropertiesById[key] ?: JsonObject(emptyMap())
            val incoming = JsonValueConverter.fromMap(properties)
            userPropertiesById[key] = buildJsonObject {
                current.forEach { (k, v) -> put(k, v) }
                incoming.forEach { (k, v) -> put(k, v) }
            }
            persistLocked()
        }
    }

    fun setOnceUserProperties(properties: Map<String, Any?>) {
        if (properties.isEmpty()) return
        synchronized(lock) {
            val key = effectiveIdLocked()
            val current = userPropertiesById[key] ?: JsonObject(emptyMap())
            val incoming = JsonValueConverter.fromMap(properties)
            var added = false
            val merged = buildJsonObject {
                current.forEach { (k, v) -> put(k, v) }
                incoming.forEach { (k, v) ->
                    if (!current.containsKey(k)) {
                        put(k, v)
                        added = true
                    }
                }
            }
            if (added) {
                userPropertiesById[key] = merged
                persistLocked()
            }
        }
    }

    /** User property lookup for future IR evaluation. */
    fun userProperty(key: String): Any? = synchronized(lock) {
        val properties = userPropertiesById[effectiveIdLocked()] ?: return null
        (properties[key] as? JsonPrimitive)?.let { primitive ->
            if (primitive.isString) return primitive.content
            primitive.booleanOrNull?.let { return it }
            primitive.longOrNull?.let { return it }
            primitive.doubleOrNull?.let { return it }
        }
        properties[key]
    }

    // MARK: locked helpers

    private fun effectiveIdLocked(): String = identifiedId ?: anonymousIdLocked()

    private fun anonymousIdLocked(): String =
        anonymousIdValue ?: TimeBasedEpochGenerator.shared.next().also {
            anonymousIdValue = it
            persistLocked()
        }

    private fun loadLocked() {
        if (!file.exists()) return
        runCatching {
            val root = Json.parseToJsonElement(file.readText()).jsonObject
            identifiedId = (root["distinctId"] as? JsonPrimitive)
                ?.takeIf { it.isString }?.content
            anonymousIdValue = (root["anonymousId"] as? JsonPrimitive)
                ?.takeIf { it.isString }?.content
            personValue = (root["person"] as? JsonPrimitive)
                ?.takeIf { it.isString }?.content?.toLongOrNull() ?: 0L
            val propertiesById = root["userPropertiesById"] as? JsonObject
            userPropertiesById = linkedMapOf()
            propertiesById?.forEach { (userId, value) ->
                (value as? JsonObject)?.let { userPropertiesById[userId] = it }
            }
        }.onFailure {
            Log.w(LOG_TAG, "Failed to load identity; resetting file.", it)
            file.delete()
        }
    }

    private fun persistLocked() {
        runCatching {
            val root = buildJsonObject {
                identifiedId?.let { put("distinctId", JsonPrimitive(it)) }
                anonymousIdValue?.let { put("anonymousId", JsonPrimitive(it)) }
                if (personValue != 0L) {
                    put("person", JsonPrimitive(personValue.toString()))
                }
                put(
                    "userPropertiesById",
                    JsonObject(userPropertiesById.mapValues { (_, v) -> v as JsonElement }),
                )
            }
            val temporary = File(file.parentFile, "identity.json.tmp")
            temporary.writeText(root.toString())
            if (!temporary.renameTo(file)) {
                file.writeText(root.toString())
                temporary.delete()
            }
        }.onFailure { Log.w(LOG_TAG, "Failed to persist identity", it) }
    }

    private companion object {
        const val LOG_TAG = "Nuxie"
        private val personRandom = SecureRandom()

        fun newPerson(after: Long?): Long {
            var candidate: Long
            do {
                candidate = personRandom.nextLong()
            } while (candidate == 0L || candidate == after)
            return candidate
        }
    }
}
