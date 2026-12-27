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
    // In-memory ONLY — never persisted to SharedPreferences, SQLite, or disk.
    private var identityProofValue: String? = null
    private var lastProofMutationOrder: Long = 0L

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

    /** Captures the current [IdentityScope] and in-memory identity proof atomically under one lock. */
    fun captureScopeAndIdentityProof(): Pair<IdentityScope, String?> = synchronized(lock) {
        IdentityScope(distinctIdValue, revisionValue, personValue) to identityProofValue
    }

    /** Returns the active in-memory identity proof, or `null` when unset. */
    fun getIdentityProof(): String? = synchronized(lock) { identityProofValue }

    /** Reads the active distinct ID and in-memory identity proof atomically together. */
    fun distinctIdAndIdentityProof(): Pair<String, String?> = synchronized(lock) {
        distinctIdValue to identityProofValue
    }

    /**
     * Updates or clears the in-memory identity proof without persisting to disk.
     * Guarded by monotonic [mutationOrder] so earlier queued facade operations cannot
     * clobber a newer `setIdentityProof` call.
     */
    fun setIdentityProof(
        proof: String?,
        mutationOrder: Long = Long.MAX_VALUE,
    ): String? = synchronized(lock) {
        val normalized = normalizeIdentityProof(proof)
        if (mutationOrder >= lastProofMutationOrder) {
            identityProofValue = normalized
            if (mutationOrder != Long.MAX_VALUE) {
                lastProofMutationOrder = mutationOrder
            }
        }
        identityProofValue
    }

    fun isProofMutationCurrent(mutationOrder: Long): Boolean = synchronized(lock) {
        lastProofMutationOrder <= mutationOrder
    }

    /**
     * Switches to [newDistinctId].
     *
     * Preserves `personGeneration` through an anonymous user's first sign-in so an active
     * Nux Experience continues uninterrupted; bumps `personGeneration` when switching between
     * two distinct identified accounts.
     *
     * Proof handling (in-memory only):
     * - If [proof] is non-blank, sets it as the active proof (unless superseded by a newer mutation).
     * - If [proof] is null/blank and [newDistinctId] differs from the previous `distinctId`,
     *   clears any stale previous user's proof (unless superseded by a newer mutation).
     * - If re-identifying the same `distinctId` without supplying a new [proof], keeps the
     *   existing in-memory proof intact.
     */
    fun applyIdentify(
        newDistinctId: String,
        proof: String? = null,
        mutationOrder: Long = Long.MAX_VALUE,
    ): IdentifyTransition = synchronized(lock) {
        val distinctChanged = distinctIdValue != newDistinctId
        val wasIdentified = identifiedValue
        val changed = distinctChanged || !wasIdentified
        val personChanged = wasIdentified && distinctChanged
        val normalizedProof = normalizeIdentityProof(proof)
        distinctIdValue = newDistinctId
        identifiedValue = true
        if (personChanged) {
            personValue += 1L
        }
        if (changed) {
            revisionValue += 1L
        }
        if (mutationOrder >= lastProofMutationOrder) {
            if (normalizedProof != null) {
                identityProofValue = normalizedProof
            } else if (distinctChanged) {
                identityProofValue = null
            }
            if (mutationOrder != Long.MAX_VALUE) {
                lastProofMutationOrder = mutationOrder
            }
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

    /** Resets to a fresh anonymous ID for `SyncCoordinator.resetInstall` and always clears any in-memory proof. */
    fun applyReset(
        newAnonymousId: String,
        mutationOrder: Long = Long.MAX_VALUE,
    ): IdentitySnapshot = synchronized(lock) {
        anonymousIdValue = newAnonymousId
        distinctIdValue = newAnonymousId
        identifiedValue = false
        personValue += 1L
        revisionValue += 1L
        identityProofValue = null
        if (mutationOrder != Long.MAX_VALUE && mutationOrder > lastProofMutationOrder) {
            lastProofMutationOrder = mutationOrder
        }
        IdentitySnapshot(
            distinctId = distinctIdValue,
            anonymousId = anonymousIdValue,
            isIdentified = identifiedValue,
            personGeneration = personValue,
        )
    }

    /**
     * Switches the active in-memory identity plane (entering/resetting/exiting an isolated
     * `PreviewSession`), monotonically advancing `personGeneration` and `revision` and clearing
     * any in-memory proof so proofs and reads never cross plane boundaries.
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
        identityProofValue = null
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

        fun normalizeIdentityProof(proof: String?): String? =
            proof?.trim()?.takeIf { it.isNotEmpty() }
    }
}
