package ai.nuxie.sdk.identity

import ai.nuxie.sdk.sync.SyncUuid

/** Synchronous snapshot of the active customer on this device. */
internal data class IdentitySnapshot(
    val distinctId: String,
    val anonymousId: String,
    val isIdentified: Boolean,
    val personGeneration: Long,
)

internal data class IdentifyTransition(
    val changed: Boolean,
    val personChanged: Boolean,
    val snapshot: IdentitySnapshot,
)

/**
 * Lightweight, thread-safe customer identity state synchronized with `SyncStore` (`sync-*.db`).
 *
 * Durable identity lives in `SyncStore` (`install_meta.initial_distinct_id`,
 * `install_meta.current_distinct_id`, and `install_meta.person_generation`).
 * `IdentityService` mirrors the active values synchronously in memory so
 * `distinctId`, `anonymousId`, `isIdentified`, and Nux person checks stay 0ms non-blocking.
 */
internal class IdentityService(
    initialDistinctId: String = generateAnonymousId(),
    currentDistinctId: String = initialDistinctId,
    personGeneration: Long = 1L,
) : IdentityProvider {
    private val lock = Any()
    private var anonymousIdValue: String = initialDistinctId
    private var distinctIdValue: String = currentDistinctId
    private var identifiedValue: Boolean =
        (currentDistinctId != initialDistinctId) && !isAnonymousFormat(currentDistinctId)
    private var personValue: Long = maxOf(1L, personGeneration)
    private var revisionValue: Long = 0L

    fun snapshot(): IdentitySnapshot = synchronized(lock) {
        IdentitySnapshot(
            distinctId = distinctIdValue,
            anonymousId = anonymousIdValue,
            isIdentified = identifiedValue,
            personGeneration = personValue,
        )
    }

    override fun distinctId(): String = synchronized(lock) { distinctIdValue }

    override fun anonymousId(): String = synchronized(lock) { anonymousIdValue }

    override fun rawDistinctId(): String? = synchronized(lock) {
        if (identifiedValue) distinctIdValue else null
    }

    override val isIdentified: Boolean
        get() = synchronized(lock) { identifiedValue }

    override fun customerKind(distinctId: String): CustomerKind = synchronized(lock) {
        when (distinctId) {
            distinctIdValue -> if (identifiedValue) CustomerKind.IDENTIFIED else CustomerKind.ANONYMOUS
            anonymousIdValue -> CustomerKind.ANONYMOUS
            else -> CustomerKind.IDENTIFIED
        }
    }

    override fun person(ifCurrentDistinctId: String): Long? = synchronized(lock) {
        if (distinctIdValue == ifCurrentDistinctId) personValue else null
    }

    override fun distinctIdAndPerson(): Pair<String, Long?> = synchronized(lock) {
        distinctIdValue to personValue
    }

    override fun captureScope(): IdentityScope = synchronized(lock) {
        IdentityScope(distinctIdValue, revisionValue, personValue)
    }

    override fun isCurrentScope(scope: IdentityScope): Boolean = synchronized(lock) {
        revisionValue == scope.revision &&
            distinctIdValue == scope.distinctId &&
            (scope.person == null || personValue == scope.person)
    }

    /**
     * Switches to [newDistinctId].
     *
     * Preserves `personGeneration` through an anonymous user's first sign-in so an active
     * Nux Experience continues uninterrupted; bumps `personGeneration` when switching between
     * two distinct identified accounts.
     */
    fun applyIdentify(newDistinctId: String): IdentifyTransition = synchronized(lock) {
        val distinctChanged = distinctIdValue != newDistinctId
        val wasIdentified = identifiedValue
        val changed = distinctChanged || !wasIdentified
        val personChanged = wasIdentified && distinctChanged
        distinctIdValue = newDistinctId
        identifiedValue = true
        if (personChanged) {
            personValue += 1L
        }
        if (changed) {
            revisionValue += 1L
        }
        IdentifyTransition(
            changed = changed,
            personChanged = personChanged,
            snapshot = IdentitySnapshot(
                distinctId = distinctIdValue,
                anonymousId = anonymousIdValue,
                isIdentified = identifiedValue,
                personGeneration = personValue,
            ),
        )
    }

    /** Resets to a fresh anonymous ID for `SyncCoordinator.resetInstall`. */
    fun applyReset(newAnonymousId: String): IdentitySnapshot = synchronized(lock) {
        anonymousIdValue = newAnonymousId
        distinctIdValue = newAnonymousId
        identifiedValue = false
        personValue += 1L
        revisionValue += 1L
        IdentitySnapshot(
            distinctId = distinctIdValue,
            anonymousId = anonymousIdValue,
            isIdentified = identifiedValue,
            personGeneration = personValue,
        )
    }

    /**
     * Switches the active in-memory identity plane (entering/resetting/exiting an isolated
     * `PreviewSession`), monotonically advancing `personGeneration` and `revision` so in-flight
     * feature reads, purchases, and Experience deliveries never cross plane boundaries.
     */
    fun applyPlaneSwitch(
        initialDistinctId: String,
        currentDistinctId: String,
    ): IdentitySnapshot = synchronized(lock) {
        anonymousIdValue = initialDistinctId
        distinctIdValue = currentDistinctId
        identifiedValue = (currentDistinctId != initialDistinctId) && !isAnonymousFormat(currentDistinctId)
        personValue += 1L
        revisionValue += 1L
        IdentitySnapshot(
            distinctId = distinctIdValue,
            anonymousId = anonymousIdValue,
            isIdentified = identifiedValue,
            personGeneration = personValue,
        )
    }

    companion object {
        private const val ANONYMOUS_PREFIX = "\$anon_"

        fun generateAnonymousId(): String = "$ANONYMOUS_PREFIX${SyncUuid.wire(SyncUuid.v7())}"

        fun isAnonymousFormat(id: String): Boolean = id.startsWith(ANONYMOUS_PREFIX)
    }
}
