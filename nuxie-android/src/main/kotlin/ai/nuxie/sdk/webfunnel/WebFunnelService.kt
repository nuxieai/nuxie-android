package ai.nuxie.sdk.webfunnel

import ai.nuxie.sdk.features.FeatureAccess
import ai.nuxie.sdk.features.FeatureService
import ai.nuxie.sdk.identity.IdentityService
import ai.nuxie.sdk.identity.IdentitySnapshot
import ai.nuxie.sdk.logging.NuxieLog as Log
import ai.nuxie.sdk.sync.NuxieSyncApiError
import ai.nuxie.sdk.sync.SyncCoordinator
import ai.nuxie.sdk.sync.SyncCoordinatorError
import ai.nuxie.sdk.sync.SyncInstallState
import ai.nuxie.sdk.sync.SyncStateSnapshot
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext

/** Outcome of an in-place App2Web Breakout purchase triggered by a native Experience `purchase()` action. */
internal enum class WebBreakoutPurchaseOutcome {
    COMPLETED,
    CANCELED,
    FAILED,
}

/**
 * Coordinates Web2App `/r/<token>` claim redemption and App2Web `/b/<entryToken>` Breakout
 * checkout with [SyncCoordinator], [FeatureService], and Chrome Custom Tabs / external browser.
 */
