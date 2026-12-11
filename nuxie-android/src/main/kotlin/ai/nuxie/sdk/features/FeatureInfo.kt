package ai.nuxie.sdk.features

import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/**
 * Reactive, thread-safe snapshot of the current customer's Feature access exposed as `Nuxie.features`.
 *
 * Hydrates synchronously from local `sync-*.db` on `Nuxie.setup()` (frame-0 [State.Ready] on launch 2+),
 * and updates live on every sync, purchase, spend, `/v1/wait` wake, and expiry timer transition.
 */
class FeatureInfo {
    /** Readiness of the current customer's feature snapshot. */
    sealed interface State {
        /** No `facts` snapshot has been loaded yet for the current customer. */
        object Unknown : State

        /** A local Play Store purchase is waiting on `POST /v1/purchase` confirmation. */
        object Reconciling : State

        /** Cached or live `facts` are loaded and active for the current customer. */
        object Ready : State
    }

    /** Coherent customer-scoped publication combining features, readiness, and generation metadata. */
    data class Snapshot(
        val all: Map<String, FeatureAccess> = emptyMap(),
        val state: State = State.Unknown,
        val identityGeneration: Long = 0L,
        val revision: Long = 0L,
    )

    private class PublishedSnapshot(
        val features: Map<String, FeatureAccess>,
        val state: State,
        val featuresRevision: Long,
        val identityGeneration: Long,
        val revision: Long,
    )

    private val published = MutableStateFlow(
        PublishedSnapshot(
            features = emptyMap(),
            state = State.Unknown,
            featuresRevision = 0L,
            identityGeneration = 0L,
            revision = 0L,
        ),
    )

    @Volatile
    internal var onFeatureChange: (
        featureId: String,
        oldAccess: FeatureAccess?,
        newAccess: FeatureAccess,
        isCurrent: () -> Boolean,
    ) -> Unit = { _, _, _, _ -> }

    /** Atomic snapshot combining [all], [state], `identityGeneration`, and monotonic `revision`. */
    val snapshot: StateFlow<Snapshot> = ProjectedStateFlow(
        source = published,
        project = { Snapshot(it.features, it.state, it.identityGeneration, it.revision) },
        distinctBy = { it.revision },
    )

    /** Readiness of [all] for the current customer. */
    val state: StateFlow<State> = ProjectedStateFlow(
        source = published,
        project = PublishedSnapshot::state,
        distinctBy = { it.state },
    )

    /** All currently known features keyed by feature ID. */
    val all: StateFlow<Map<String, FeatureAccess>> = ProjectedStateFlow(
        source = published,
        project = PublishedSnapshot::features,
        distinctBy = { it.featuresRevision },
    )

    // MARK: - 0ms Synchronous Reads & Fine-Grained Observation

    /** Returns `true` if [featureId] is allowed and satisfies [requiredBalance] (default `1`). */
    fun isAllowed(featureId: String, requiredBalance: Int = 1): Boolean =
        all.value[featureId]?.canAfford(requiredBalance) ?: false

    /** Returns `true` if [featureId] is unlimited or has a positive remaining balance. */
    fun hasBalance(featureId: String): Boolean =
        all.value[featureId]?.hasBalance ?: false

    /** Returns the remaining integer balance for a metered feature, or `null` for boolean/absent features. */
    fun balance(featureId: String): Int? =
        all.value[featureId]?.balance

    /** Returns the current [FeatureAccess] entry if present in the current snapshot. */
    operator fun get(featureId: String): FeatureAccess? =
        all.value[featureId]

    /**
     * Observes a single feature's [FeatureAccess] with `.distinctUntilChanged()`.
     * Absent features project as [FeatureAccess.denied].
     */
    fun feature(featureId: String): Flow<FeatureAccess> =
        all.map { it[featureId] ?: FeatureAccess.denied(featureId) }.distinctUntilChanged()

    /** Suspends until `facts`-backed Feature access is [State.Ready]. */
    suspend fun awaitReady() {
        state.filterIsInstance<State.Ready>().first()
    }

    // MARK: - Internal Publication

    /**
     * Atomically publishes a newly evaluated feature map and readiness state.
     *
     * Lock-free CAS guarantees an older `identityGeneration` can never overwrite a newer
     * generation (except explicit shutdown reset with `allowGenerationRollback = true`).
     */
    internal fun publish(
        features: Map<String, FeatureAccess>,
        state: State,
        identityGeneration: Long,
        notifyListener: Boolean = true,
        allowGenerationRollback: Boolean = false,
    ) {
        val snapshotCopy = features.toMap()
        var previousFeatures: Map<String, FeatureAccess>
        var committedGeneration: Long
        while (true) {
            val current = published.value
            if (!allowGenerationRollback && current.identityGeneration > identityGeneration) {
                return
            }
            val featuresChanged = current.features != snapshotCopy
            val stateChanged = current.state != state
            val sameGeneration = current.identityGeneration == identityGeneration
            if (sameGeneration && !featuresChanged && !stateChanged) {
                return
            }
            val next = PublishedSnapshot(
                features = if (featuresChanged) snapshotCopy else current.features,
                state = state,
                featuresRevision = current.featuresRevision + if (featuresChanged) 1L else 0L,
                identityGeneration = identityGeneration,
                revision = current.revision + 1L,
            )
            if (published.compareAndSet(current, next)) {
                previousFeatures = current.features
                committedGeneration = identityGeneration
                break
            }
        }

        if (!notifyListener) return
        val callback = onFeatureChange
        val allKeys = (previousFeatures.keys + snapshotCopy.keys).toSortedSet()
        for (featureId in allKeys) {
            if (published.value.identityGeneration != committedGeneration) return
            val oldAccess = previousFeatures[featureId]
            val newAccess = snapshotCopy[featureId] ?: FeatureAccess.denied(featureId)
            if (oldAccess != newAccess) {
                callback(featureId, oldAccess, newAccess) {
                    published.value.identityGeneration == committedGeneration
                }
            }
        }
    }

    /** Resets visible state to [State.Unknown] on identity switch or SDK shutdown. */
    internal fun reset(
        identityGeneration: Long = 0L,
        notifyListener: Boolean = false,
        allowGenerationRollback: Boolean = false,
    ) {
        publish(
            features = emptyMap(),
            state = State.Unknown,
            identityGeneration = identityGeneration,
            notifyListener = notifyListener,
            allowGenerationRollback = allowGenerationRollback,
        )
    }

    companion object {
        /** Builds a pre-populated [FeatureInfo] for Compose previews and UI tests. */
        fun preview(
            features: Map<String, FeatureAccess>,
            state: State = State.Ready,
        ): FeatureInfo = FeatureInfo().apply {
            publish(features = features, state = state, identityGeneration = 1L, notifyListener = false)
        }
    }
}

/**
 * A read-only [StateFlow] projecting one field of the published snapshot,
 * emitting only when its projection's distinct key changes.
 */
@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
private class ProjectedStateFlow<S, T>(
    private val source: StateFlow<S>,
    private val project: (S) -> T,
    private val distinctBy: (S) -> Any?,
) : StateFlow<T> {
    override val value: T get() = project(source.value)
    override val replayCache: List<T> get() = source.replayCache.map(project)
    override suspend fun collect(collector: FlowCollector<T>): Nothing {
        var lastKey: Any? = Unset
        source.collect { snapshot ->
            val key = distinctBy(snapshot)
            if (lastKey === Unset || lastKey != key) {
                lastKey = key
                collector.emit(project(snapshot))
            }
        }
    }

    private object Unset
}
