package ai.nuxie.sdk.runtime

import ai.nuxie.sdk.logging.NuxieLog
import java.util.UUID

/**
 * Shared across runtime lanes (both published Experiences and Nux machine
 * Experiences). Revocation retains capacity until decoder disposal is
 * acknowledged with [release] or [withdraw].
 */
internal class ExperienceVideoDecoderPool(
    private val budget: () -> NuxieVideoDecoderBudget,
    private val allocator: (List<NuxieVideoDecoderRequest>, NuxieVideoDecoderBudget) -> List<NuxieVideoAllocation>,
) {
    constructor(budget: () -> NuxieVideoDecoderBudget) : this(
        budget = budget,
        allocator = JniNuxieTypedRuntimeNative::videoAllocateDecoders,
    )

    companion object {
        // Shared across overlapping screens and Experiences. SDK workload
        // ceilings do not assert the platform's hardware decoder capacity.
        // Include upward rounding of the shortest sample interval.
        val productionBudget = NuxieVideoDecoderBudget(
            maxPlayers = 4, managedPlayers = 4, hardwarePlayers = 0,
            managedPixelsPerSecond = 3840L * 2160L * 61L, softwarePixelsPerSecond = 0,
        )
        val shared = ExperienceVideoDecoderPool { productionBudget }
    }

    private data class Key(val owner: UUID, val componentId: Long)
    private data class Entry(val id: Long, val request: NuxieVideoDecoderRequest)
    private var nextId = 0L
    private val entries = mutableMapOf<Key, Entry>()
    private val claims = mutableMapOf<Key, Long>()
    private val capacityListeners = mutableMapOf<UUID, () -> Unit>()

    /**
     * Registers a callback invoked when another owner releases or withdraws
     * decoder capacity, or when a higher-priority sibling preempts a claim held
     * by [owner]. Automatically removed when [remove] is called.
     */
    fun setCapacityListener(owner: UUID, listener: (() -> Unit)?) {
        synchronized(this) {
            if (listener != null) {
                capacityListeners[owner] = listener
            } else {
                capacityListeners.remove(owner)
            }
        }
    }

    /**
     * Pure allocation only: never calls into another owner's player or render lane.
     * Atomic on throw: if validation or native allocation throws, previous demand
     * entries and IDs are restored untouched.
     *
     * If this update preempts a claim still held by another owner (for example, a
     * paused host that stopped ticking), notifies that preempted owner's capacity
     * listener outside the pool lock so it can retire its decoder promptly.
     */
    fun update(owner: UUID, requests: List<NuxieVideoDecoderRequest>): Set<Long> {
        val admitted: Set<Long>
        val preemptedListeners: List<() -> Unit>
        synchronized(this) {
            require(requests.map { it.id }.toSet().size == requests.size)
            require(requests.all { it.managedSupported && !it.hardwareSupported && !it.softwareSupported })
            val limits = budget()
            val previousEntries = HashMap(entries)
            val previousNextId = nextId
            val ordered: List<Map.Entry<Key, Entry>>
            val choices: List<NuxieVideoAllocation>
            try {
                val live = requests.map { it.id }.toSet()
                entries.keys.removeAll { it.owner == owner && it.componentId !in live }
                for (request in requests.sortedBy { it.id }) {
                    val key = Key(owner, request.id)
                    val id = entries[key]?.id ?: run {
                        check(nextId < Long.MAX_VALUE) { "Video decoder identity exhausted" }
                        nextId++
                    }
                    entries[key] = Entry(id, request)
                }
                ordered = entries.entries.sortedBy { it.value.id }
                choices = allocator(ordered.map { it.value.request.copy(id = it.value.id) }, limits)
            } catch (error: Throwable) {
                entries.clear()
                entries.putAll(previousEntries)
                nextId = previousNextId
                throw error
            }
            val selected = ordered.zip(choices)
                .filter { it.second == NuxieVideoAllocation.PlatformManaged }
                .map { it.first.key }
                .toSet()
            val granted = mutableSetOf<Long>()
            for ((key, entry) in ordered) {
                if (key.owner != owner || key !in selected) continue
                val held = claims[key]
                if (held != null) {
                    if (held == entry.request.pixelsPerSecond) granted.add(key.componentId)
                    continue
                }
                if (claims.size >= minOf(limits.maxPlayers, limits.managedPlayers)) continue
                var available = limits.managedPixelsPerSecond
                for (cost in claims.values) available = if (cost > available) 0 else available - cost
                if (entry.request.pixelsPerSecond > available) continue
                claims[key] = entry.request.pixelsPerSecond
                granted.add(key.componentId)
            }
            admitted = granted
            val preemptedOwners = claims.keys
                .asSequence()
                .filter { it.owner != owner && it !in selected }
                .map { it.owner }
                .toSet()
            preemptedListeners = preemptedOwners.mapNotNull { capacityListeners[it] }
        }
        invokeListeners(preemptedListeners)
        return admitted
    }

    /** Call only after close succeeds; a timed-out close still owns its reservation. */
    fun release(owner: UUID, componentId: Long) {
        val listeners = synchronized(this) {
            if (claims.remove(Key(owner, componentId)) != null) {
                siblingListenersLocked(owner)
            } else {
                emptyList()
            }
        }
        invokeListeners(listeners)
    }

    /**
     * Removes demand entries and any active claims for occurrences that will
     * not own a live decoder (for example, when an aborted admission rolls
     * back), then notifies sibling listeners once if any claim or visible
     * demand was withdrawn.
     */
    fun withdraw(owner: UUID, componentIds: Set<Long>) {
        if (componentIds.isEmpty()) return
        val listeners = synchronized(this) {
            var freed = false
            for (componentId in componentIds) {
                val key = Key(owner, componentId)
                if (entries.remove(key)?.request?.visible == true) {
                    freed = true
                }
                if (claims.remove(key) != null) {
                    freed = true
                }
            }
            if (freed) siblingListenersLocked(owner) else emptyList()
        }
        invokeListeners(listeners)
    }

    /**
     * Removes demand entries for [componentIds] while keeping any active
     * [claims] reserved (for example, when a failed decoder's synchronous close
     * timed out and still holds native media resources until `whenReleased`).
     */
    fun withdrawDemandOnly(owner: UUID, componentIds: Set<Long>) {
        if (componentIds.isEmpty()) return
        val listeners = synchronized(this) {
            var freed = false
            for (componentId in componentIds) {
                val key = Key(owner, componentId)
                if (entries.remove(key)?.request?.visible == true) {
                    freed = true
                }
            }
            if (freed) siblingListenersLocked(owner) else emptyList()
        }
        invokeListeners(listeners)
    }

    /** Call only after all of this owner's decoders have closed successfully. */
    fun remove(owner: UUID) {
        val listeners = synchronized(this) {
            capacityListeners.remove(owner)
            var freed = false
            val entryIterator = entries.entries.iterator()
            while (entryIterator.hasNext()) {
                val entry = entryIterator.next()
                if (entry.key.owner == owner) {
                    if (entry.value.request.visible) freed = true
                    entryIterator.remove()
                }
            }
            val claimIterator = claims.entries.iterator()
            while (claimIterator.hasNext()) {
                if (claimIterator.next().key.owner == owner) {
                    freed = true
                    claimIterator.remove()
                }
            }
            if (freed) siblingListenersLocked(owner) else emptyList()
        }
        invokeListeners(listeners)
    }

    /** Number of active reservations held for [owner], for tests. */
    fun claimCount(owner: UUID): Int = synchronized(this) {
        claims.keys.count { it.owner == owner }
    }

    /** Number of active demand entries held for [owner], for tests. */
    fun entryCount(owner: UUID): Int = synchronized(this) {
        entries.keys.count { it.owner == owner }
    }

    /** Total active reservations across all owners, for tests. */
    val totalClaimCount: Int
        get() = synchronized(this) { claims.size }

    /** Number of registered capacity listeners, for tests. */
    val capacityListenerCount: Int
        get() = synchronized(this) { capacityListeners.size }

    private fun siblingListenersLocked(owner: UUID): List<() -> Unit> =
        capacityListeners.entries.mapNotNull { (key, listener) ->
            if (key == owner) null else listener
        }

    private fun invokeListeners(listeners: List<() -> Unit>) {
        for (listener in listeners) {
            try {
                listener()
            } catch (error: RuntimeException) {
                NuxieLog.w("Nuxie", "Video decoder capacity listener failed", error)
            }
        }
    }
}
