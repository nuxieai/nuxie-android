package ai.nuxie.sdk.billing

import ai.nuxie.sdk.events.SystemEventNames
import ai.nuxie.sdk.identity.CustomerKind
import ai.nuxie.sdk.identity.IdentityProvider
import ai.nuxie.sdk.logging.NuxieLog as Log
import ai.nuxie.sdk.preview.PreviewPurchaseHandler
import ai.nuxie.sdk.preview.PreviewSessionException
import ai.nuxie.sdk.preview.PreviewSessionState
import ai.nuxie.sdk.preview.PreviewSimulatedPurchaseOutcome
import ai.nuxie.sdk.sync.NuxieSyncApiError
import ai.nuxie.sdk.sync.SyncCoordinator
import ai.nuxie.sdk.sync.SyncCoordinatorError
import ai.nuxie.sdk.sync.SyncPlayStoreProductType
import ai.nuxie.sdk.sync.SyncPurchaseReason
import ai.nuxie.sdk.sync.SyncPurchaseResponse
import ai.nuxie.sdk.sync.SyncUuid
import android.app.Activity
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingFlowParams
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Server-authoritative checkout owner during opt-in remote migration cutover (Decision D6). */
enum class NuxieBillingAuthority(val wireName: String) {
    INCUMBENT("incumbent"),
    NUXIE("nuxie"),
    ;

    companion object {
        fun fromWireName(raw: String?): NuxieBillingAuthority? =
            entries.firstOrNull { it.wireName == raw }
    }
}

/** Server-authoritative provider migration cutover state returned by `POST /v1/sync`. */
data class NuxieMigrationState(
    val phase: String,
    val experienceCanaryPercent: Int,
    val isInExperienceCanaryCohort: Boolean,
    val billingAuthority: NuxieBillingAuthority? = null,
)

internal data class CheckoutAuthoritySnapshot(
    val delegate: NuxiePurchaseDelegate?,
    val handlingMode: PurchaseHandlingMode,
    val incumbentAuthorityBlocked: Boolean,
) {
    val isNuxieManaged: Boolean
        get() = handlingMode == PurchaseHandlingMode.NUXIE_MANAGED &&
            delegate == null &&
            !incumbentAuthorityBlocked
}

internal class PurchaseSettings(
    delegate: NuxiePurchaseDelegate?,
    handlingMode: PurchaseHandlingMode,
    passiveStoreSync: Boolean = true,
    private val allowRemoteBillingAuthoritySwitch: Boolean = false,
    initialMigrationState: NuxieMigrationState? = null,
    initialMigrationDistinctId: String? = null,
) {
    private val lock = Any()
    @Volatile private var configuredDelegate: NuxiePurchaseDelegate? = delegate
    @Volatile private var configuredHandlingMode: PurchaseHandlingMode = handlingMode
    @Volatile var passiveStoreSync: Boolean = passiveStoreSync
    @Volatile private var currentMigrationState: NuxieMigrationState? = initialMigrationState
    @Volatile private var currentMigrationDistinctId: String? =
        if (initialMigrationState == null) null else initialMigrationDistinctId

    private fun effectiveDelegateLocked(): NuxiePurchaseDelegate? {
        if (allowRemoteBillingAuthoritySwitch &&
            currentMigrationState?.billingAuthority == NuxieBillingAuthority.NUXIE
        ) {
            return null
        }
        return configuredDelegate
    }

    private fun effectiveHandlingModeLocked(): PurchaseHandlingMode {
        val authority = if (allowRemoteBillingAuthoritySwitch) {
            currentMigrationState?.billingAuthority
        } else {
            null
        }
        return when (authority) {
            NuxieBillingAuthority.NUXIE -> PurchaseHandlingMode.NUXIE_MANAGED
            NuxieBillingAuthority.INCUMBENT -> PurchaseHandlingMode.APP_MANAGED
            null -> configuredHandlingMode
        }
    }

    private fun isIncumbentAuthorityBlockedLocked(): Boolean =
        allowRemoteBillingAuthoritySwitch &&
            currentMigrationState?.billingAuthority == NuxieBillingAuthority.INCUMBENT &&
            configuredDelegate == null

    var delegate: NuxiePurchaseDelegate?
        get() = synchronized(lock) { effectiveDelegateLocked() }
        set(value) {
            synchronized(lock) { configuredDelegate = value }
        }

    var handlingMode: PurchaseHandlingMode
        get() = synchronized(lock) { effectiveHandlingModeLocked() }
        set(value) {
            synchronized(lock) { configuredHandlingMode = value }
        }

    /** Captures effective delegate, handling mode, and incumbent block state atomically under one lock. */
    fun snapshotCheckoutAuthority(): CheckoutAuthoritySnapshot = synchronized(lock) {
        CheckoutAuthoritySnapshot(
            delegate = effectiveDelegateLocked(),
            handlingMode = effectiveHandlingModeLocked(),
            incumbentAuthorityBlocked = isIncumbentAuthorityBlockedLocked(),
        )
    }

    fun migrationStateFor(activeDistinctId: String): NuxieMigrationState? = synchronized(lock) {
        val state = currentMigrationState ?: return null
        val owner = currentMigrationDistinctId ?: return null
        if (owner != activeDistinctId) return null
        state
    }

    /**
     * Updates cached migration state bound to [distinctId] and returns `true` iff effective
     * checkout authority (effective delegate presence, [handlingMode], or incumbent-block state)
     * changed.
     */
    fun setMigrationState(state: NuxieMigrationState?, distinctId: String? = null): Boolean = synchronized(lock) {
        val beforeHasDelegate = effectiveDelegateLocked() != null
        val beforeMode = effectiveHandlingModeLocked()
        val beforeBlocked = isIncumbentAuthorityBlockedLocked()
        currentMigrationState = state
        currentMigrationDistinctId = if (state == null) null else distinctId
        val afterHasDelegate = effectiveDelegateLocked() != null
        val afterMode = effectiveHandlingModeLocked()
        val afterBlocked = isIncumbentAuthorityBlockedLocked()
        beforeHasDelegate != afterHasDelegate ||
            beforeMode != afterMode ||
            beforeBlocked != afterBlocked
    }
}

internal sealed interface PurchaseSyncOutcome {
    data class Accepted(val response: SyncPurchaseResponse) : PurchaseSyncOutcome

    /**
     * [refused] is true for definitive server refusals (400/409); false for retryable failures.
     */
    data class Rejected(val refused: Boolean = false) : PurchaseSyncOutcome

    /** Active install or customer changed before submission could commit. */
    data object AbortedForScopeChange : PurchaseSyncOutcome
}

internal data class PurchaseSyncRequest(
    val reason: PurchaseSyncReason,
    val distinctId: String,
    val customerKind: CustomerKind,
    val installId: UUID? = null,
)

internal fun interface PurchaseSynchronizer {
    suspend fun sync(evidence: PurchaseEvidence, request: PurchaseSyncRequest): PurchaseSyncOutcome
}

/**
 * Submits Google Play purchase evidence directly to `POST /v1/purchase` (`type = "playstore"`)
 * through [SyncCoordinator], which commits returned `facts` atomically into `sync-*.db`.
 */