internal class WebFunnelService(
    private val coreInstanceId: UUID = UUID.randomUUID(),
    private val api: WebFunnelApiClient,
    private val syncCoordinator: SyncCoordinator,
    private val features: FeatureService,
    private val identity: IdentityService,
    private val scope: CoroutineScope,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val sleepMillis: suspend (Long) -> Unit = ::delay,
    private val foregroundBreakoutGraceMillis: Long = DEFAULT_FOREGROUND_BREAKOUT_GRACE_MILLIS,
    private val foregroundBreakoutRetryMillis: Long = DEFAULT_FOREGROUND_BREAKOUT_RETRY_MILLIS,
    private val breakoutWaiterTimeoutMillisOverride: Long? = null,
    private val openBreakoutUrl: (Activity, String) -> Boolean = ::defaultOpenBreakoutUrl,
    private val onClaimRedeemed: suspend (WebClaimRedemptionResult, Long) -> Unit = { _, _ -> },
) {
    private class BreakoutPurchaseWaiter(
        val id: UUID = UUID.randomUUID(),
        val breakoutId: String,
    ) {
        val outcome = CompletableDeferred<WebBreakoutPurchaseOutcome>()
    }

    private data class PendingBreakout(
        val breakoutId: String,
        val reconcileUntilMillis: Long,
        val installId: UUID,
        val personGeneration: Long,
        val baselineFeatures: Map<String, FeatureAccess>,
        val purchaseWaiter: BreakoutPurchaseWaiter? = null,
    )

    private val stateLock = Any()
    private val stopped = AtomicBoolean(false)
    private var pendingBreakout: PendingBreakout? = null
    private var reconciliationJob: Job? = null
    private var activeRedemptionCount: Int = 0
    private val redemptionIdleWaiters = ArrayList<CompletableDeferred<Unit>>()

    // MARK: - Web2App Claim Redemption

    suspend fun redeemClaim(
        rawToken: String,
        expectedPersonGeneration: Long? = null,
    ): WebClaimRedemptionResult {
        ensureNotStopped()
        val token = WebClaimUrlParser.validateToken(rawToken) ?: throw WebFunnelException(
            code = "invalid_token",
            message = "Claim token must be 16 to 256 base64url characters.",
            isRetryable = false,
        )

        beginActiveRedemption()
        var matchedBreakoutWaiter: BreakoutPurchaseWaiter? = null
        try {
            // Pin the initiating identity & install BEFORE suspending on `/v1/sync`.
            val startIdentity = identity.snapshot()
            if (expectedPersonGeneration != null && startIdentity.personGeneration != expectedPersonGeneration) {
                throw CancellationException("Identity changed before web claim redemption started.")
            }
            val startDistinctId = startIdentity.distinctId
            if (startDistinctId.isEmpty() || startDistinctId.toByteArray(Charsets.UTF_8).size > 2048) {
                throw WebFunnelException(
                    code = "invalid_request",
                    message = "Active distinctId is invalid for claim redemption.",
                    isRetryable = false,
                )
            }
            val initialInstall = syncCoordinator.installState()
            if (initialInstall.isTombstoned) {
                throw WebFunnelException(
                    code = "install_tombstoned",
                    message = "Install has been reset or erased; call reset() before redeeming a web claim.",
                    statusCode = 410,
                    isRetryable = false,
                )
            }
            val startInstallId = initialInstall.installId

            syncBeforeWebCall(
                expectedIdentity = startIdentity,
                expectedInstallId = startInstallId,
                forceFullSync = false,
            )

            var attempt = 0
            var result: WebClaimRedemptionResult? = null
            while (result == null) {
                coroutineContext.ensureActive()
                verifyPinnedIdentity(
                    expectedIdentity = startIdentity,
                    expectedInstallId = startInstallId,
                    currentInstall = syncCoordinator.installState(),
                )
                try {
                    result = api.redeemClaim(
                        token = token,
                        installId = startInstallId,
                        distinctId = startDistinctId,
                    )
                } catch (error: WebFunnelException) {
                    if (attempt >= MAX_CLAIM_RETRIES) {
                        throw error
                    }
                    if (error.statusCode == 403 && error.code == "claim_recipient_unverified") {
                        attempt += 1
                        Log.d(
                            LOG_TAG,
                            "Web claim recipient unverified; resyncing install before retry",
                            null,
                            Log.status("attempt", attempt),
                        )
                        syncBeforeWebCall(
                            expectedIdentity = startIdentity,
                            expectedInstallId = startInstallId,
                            forceFullSync = true,
                        )
                        continue
                    }
                    val isBusyOrUnavailable =
                        (error.statusCode == 409 && error.code == "claim_redemption_in_progress") ||
                            error.statusCode == 503
                    if (!isBusyOrUnavailable) {
                        throw error
                    }
                    attempt += 1
                    val backoffMillis = 1_000L shl (attempt - 1) // 1s, 2s
                    val serverHintMillis = error.retryAfterMillis ?: 0L
                    val delayMillis = maxOf(serverHintMillis, backoffMillis)
                        .coerceIn(MIN_RETRY_DELAY_MILLIS, MAX_RETRY_DELAY_MILLIS)
                    Log.d(
                        LOG_TAG,
                        "Web claim redemption busy; retrying",
                        null,
                        Log.sensitive("code", error.code),
                        Log.status("attempt", attempt),
                    )
                    sleepMillis(delayMillis)
                }
            }
            val redeemed = result

            // Only clear the pending Breakout when both the return kind and breakout ID match.
            // Capture any awaiting native purchase waiter immediately so concurrent foreground
            // reconciliation cannot race it to CANCELED while post-commit feature refresh runs.
            if (redeemed.isBreakoutReturn && redeemed.breakoutId != null) {
                synchronized(stateLock) {
                    val currentPending = pendingBreakout
                    if (currentPending != null && currentPending.breakoutId == redeemed.breakoutId) {
                        matchedBreakoutWaiter = currentPending.purchaseWaiter
                        pendingBreakout = null
                    }
                }
            }

            // Non-coalescing post-commit refresh so full account facts and `$web_handoff` hydrate
            // immediately; transient refresh failure never discards an already-redeemed claim.
            val postCommitInstall = syncCoordinator.installState()
            val stillSameCustomer = !stopped.get() &&
                identity.snapshot().personGeneration == startIdentity.personGeneration &&
                postCommitInstall.installId == startInstallId &&
                !postCommitInstall.isTombstoned

            if (stillSameCustomer) {
                var refreshedAfterClaim: Map<String, FeatureAccess>? = null
                try {
                    refreshedAfterClaim = features.refreshFeatures(forceFullSync = true)
                } catch (_: CancellationException) {
                    // Keep post-commit refresh cancellation non-fatal for the already-redeemed result.
                } catch (error: Throwable) {
                    Log.w(LOG_TAG, "Post-claim feature refresh failed; background sync will reconcile", error)
                }

                // If a different claim redeemed while another Breakout purchase is awaiting manual
                // foreground confirmation, fold its updated features into that Breakout's baseline
                // so unrelated grants cannot falsely mark the waiting Breakout completed.
                if (matchedBreakoutWaiter == null && refreshedAfterClaim != null) {
                    synchronized(stateLock) {
                        val currentPending = pendingBreakout
                        if (currentPending != null &&
                            currentPending.personGeneration == startIdentity.personGeneration &&
                            currentPending.installId == startInstallId
                        ) {
                            pendingBreakout = currentPending.copy(baselineFeatures = refreshedAfterClaim)
                        }
                    }
                }

                matchedBreakoutWaiter?.outcome?.complete(WebBreakoutPurchaseOutcome.COMPLETED)

                val postRefreshInstall = syncCoordinator.installState()
                if (!stopped.get() &&
                    identity.snapshot().personGeneration == startIdentity.personGeneration &&
                    postRefreshInstall.installId == startInstallId &&
                    !postRefreshInstall.isTombstoned
                ) {
                    onClaimRedeemed(redeemed, startIdentity.personGeneration)
                }
            }

            return redeemed
        } finally {
            matchedBreakoutWaiter?.outcome?.complete(WebBreakoutPurchaseOutcome.COMPLETED)
            finishActiveRedemption()
        }
    }

    // MARK: - App2Web Breakout Checkout

    suspend fun prepareBreakout(
        request: WebBreakoutRequest,
        expectedPersonGeneration: Long? = null,
    ): WebBreakoutSession {
        ensureNotStopped()
        val normalized = validateBreakoutRequest(request)

        val startIdentity = identity.snapshot()
        if (expectedPersonGeneration != null && startIdentity.personGeneration != expectedPersonGeneration) {
            throw CancellationException("Identity changed before Breakout preparation started.")
        }
        val startDistinctId = startIdentity.distinctId
        if (startDistinctId.isEmpty() || startDistinctId.length > 200) {
            throw WebFunnelException(
                code = "invalid_request",
                message = "Breakout checkout requires a distinctId between 1 and 200 characters.",
                isRetryable = false,
            )
        }
        val initialInstall = syncCoordinator.installState()
        if (initialInstall.isTombstoned) {
            throw WebFunnelException(
                code = "install_tombstoned",
                message = "Install has been reset or erased; call reset() before starting Breakout checkout.",
                statusCode = 410,
                isRetryable = false,
            )
        }
        val startInstallId = initialInstall.installId

        syncBeforeWebCall(
            expectedIdentity = startIdentity,
            expectedInstallId = startInstallId,
            forceFullSync = false,
        )

        verifyPinnedIdentity(
            expectedIdentity = startIdentity,
            expectedInstallId = startInstallId,
            currentInstall = syncCoordinator.installState(),
        )

        val rawSession = api.prepareBreakout(
            request = normalized,
            installId = startInstallId,
            distinctId = startDistinctId,
        )

        verifyPinnedIdentity(
            expectedIdentity = startIdentity,
            expectedInstallId = startInstallId,
            currentInstall = syncCoordinator.installState(),
        )

        return WebBreakoutSession(
            breakoutId = rawSession.breakoutId,
            entryUrl = rawSession.entryUrl,
            expiresAtMillis = rawSession.expiresAtMillis,
            preparedScope = WebBreakoutScope(
                coreInstanceId = coreInstanceId,
                installId = startInstallId,
                distinctId = startDistinctId,
                personGeneration = startIdentity.personGeneration,
            ),
        )
    }

    suspend fun openBreakout(
        activity: Activity,
        session: WebBreakoutSession,
        expectedPersonGeneration: Long? = null,
    ) {
        openBreakoutInternal(
            activity = activity,
            session = session,
            expectedPersonGeneration = expectedPersonGeneration,
            purchaseWaiter = null,
        )
    }

    private suspend fun openBreakoutInternal(
        activity: Activity,
        session: WebBreakoutSession,
        expectedPersonGeneration: Long?,
        purchaseWaiter: BreakoutPurchaseWaiter?,
    ) {
        ensureNotStopped()
        if (!WebClaimUrlParser.isSafeWebDestination(session.entryUrl)) {
            throw WebFunnelException(
                code = "invalid_url",
                message = "Breakout entry URL must use https.",
                isRetryable = false,
            )
        }

        val currentInstall = syncCoordinator.installState()
        val snapshot = syncCoordinator.currentState()
        ensureNotStopped()
        if (currentInstall.isTombstoned) {
            throw WebFunnelException(
                code = "install_tombstoned",
                message = "Install has been reset or erased; call reset() before opening Breakout checkout.",
                statusCode = 410,
                isRetryable = false,
            )
        }

        // Re-read live identity AFTER asynchronous store reads so an account switch during
        // suspension can never launch the previous customer's checkout URL.
        val liveIdentity = identity.snapshot()
        if (expectedPersonGeneration != null && liveIdentity.personGeneration != expectedPersonGeneration) {
            throw CancellationException("Identity changed before Breakout checkout opened.")
        }
        session.preparedScope?.let { prepared ->
            val scopeMatches = prepared.coreInstanceId == coreInstanceId &&
                prepared.installId == currentInstall.installId &&
                prepared.personGeneration == liveIdentity.personGeneration &&
                prepared.distinctId == liveIdentity.distinctId
            if (!scopeMatches) {
                throw WebFunnelException(
                    code = "breakout_identity_mismatch",
                    message = "Breakout checkout session belongs to a different account or install; prepare a fresh session.",
                    isRetryable = false,
                )
            }
        }

        val adjustedNowMillis = snapshot.adjustedNowMillis(nowMillis())
        if (session.expiresAtMillis <= adjustedNowMillis) {
            throw WebFunnelException(
                code = "breakout_expired",
                message = "Breakout checkout session has expired; prepare a fresh session.",
                statusCode = 410,
                isRetryable = false,
            )
        }

        val baselineFeatures = evaluateFeatures(snapshot, adjustedNowMillis)
        val reconcileUntilMillis = maxOf(
            session.expiresAtMillis,
            adjustedNowMillis + CHECKOUT_RECONCILIATION_LIFETIME_MILLIS,
        )
        val supersededWaiter = synchronized(stateLock) {
            val previous = pendingBreakout?.purchaseWaiter
            pendingBreakout = PendingBreakout(
                breakoutId = session.breakoutId,
                reconcileUntilMillis = reconcileUntilMillis,
                installId = currentInstall.installId,
                personGeneration = liveIdentity.personGeneration,
                baselineFeatures = baselineFeatures,
                purchaseWaiter = purchaseWaiter,
            )
            previous
        }
        supersededWaiter?.outcome?.complete(WebBreakoutPurchaseOutcome.CANCELED)

        val opened = withContext(mainDispatcher) {
            ensureNotStopped()
            val launchIdentity = identity.snapshot()
            if (launchIdentity.personGeneration != liveIdentity.personGeneration ||
                launchIdentity.distinctId != liveIdentity.distinctId
            ) {
                synchronized(stateLock) {
                    if (pendingBreakout?.breakoutId == session.breakoutId) {
                        pendingBreakout = null
                    }
                }
                purchaseWaiter?.outcome?.complete(WebBreakoutPurchaseOutcome.CANCELED)
                throw CancellationException("Identity changed before Breakout browser launch.")
            }
            if (activity.isFinishing || activity.isDestroyed) {
                false
            } else {
                runCatching { openBreakoutUrl(activity, session.entryUrl) }.getOrDefault(false)
            }
        }
        if (!opened) {
            synchronized(stateLock) {
                if (pendingBreakout?.breakoutId == session.breakoutId) {
                    pendingBreakout = null
                }
            }
            purchaseWaiter?.outcome?.complete(WebBreakoutPurchaseOutcome.FAILED)
            throw WebFunnelException(
                code = "browser_launch_failed",
                message = "Unable to open the Breakout checkout URL in Chrome Custom Tabs or the system browser.",
                isRetryable = false,
            )
        }
    }

    /**
     * Prepares and opens a Breakout checkout session for an in-place native Experience `purchase()`
     * action, suspending until matching `breakout_return` redemption or confirmed foreground
     * reconciliation settles without dismissing the paywall.
     */
    suspend fun purchaseViaBreakout(
        activity: Activity,
        request: WebBreakoutRequest,
        expectedPersonGeneration: Long,
    ): WebBreakoutPurchaseOutcome = purchaseViaBreakout(
        activityProvider = { activity },
        request = request,
        expectedPersonGeneration = expectedPersonGeneration,
    )

    suspend fun purchaseViaBreakout(
        activityProvider: () -> Activity?,
        request: WebBreakoutRequest,
        expectedPersonGeneration: Long,
    ): WebBreakoutPurchaseOutcome {
        if (stopped.get()) return WebBreakoutPurchaseOutcome.FAILED
        if (identity.snapshot().personGeneration != expectedPersonGeneration) {
            Log.i(LOG_TAG, "Nux Web Breakout purchase refused because its person is no longer on this device")
            return WebBreakoutPurchaseOutcome.FAILED
        }

        val session = try {
            prepareBreakout(
                request = request,
                expectedPersonGeneration = expectedPersonGeneration,
            )
        } catch (cancelled: CancellationException) {
            coroutineContext.ensureActive()
            return WebBreakoutPurchaseOutcome.FAILED
        } catch (error: Throwable) {
            Log.w(LOG_TAG, "Nux Web Breakout prepare failed", error)
            return WebBreakoutPurchaseOutcome.FAILED
        }

        coroutineContext.ensureActive()
        val activity = withContext(mainDispatcher) { activityProvider() }
        if (activity == null) {
            Log.w(LOG_TAG, "Nux Web Breakout purchase failed because no foreground Activity is available")
            return WebBreakoutPurchaseOutcome.FAILED
        }

        val waiter = BreakoutPurchaseWaiter(breakoutId = session.breakoutId)
        try {
            openBreakoutInternal(
                activity = activity,
                session = session,
                expectedPersonGeneration = session.preparedScope?.personGeneration ?: expectedPersonGeneration,
                purchaseWaiter = waiter,
            )
        } catch (cancelled: CancellationException) {
            waiter.outcome.complete(WebBreakoutPurchaseOutcome.CANCELED)
            coroutineContext.ensureActive()
            return WebBreakoutPurchaseOutcome.FAILED
        } catch (error: Throwable) {
            waiter.outcome.complete(WebBreakoutPurchaseOutcome.FAILED)
            Log.w(LOG_TAG, "Nux Web Breakout open failed", error)
            return WebBreakoutPurchaseOutcome.FAILED
        }

        val adjustedNowMillis = syncCoordinator.currentState().adjustedNowMillis(nowMillis())
        val timeoutMillis = breakoutWaiterTimeoutMillisOverride
            ?: (session.expiresAtMillis - adjustedNowMillis + WAITER_EXPIRY_GRACE_MILLIS)
                .coerceIn(MIN_WAITER_TIMEOUT_MILLIS, MAX_WAITER_TIMEOUT_MILLIS)

        return try {
            val settled = withTimeoutOrNull(timeoutMillis) {
                waiter.outcome.await()
            }
            if (settled != null) {
                settled
            } else {
                detachAndResolveWaiter(
                    waiterId = waiter.id,
                    breakoutId = session.breakoutId,
                    outcome = WebBreakoutPurchaseOutcome.CANCELED,
                )
                waiter.outcome.await()
            }
        } catch (cancelled: CancellationException) {
            detachBreakoutWaiter(waiter.id, session.breakoutId)
            waiter.outcome.complete(WebBreakoutPurchaseOutcome.CANCELED)
            throw cancelled
        }
    }

    fun hasActivePurchaseWaiter(): Boolean = synchronized(stateLock) {
        pendingBreakout?.purchaseWaiter != null
    }

    suspend fun startBreakout(
        activity: Activity,
        request: WebBreakoutRequest,
        expectedPersonGeneration: Long? = null,
    ): WebBreakoutSession {
        val session = prepareBreakout(
            request = request,
            expectedPersonGeneration = expectedPersonGeneration,
        )
        openBreakout(
            activity = activity,
            session = session,
            expectedPersonGeneration = session.preparedScope?.personGeneration ?: expectedPersonGeneration,
        )
        return session
    }

    fun scheduleForegroundReconciliation() {
        if (stopped.get()) return
        synchronized(stateLock) {
            if (pendingBreakout == null) return
            reconciliationJob?.cancel()
            reconciliationJob = scope.launch {
                reconcilePendingBreakoutOnForeground()
            }
        }
    }

    suspend fun reconcilePendingBreakoutOnForeground() {
        if (stopped.get()) return
        val initialPending = synchronized(stateLock) { pendingBreakout } ?: return

        if (initialPending.purchaseWaiter != null) {
            val hasRedemption = synchronized(stateLock) { activeRedemptionCount > 0 }
            if (!hasRedemption && foregroundBreakoutGraceMillis > 0L) {
                sleepMillis(foregroundBreakoutGraceMillis)
            }
            waitForActiveRedemptions()
            coroutineContext.ensureActive()
            if (stopped.get()) return
        }

        val pending = synchronized(stateLock) {
            val current = pendingBreakout
            if (current != null && current.breakoutId == initialPending.breakoutId) current else null
        } ?: return

        val currentInstall = syncCoordinator.installState()
        val currentSnapshot = syncCoordinator.currentState()
        val currentIdentity = identity.snapshot()
        val adjustedNowMillis = currentSnapshot.adjustedNowMillis(nowMillis())

        if (stopped.get() ||
            currentInstall.isTombstoned ||
            pending.installId != currentInstall.installId ||
            pending.personGeneration != currentIdentity.personGeneration ||
            pending.reconcileUntilMillis <= adjustedNowMillis
        ) {
            val expiredWaiter = synchronized(stateLock) {
                if (pendingBreakout?.breakoutId == pending.breakoutId) {
                    val waiter = pendingBreakout?.purchaseWaiter
                    pendingBreakout = null
                    waiter
                } else {
                    null
                }
            }
            expiredWaiter?.outcome?.complete(WebBreakoutPurchaseOutcome.CANCELED)
            return
        }

        if (refreshAndConfirmBreakoutAccess(pending)) {
            return
        }
        coroutineContext.ensureActive()
        if (stopped.get()) return

        val activeWaiter = synchronized(stateLock) {
            val current = pendingBreakout
            if (current != null && current.breakoutId == pending.breakoutId) current.purchaseWaiter else null
        } ?: return

        val hasRedemptionBeforeRetry = synchronized(stateLock) { activeRedemptionCount > 0 }
        if (!hasRedemptionBeforeRetry && foregroundBreakoutRetryMillis > 0L) {
            sleepMillis(foregroundBreakoutRetryMillis)
        }
        waitForActiveRedemptions()
        coroutineContext.ensureActive()
        if (stopped.get()) return

        val rechecked = synchronized(stateLock) {
            val current = pendingBreakout
            if (current != null && current.breakoutId == pending.breakoutId) current else null
        } ?: return

        if (refreshAndConfirmBreakoutAccess(rechecked)) {
            return
        }
        coroutineContext.ensureActive()
        if (stopped.get()) return

        // Atomically recheck active redemptions before detaching the waiter as CANCELED so a
        // matching return claim that started during the second feature refresh can finish first.
        var redemptionRewaits = 0
        while (true) {
            val outcome = synchronized(stateLock) {
                val current = pendingBreakout
                if (current == null || current.breakoutId != pending.breakoutId || current.purchaseWaiter?.id != activeWaiter.id) {
                    "already_settled"
                } else if (activeRedemptionCount > 0 && redemptionRewaits < MAX_REDEMPTION_REWAITS) {
                    "wait_redemption"
                } else {
                    pendingBreakout = current.copy(purchaseWaiter = null)
                    "detached"
                }
            }
            when (outcome) {
                "already_settled" -> return
                "detached" -> {
                    activeWaiter.outcome.complete(WebBreakoutPurchaseOutcome.CANCELED)
                    return
                }
                else -> {
                    redemptionRewaits += 1
                    waitForActiveRedemptions()
                    coroutineContext.ensureActive()
                    if (stopped.get()) return
                    val afterRedemption = synchronized(stateLock) {
                        val current = pendingBreakout
                        if (current != null && current.breakoutId == pending.breakoutId) current else null
                    } ?: return
                    if (refreshAndConfirmBreakoutAccess(afterRedemption)) {
                        return
                    }
                    coroutineContext.ensureActive()
                    if (stopped.get()) return
                }
            }
        }
    }

    fun handleIdentityChanged() {
        val waiter: BreakoutPurchaseWaiter?
        val idleWaiters: List<CompletableDeferred<Unit>>
        synchronized(stateLock) {
            waiter = pendingBreakout?.purchaseWaiter
            pendingBreakout = null
            reconciliationJob?.cancel()
            reconciliationJob = null
            idleWaiters = ArrayList(redemptionIdleWaiters)
            redemptionIdleWaiters.clear()
        }
        waiter?.outcome?.complete(WebBreakoutPurchaseOutcome.CANCELED)
        idleWaiters.forEach { it.complete(Unit) }
    }

    fun stop() {
        stopped.set(true)
        val waiter: BreakoutPurchaseWaiter?
        val idleWaiters: List<CompletableDeferred<Unit>>
        synchronized(stateLock) {
            waiter = pendingBreakout?.purchaseWaiter
            pendingBreakout = null
            reconciliationJob?.cancel()
            reconciliationJob = null
            idleWaiters = ArrayList(redemptionIdleWaiters)
            redemptionIdleWaiters.clear()
        }
        waiter?.outcome?.complete(WebBreakoutPurchaseOutcome.CANCELED)
        idleWaiters.forEach { it.complete(Unit) }
    }

    private suspend fun refreshAndConfirmBreakoutAccess(pending: PendingBreakout): Boolean {
        return try {
            val refreshed = features.refreshFeatures(forceFullSync = true)
            if (hasNewOrExtendedAccess(pending.baselineFeatures, refreshed)) {
                val matchedWaiter = synchronized(stateLock) {
                    if (pendingBreakout?.breakoutId == pending.breakoutId) {
                        val waiter = pendingBreakout?.purchaseWaiter
                        pendingBreakout = null
                        waiter
                    } else {
                        null
                    }
                }
                matchedWaiter?.outcome?.complete(WebBreakoutPurchaseOutcome.COMPLETED)
                true
            } else {
                false
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            Log.d(LOG_TAG, "Foreground Breakout reconciliation refresh failed", error)
            false
        }
    }

    private fun detachBreakoutWaiter(waiterId: UUID, breakoutId: String) {
        synchronized(stateLock) {
            val current = pendingBreakout
            if (current != null && current.breakoutId == breakoutId && current.purchaseWaiter?.id == waiterId) {
                pendingBreakout = current.copy(purchaseWaiter = null)
            }
        }
    }

    private fun detachAndResolveWaiter(
        waiterId: UUID,
        breakoutId: String,
        outcome: WebBreakoutPurchaseOutcome,
    ) {
        val waiter = synchronized(stateLock) {
            val current = pendingBreakout
            if (current != null && current.breakoutId == breakoutId && current.purchaseWaiter?.id == waiterId) {
                pendingBreakout = current.copy(purchaseWaiter = null)
                current.purchaseWaiter
            } else {
                null
            }
        }
        waiter?.outcome?.complete(outcome)
    }

    private fun beginActiveRedemption() {
        synchronized(stateLock) {
            activeRedemptionCount += 1
        }
    }

    private fun finishActiveRedemption() {
        val toNotify: List<CompletableDeferred<Unit>> = synchronized(stateLock) {
            activeRedemptionCount = maxOf(0, activeRedemptionCount - 1)
            if (activeRedemptionCount == 0 && redemptionIdleWaiters.isNotEmpty()) {
                ArrayList(redemptionIdleWaiters).also { redemptionIdleWaiters.clear() }
            } else {
                emptyList()
            }
        }
        toNotify.forEach { it.complete(Unit) }
    }

    private suspend fun waitForActiveRedemptions() {
        while (!stopped.get()) {
            coroutineContext.ensureActive()
            val barrier = synchronized(stateLock) {
                if (activeRedemptionCount == 0 || stopped.get()) {
                    null
                } else {
                    CompletableDeferred<Unit>().also { redemptionIdleWaiters.add(it) }
                }
            } ?: return
            try {
                barrier.await()
            } finally {
                synchronized(stateLock) {
                    redemptionIdleWaiters.remove(barrier)
                }
            }
        }
    }

    // MARK: - Helpers

    private fun ensureNotStopped() {
        if (stopped.get()) {
            throw CancellationException("Nuxie SDK is shutting down.")
        }
    }

    private suspend fun syncBeforeWebCall(
        expectedIdentity: IdentitySnapshot,
        expectedInstallId: UUID,
        forceFullSync: Boolean,
    ): SyncStateSnapshot {
        ensureNotStopped()
        val snapshot = try {
            var synced = syncCoordinator.sync(forceFullSync = forceFullSync)
            if (!forceFullSync && synced.distinctId == null) {
                synced = syncCoordinator.sync(forceFullSync = true)
            }
            synced
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SyncCoordinatorError.Tombstoned) {
            throw WebFunnelException(
                code = "install_tombstoned",
                message = "Install has been erased; call reset() before continuing.",
                statusCode = 410,
                isRetryable = false,
            )
        } catch (_: SyncCoordinatorError.InstallResetInFlight) {
            throw CancellationException("Install reset while syncing for web funnel request.")
        } catch (_: SyncCoordinatorError.IdentityChangedInFlight) {
            throw CancellationException("Identity changed while syncing for web funnel request.")
        } catch (error: NuxieSyncApiError) {
            throw mapSyncApiError(error)
        } catch (error: Throwable) {
            throw WebFunnelException(
                code = "sync_failed",
                message = "Failed to sync install before web funnel request: ${error.message ?: "unknown error"}",
                isRetryable = true,
                cause = error,
            )
        }

        if (snapshot.isTombstoned) {
            throw WebFunnelException(
                code = "install_tombstoned",
                message = "Install has been erased; call reset() before continuing.",
                statusCode = 410,
                isRetryable = false,
            )
        }
        if (stopped.get() ||
            identity.snapshot().personGeneration != expectedIdentity.personGeneration ||
            snapshot.installId != expectedInstallId ||
            snapshot.distinctId != expectedIdentity.distinctId
        ) {
            throw CancellationException("Identity or install changed while syncing for web funnel request.")
        }
        return snapshot
    }

    private fun verifyPinnedIdentity(
        expectedIdentity: IdentitySnapshot,
        expectedInstallId: UUID,
        currentInstall: SyncInstallState,
    ) {
        ensureNotStopped()
        if (currentInstall.isTombstoned) {
            throw WebFunnelException(
                code = "install_tombstoned",
                message = "Install has been reset or erased; call reset() before continuing.",
                statusCode = 410,
                isRetryable = false,
            )
        }
        val currentIdentity = identity.snapshot()
        if (currentIdentity.personGeneration != expectedIdentity.personGeneration ||
            currentInstall.installId != expectedInstallId ||
            currentIdentity.distinctId != expectedIdentity.distinctId
        ) {
            throw CancellationException("Identity or install changed during web funnel request.")
        }
    }

    private fun validateBreakoutRequest(request: WebBreakoutRequest): WebBreakoutRequest {
        val experienceId = request.experienceId.trim()
        if (!WebClaimUrlParser.isSafeSegment(experienceId)) {
            throw WebFunnelException(
                code = "invalid_request",
                message = "experienceId must be 1 to 128 ASCII letters, digits, hyphens, or underscores.",
                isRetryable = false,
            )
        }
        val productId = request.productId.trim()
        if (productId.isEmpty() || productId.length > 256) {
            throw WebFunnelException(
                code = "invalid_request",
                message = "productId must be 1 to 256 characters.",
                isRetryable = false,
            )
        }
        val variantId = request.variantId?.let { raw ->
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.length > 128) {
                throw WebFunnelException(
                    code = "invalid_request",
                    message = "variantId must be 1 to 128 characters when provided.",
                    isRetryable = false,
                )
            }
            trimmed
        }
        val locale = request.locale?.let { raw ->
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.length > 64) {
                throw WebFunnelException(
                    code = "invalid_request",
                    message = "locale must be 1 to 64 characters when provided.",
                    isRetryable = false,
                )
            }
            trimmed
        }
        val customerEmail = request.customerEmail?.let { raw ->
            val trimmed = raw.trim()
            if (!isPlausibleEmail(trimmed)) {
                throw WebFunnelException(
                    code = "invalid_request",
                    message = "customerEmail must be a valid email address when provided.",
                    isRetryable = false,
                )
            }
            trimmed
        }
        return WebBreakoutRequest(
            experienceId = experienceId,
            productId = productId,
            variantId = variantId,
            locale = locale,
            screenState = request.screenState,
            customerEmail = customerEmail,
        )
    }

    internal companion object {
        const val LOG_TAG = "Nuxie"
        const val MAX_CLAIM_RETRIES = 2
        const val MIN_RETRY_DELAY_MILLIS = 100L
        const val MAX_RETRY_DELAY_MILLIS = 30_000L
        const val CHECKOUT_RECONCILIATION_LIFETIME_MILLIS = 45L * 60L * 1_000L
        const val DEFAULT_FOREGROUND_BREAKOUT_GRACE_MILLIS = 500L
        const val DEFAULT_FOREGROUND_BREAKOUT_RETRY_MILLIS = 1_500L
        const val WAITER_EXPIRY_GRACE_MILLIS = 30_000L
        const val MIN_WAITER_TIMEOUT_MILLIS = 60_000L
        const val MAX_WAITER_TIMEOUT_MILLIS = 15L * 60L * 1_000L
        const val MAX_REDEMPTION_REWAITS = 3

        fun mapSyncApiError(error: NuxieSyncApiError): WebFunnelException = when (error) {
            is NuxieSyncApiError.Gone -> WebFunnelException(
                code = "install_tombstoned",
                message = error.detail,
                statusCode = 410,
                isRetryable = false,
                cause = error,
            )
            is NuxieSyncApiError.Unauthorized -> WebFunnelException(
                code = "unauthorized",
                message = error.detail,
                statusCode = 401,
                isRetryable = false,
                cause = error,
            )
            is NuxieSyncApiError.BadRequest -> WebFunnelException(
                code = "bad_request",
                message = error.detail,
                statusCode = 400,
                isRetryable = false,
                cause = error,
            )
            is NuxieSyncApiError.NotFound -> WebFunnelException(
                code = "not_found",
                message = error.detail,
                statusCode = 404,
                isRetryable = false,
                cause = error,
            )
            is NuxieSyncApiError.PayloadTooLarge -> WebFunnelException(
                code = "payload_too_large",
                message = error.detail,
                statusCode = 413,
                isRetryable = false,
                cause = error,
            )
            is NuxieSyncApiError.RateLimited -> WebFunnelException(
                code = "rate_limited",
                message = error.detail,
                statusCode = 429,
                retryAfterMillis = error.retryAfterMillis,
                isRetryable = true,
                cause = error,
            )
            is NuxieSyncApiError.ServiceUnavailable -> WebFunnelException(
                code = "service_unavailable",
                message = error.detail,
                statusCode = 503,
                retryAfterMillis = error.retryAfterMillis,
                isRetryable = true,
                cause = error,
            )
            is NuxieSyncApiError.HttpError -> WebFunnelException(
                code = "sync_failed",
                message = error.detail,
                statusCode = error.statusCode,
                retryAfterMillis = error.retryAfterMillis,
                isRetryable = error.statusCode == 429 || error.statusCode >= 500,
                cause = error,
            )
            NuxieSyncApiError.InvalidUrl -> WebFunnelException(
                code = "invalid_url",
                message = error.message,
                isRetryable = false,
                cause = error,
            )
            is NuxieSyncApiError.DecodingError -> WebFunnelException(
                code = "decoding_error",
                message = error.description,
                isRetryable = false,
                cause = error,
            )
            else -> WebFunnelException(
                code = "sync_failed",
                message = "Failed to sync install before web funnel request: ${error.message}",
                retryAfterMillis = error.retryAfterMillis,
                isRetryable = true,
                cause = error,
            )
        }

        fun evaluateFeatures(
            snapshot: SyncStateSnapshot,
            nowMillis: Long,
        ): Map<String, FeatureAccess> {
            val facts = snapshot.facts ?: return emptyMap()
            val result = LinkedHashMap<String, FeatureAccess>(facts.access.size)
            for ((key, entry) in facts.access) {
                result[key] = FeatureAccess.evaluate(
                    featureId = key,
                    entry = entry,
                    requiredBalance = 1,
                    nowMillis = nowMillis,
                )
            }
            return result
        }

        fun hasNewOrExtendedAccess(
            baseline: Map<String, FeatureAccess>,
            refreshed: Map<String, FeatureAccess>,
        ): Boolean {
            for ((featureId, next) in refreshed) {
                if (!next.allowed) continue
                val prev = baseline[featureId]
                if (prev == null || !prev.allowed) return true
                if (next.unlimited && !prev.unlimited) return true
                val nextBalance = next.balance
                if (nextBalance != null && nextBalance > (prev.balance ?: 0)) return true
                val prevEnds = prev.endsAtMillis
                val nextEnds = next.endsAtMillis
                if (prevEnds != null && (nextEnds == null || nextEnds > prevEnds)) return true
            }
            return false
        }

        fun isPlausibleEmail(email: String): Boolean {
            if (email.length < 3 || email.length > 320) return false
            for (ch in email) {
                if (ch.code <= 0x20 || ch.code == 0x7F) return false
            }
            val at = email.indexOf('@')
            if (at <= 0 || at != email.lastIndexOf('@')) return false
            val domain = email.substring(at + 1)
            return domain.contains('.') && !domain.startsWith('.') && !domain.endsWith('.')
        }

        fun defaultOpenBreakoutUrl(activity: Activity, url: String): Boolean {
            val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
            return try {
                CustomTabsIntent.Builder().build().launchUrl(activity, uri)
                true
            } catch (_: ActivityNotFoundException) {
                launchExternalBrowserFallback(activity, uri)
            } catch (_: SecurityException) {
                launchExternalBrowserFallback(activity, uri)
            } catch (error: Throwable) {
                Log.w(LOG_TAG, "Custom Tabs launch failed for Breakout checkout", error)
                launchExternalBrowserFallback(activity, uri)
            }
        }

        private fun launchExternalBrowserFallback(activity: Activity, uri: Uri): Boolean {
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
            }
            return try {
                activity.startActivity(intent)
                true
            } catch (error: Throwable) {
                Log.w(LOG_TAG, "Failed to launch external browser for Breakout checkout", error)
                false
            }
        }
    }
}