internal class SyncPurchaseSynchronizer(
    private val syncCoordinatorProvider: () -> SyncCoordinator,
) : PurchaseSynchronizer {
    constructor(syncCoordinator: SyncCoordinator) : this({ syncCoordinator })

    override suspend fun sync(
        evidence: PurchaseEvidence,
        request: PurchaseSyncRequest,
    ): PurchaseSyncOutcome = try {
        val response = syncCoordinatorProvider().submitPlayStorePurchase(
            purchaseToken = evidence.purchaseToken,
            productId = evidence.storeProductIds.firstOrNull()?.takeIf(String::isNotBlank),
            packageName = evidence.packageName.takeIf(String::isNotBlank),
            basePlanId = evidence.basePlanId,
            purchaseOptionId = evidence.purchaseOptionId,
            offerId = evidence.offerId,
            obfuscatedAccountId = evidence.obfuscatedAccountId,
            productType = evidence.productType.toSyncPlayStoreProductType(),
            reason = request.reason.toSyncPurchaseReason(),
            expectedInstallId = request.installId,
            expectedDistinctId = request.distinctId,
        )
        PurchaseSyncOutcome.Accepted(response)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (scopeError: SyncCoordinatorError) {
        when (scopeError) {
            SyncCoordinatorError.InstallResetInFlight,
            SyncCoordinatorError.IdentityChangedInFlight,
            SyncCoordinatorError.Tombstoned,
            -> PurchaseSyncOutcome.AbortedForScopeChange
        }
    } catch (apiError: NuxieSyncApiError) {
        when (apiError) {
            is NuxieSyncApiError.BadRequest,
            is NuxieSyncApiError.Conflict,
            -> PurchaseSyncOutcome.Rejected(refused = true)
            is NuxieSyncApiError.Gone,
            is NuxieSyncApiError.PreviewSessionEnded,
            -> PurchaseSyncOutcome.AbortedForScopeChange
            else -> {
                Log.w("NuxieBilling", "Play purchase sync failed", apiError)
                PurchaseSyncOutcome.Rejected(refused = false)
            }
        }
    } catch (error: Exception) {
        Log.w("NuxieBilling", "Play purchase sync failed", error)
        PurchaseSyncOutcome.Rejected(refused = false)
    }
}

internal fun String?.toSyncPlayStoreProductType(): SyncPlayStoreProductType? = when (this) {
    BillingClient.ProductType.SUBS -> SyncPlayStoreProductType.SUBSCRIPTION
    BillingClient.ProductType.INAPP -> SyncPlayStoreProductType.ONE_TIME
    else -> null
}

internal fun PurchaseSyncReason.toSyncPurchaseReason(): SyncPurchaseReason = when (this) {
    PurchaseSyncReason.PURCHASE -> SyncPurchaseReason.PURCHASE
    PurchaseSyncReason.RESTORE -> SyncPurchaseReason.RESTORE
    PurchaseSyncReason.SYNC -> SyncPurchaseReason.SYNC
}

internal class RestoreReconciliationException(message: String) : IllegalStateException(message)

internal fun outboxRetryDelayMillis(
    attempts: Int,
    initialMillis: Long = 30_000L,
    maximumMillis: Long = 3_600_000L,
): Long = (initialMillis * (1L shl (attempts.coerceIn(1, 16) - 1))).coerceAtMost(maximumMillis)

/** Why a Restore that found purchases restored none of them. */
internal enum class RestoreClaimError(val description: String) {
    OWNED_BY_ANOTHER_ACCOUNT(
        "These purchases belong to another account, so they weren't restored. Sign in to that account to use them.",
    ),
    UNCONFIRMED("Your purchases couldn't be restored right now. Check your connection and try again."),
}

internal class RestoreClaimException(val error: RestoreClaimError) : IllegalStateException(error.description)

internal class PurchaseAlreadyOwnedException : IllegalStateException("already_owned")

/**
 * Owns Google Play checkout correlation, durable evidence outbox, `POST /v1/purchase` submission
 * via [SyncCoordinator], `NUXIE_MANAGED` vs `APP_MANAGED` completion, deferred checkout recovery,
 * `NuxiePurchaseDelegate` delegation, and `NuxieTestStore` execution.
 */
internal class PurchaseService(
    private val billing: PlayBillingGateway,
    private val evidenceStore: PurchaseEvidenceStore,
    private val synchronizer: PurchaseSynchronizer,
    private val distinctId: () -> String,
    private val customerKind: (String) -> CustomerKind,
    private val installIdProvider: () -> UUID? = { null },
    private val emit: (name: String, properties: Map<String, Any?>, distinctId: String) -> Unit = { _, _, _ -> },
    private val settings: PurchaseSettings,
    private val scope: CoroutineScope,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val purchaseStorageScope: String,
    private val verifyPurchaseSignature: (String, String, String) -> Boolean =
        PlayPurchaseSignatureVerifier::verify,
    private val testStore: NuxieTestStore? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val outboxRetryInitialDelayMillis: Long = 30_000L,
    private val outboxRetryMaxDelayMillis: Long = 3_600_000L,
    private val completionInitialRetryDelayMillis: Long = 1_000L,
    private val completionMaxRetryDelayMillis: Long = 60_000L,
    private val identity: IdentityProvider? = null,
    private val onReconcilingChanged: suspend (Boolean) -> Unit = {},
    private val onFactsCommitted: suspend () -> Unit = {},
    private val previewPurchaseHandler: PreviewPurchaseHandler? = null,
) {
    private data class InFlightPurchase(
        val result: CompletableDeferred<PurchaseResult>,
        val owner: String,
        val ownerKind: CustomerKind,
        val installId: UUID?,
        val obfuscatedAccountId: String,
        val priorTokens: Set<String>,
        val product: StoreProduct,
        val nuxieManaged: Boolean,
        val checkoutId: String,
    )

    private enum class SyncResult {
        ACCEPTED,
        REFUSED,
        UNAVAILABLE,
        ABORTED,
    }

    private data class SendAnswer(val send: PurchaseSend?, val result: SyncResult)

    private val processing = Mutex()
    private val storeLock = Mutex()
    private val checkoutSlotLock = Any()
    private var activeCheckoutId: String? = null
    private val inFlight = ConcurrentHashMap<String, InFlightPurchase>()
    private val sendingLock = Any()
    private val tokenSendLocks = mutableMapOf<String, Mutex>()
    private val sendingByAdmission = mutableMapOf<Pair<String, String>, CompletableDeferred<SendAnswer>>()
    private val sendRetryJobs = ConcurrentHashMap<String, Job>()
    private val completionRetryJobs = ConcurrentHashMap<String, Job>()
    private val passiveSyncJobs = ConcurrentHashMap<UUID, Job>()
    private val managedCompletionClaims = mutableSetOf<String>()

    @Volatile private var started = false
    @Volatile private var checkoutIntakeClosed = false
    @Volatile private var outboxOff = false
    @Volatile private var launchOpen: Job? = null
    @Volatile private var lastReportedReconciling = false

    /**
     * Native Google Play checkout (`NUXIE_MANAGED` without a host delegate) always observes Play
     * purchases so Nuxie can recover and acknowledge/consume durably. In `APP_MANAGED` mode or
     * when a host [NuxiePurchaseDelegate] owns checkout, passive observation is governed by
     * `settings.passiveStoreSync`.
     */
    private val shouldObserveStorePassively: Boolean
        get() = if (settings.snapshotCheckoutAuthority().isNuxieManaged) {
            true
        } else {
            settings.passiveStoreSync
        }

    /**
     * Strict non-interference invariant: never call `acknowledgePurchase()` or `consumeAsync()`
     * in `APP_MANAGED` mode or when a host [NuxiePurchaseDelegate] owns Google Play checkout.
     */
    private val shouldManagePlayCompletion: Boolean
        get() = settings.snapshotCheckoutAuthority().isNuxieManaged

    /**
     * Pending native checkout bindings apply whenever Nuxie ran native Play checkout
     * (both `NUXIE_MANAGED` and `APP_MANAGED` without a host delegate), never for delegate checkouts.
     */
    private val shouldMatchPendingNativeBinding: Boolean
        get() {
            val authority = settings.snapshotCheckoutAuthority()
            return authority.delegate == null && !authority.incumbentAuthorityBlocked
        }

    fun handlePurchaseSettingsChanged(runRecovery: Boolean = true) {
        if (checkoutIntakeClosed || testStore != null) return
        if (previewPurchaseHandler?.isInPreviewMode() == true) return
        if (!shouldManagePlayCompletion) {
            cancelManagedCompletionWork()
        }
        if (!shouldObserveStorePassively) {
            cancelPassiveSyncJobs()
            return
        }
        if (started && runRecovery) {
            scope.launch {
                runCatching { recover() }
            }
        }
    }

    private fun cancelManagedCompletionWork() {
        val retryJobs = completionRetryJobs.values.toList()
        completionRetryJobs.clear()
        retryJobs.forEach { it.cancel() }
    }

    private fun schedulePassiveActivePurchasesSync(
        owner: String,
        ownerKind: CustomerKind,
        installId: UUID?,
        onOwnedIdsObserved: ((Set<String>, Boolean) -> Unit)? = null,
    ) {
        if (checkoutIntakeClosed || testStore != null) return
        if (previewPurchaseHandler?.isInPreviewMode() == true) return
        if (!shouldObserveStorePassively) return
        val jobId = UUID.randomUUID()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                syncPassiveActivePurchases(owner, ownerKind, installId, onOwnedIdsObserved)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Log.w("NuxieBilling", "Passive Play purchase sync failed", error)
            }
        }
        passiveSyncJobs[jobId] = job
        job.invokeOnCompletion { passiveSyncJobs.remove(jobId, job) }
        job.start()
    }

    private fun cancelPassiveSyncJobs() {
        val jobs = passiveSyncJobs.values.toList()
        passiveSyncJobs.clear()
        jobs.forEach { it.cancel() }
    }

    internal suspend fun awaitPendingPassiveSyncsForTesting() {
        while (true) {
            val active = passiveSyncJobs.values.firstOrNull() ?: break
            active.join()
        }
    }

    // MARK: - Lifecycle

    fun start() {
        if (started) return
        started = true
        val open = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (!evidenceStore.openAtLaunch()) switchOutboxOff()
        }
        launchOpen = open
        scope.launch {
            open.join()
            updateReconcilingState()
            scheduleStoredRetries()
        }
    }

    fun stopCheckoutIntake() {
        checkoutIntakeClosed = true
        synchronized(checkoutSlotLock) {
            activeCheckoutId = null
        }
        val active = inFlight.values.toList()
        inFlight.clear()
        active.forEach {
            it.result.complete(PurchaseResult.Failed(IllegalStateException("Nuxie SDK is shutting down.")))
        }
        cancelAllRetryJobs()
        cancelManagedCompletionWork()
        cancelPassiveSyncJobs()
    }

    suspend fun handleIdentityChanged() {
        updateReconcilingState()
        if (!checkoutIntakeClosed && testStore == null && previewPurchaseHandler?.isInPreviewMode() != true) {
            recover()
        }
    }

    // MARK: - Purchase Checkout

    suspend fun purchase(
        activity: Activity,
        product: StoreProduct,
        replacement: SubscriptionReplacement? = null,
        expectedOwnerDistinctId: String? = null,
    ): PurchaseResult {
        if (checkoutIntakeClosed) {
            return PurchaseResult.Failed(IllegalStateException("Nuxie SDK is shutting down."))
        }
        val owner = distinctId()
        if (expectedOwnerDistinctId != null && owner != expectedOwnerDistinctId) {
            return PurchaseResult.Failed(IllegalStateException("Customer changed before checkout could start."))
        }
        val installId = installIdProvider()

        // 0. Isolated PreviewSession simulated purchase (`side_effects == "simulated"`).
        //    Active sessions route to `POST /v1/preview/simulate-purchase`; ended sessions fail
        //    closed without ever touching Google Play Billing, Test Store, or NuxiePurchaseDelegate.
        val activePreviewHandler = previewPurchaseHandler
        when (val previewState = activePreviewHandler?.currentState()) {
            is PreviewSessionState.Active -> {
                val outcome = activePreviewHandler.purchase(
                    activity = activity,
                    product = product,
                    distinctId = owner,
                    installId = installId,
                )
                if (outcome.result is PurchaseResult.Purchased) {
                    runCatching { onFactsCommitted() }
                }
                emitPreviewSimulatedPurchaseResult(product, owner, outcome)
                return outcome.result
            }
            is PreviewSessionState.Ended -> {
                val blocked = PreviewSessionException.Ended(
                    reason = previewState.reason,
                    rawReason = previewState.rawReason,
                )
                emitPreviewPurchaseFailed(product, owner, blocked)
                return PurchaseResult.Failed(blocked)
            }
            PreviewSessionState.Inactive, null -> Unit
        }

        // 1. Nuxie Test Store (debug + pk_test_* only; never touches Play Billing or delegate).
        val activeTestStore = testStore
        if (activeTestStore != null) {
            val response = activeTestStore.purchase(
                product = product,
                distinctId = owner,
                installId = installId,
                activity = activity,
            )
            if (response.result is PurchaseResult.Purchased) {
                runCatching { onFactsCommitted() }
            }
            emitTestStorePurchaseResult(product, owner, response)
            return response.result
        }

        // 2. Capture effective checkout authority atomically so a mid-checkout remote
        //    rollback cannot split delegate admission from native completion mode.
        val checkoutAuthority = settings.snapshotCheckoutAuthority()
        val delegate = checkoutAuthority.delegate
        if (delegate != null) {
            val result = try {
                withContext(ioDispatcher) { delegate.purchase(product) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                PurchaseResult.Failed(error)
            }
            emitDelegatePurchaseResult(product, owner, result)
            if (result == PurchaseResult.Purchased && settings.passiveStoreSync) {
                schedulePassiveActivePurchasesSync(owner, customerKind(owner), installId)
            }
            return result
        }
        if (checkoutAuthority.incumbentAuthorityBlocked) {
            val blocked = IllegalStateException(
                "Remote billing authority is set to incumbent, but no NuxiePurchaseDelegate is configured.",
            )
            emitPurchaseFailed(product, owner, blocked, testStore = false)
            return PurchaseResult.Failed(blocked)
        }

        // 3. Native Google Play Billing checkout (single-checkout admission guard).
        val checkoutId = SyncUuid.wire(SyncUuid.v7())
        val admitted = synchronized(checkoutSlotLock) {
            if (checkoutIntakeClosed || activeCheckoutId != null) {
                false
            } else {
                activeCheckoutId = checkoutId
                true
            }
        }
        if (!admitted) {
            val conflict = IllegalStateException("Another Google Play checkout is already in progress.")
            emitPurchaseFailed(product, owner, conflict, testStore = false)
            return PurchaseResult.Failed(conflict)
        }

        try {
            if (product.productType == BillingClient.ProductType.SUBS && replacement == null) {
                val activeSubs = billing.queryActive(BillingClient.ProductType.SUBS)
                if (activeSubs is ActivePurchasesResult.Success) {
                    val hasActiveMatchingSub = activeSubs.purchases.any { existing ->
                        existing.state == StoredPurchaseState.PURCHASED &&
                            existing.products.contains(product.storeProductId)
                    }
                    if (hasActiveMatchingSub) {
                        val ex = SubscriptionReplacementRequiredException()
                        emitPurchaseFailed(product, owner, ex, testStore = false)
                        return PurchaseResult.Failed(ex)
                    }
                }
            }

            val priorTokens = collectActiveTokens(product.productType)
            val obfuscatedAccountId = obfuscatedAccountId(owner)
            val nuxieManaged = checkoutAuthority.isNuxieManaged
            val deferred = CompletableDeferred<PurchaseResult>()
            val flight = InFlightPurchase(
                result = deferred,
                owner = owner,
                ownerKind = customerKind(owner),
                installId = installId,
                obfuscatedAccountId = obfuscatedAccountId,
                priorTokens = priorTokens,
                product = product,
                nuxieManaged = nuxieManaged,
                checkoutId = checkoutId,
            )

            val binding = StoredPurchaseBinding(
                obfuscatedAccountId = obfuscatedAccountId,
                distinctId = owner,
                storeProductId = product.storeProductId,
                nuxieProductId = product.productId,
                basePlanId = product.basePlanId,
                purchaseOptionId = product.purchaseOptionId,
                offerId = product.offerId,
                productType = product.productType,
                consumable = product.consumable,
                context = product.toStoredContext(),
                licensingPublicKey = product.licensingPublicKey,
                nuxieManaged = nuxieManaged,
                awaitingCheckout = true,
                priorTokens = priorTokens,
                checkoutId = checkoutId,
            )
            saveBinding(binding)
            saveMapping(product.toStoredMapping(), catalogChange = false)
            inFlight[checkoutId] = flight

            val checkoutRequest = CheckoutRequest(
                product = product,
                obfuscatedAccountId = obfuscatedAccountId,
                replacement = replacement,
            )

            val launchResult = try {
                billing.launch(activity, checkoutRequest)
            } catch (cancelled: CancellationException) {
                inFlight.remove(checkoutId, flight)
                retireBinding(checkoutId)
                throw cancelled
            } catch (error: Throwable) {
                inFlight.remove(checkoutId, flight)
                retireBinding(checkoutId)
                emitPurchaseFailed(product, owner, error, testStore = false)
                return PurchaseResult.Failed(error)
            }

            return when (launchResult.responseCode) {
                BillingClient.BillingResponseCode.OK -> {
                    try {
                        deferred.await()
                    } finally {
                        inFlight.remove(checkoutId, flight)
                    }
                }
                BillingClient.BillingResponseCode.USER_CANCELED -> {
                    inFlight.remove(checkoutId, flight)
                    retireBinding(checkoutId)
                    emitPurchaseCancelled(product, owner, testStore = false)
                    PurchaseResult.Cancelled
                }
                BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> {
                    inFlight.remove(checkoutId, flight)
                    retireBinding(checkoutId)
                    handleAlreadyOwned(product, owner, installId, nuxieManaged)
                }
                else -> {
                    inFlight.remove(checkoutId, flight)
                    retireBinding(checkoutId)
                    val failure = BillingUnavailableException(launchResult.responseCode, launchResult.debugMessage)
                    emitPurchaseFailed(product, owner, failure, testStore = false)
                    PurchaseResult.Failed(failure)
                }
            }
        } finally {
            synchronized(checkoutSlotLock) {
                if (activeCheckoutId == checkoutId) {
                    activeCheckoutId = null
                }
            }
        }
    }

    // MARK: - Restore Purchases

    suspend fun restorePurchases(
        expectedOwnerDistinctId: String? = null,
        onDelegated: () -> Unit = {},
        onPassiveOwnedIdsObserved: ((Set<String>, Boolean) -> Unit)? = null,
    ): RestoreResult {
        if (checkoutIntakeClosed) {
            return RestoreResult.Failed(IllegalStateException("Nuxie SDK is shutting down."))
        }
        val owner = distinctId()
        if (expectedOwnerDistinctId != null && owner != expectedOwnerDistinctId) {
            return RestoreResult.Failed(IllegalStateException("Customer changed before restore could start."))
        }
        val ownerKind = customerKind(owner)
        val installId = installIdProvider()

        // 0. Isolated PreviewSession restore (never queries Google Play Billing or delegate).
        val activePreviewHandler = previewPurchaseHandler
        when (val previewState = activePreviewHandler?.currentState()) {
            is PreviewSessionState.Active -> {
                val result = activePreviewHandler.restorePurchases(owner)
                when (result) {
                    RestoreResult.Restored -> emit(
                        SystemEventNames.RESTORE_COMPLETED,
                        mapOf("simulated" to true),
                        owner,
                    )
                    RestoreResult.NoPurchases -> emit(
                        SystemEventNames.RESTORE_NO_PURCHASES,
                        mapOf("simulated" to true),
                        owner,
                    )
                    is RestoreResult.Failed -> emit(
                        SystemEventNames.RESTORE_FAILED,
                        mapOf("simulated" to true, "error" to (result.cause.message ?: "restore_failed")),
                        owner,
                    )
                }
                return result
            }
            is PreviewSessionState.Ended -> {
                val blocked = PreviewSessionException.Ended(
                    reason = previewState.reason,
                    rawReason = previewState.rawReason,
                )
                emit(
                    SystemEventNames.RESTORE_FAILED,
                    mapOf("simulated" to true, "error" to blocked.message),
                    owner,
                )
                return RestoreResult.Failed(blocked)
            }
            PreviewSessionState.Inactive, null -> Unit
        }

        // 1. Test Store
        val activeTestStore = testStore
        if (activeTestStore != null) {
            val response = activeTestStore.restorePurchases(owner)
            when (response.result) {
                RestoreResult.Restored -> emit(
                    SystemEventNames.RESTORE_COMPLETED,
                    mapOf("test_store" to true),
                    owner,
                )
                RestoreResult.NoPurchases -> emit(
                    SystemEventNames.RESTORE_NO_PURCHASES,
                    mapOf("test_store" to true),
                    owner,
                )
                is RestoreResult.Failed -> emit(
                    SystemEventNames.RESTORE_FAILED,
                    mapOf("test_store" to true, "error" to (response.result.cause.message ?: "restore_failed")),
                    owner,
                )
            }
            return response.result
        }

        // 2. Host-provided purchase delegate (captured atomically with remote billing authority)
        val restoreAuthority = settings.snapshotCheckoutAuthority()
        val delegate = restoreAuthority.delegate
        if (delegate != null) {
            onDelegated()
            val result = try {
                withContext(ioDispatcher) { delegate.restorePurchases() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                RestoreResult.Failed(error)
            }
            when (result) {
                RestoreResult.Restored -> {
                    emit(
                        SystemEventNames.RESTORE_COMPLETED,
                        mapOf("source" to "external_delegate"),
                        owner,
                    )
                    if (settings.passiveStoreSync) {
                        schedulePassiveActivePurchasesSync(
                            owner = owner,
                            ownerKind = ownerKind,
                            installId = installId,
                            onOwnedIdsObserved = onPassiveOwnedIdsObserved,
                        )
                    }
                }
                RestoreResult.NoPurchases -> emit(
                    SystemEventNames.RESTORE_NO_PURCHASES,
                    mapOf("source" to "external_delegate"),
                    owner,
                )
                is RestoreResult.Failed -> emit(
                    SystemEventNames.RESTORE_FAILED,
                    mapOf("source" to "external_delegate", "error" to (result.cause.message ?: "restore_failed")),
                    owner,
                )
            }
            return result
        }
        if (restoreAuthority.incumbentAuthorityBlocked) {
            val blocked = IllegalStateException(
                "Remote billing authority is set to incumbent, but no NuxiePurchaseDelegate is configured.",
            )
            emit(
                SystemEventNames.RESTORE_FAILED,
                mapOf("error" to (blocked.message ?: "incumbent_billing_authority_unavailable")),
                owner,
            )
            return RestoreResult.Failed(blocked)
        }

        // 3. Native Google Play restore
        val query = queryAllActivePurchases()
        if (query.bothFailed) {
            val failure = RestoreReconciliationException("Could not query Google Play purchases.")
            emit(SystemEventNames.RESTORE_FAILED, mapOf("error" to (failure.message ?: "query_failed")), owner)
            return RestoreResult.Failed(failure)
        }

        val purchased = query.purchases.filter { it.purchase.state == StoredPurchaseState.PURCHASED }
        if (purchased.isEmpty()) {
            if (query.hadFailure) {
                val failure = RestoreReconciliationException("Could not query all Google Play purchases.")
                emit(SystemEventNames.RESTORE_FAILED, mapOf("error" to (failure.message ?: "partial_query_failed")), owner)
                return RestoreResult.Failed(failure)
            }
            emit(SystemEventNames.RESTORE_NO_PURCHASES, emptyMap(), owner)
            return RestoreResult.NoPurchases
        }

        var acceptedCount = 0
        var refusedCount = 0
        var unavailableCount = if (query.hadFailure) 1 else 0

        for (active in purchased) {
            val mapping = findProductMapping(active.purchase)
            if (!verifySignatureIfConfigured(active.purchase, product = null, binding = null, mapping = mapping)) {
                unavailableCount += 1
                continue
            }
            val evidence = recordPlayPurchase(
                purchase = active.purchase,
                source = PurchaseOutcomeSource.STARTUP_RECOVERY,
                explicitReason = PurchaseSyncReason.RESTORE,
                explicitOwner = owner,
                explicitOwnerKind = ownerKind,
                explicitInstallId = installId,
                matchedFlight = null,
                queriedProductType = active.productType,
            ) ?: continue

            val send = evidence.pendingSend ?: PurchaseSend.admit(
                reason = PurchaseSyncReason.RESTORE,
                distinctId = owner,
                customerKind = ownerKind,
                installId = installId?.let(SyncUuid::wire),
            )
            when (sendEntry(evidence.purchaseToken, send, fallbackEvidence = evidence).result) {
                SyncResult.ACCEPTED -> acceptedCount += 1
                SyncResult.REFUSED -> refusedCount += 1
                SyncResult.UNAVAILABLE, SyncResult.ABORTED -> unavailableCount += 1
            }
        }

        return when {
            acceptedCount > 0 -> {
                emit(SystemEventNames.RESTORE_COMPLETED, mapOf("restored_count" to acceptedCount), owner)
                RestoreResult.Restored
            }
            refusedCount > 0 && unavailableCount == 0 -> {
                val ex = RestoreClaimException(RestoreClaimError.OWNED_BY_ANOTHER_ACCOUNT)
                emit(SystemEventNames.RESTORE_FAILED, mapOf("reason" to "owned_by_another_account"), owner)
                RestoreResult.Failed(ex)
            }
            else -> {
                val ex = RestoreClaimException(RestoreClaimError.UNCONFIRMED)
                emit(SystemEventNames.RESTORE_FAILED, mapOf("reason" to "unconfirmed"), owner)
                RestoreResult.Failed(ex)
            }
        }
    }

    // MARK: - Play PurchasesUpdated Stream & Recovery

    suspend fun onPurchasesUpdated(update: PurchaseUpdate) {
        if (testStore != null || previewPurchaseHandler?.isInPreviewMode() == true) return
        val result = update.billingResult
        when (result.responseCode) {
            BillingClient.BillingResponseCode.OK -> {
                val delivered = update.purchases.orEmpty()
                if (delivered.isEmpty()) {
                    completeUnmatchedFlights(PurchaseResult.Cancelled)
                    return
                }
                for (purchase in delivered) {
                    handleDeliveredPurchase(
                        purchase = purchase,
                        source = PurchaseOutcomeSource.PURCHASES_UPDATED_STREAM,
                        queriedProductType = null,
                    )
                }
            }
            BillingClient.BillingResponseCode.USER_CANCELED -> {
                val active = inFlight.values.toList()
                inFlight.clear()
                active.forEach { flight ->
                    retireBinding(flight.checkoutId)
                    emitPurchaseCancelled(flight.product, flight.owner, testStore = false)
                    flight.result.complete(PurchaseResult.Cancelled)
                }
            }
            BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> {
                val active = inFlight.values.toList()
                inFlight.clear()
                for (flight in active) {
                    retireBinding(flight.checkoutId)
                    val outcome = handleAlreadyOwned(
                        product = flight.product,
                        owner = flight.owner,
                        installId = flight.installId,
                        nuxieManaged = flight.nuxieManaged,
                    )
                    flight.result.complete(outcome)
                }
            }
            else -> {
                val error = BillingUnavailableException(result.responseCode, result.debugMessage)
                val active = inFlight.values.toList()
                inFlight.clear()
                active.forEach { flight ->
                    retireBinding(flight.checkoutId)
                    emitPurchaseFailed(flight.product, flight.owner, error, testStore = false)
                    flight.result.complete(PurchaseResult.Failed(error))
                }
            }
        }
    }

    /**
     * Reconciles active Google Play purchases, deferred checkout completions, pending `/v1/purchase`
     * retries, and pending `NUXIE_MANAGED` acknowledgements/consumptions.
     */
    suspend fun recover() {
        if (testStore != null || checkoutIntakeClosed || previewPurchaseHandler?.isInPreviewMode() == true) return
        val observePassively = shouldObserveStorePassively
        val hasAwaitingNativeBinding = !observePassively &&
            shouldMatchPendingNativeBinding &&
            readBindings().any { it.awaitingCheckout }
        if (observePassively || hasAwaitingNativeBinding) {
            val startedWithDelegate = settings.delegate != null
            val query = queryAllActivePurchases()
            if (!query.bothFailed) {
                for (active in query.purchases) {
                    if (active.purchase.state != StoredPurchaseState.PURCHASED) continue
                    val allowPassive = shouldObserveStorePassively
                    if (!allowPassive && !shouldMatchPendingNativeBinding) break
                    handleDeliveredPurchase(
                        purchase = active.purchase,
                        source = PurchaseOutcomeSource.STARTUP_RECOVERY,
                        queriedProductType = active.productType,
                        readOnlyPassive = startedWithDelegate,
                    )
                }
            }
        }
        flushPendingPurchasesForCurrentScope(includeDeferredRetries = false)
        completePendingManagedPurchases()
        updateReconcilingState()
    }

    /**
     * Strictly read-only post-delegate Play scan: queries active Play purchases and uploads
     * verified `purchaseToken`s with `reason = PurchaseSyncReason.SYNC` without ever acknowledging,
     * consuming, or emitting a duplicate `$purchase_completed`.
     */
    private suspend fun syncPassiveActivePurchases(
        owner: String,
        ownerKind: CustomerKind,
        installId: UUID?,
        onOwnedIdsObserved: ((Set<String>, Boolean) -> Unit)? = null,
    ) {
        if (testStore != null || checkoutIntakeClosed || previewPurchaseHandler?.isInPreviewMode() == true) return
        if (!shouldObserveStorePassively) return
        if (distinctId() != owner || installIdProvider() != installId) return
        val query = queryAllActivePurchases()
        if (query.bothFailed) return
        if (!shouldObserveStorePassively) return
        if (distinctId() != owner || installIdProvider() != installId) return

        val ownedIds = LinkedHashSet<String>()
        for (active in query.purchases) {
            if (active.purchase.state == StoredPurchaseState.PURCHASED) {
                ownedIds.addAll(active.purchase.products)
            }
        }
        onOwnedIdsObserved?.invoke(ownedIds, !query.hadFailure)

        for (active in query.purchases) {
            if (!shouldObserveStorePassively) break
            if (distinctId() != owner || installIdProvider() != installId) break
            if (active.purchase.state != StoredPurchaseState.PURCHASED) continue
            val mapping = findProductMapping(active.purchase)
            if (!verifySignatureIfConfigured(active.purchase, product = null, binding = null, mapping = mapping)) {
                continue
            }
            val evidence = recordPlayPurchase(
                purchase = active.purchase,
                source = PurchaseOutcomeSource.STARTUP_RECOVERY,
                explicitReason = PurchaseSyncReason.SYNC,
                explicitOwner = owner,
                explicitOwnerKind = ownerKind,
                explicitInstallId = installId,
                matchedFlight = null,
                matchedBinding = null,
                explicitNuxieManaged = null,
                readOnlyPassive = true,
                queriedProductType = active.productType,
            ) ?: continue
            val send = evidence.pendingSend ?: continue
            sendEntry(evidence.purchaseToken, send, fallbackEvidence = evidence)
        }
    }

    /**
     * Flushes any pending local Play purchases for the current customer/install immediately
     * (used by [ai.nuxie.sdk.features.FeatureService.spendFeature] before `POST /v1/spend`).
     */
    suspend fun flushPendingPurchases() {
        if (testStore != null || checkoutIntakeClosed || previewPurchaseHandler?.isInPreviewMode() == true) return
        flushPendingPurchasesForCurrentScope(includeDeferredRetries = true)
    }

    // MARK: - Internal Delivery & Outbox Mechanics

    private suspend fun handleDeliveredPurchase(
        purchase: PlayPurchase,
        source: PurchaseOutcomeSource,
        queriedProductType: String?,
        readOnlyPassive: Boolean = false,
    ) {
        val matchedFlight = if (readOnlyPassive) null else findMatchingFlight(purchase)
        val matchedBinding = if (matchedFlight == null && !readOnlyPassive && shouldMatchPendingNativeBinding) {
            findMatchingBinding(purchase)
        } else {
            null
        }
        // Apply passiveStoreSync opt-out per individual delivery: never drop an active
        // native flight or awaiting deferred native checkout binding, while dropping unrelated
        // passive purchases whenever passive observation is disabled.
        if (matchedFlight == null && matchedBinding == null && !shouldObserveStorePassively) {
            return
        }

        if (purchase.state == StoredPurchaseState.PENDING) {
            val owner = matchedFlight?.owner ?: matchedBinding?.distinctId ?: distinctId()
            val product = matchedFlight?.product
            if (product != null) {
                emit(
                    SystemEventNames.PURCHASE_PENDING,
                    mapOf("store_product_id" to product.storeProductId, "product_id" to product.productId),
                    owner,
                )
            }
            matchedFlight?.let { flight ->
                inFlight.remove(flight.checkoutId, flight)
                flight.result.complete(PurchaseResult.Pending)
            }
            return
        }

        val mapping = if (matchedFlight == null && matchedBinding == null) findProductMapping(purchase) else null
        if (!verifySignatureIfConfigured(purchase, matchedFlight?.product, matchedBinding, mapping)) {
            val failure = IllegalStateException("Google Play purchase signature verification failed.")
            val owner = matchedFlight?.owner ?: matchedBinding?.distinctId ?: distinctId()
            matchedFlight?.let { flight ->
                inFlight.remove(flight.checkoutId, flight)
                retireBinding(flight.checkoutId)
                emitPurchaseFailed(flight.product, owner, failure, testStore = false)
                flight.result.complete(PurchaseResult.Failed(failure))
            }
            return
        }

        val owner = matchedFlight?.owner ?: matchedBinding?.distinctId ?: distinctId()
        val ownerKind = matchedFlight?.ownerKind ?: customerKind(owner)
        val installId = matchedFlight?.installId ?: installIdProvider()
        val reason = if (matchedFlight != null || matchedBinding?.awaitingCheckout == true) {
            PurchaseSyncReason.PURCHASE
        } else {
            PurchaseSyncReason.SYNC
        }

        val evidence = recordPlayPurchase(
            purchase = purchase,
            source = source,
            explicitReason = reason,
            explicitOwner = owner,
            explicitOwnerKind = ownerKind,
            explicitInstallId = installId,
            matchedFlight = matchedFlight,
            matchedBinding = matchedBinding,
            readOnlyPassive = readOnlyPassive,
            queriedProductType = queriedProductType,
        )

        if (evidence == null) {
            matchedFlight?.let { flight ->
                inFlight.remove(flight.checkoutId, flight)
                flight.result.complete(PurchaseResult.Failed(IllegalStateException("Could not record purchase.")))
            }
            return
        }

        val send = evidence.pendingSend
        val answer = if (send != null) {
            sendEntry(evidence.purchaseToken, send, fallbackEvidence = evidence)
        } else if (evidence.synced) {
            if (evidence.needsManagedCompletion) {
                scope.launch { completeManagedPurchase(evidence.purchaseToken) }
            }
            SendAnswer(null, SyncResult.ACCEPTED)
        } else {
            SendAnswer(null, if (evidence.refused) SyncResult.REFUSED else SyncResult.UNAVAILABLE)
        }

        matchedFlight?.let { flight ->
            inFlight.remove(flight.checkoutId, flight)
            retireBinding(flight.checkoutId)
            when (answer.result) {
                SyncResult.ACCEPTED -> {
                    if (!evidence.completionEmitted && readEntries()[purchase.purchaseToken]?.completionEmitted != true) {
                        emitPurchaseCompleted(flight.product, flight.owner, purchase.purchaseToken, testStore = false)
                        markCompletionEmitted(purchase.purchaseToken)
                    }
                    flight.result.complete(PurchaseResult.Purchased)
                }
                SyncResult.REFUSED -> {
                    val failure = IllegalStateException("Purchase was rejected by server.")
                    emitPurchaseFailed(flight.product, flight.owner, failure, testStore = false)
                    flight.result.complete(PurchaseResult.Failed(failure))
                }
                SyncResult.UNAVAILABLE -> {
                    // Purchase succeeded on Google Play; keep completion pending if the buyer
                    // is no longer active or wait until the outbox retry settles for the buyer.
                    if (distinctId() == flight.owner) {
                        emitPurchaseCompleted(flight.product, flight.owner, purchase.purchaseToken, testStore = false)
                        markCompletionEmitted(purchase.purchaseToken)
                    }
                    flight.result.complete(PurchaseResult.Purchased)
                }
                SyncResult.ABORTED -> {
                    // Identity/install changed before completion could be captured for the buyer;
                    // leave completionEmitted=false so durable evidence retains it for the buyer.
                    flight.result.complete(PurchaseResult.Purchased)
                }
            }
        }
        if (matchedFlight == null && matchedBinding != null && matchedBinding.awaitingCheckout) {
            // Retire binding only once durable evidence retains buyerDistinctId / completion state.
            if (!outboxOff) {
                matchedBinding.checkoutId?.let { retireBinding(it) }
            }
        }
    }

    private suspend fun handleAlreadyOwned(
        product: StoreProduct,
        owner: String,
        installId: UUID?,
        nuxieManaged: Boolean,
    ): PurchaseResult {
        val active = billing.queryActive(product.productType)
        val matching = (active as? ActivePurchasesResult.Success)?.purchases?.firstOrNull { purchase ->
            purchase.state == StoredPurchaseState.PURCHASED && product.storeProductId in purchase.products
        } ?: run {
            val ex = PurchaseAlreadyOwnedException()
            emitPurchaseFailed(product, owner, ex, testStore = false)
            return PurchaseResult.Failed(ex)
        }

        if (!verifySignatureIfConfigured(matching, product = product, binding = null, mapping = null)) {
            val failure = IllegalStateException("Google Play purchase signature verification failed.")
            emitPurchaseFailed(product, owner, failure, testStore = false)
            return PurchaseResult.Failed(failure)
        }

        val evidence = recordPlayPurchase(
            purchase = matching,
            source = PurchaseOutcomeSource.CHECKOUT,
            explicitReason = PurchaseSyncReason.PURCHASE,
            explicitOwner = owner,
            explicitOwnerKind = customerKind(owner),
            explicitInstallId = installId,
            matchedFlight = null,
            explicitProduct = product,
            explicitNuxieManaged = nuxieManaged,
        ) ?: return PurchaseResult.Failed(PurchaseAlreadyOwnedException())

        val send = evidence.pendingSend ?: PurchaseSend.admit(
            reason = PurchaseSyncReason.PURCHASE,
            distinctId = owner,
            customerKind = customerKind(owner),
            installId = installId?.let(SyncUuid::wire),
        )
        return when (sendEntry(evidence.purchaseToken, send, fallbackEvidence = evidence).result) {
            SyncResult.ACCEPTED -> PurchaseResult.Purchased
            SyncResult.REFUSED, SyncResult.UNAVAILABLE, SyncResult.ABORTED ->
                PurchaseResult.Failed(PurchaseAlreadyOwnedException())
        }
    }

    private suspend fun recordPlayPurchase(
        purchase: PlayPurchase,
        source: PurchaseOutcomeSource,
        explicitReason: PurchaseSyncReason,
        explicitOwner: String,
        explicitOwnerKind: CustomerKind,
        explicitInstallId: UUID?,
        matchedFlight: InFlightPurchase? = null,
        matchedBinding: StoredPurchaseBinding? = null,
        explicitProduct: StoreProduct? = null,
        explicitNuxieManaged: Boolean? = null,
        readOnlyPassive: Boolean = false,
        queriedProductType: String? = null,
    ): PurchaseEvidence? = processing.withLock {
        val existing = readEntries()[purchase.purchaseToken]
        val mapping = if (matchedFlight == null && matchedBinding == null && explicitProduct == null) {
            findProductMapping(purchase)
        } else {
            null
        }
        val product = matchedFlight?.product ?: explicitProduct
        // Preserve native checkout/binding ownership over any earlier passive false flag,
        // preserve existing ownership for already-owned tokens and temporary delegates, and
        // gate Play mutation execution strictly on `shouldManagePlayCompletion`.
        val nuxieManaged = matchedFlight?.nuxieManaged
            ?: matchedBinding?.nuxieManaged
            ?: existing?.nuxieManaged
            ?: explicitNuxieManaged
            ?: (!readOnlyPassive && shouldManagePlayCompletion)
        val consumable = product?.consumable
            ?: matchedBinding?.consumable
            ?: mapping?.consumable
            ?: existing?.consumable
            ?: false
        val productType = product?.productType
            ?: matchedBinding?.productType
            ?: mapping?.productType
            ?: queriedProductType
            ?: existing?.productType
        val catalogResolved = product != null || matchedBinding != null || mapping != null ||
            (existing?.catalogResolved == true)

        val installWire = explicitInstallId?.let(SyncUuid::wire)
        val alreadySettledForOwner = existing != null &&
            existing.synced &&
            existing.ownerDistinctId == explicitOwner &&
            existing.pendingSend == null &&
            explicitReason == PurchaseSyncReason.SYNC
        val alreadyRefusedForSync = existing != null &&
            existing.refused &&
            existing.pendingSend == null &&
            explicitReason == PurchaseSyncReason.SYNC
        val isGuestUpgradeToSignedIn = explicitReason == PurchaseSyncReason.SYNC &&
            existing?.pendingSend != null &&
            existing.pendingSend.customerKind == CustomerKind.ANONYMOUS &&
            explicitOwnerKind == CustomerKind.IDENTIFIED &&
            existing.pendingSend.distinctId == identity?.anonymousId()
        val preserveExistingPendingForPassiveSync = explicitReason == PurchaseSyncReason.SYNC &&
            !isGuestUpgradeToSignedIn &&
            existing?.pendingSend != null &&
            (existing.pendingSend.distinctId != explicitOwner || existing.pendingSend.reason != PurchaseSyncReason.SYNC)

        val nextPendingSend: PurchaseSend? = when {
            alreadySettledForOwner || alreadyRefusedForSync -> null
            explicitReason == PurchaseSyncReason.RESTORE ->
                PurchaseSend.admit(PurchaseSyncReason.RESTORE, explicitOwner, explicitOwnerKind, installWire)
            isGuestUpgradeToSignedIn ->
                PurchaseSend.admit(existing!!.pendingSend!!.reason, explicitOwner, explicitOwnerKind, installWire)
            preserveExistingPendingForPassiveSync -> existing?.pendingSend
            existing?.pendingSend != null &&
                existing.pendingSend.distinctId == explicitOwner &&
                (existing.pendingSend.installId == null || existing.pendingSend.installId == installWire) -> {
                val strongest = existing.pendingSend.reason.strongest(explicitReason)
                if (strongest != existing.pendingSend.reason) {
                    PurchaseSend.admit(strongest, explicitOwner, explicitOwnerKind, installWire)
                } else {
                    existing.pendingSend
                }
            }
            else -> PurchaseSend.admit(explicitReason, explicitOwner, explicitOwnerKind, installWire)
        }

        val updated = PurchaseEvidence(
            purchaseToken = purchase.purchaseToken,
            packageName = purchase.packageName.ifBlank { existing?.packageName.orEmpty() },
            storeProductIds = purchase.products.ifEmpty { existing?.storeProductIds.orEmpty() },
            nuxieProductId = product?.productId ?: matchedBinding?.nuxieProductId ?: mapping?.nuxieProductId
                ?: existing?.nuxieProductId,
            basePlanId = product?.basePlanId ?: matchedBinding?.basePlanId ?: mapping?.basePlanId
                ?: existing?.basePlanId,
            purchaseOptionId = product?.purchaseOptionId ?: matchedBinding?.purchaseOptionId
                ?: mapping?.purchaseOptionId ?: existing?.purchaseOptionId,
            offerId = product?.offerId ?: matchedBinding?.offerId ?: mapping?.offerId ?: existing?.offerId,
            productType = productType,
            purchaseState = purchase.state,
            // Only record Play-supplied obfuscatedAccountId on wire evidence; never fabricate it
            // from local checkout bindings so another customer's explicit Restore is not blocked.
            obfuscatedAccountId = purchase.obfuscatedAccountId ?: existing?.obfuscatedAccountId,
            buyerDistinctId = matchedFlight?.owner ?: matchedBinding?.distinctId ?: existing?.buyerDistinctId,
            ownerDistinctId = if (nextPendingSend != null && existing?.ownerDistinctId != explicitOwner) {
                existing?.ownerDistinctId
            } else {
                existing?.ownerDistinctId
            },
            refused = if (nextPendingSend != null) false else (existing?.refused ?: false),
            pendingSend = nextPendingSend,
            context = product?.toStoredContext() ?: matchedBinding?.context ?: mapping?.context ?: existing?.context,
            acknowledged = purchase.acknowledged || (existing?.acknowledged ?: false),
            consumed = existing?.consumed ?: false,
            syncAttempts = if (nextPendingSend != existing?.pendingSend) 0 else (existing?.syncAttempts ?: 0),
            retryDueAtMillis = if (nextPendingSend != existing?.pendingSend) null else existing?.retryDueAtMillis,
            completionAttempts = existing?.completionAttempts ?: 0,
            firstSeenMillis = existing?.firstSeenMillis ?: nowMillis(),
            consumable = consumable,
            catalogResolved = catalogResolved,
            completionEmitted = existing?.completionEmitted ?: false,
            syncedEventEmitted = existing?.syncedEventEmitted ?: false,
            syncedCustomerId = existing?.syncedCustomerId,
            nuxieManaged = nuxieManaged,
            signatureVerified = true,
            authorityScope = purchaseStorageScope,
            backendSyncedAtMillis = existing?.backendSyncedAtMillis,
            checkoutId = matchedFlight?.checkoutId ?: matchedBinding?.checkoutId ?: existing?.checkoutId,
        )

        // Revalidate passive scan authorization and customer/install scope AFTER all suspending
        // evidence-store reads for all unmatched passive SYNC deliveries (whether delegated or
        // APP_MANAGED) so a concurrent reset, identify, or opt-out cannot persist stale evidence.
        val isUnmatchedPassiveSync = readOnlyPassive ||
            (explicitReason == PurchaseSyncReason.SYNC && matchedFlight == null && matchedBinding == null)
        if (isUnmatchedPassiveSync) {
            if (!shouldObserveStorePassively ||
                distinctId() != explicitOwner ||
                installIdProvider() != explicitInstallId
            ) {
                return@withLock null
            }
        }

        if (!outboxOff) {
            saveEntry(updated)
        }
        updateReconcilingStateLocked()
        updated
    }

    private suspend fun sendEntry(
        purchaseToken: String,
        send: PurchaseSend,
        fallbackEvidence: PurchaseEvidence? = null,
    ): SendAnswer {
        val admissionKey = purchaseToken to send.admissionId
        val (deferred, isLeader) = synchronized(sendingLock) {
            val existing = sendingByAdmission[admissionKey]
            if (existing != null && existing.isActive) {
                existing to false
            } else {
                val created = CompletableDeferred<SendAnswer>()
                sendingByAdmission[admissionKey] = created
                created to true
            }
        }
        if (!isLeader) {
            return deferred.await()
        }

        val tokenMutex = synchronized(sendingLock) {
            tokenSendLocks.getOrPut(purchaseToken) { Mutex() }
        }
        try {
            return tokenMutex.withLock {
                val persisted = readEntries()[purchaseToken]
                val evidence = persisted ?: fallbackEvidence
                if (evidence == null) {
                    val answer = SendAnswer(send, SyncResult.UNAVAILABLE)
                    deferred.complete(answer)
                    return@withLock answer
                }
                val isDurable = persisted != null && !outboxOff
                if (isDurable && persisted?.pendingSend?.admissionId != send.admissionId) {
                    // Superseded while waiting for tokenMutex: drop before making any HTTP call.
                    val answer = SendAnswer(send, SyncResult.ABORTED)
                    deferred.complete(answer)
                    return@withLock answer
                }
                val activeInstallId = installIdProvider()
                val sendInstallId = send.installId?.let(SyncUuid::parseOrNull)
                if (sendInstallId != null && activeInstallId != null && sendInstallId != activeInstallId) {
                    val answer = SendAnswer(send, SyncResult.ABORTED)
                    deferred.complete(answer)
                    return@withLock answer
                }

                val outcome = synchronizer.sync(
                    evidence = evidence,
                    request = PurchaseSyncRequest(
                        reason = send.reason,
                        distinctId = send.distinctId,
                        customerKind = send.customerKind,
                        installId = sendInstallId ?: activeInstallId,
                    ),
                )

                val answer = when (outcome) {
                    is PurchaseSyncOutcome.Accepted -> {
                        cancelOtherRetryJob(sendRetryJobs, purchaseToken)
                        var emitDeferredCompletionFor: PurchaseEvidence? = null
                        val shouldComplete = if (isDurable) {
                            processing.withLock {
                                val current = readEntries()[purchaseToken] ?: evidence
                                if (current.pendingSend?.admissionId != send.admissionId) {
                                    // Another admission replaced this one while HTTP was in flight; do not clobber it.
                                    return@withLock false
                                }
                                val needsDeferredCompletion = current.buyerDistinctId != null &&
                                    current.buyerDistinctId == send.distinctId &&
                                    !current.completionEmitted
                                val settled = current.copy(
                                    ownerDistinctId = send.distinctId,
                                    refused = false,
                                    pendingSend = null,
                                    retryDueAtMillis = null,
                                    backendSyncedAtMillis = nowMillis(),
                                    completionEmitted = current.completionEmitted || needsDeferredCompletion,
                                    syncedEventEmitted = true,
                                    syncedCustomerId = send.distinctId,
                                )
                                if (needsDeferredCompletion) {
                                    emitDeferredCompletionFor = settled
                                }
                                saveEntry(settled)
                                updateReconcilingStateLocked()
                                settled.needsManagedCompletion && shouldManagePlayCompletion
                            }
                        } else {
                            // Outbox is unavailable: leave Play transaction unfinished for recovery.
                            false
                        }
                        emitDeferredCompletionFor?.let { completed ->
                            emit(
                                SystemEventNames.PURCHASE_COMPLETED,
                                buildMap {
                                    put("source", PurchaseOutcomeSource.CHECKOUT.wireValue)
                                    completed.nuxieProductId?.let { put("product_id", it) }
                                    completed.storeProductIds.firstOrNull()?.let { put("store_product_id", it) }
                                    put("transaction_id", purchaseToken)
                                    completed.context?.placementId?.let { put("placement_id", it) }
                                    completed.context?.experienceId?.let { put("experience_id", it) }
                                    completed.context?.experienceVersion?.let { put("experience_version_id", it) }
                                    completed.context?.price?.let { put("price", it.toDouble()) }
                                    completed.context?.displayPrice?.let { put("display_price", it) }
                                },
                                send.distinctId,
                            )
                        }
                        emit(
                            SystemEventNames.PURCHASE_SYNCED,
                            buildMap {
                                evidence.storeProductIds.firstOrNull()?.let { put("product_id", it) }
                                put("transaction_id", purchaseToken)
                            },
                            send.distinctId,
                        )
                        if (shouldComplete) {
                            completeManagedPurchase(purchaseToken)
                        }
                        runCatching { onFactsCommitted() }
                        SendAnswer(send, SyncResult.ACCEPTED)
                    }
                    is PurchaseSyncOutcome.Rejected -> {
                        if (outcome.refused) {
                            cancelOtherRetryJob(sendRetryJobs, purchaseToken)
                            if (isDurable) {
                                processing.withLock {
                                    val current = readEntries()[purchaseToken] ?: evidence
                                    if (current.pendingSend?.admissionId == send.admissionId) {
                                        val refusedEntry = current.copy(
                                            refused = true,
                                            pendingSend = null,
                                            retryDueAtMillis = null,
                                        )
                                        saveEntry(refusedEntry)
                                    }
                                    updateReconcilingStateLocked()
                                }
                            }
                            SendAnswer(send, SyncResult.REFUSED)
                        } else {
                            if (isDurable) {
                                val retryAt = processing.withLock {
                                    val current = readEntries()[purchaseToken] ?: evidence
                                    val attempts = current.syncAttempts + 1
                                    val delayMs = outboxRetryDelayMillis(
                                        attempts = attempts,
                                        initialMillis = outboxRetryInitialDelayMillis,
                                        maximumMillis = outboxRetryMaxDelayMillis,
                                    )
                                    val dueAt = nowMillis() + delayMs
                                    if (current.pendingSend?.admissionId == send.admissionId) {
                                        val updated = current.copy(syncAttempts = attempts, retryDueAtMillis = dueAt)
                                        saveEntry(updated)
                                    }
                                    updateReconcilingStateLocked()
                                    dueAt
                                }
                                scheduleSendRetry(purchaseToken, send, retryAt)
                            }
                            SendAnswer(send, SyncResult.UNAVAILABLE)
                        }
                    }
                    PurchaseSyncOutcome.AbortedForScopeChange -> {
                        updateReconcilingState()
                        SendAnswer(send, SyncResult.ABORTED)
                    }
                }
                deferred.complete(answer)
                answer
            }
        } catch (cancelled: CancellationException) {
            deferred.cancel(cancelled)
            throw cancelled
        } catch (error: Throwable) {
            deferred.complete(SendAnswer(send, SyncResult.UNAVAILABLE))
            return SendAnswer(send, SyncResult.UNAVAILABLE)
        } finally {
            synchronized(sendingLock) {
                if (sendingByAdmission[admissionKey] === deferred) {
                    sendingByAdmission.remove(admissionKey)
                }
            }
        }
    }

    private suspend fun completeManagedPurchase(purchaseToken: String) {
        if (!shouldManagePlayCompletion) return
        val claimed = synchronized(sendingLock) { managedCompletionClaims.add(purchaseToken) }
        if (!claimed) return
        try {
            val entry = readEntries()[purchaseToken] ?: return
            if (!shouldManagePlayCompletion || !entry.synced || !entry.needsManagedCompletion) return

            val completed = try {
                if (entry.consumable) {
                    val result = billing.consume(purchaseToken)
                    if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                        withContext(NonCancellable) {
                            processing.withLock {
                                val current = readEntries()[purchaseToken] ?: entry
                                if (!outboxOff) saveEntry(current.copy(consumed = true, acknowledged = true))
                            }
                        }
                        true
                    } else {
                        false
                    }
                } else {
                    val result = billing.acknowledge(purchaseToken)
                    if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                        withContext(NonCancellable) {
                            processing.withLock {
                                val current = readEntries()[purchaseToken] ?: entry
                                if (!outboxOff) saveEntry(current.copy(acknowledged = true))
                            }
                        }
                        true
                    } else {
                        false
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Log.w("NuxieBilling", "Play purchase completion failed", error)
                false
            }

            if (completed) {
                cancelOtherRetryJob(completionRetryJobs, purchaseToken)
            } else if (shouldManagePlayCompletion) {
                val attempts = processing.withLock {
                    val current = readEntries()[purchaseToken] ?: entry
                    val nextAttempts = current.completionAttempts + 1
                    if (!outboxOff) saveEntry(current.copy(completionAttempts = nextAttempts))
                    nextAttempts
                }
                scheduleCompletionRetry(purchaseToken, attempts)
            }
        } finally {
            synchronized(sendingLock) { managedCompletionClaims.remove(purchaseToken) }
        }
    }

    private suspend fun completePendingManagedPurchases() {
        if (outboxOff || !shouldManagePlayCompletion) return
        readEntries().values
            .filter { it.synced && it.needsManagedCompletion }
            .forEach { completeManagedPurchase(it.purchaseToken) }
    }

    private suspend fun flushPendingPurchasesForCurrentScope(includeDeferredRetries: Boolean) {
        val activeDistinctId = distinctId()
        val activeInstallWire = installIdProvider()?.let(SyncUuid::wire)
        val now = nowMillis()
        val pending = readEntries().values.filter { entry ->
            val send = entry.pendingSend ?: return@filter false
            val matchesOwner = send.distinctId == activeDistinctId
            val matchesInstall = send.installId == null || activeInstallWire == null || send.installId == activeInstallWire
            val dueNow = includeDeferredRetries || entry.retryDueAtMillis == null || entry.retryDueAtMillis <= now
            matchesOwner && matchesInstall && dueNow
        }
        for (entry in pending) {
            val send = entry.pendingSend ?: continue
            sendEntry(entry.purchaseToken, send)
        }
    }

    private suspend fun scheduleStoredRetries() {
        if (testStore != null || outboxOff) return
        val now = nowMillis()
        readEntries().values.forEach { entry ->
            val send = entry.pendingSend ?: return@forEach
            scheduleSendRetry(entry.purchaseToken, send, entry.retryDueAtMillis ?: now)
        }
    }

    private suspend fun cancelOtherRetryJob(jobs: ConcurrentHashMap<String, Job>, purchaseToken: String) {
        val caller = currentCoroutineContext()[Job]
        val existing = jobs.remove(purchaseToken)
        if (existing != null && existing !== caller) {
            existing.cancel()
        }
    }

    private suspend fun scheduleSendRetry(purchaseToken: String, send: PurchaseSend, dueAtMillis: Long) {
        if (checkoutIntakeClosed || outboxOff || testStore != null) return
        cancelOtherRetryJob(sendRetryJobs, purchaseToken)
        val job = scope.launch {
            val waitMillis = (dueAtMillis - nowMillis()).coerceAtLeast(0L)
            if (waitMillis > 0L) delay(waitMillis)
            if (checkoutIntakeClosed || outboxOff) return@launch
            val current = readEntries()[purchaseToken] ?: return@launch
            val pending = current.pendingSend ?: return@launch
            if (pending.admissionId != send.admissionId) return@launch
            val activeInstallWire = installIdProvider()?.let(SyncUuid::wire)
            if (pending.installId != null && activeInstallWire != null && pending.installId != activeInstallWire) {
                return@launch
            }
            if (pending.distinctId != distinctId()) {
                return@launch
            }
            sendEntry(purchaseToken, pending)
        }
        sendRetryJobs[purchaseToken] = job
    }

    private suspend fun scheduleCompletionRetry(purchaseToken: String, attempts: Int) {
        if (checkoutIntakeClosed || outboxOff || testStore != null) return
        cancelOtherRetryJob(completionRetryJobs, purchaseToken)
        val delayMs = outboxRetryDelayMillis(
            attempts = attempts,
            initialMillis = completionInitialRetryDelayMillis,
            maximumMillis = completionMaxRetryDelayMillis,
        )
        val job = scope.launch {
            delay(delayMs)
            // Detach from retry tracking once the delay elapses so a subsequent ownership
            // transition does not cancel an already-submitted consumeAsync/acknowledgePurchase
            // before its result can be persisted.
            currentCoroutineContext()[Job]?.let { completionRetryJobs.remove(purchaseToken, it) }
            if (!checkoutIntakeClosed && !outboxOff) {
                completeManagedPurchase(purchaseToken)
            }
        }
        completionRetryJobs[purchaseToken] = job
    }

    private fun cancelAllRetryJobs() {
        for (jobs in listOf(sendRetryJobs, completionRetryJobs)) {
            jobs.values.forEach { it.cancel() }
            jobs.clear()
        }
    }

    private suspend fun updateReconcilingState() {
        val reconciling = computeReconcilingForActiveScope()
        if (reconciling != lastReportedReconciling) {
            lastReportedReconciling = reconciling
            runCatching { onReconcilingChanged(reconciling) }
        }
    }

    private suspend fun updateReconcilingStateLocked() {
        val reconciling = computeReconcilingForActiveScope()
        if (reconciling != lastReportedReconciling) {
            lastReportedReconciling = reconciling
            scope.launch { runCatching { onReconcilingChanged(reconciling) } }
        }
    }

    private suspend fun computeReconcilingForActiveScope(): Boolean {
        if (outboxOff || testStore != null) return false
        val activeDistinctId = distinctId()
        val activeInstallWire = installIdProvider()?.let(SyncUuid::wire)
        return readEntries().values.any { entry ->
            val send = entry.pendingSend ?: return@any false
            send.distinctId == activeDistinctId &&
                (send.installId == null || activeInstallWire == null || send.installId == activeInstallWire)
        }
    }

    // MARK: - Helpers & Store Access

    private data class ActivePlayPurchase(
        val purchase: PlayPurchase,
        val productType: String,
    )

    private data class ActivePurchasesQuery(
        val purchases: List<ActivePlayPurchase>,
        val hadFailure: Boolean,
        val bothFailed: Boolean,
    )

    private fun verifySignatureIfConfigured(
        purchase: PlayPurchase,
        product: StoreProduct?,
        binding: StoredPurchaseBinding?,
        mapping: StoredProductMapping?,
    ): Boolean {
        val licensingKey = product?.licensingPublicKey
            ?: binding?.licensingPublicKey
            ?: mapping?.licensingPublicKey
        if (licensingKey.isNullOrBlank()) return true
        return runCatching {
            verifyPurchaseSignature(licensingKey, purchase.originalJson, purchase.signature)
        }.getOrDefault(false)
    }

    private suspend fun queryAllActivePurchases(): ActivePurchasesQuery {
        val subs = billing.queryActive(BillingClient.ProductType.SUBS)
        val inApp = billing.queryActive(BillingClient.ProductType.INAPP)
        val subsFailed = subs is ActivePurchasesResult.Failed
        val inAppFailed = inApp is ActivePurchasesResult.Failed
        if (subsFailed && inAppFailed) {
            return ActivePurchasesQuery(emptyList(), hadFailure = true, bothFailed = true)
        }
        val combined = ArrayList<ActivePlayPurchase>()
        if (subs is ActivePurchasesResult.Success) {
            subs.purchases.forEach { combined.add(ActivePlayPurchase(it, BillingClient.ProductType.SUBS)) }
        }
        if (inApp is ActivePurchasesResult.Success) {
            inApp.purchases.forEach { combined.add(ActivePlayPurchase(it, BillingClient.ProductType.INAPP)) }
        }
        return ActivePurchasesQuery(
            purchases = combined,
            hadFailure = subsFailed || inAppFailed,
            bothFailed = false,
        )
    }

    private suspend fun collectActiveTokens(productType: String): Set<String> =
        when (val active = billing.queryActive(productType)) {
            is ActivePurchasesResult.Success -> active.purchases.mapTo(HashSet()) { it.purchaseToken }
            is ActivePurchasesResult.Failed -> emptySet()
        }

    private fun findMatchingFlight(purchase: PlayPurchase): InFlightPurchase? {
        val candidates = inFlight.values.filter { flight ->
            purchase.purchaseToken !in flight.priorTokens &&
                flight.product.storeProductId in purchase.products &&
                (purchase.obfuscatedAccountId == null || purchase.obfuscatedAccountId == flight.obfuscatedAccountId)
        }
        return candidates.singleOrNull() ?: candidates.firstOrNull {
            purchase.obfuscatedAccountId != null && purchase.obfuscatedAccountId == it.obfuscatedAccountId
        }
    }

    private suspend fun findMatchingBinding(purchase: PlayPurchase): StoredPurchaseBinding? {
        val bindings = readBindings()
        // Only correlate active awaiting checkouts; retired bindings must never claim later deliveries.
        val awaiting = bindings.filter { binding ->
            binding.awaitingCheckout &&
                binding.storeProductId in purchase.products &&
                purchase.purchaseToken !in binding.priorTokens &&
                (purchase.obfuscatedAccountId == null || purchase.obfuscatedAccountId == binding.obfuscatedAccountId)
        }
        return awaiting.singleOrNull() ?: awaiting.firstOrNull {
            purchase.obfuscatedAccountId != null && purchase.obfuscatedAccountId == it.obfuscatedAccountId
        }
    }

    private suspend fun findProductMapping(purchase: PlayPurchase): StoredProductMapping? =
        readMappings().singleOrNull { it.storeProductId in purchase.products }

    private fun completeUnmatchedFlights(result: PurchaseResult) {
        val active = inFlight.values.toList()
        inFlight.clear()
        active.forEach { it.result.complete(result) }
    }

    private suspend fun markCompletionEmitted(purchaseToken: String) {
        if (outboxOff) return
        processing.withLock {
            val current = readEntries()[purchaseToken] ?: return@withLock
            if (!current.completionEmitted) {
                saveEntry(current.copy(completionEmitted = true))
            }
        }
    }

    internal fun obfuscatedAccountId(distinctId: String): String = playAccountId(distinctId)

    // MARK: - Store Read/Write Helpers

    private suspend fun switchOutboxOff() {
        if (outboxOff) return
        outboxOff = true
        Log.w("NuxieBilling", "The purchase outbox cannot save; it is off until the next launch.")
        val caller = currentCoroutineContext()[Job]
        for (jobs in listOf(sendRetryJobs, completionRetryJobs)) {
            jobs.values.filter { it !== caller }.forEach { it.cancel() }
            jobs.clear()
        }
    }

    private suspend fun readEntries(): Map<String, PurchaseEvidence> =
        readStore(emptyMap()) { evidenceStore.loadOrNull() }

    private suspend fun readBindings(): List<StoredPurchaseBinding> =
        readStore(emptyList()) { evidenceStore.loadBindingsOrNull() }

    private suspend fun readMappings(): List<StoredProductMapping> =
        readStore(emptyList()) { evidenceStore.loadProductMappingsOrNull() }

    private suspend fun <T> readStore(nothing: T, read: suspend () -> T?): T {
        val open = launchOpen
        open?.join()
        return read() ?: nothing.also { if (open != null) switchOutboxOff() }
    }

    private suspend fun saveEntry(evidence: PurchaseEvidence): Boolean {
        launchOpen?.join()
        return storeLock.withLock {
            !outboxOff && (evidenceStore.upsert(evidence) || false.also { switchOutboxOff() })
        }
    }

    private suspend fun saveBinding(binding: StoredPurchaseBinding): Boolean {
        launchOpen?.join()
        return storeLock.withLock {
            !outboxOff && (evidenceStore.upsertBinding(binding) || false.also { switchOutboxOff() })
        }
    }

    private suspend fun retireBinding(checkoutId: String): Boolean {
        launchOpen?.join()
        return storeLock.withLock {
            !outboxOff && (evidenceStore.retireCheckoutBinding(checkoutId) || false.also { switchOutboxOff() })
        }
    }

    private suspend fun saveMapping(mapping: StoredProductMapping, catalogChange: Boolean = true): Boolean {
        launchOpen?.join()
        return storeLock.withLock {
            !outboxOff && (evidenceStore.upsertProductMapping(mapping, catalogChange) || false.also { switchOutboxOff() })
        }
    }

    // MARK: - Telemetry Helpers

    private fun emitPreviewSimulatedPurchaseResult(
        product: StoreProduct,
        owner: String,
        outcome: PreviewSimulatedPurchaseOutcome,
    ) {
        when (val result = outcome.result) {
            PurchaseResult.Purchased -> emit(
                SystemEventNames.PURCHASE_COMPLETED,
                buildMap {
                    put("source", PurchaseOutcomeSource.CHECKOUT.wireValue)
                    put("product_id", product.productId)
                    put("store_product_id", product.storeProductId)
                    outcome.transactionId?.let { put("transaction_id", it) }
                    put("simulated", true)
                },
                owner,
            )
            PurchaseResult.Pending -> emit(
                SystemEventNames.PURCHASE_PENDING,
                mapOf(
                    "product_id" to product.productId,
                    "store_product_id" to product.storeProductId,
                    "simulated" to true,
                ),
                owner,
            )
            PurchaseResult.Cancelled -> emit(
                SystemEventNames.PURCHASE_CANCELLED,
                mapOf(
                    "product_id" to product.productId,
                    "store_product_id" to product.storeProductId,
                    "simulated" to true,
                ),
                owner,
            )
            is PurchaseResult.Failed -> emitPreviewPurchaseFailed(product, owner, result.cause)
        }
    }

    private fun emitPreviewPurchaseFailed(
        product: StoreProduct,
        owner: String,
        cause: Throwable,
    ) {
        emit(
            SystemEventNames.PURCHASE_FAILED,
            mapOf(
                "product_id" to product.productId,
                "store_product_id" to product.storeProductId,
                "error" to (cause.message ?: cause.javaClass.simpleName),
                "simulated" to true,
            ),
            owner,
        )
    }

    private fun emitTestStorePurchaseResult(
        product: StoreProduct,
        owner: String,
        response: TestStorePurchaseResponse,
    ) {
        when (val result = response.result) {
            PurchaseResult.Purchased -> emitPurchaseCompleted(product, owner, response.transactionId, testStore = true)
            PurchaseResult.Pending -> emit(
                SystemEventNames.PURCHASE_PENDING,
                mapOf("product_id" to product.productId, "store_product_id" to product.storeProductId, "test_store" to true),
                owner,
            )
            PurchaseResult.Cancelled -> emitPurchaseCancelled(product, owner, testStore = true)
            is PurchaseResult.Failed -> emitPurchaseFailed(product, owner, result.cause, testStore = true)
        }
    }

    private fun emitDelegatePurchaseResult(
        product: StoreProduct,
        owner: String,
        result: PurchaseResult,
    ) {
        when (result) {
            PurchaseResult.Purchased -> emit(
                SystemEventNames.PURCHASE_COMPLETED,
                mapOf(
                    "product_id" to product.productId,
                    "store_product_id" to product.storeProductId,
                    "source" to PurchaseOutcomeSource.EXTERNAL_DELEGATE.wireValue,
                ),
                owner,
            )
            PurchaseResult.Pending -> emit(
                SystemEventNames.PURCHASE_PENDING,
                mapOf(
                    "product_id" to product.productId,
                    "store_product_id" to product.storeProductId,
                    "source" to PurchaseOutcomeSource.EXTERNAL_DELEGATE.wireValue,
                ),
                owner,
            )
            PurchaseResult.Cancelled -> emit(
                SystemEventNames.PURCHASE_CANCELLED,
                mapOf(
                    "product_id" to product.productId,
                    "store_product_id" to product.storeProductId,
                    "source" to PurchaseOutcomeSource.EXTERNAL_DELEGATE.wireValue,
                ),
                owner,
            )
            is PurchaseResult.Failed -> emit(
                SystemEventNames.PURCHASE_FAILED,
                mapOf(
                    "product_id" to product.productId,
                    "store_product_id" to product.storeProductId,
                    "source" to PurchaseOutcomeSource.EXTERNAL_DELEGATE.wireValue,
                    "error" to (result.cause.message ?: "purchase_failed"),
                ),
                owner,
            )
        }
    }

    private fun emitPurchaseCompleted(
        product: StoreProduct,
        owner: String,
        transactionId: String?,
        testStore: Boolean,
    ) {
        val price = product.storePrice()
        emit(
            SystemEventNames.PURCHASE_COMPLETED,
            buildMap {
                put("source", PurchaseOutcomeSource.CHECKOUT.wireValue)
                put("product_id", product.productId)
                put("store_product_id", product.storeProductId)
                transactionId?.let { put("transaction_id", it) }
                product.placementId?.let { put("placement_id", it) }
                product.purchaseContext?.experienceId?.let { put("experience_id", it) }
                product.purchaseContext?.experienceVersion?.let { put("experience_version_id", it) }
                price?.amount?.let { put("price", it.toDouble()) }
                price?.display?.let { put("display_price", it) }
                if (testStore) put("test_store", true)
            },
            owner,
        )
    }

    private fun emitPurchaseCancelled(product: StoreProduct, owner: String, testStore: Boolean) {
        emit(
            SystemEventNames.PURCHASE_CANCELLED,
            buildMap {
                put("product_id", product.productId)
                put("store_product_id", product.storeProductId)
                if (testStore) put("test_store", true)
            },
            owner,
        )
    }

    private fun emitPurchaseFailed(
        product: StoreProduct,
        owner: String,
        cause: Throwable,
        testStore: Boolean,
    ) {
        emit(
            SystemEventNames.PURCHASE_FAILED,
            buildMap {
                put("product_id", product.productId)
                put("store_product_id", product.storeProductId)
                put("error", cause.message ?: cause.javaClass.simpleName)
                if (testStore) put("test_store", true)
            },
            owner,
        )
    }

    private fun StoreProduct.toStoredContext(): StoredPurchaseContext {
        val price = storePrice()
        return StoredPurchaseContext(
            placementId = placementId,
            experienceId = purchaseContext?.experienceId,
            experienceVersion = purchaseContext?.experienceVersion,
            price = price?.amount,
            displayPrice = price?.display,
        )
    }

    private fun StoreProduct.toStoredMapping(): StoredProductMapping = StoredProductMapping(
        storeProductId = storeProductId,
        nuxieProductId = productId,
        basePlanId = basePlanId,
        purchaseOptionId = purchaseOptionId,
        offerId = offerId,
        productType = productType,
        consumable = consumable,
        context = toStoredContext(),
        licensingPublicKey = licensingPublicKey,
    )
}
