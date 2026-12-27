package ai.nuxie.sdk.webfunnel

import ai.nuxie.sdk.features.FeatureService
import ai.nuxie.sdk.identity.IdentityService
import ai.nuxie.sdk.identity.IdentitySnapshot
import ai.nuxie.sdk.logging.NuxieLog as Log
import ai.nuxie.sdk.nux.NuxPublication
import ai.nuxie.sdk.nux.NuxWebSurfaceOpenRequest
import ai.nuxie.sdk.nux.NuxWebSurfaceReturn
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
import java.util.Locale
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
import kotlin.coroutines.coroutineContext

/**
 * Coordinates Web-to-App `/r/<token>` claim redemption and App-to-Web `/s/<token>` surface
 * sessions with [SyncCoordinator], [FeatureService], waiting Nux Experience sessions, and Chrome
 * Custom Tabs / external browser.
 */
internal class WebFunnelService(
    private val coreInstanceId: UUID = UUID.randomUUID(),
    private val api: WebFunnelApiClient,
    @Volatile
    private var syncCoordinator: SyncCoordinator,
    private val features: FeatureService,
    private val identity: IdentityService,
    private val scope: CoroutineScope,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val sleepMillis: suspend (Long) -> Unit = ::delay,
    private val foregroundReconcileGraceMillis: Long = DEFAULT_FOREGROUND_RECONCILE_GRACE_MILLIS,
    private val foregroundStatusRetryDelayMillis: Long = DEFAULT_FOREGROUND_STATUS_RETRY_DELAY_MILLIS,
    private val openWebSessionUrl: (Activity, String) -> Boolean = ::defaultOpenWebSessionUrl,
    private val onClaimRedeemed: suspend (WebClaimRedemptionResult, Long) -> Unit = { _, _ -> },
    private val onClaimFailed: suspend (WebFunnelException, Long, String, UUID?, () -> Boolean) -> Unit =
        { _, _, _, _, _ -> },
    private val onWebSurfaceReturn: suspend (NuxWebSurfaceReturn) -> Unit = {},
) {
    fun rebindSyncCoordinator(newCoordinator: SyncCoordinator) {
        syncCoordinator = newCoordinator
    }
    private data class PendingWebSession(
        val sessionId: String,
        val authoredExperienceId: String?,
        val experienceId: String?,
        val reconcileUntilMillis: Long,
        val installId: UUID,
        val personGeneration: Long,
        val hasWaitingExperience: Boolean,
    )

    private data class PrestageEntry(
        val request: WebSessionRequest,
        val scope: WebSessionScope,
        val session: WebSession,
    )

    private val stateLock = Any()
    private val stopped = AtomicBoolean(false)
    private var pendingSession: PendingWebSession? = null
    private val preStagedSessions = ArrayList<PrestageEntry>()
    private var reconciliationJob: Job? = null
    private var reconcilingSessionId: String? = null
    private var activeRedemptionCount: Int = 0
    private val redemptionIdleWaiters = ArrayList<CompletableDeferred<Unit>>()

    // MARK: - Web-to-App & Web Session Claim Redemption

    suspend fun redeemClaim(
        rawToken: String,
        expectedPersonGeneration: Long? = null,
        expectedDistinctId: String? = null,
    ): WebClaimRedemptionResult = redeemClaimInternal(
        rawToken = rawToken,
        expectedPersonGeneration = expectedPersonGeneration,
        expectedDistinctId = expectedDistinctId,
        reconcilingSessionId = null,
    )

    private suspend fun redeemClaimInternal(
        rawToken: String,
        expectedPersonGeneration: Long?,
        expectedDistinctId: String? = null,
        reconcilingSessionId: String?,
    ): WebClaimRedemptionResult {
        ensureNotStopped()
        // Pin the initiating identity BEFORE validating or suspending on `/v1/sync`.
        val startIdentity = identity.snapshot()
        if (expectedPersonGeneration != null && startIdentity.personGeneration != expectedPersonGeneration) {
            throw CancellationException("Identity changed before web claim redemption started.")
        }
        if (expectedDistinctId != null && startIdentity.distinctId != expectedDistinctId) {
            throw CancellationException("Distinct ID changed before web claim redemption started.")
        }
        val token = WebClaimUrlParser.validateToken(rawToken) ?: run {
            val error = WebFunnelException(
                code = "invalid_token",
                message = "Claim token must be 16 to 256 base64url characters.",
                isRetryable = false,
            )
            if (reconcilingSessionId != null) {
                waitForActiveRedemptions()
            }
            notifyClaimFailedIfCurrent(
                error = error,
                expectedIdentity = startIdentity,
                expectedInstallId = null,
                reconcilingSessionId = reconcilingSessionId,
            )
            throw error
        }

        beginActiveRedemption()
        var pendingFailure: Pair<WebFunnelException, UUID?>? = null
        try {
            val startDistinctId = startIdentity.distinctId
            if (startDistinctId.isEmpty() || startDistinctId.toByteArray(Charsets.UTF_8).size > 2048) {
                val error = WebFunnelException(
                    code = "invalid_request",
                    message = "Active distinctId is invalid for claim redemption.",
                    isRetryable = false,
                )
                pendingFailure = error to null
                throw error
            }
            val initialInstall = syncCoordinator.installState()
            if (initialInstall.isTombstoned) {
                val error = WebFunnelException(
                    code = "install_tombstoned",
                    message = "Install has been reset or erased; call reset() before redeeming a web claim.",
                    statusCode = 410,
                    isRetryable = false,
                )
                pendingFailure = error to null
                throw error
            }
            val startInstallId = initialInstall.installId

            val redeemed = try {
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
                result
            } catch (error: WebFunnelException) {
                pendingFailure = error to startInstallId
                throw error
            }

            // An explicit session ID is strictly authoritative: never clear a newer pending session
            // via experience-ID fallback when a delayed return names an older session.
            val explicitSessionId = redeemed.sessionId ?: reconcilingSessionId
            val matchedPending = synchronized(stateLock) {
                val currentPending = pendingSession
                val match = when {
                    currentPending == null -> null
                    explicitSessionId != null ->
                        if (currentPending.sessionId == explicitSessionId) currentPending else null
                    currentPending.hasWaitingExperience &&
                        currentPending.personGeneration == startIdentity.personGeneration &&
                        currentPending.installId == startInstallId &&
                        redeemed.authoredExperienceId != null &&
                        (currentPending.authoredExperienceId == redeemed.authoredExperienceId ||
                            currentPending.experienceId == redeemed.authoredExperienceId) -> currentPending
                    else -> null
                }
                if (match != null && pendingSession?.sessionId == match.sessionId) {
                    pendingSession = null
                }
                match
            }

            // Run post-commit refresh and runner handoff on SDK-owned `scope` so caller
            // cancellation after the single-use claim succeeds server-side never strands a
            // waiting native Experience. Deliver `onClaimRedeemed` on the caller context when
            // still active so main-thread callers never deadlock waiting on the main looper.
            val settlementJob = scope.launch {
                if (isSameCustomer(startIdentity.personGeneration, startInstallId)) {
                    refreshFeaturesBestEffort()

                    if (isSameCustomer(startIdentity.personGeneration, startInstallId)) {
                        val effectiveSessionId = redeemed.sessionId ?: reconcilingSessionId ?: matchedPending?.sessionId
                        val hasReturnRoute = !redeemed.returnRoute.isNullOrEmpty()
                        val shouldDispatchRunner = redeemed.cancelled ||
                            hasReturnRoute ||
                            matchedPending?.hasWaitingExperience == true
                        if (shouldDispatchRunner) {
                            dispatchWebSurfaceReturnBestEffort(
                                NuxWebSurfaceReturn(
                                    sessionId = effectiveSessionId,
                                    authoredExperienceId = redeemed.authoredExperienceId ?: matchedPending?.authoredExperienceId,
                                    experienceId = redeemed.webContext?.experienceId ?: matchedPending?.experienceId,
                                    returnRoute = if (hasReturnRoute) redeemed.returnRoute else null,
                                    returnParams = if (hasReturnRoute) redeemed.returnParams.orEmpty() else emptyMap(),
                                    returnMode = redeemed.returnMode ?: WebReturnMode.REPLACE,
                                    persistedState = if (hasReturnRoute) redeemed.persistedState.orEmpty() else emptyMap(),
                                    cancelled = redeemed.cancelled || !hasReturnRoute,
                                    person = startIdentity.personGeneration,
                                ),
                            )
                        }
                    }
                }
            }
            try {
                settlementJob.join()
            } catch (cancelled: CancellationException) {
                scope.launch {
                    settlementJob.join()
                    if (isSameCustomer(startIdentity.personGeneration, startInstallId)) {
                        runCatching { onClaimRedeemed(redeemed, startIdentity.personGeneration) }
                    }
                }
                throw cancelled
            }
            if (isSameCustomer(startIdentity.personGeneration, startInstallId)) {
                onClaimRedeemed(redeemed, startIdentity.personGeneration)
            }

            return redeemed
        } finally {
            finishActiveRedemption()
            pendingFailure?.let { (error, expectedInstallId) ->
                if (reconcilingSessionId != null) {
                    waitForActiveRedemptions()
                }
                notifyClaimFailedIfCurrent(
                    error = error,
                    expectedIdentity = startIdentity,
                    expectedInstallId = expectedInstallId,
                    reconcilingSessionId = reconcilingSessionId,
                )
            }
        }
    }

    // MARK: - App-to-Web Surface Sessions

    suspend fun prepareWebSession(
        request: WebSessionRequest,
        expectedPersonGeneration: Long? = null,
    ): WebSession = prepareWebSessionInternal(
        request = request,
        expectedPersonGeneration = expectedPersonGeneration,
        cachePrestaged = true,
    )

    private suspend fun prepareWebSessionInternal(
        request: WebSessionRequest,
        expectedPersonGeneration: Long?,
        cachePrestaged: Boolean,
    ): WebSession {
        ensureNotStopped()
        val normalized = validateWebSessionRequest(request)

        val startIdentity = identity.snapshot()
        if (expectedPersonGeneration != null && startIdentity.personGeneration != expectedPersonGeneration) {
            throw CancellationException("Identity changed before web session preparation started.")
        }
        val startDistinctId = startIdentity.distinctId
        if (startDistinctId.isEmpty() || startDistinctId.length > 200) {
            throw WebFunnelException(
                code = "invalid_request",
                message = "Web session requires a distinctId between 1 and 200 characters.",
                isRetryable = false,
            )
        }
        val initialInstall = syncCoordinator.installState()
        if (initialInstall.isTombstoned) {
            throw WebFunnelException(
                code = "install_tombstoned",
                message = "Install has been reset or erased; call reset() before starting a web session.",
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

        val rawSession = api.prepareWebSession(
            request = normalized,
            installId = startInstallId,
            distinctId = startDistinctId,
        )

        verifyPinnedIdentity(
            expectedIdentity = startIdentity,
            expectedInstallId = startInstallId,
            currentInstall = syncCoordinator.installState(),
        )

        val sessionScope = WebSessionScope(
            coreInstanceId = coreInstanceId,
            installId = startInstallId,
            distinctId = startDistinctId,
            personGeneration = startIdentity.personGeneration,
        )
        val session = WebSession(
            sessionId = rawSession.sessionId,
            sessionUrl = rawSession.sessionUrl,
            expiresAtMillis = rawSession.expiresAtMillis,
            precreatedStripeSessionId = rawSession.precreatedStripeSessionId,
            preparedScope = sessionScope,
            preparedRequest = normalized,
        )

        if (cachePrestaged) {
            storePrestagedSession(normalized, sessionScope, session)
        }

        return session
    }

    suspend fun openWebSession(
        activity: Activity,
        session: WebSession,
        expectedPersonGeneration: Long? = null,
    ) {
        openWebSessionInternal(
            activity = activity,
            session = session,
            expectedPersonGeneration = expectedPersonGeneration,
            requestContext = session.preparedRequest,
            fromExperience = false,
            onSessionReady = null,
        )
    }

    suspend fun openWebSession(
        activity: Activity,
        request: WebSessionRequest,
        expectedPersonGeneration: Long? = null,
    ): WebSession {
        ensureNotStopped()
        val normalized = validateWebSessionRequest(request)

        val currentInstall = syncCoordinator.installState()
        val snapshot = syncCoordinator.currentState()
        val liveIdentity = identity.snapshot()
        if (expectedPersonGeneration != null && liveIdentity.personGeneration != expectedPersonGeneration) {
            throw CancellationException("Identity changed before web session opened.")
        }

        val currentScope = WebSessionScope(
            coreInstanceId = coreInstanceId,
            installId = currentInstall.installId,
            distinctId = liveIdentity.distinctId,
            personGeneration = liveIdentity.personGeneration,
        )
        val adjustedNowMillis = snapshot.adjustedNowMillis(nowMillis())
        val cached = if (!currentInstall.isTombstoned) {
            takePrestagedSession(
                matching = normalized,
                scope = currentScope,
                adjustedNowMillis = adjustedNowMillis,
            )
        } else {
            null
        }

        val session = cached ?: prepareWebSessionInternal(
            request = normalized,
            expectedPersonGeneration = expectedPersonGeneration ?: liveIdentity.personGeneration,
            cachePrestaged = false,
        )
        openWebSessionInternal(
            activity = activity,
            session = session,
            expectedPersonGeneration = session.preparedScope?.personGeneration ?: expectedPersonGeneration,
            requestContext = normalized,
            fromExperience = false,
            onSessionReady = null,
        )
        return session
    }

    /**
     * Prepares and opens a hosted `surface="web"` session requested by a running `NuxMachine`
     * record (`NUX_MACHINE_ROW_OPEN_WEB_SURFACE`). Returns `true` when the browser launched,
     * or `false` if preparation or browser launch failed so the caller rolls back cleanly.
     */
    suspend fun openWebSurfaceForExperience(
        activityProvider: () -> Activity?,
        publication: NuxPublication,
        person: Long,
        request: NuxWebSurfaceOpenRequest,
        onSessionReady: suspend (String) -> Unit = {},
        locale: String = Locale.getDefault().toLanguageTag(),
    ): Boolean {
        if (stopped.get()) return false
        if (identity.snapshot().personGeneration != person) {
            Log.i(LOG_TAG, "Nux web surface launch refused because its person is no longer on this device")
            return false
        }

        // Send only `experienceId` (published delivery ID) when the canonical authored ID is not
        // carried in `NuxPublication`, allowing the server to resolve `authored_experience_id`.
        val sessionRequest = WebSessionRequest(
            authoredExperienceId = null,
            experienceId = publication.experienceId,
            experienceVersionId = publication.experienceVersionId,
            targetRoute = request.targetRoute,
            targetParams = request.targetParams.takeIf { it.isNotEmpty() },
            targetQuery = request.targetQuery?.takeIf { it.isNotEmpty() },
            persistedState = request.persistedState.takeIf { it.isNotEmpty() },
            locale = locale.takeIf { it.isNotBlank() },
        )

        val normalized = try {
            validateWebSessionRequest(sessionRequest)
        } catch (error: Throwable) {
            Log.w(LOG_TAG, "Nux web surface session request validation failed", error)
            return false
        }

        val session = try {
            val currentInstall = syncCoordinator.installState()
            val snapshot = syncCoordinator.currentState()
            val liveIdentity = identity.snapshot()
            if (liveIdentity.personGeneration != person) {
                return false
            }
            val currentScope = WebSessionScope(
                coreInstanceId = coreInstanceId,
                installId = currentInstall.installId,
                distinctId = liveIdentity.distinctId,
                personGeneration = liveIdentity.personGeneration,
            )
            val cached = if (!currentInstall.isTombstoned) {
                takePrestagedSession(
                    matching = normalized,
                    scope = currentScope,
                    adjustedNowMillis = snapshot.adjustedNowMillis(nowMillis()),
                )
            } else {
                null
            }
            cached ?: prepareWebSessionInternal(
                request = normalized,
                expectedPersonGeneration = person,
                cachePrestaged = false,
            )
        } catch (cancelled: CancellationException) {
            coroutineContext.ensureActive()
            return false
        } catch (error: Throwable) {
            Log.w(LOG_TAG, "Nux web surface session prepare failed", error)
            return false
        }

        coroutineContext.ensureActive()
        val activity = withContext(mainDispatcher) { activityProvider() }
        if (activity == null) {
            Log.w(LOG_TAG, "Nux web surface session failed because no foreground Activity is available")
            return false
        }

        return try {
            openWebSessionInternal(
                activity = activity,
                session = session,
                expectedPersonGeneration = session.preparedScope?.personGeneration ?: person,
                requestContext = normalized,
                fromExperience = true,
                onSessionReady = onSessionReady,
            )
            true
        } catch (cancelled: CancellationException) {
            coroutineContext.ensureActive()
            false
        } catch (error: Throwable) {
            Log.w(LOG_TAG, "Nux web surface session open failed", error)
            false
        }
    }

    suspend fun getWebSessionStatus(
        sessionId: String,
        expectedPersonGeneration: Long? = null,
    ): WebSessionStatus {
        ensureNotStopped()
        val trimmedId = sessionId.trim()
        if (!WebClaimUrlParser.isSafeSegment(trimmedId)) {
            throw WebFunnelException(
                code = "invalid_request",
                message = "sessionId must be 1 to 128 ASCII letters, digits, hyphens, or underscores.",
                isRetryable = false,
            )
        }
        val startIdentity = identity.snapshot()
        if (expectedPersonGeneration != null && startIdentity.personGeneration != expectedPersonGeneration) {
            throw CancellationException("Identity changed before web session status check started.")
        }
        val initialInstall = syncCoordinator.installState()
        if (initialInstall.isTombstoned) {
            throw WebFunnelException(
                code = "install_tombstoned",
                message = "Install has been reset or erased; call reset() before checking a web session.",
                statusCode = 410,
                isRetryable = false,
            )
        }
        val status = api.getWebSessionStatus(
            sessionId = trimmedId,
            distinctId = startIdentity.distinctId,
        )
        verifyPinnedIdentity(
            expectedIdentity = startIdentity,
            expectedInstallId = initialInstall.installId,
            currentInstall = syncCoordinator.installState(),
        )
        return status
    }

    private suspend fun openWebSessionInternal(
        activity: Activity,
        session: WebSession,
        expectedPersonGeneration: Long?,
        requestContext: WebSessionRequest?,
        fromExperience: Boolean,
        onSessionReady: (suspend (String) -> Unit)?,
    ) {
        ensureNotStopped()
        if (!WebClaimUrlParser.isSafeWebDestination(session.sessionUrl)) {
            throw WebFunnelException(
                code = "invalid_url",
                message = "Web session URL must use https.",
                isRetryable = false,
            )
        }

        val currentInstall = syncCoordinator.installState()
        val snapshot = syncCoordinator.currentState()
        ensureNotStopped()
        if (currentInstall.isTombstoned) {
            throw WebFunnelException(
                code = "install_tombstoned",
                message = "Install has been reset or erased; call reset() before opening a web session.",
                statusCode = 410,
                isRetryable = false,
            )
        }

        // Re-read live identity AFTER asynchronous store reads so an account switch during
        // suspension can never launch the previous customer's session URL.
        val liveIdentity = identity.snapshot()
        if (expectedPersonGeneration != null && liveIdentity.personGeneration != expectedPersonGeneration) {
            throw CancellationException("Identity changed before web session opened.")
        }
        session.preparedScope?.let { prepared ->
            val scopeMatches = prepared.coreInstanceId == coreInstanceId &&
                prepared.installId == currentInstall.installId &&
                prepared.personGeneration == liveIdentity.personGeneration &&
                prepared.distinctId == liveIdentity.distinctId
            if (!scopeMatches) {
                throw WebFunnelException(
                    code = "web_session_identity_mismatch",
                    message = "Web session belongs to a different account or install; prepare a fresh session.",
                    isRetryable = false,
                )
            }
        }

        val adjustedNowMillis = snapshot.adjustedNowMillis(nowMillis())
        if (session.expiresAtMillis <= adjustedNowMillis) {
            throw WebFunnelException(
                code = "web_session_expired",
                message = "Web session has expired; prepare a fresh session.",
                statusCode = 410,
                isRetryable = false,
            )
        }

        val reconcileUntilMillis = maxOf(
            session.expiresAtMillis,
            adjustedNowMillis + SESSION_RECONCILIATION_LIFETIME_MILLIS,
        )
        val supersededPending = synchronized(stateLock) {
            preStagedSessions.removeAll { it.session.sessionId == session.sessionId }
            val previous = pendingSession
            pendingSession = PendingWebSession(
                sessionId = session.sessionId,
                authoredExperienceId = requestContext?.authoredExperienceId,
                experienceId = requestContext?.experienceId,
                reconcileUntilMillis = reconcileUntilMillis,
                installId = currentInstall.installId,
                personGeneration = liveIdentity.personGeneration,
                hasWaitingExperience = fromExperience,
            )
            previous
        }

        if (supersededPending != null &&
            supersededPending.hasWaitingExperience &&
            supersededPending.sessionId != session.sessionId &&
            supersededPending.personGeneration == liveIdentity.personGeneration
        ) {
            dispatchWebSurfaceReturnBestEffort(
                NuxWebSurfaceReturn(
                    sessionId = supersededPending.sessionId,
                    authoredExperienceId = supersededPending.authoredExperienceId,
                    experienceId = supersededPending.experienceId,
                    cancelled = true,
                    person = supersededPending.personGeneration,
                ),
            )
            ensureStillOwnsPendingSession(
                sessionId = session.sessionId,
                expectedInstallId = currentInstall.installId,
                expectedIdentity = liveIdentity,
            )
        }

        if (onSessionReady != null) {
            onSessionReady(session.sessionId)
            ensureStillOwnsPendingSession(
                sessionId = session.sessionId,
                expectedInstallId = currentInstall.installId,
                expectedIdentity = liveIdentity,
            )
        }

        val opened = withContext(mainDispatcher) {
            ensureNotStopped()
            val launchIdentity = identity.snapshot()
            val stillOwns = synchronized(stateLock) {
                pendingSession?.sessionId == session.sessionId
            }
            if (!stillOwns ||
                launchIdentity.personGeneration != liveIdentity.personGeneration ||
                launchIdentity.distinctId != liveIdentity.distinctId
            ) {
                clearPendingMatching(session.sessionId)
                throw CancellationException("Session ownership or identity changed before browser launch.")
            }
            if (activity.isFinishing || activity.isDestroyed) {
                false
            } else {
                runCatching { openWebSessionUrl(activity, session.sessionUrl) }.getOrDefault(false)
            }
        }
        if (!opened) {
            clearPendingMatching(session.sessionId)
            throw WebFunnelException(
                code = "browser_launch_failed",
                message = "Unable to open the web session URL in Chrome Custom Tabs or the system browser.",
                isRetryable = false,
            )
        }
    }

    private suspend fun ensureStillOwnsPendingSession(
        sessionId: String,
        expectedInstallId: UUID,
        expectedIdentity: IdentitySnapshot,
    ) {
        coroutineContext.ensureActive()
        val postInstall = syncCoordinator.installState()
        val postIdentity = identity.snapshot()
        val stillOwns = synchronized(stateLock) { pendingSession?.sessionId == sessionId }
        val valid = !stopped.get() &&
            !postInstall.isTombstoned &&
            postInstall.installId == expectedInstallId &&
            postIdentity.personGeneration == expectedIdentity.personGeneration &&
            postIdentity.distinctId == expectedIdentity.distinctId &&
            stillOwns
        if (!valid) {
            clearPendingMatching(sessionId)
            throw CancellationException("Web session ownership or identity changed before browser launch.")
        }
    }

    fun hasPendingWebSession(): Boolean = synchronized(stateLock) {
        pendingSession != null
    }

    fun scheduleForegroundReconciliation() {
        if (stopped.get()) return
        synchronized(stateLock) {
            val current = pendingSession ?: return
            if (reconciliationJob?.isActive == true && reconcilingSessionId == current.sessionId) {
                return
            }
            reconciliationJob?.cancel()
            reconcilingSessionId = current.sessionId
            val targetSessionId = current.sessionId
            reconciliationJob = scope.launch {
                try {
                    reconcilePendingWebSession(waitForGrace = true, throwOnError = false)
                } finally {
                    synchronized(stateLock) {
                        if (reconcilingSessionId == targetSessionId) {
                            reconcilingSessionId = null
                        }
                    }
                }
            }
        }
    }

    /**
     * Polls `GET /v1/web/sessions/:id/status` for any active pending web session, redeems any
     * minted `claimToken`, refreshes entitlements, and resumes or cancels any waiting native
     * `NuxMachine` session.
     */
    suspend fun reconcilePendingWebSession(
        waitForGrace: Boolean = false,
        throwOnError: Boolean = true,
    ): WebSessionStatus? {
        if (stopped.get()) return null
        val initialPending = synchronized(stateLock) { pendingSession } ?: return null

        if (waitForGrace) {
            val hasRedemption = synchronized(stateLock) { activeRedemptionCount > 0 }
            if (!hasRedemption && foregroundReconcileGraceMillis > 0L) {
                sleepMillis(foregroundReconcileGraceMillis)
            }
        }
        waitForActiveRedemptions()
        coroutineContext.ensureActive()
        if (stopped.get()) return null

        val pending = synchronized(stateLock) {
            val current = pendingSession
            if (current != null && current.sessionId == initialPending.sessionId) current else null
        } ?: return null

        val currentInstall = syncCoordinator.installState()
        val currentSnapshot = syncCoordinator.currentState()
        val currentIdentity = identity.snapshot()
        val adjustedNowMillis = currentSnapshot.adjustedNowMillis(nowMillis())

        if (stopped.get() ||
            currentInstall.isTombstoned ||
            pending.installId != currentInstall.installId ||
            pending.personGeneration != currentIdentity.personGeneration
        ) {
            clearPendingMatching(pending.sessionId)
            return null
        }

        if (pending.reconcileUntilMillis <= adjustedNowMillis) {
            val cleared = clearPendingMatching(pending.sessionId)
            if (cleared?.hasWaitingExperience == true) {
                dispatchWebSurfaceReturnBestEffort(
                    NuxWebSurfaceReturn(
                        sessionId = cleared.sessionId,
                        authoredExperienceId = cleared.authoredExperienceId,
                        experienceId = cleared.experienceId,
                        cancelled = true,
                        person = cleared.personGeneration,
                    ),
                )
            }
            return null
        }

        val status = try {
            fetchStatusWithBoundedRetry(pending = pending, distinctId = currentIdentity.distinctId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: WebFunnelException) {
            if (error.statusCode == 404 || error.statusCode == 410) {
                waitForActiveRedemptions()
                coroutineContext.ensureActive()
                val cleared = clearPendingMatching(pending.sessionId)
                if (cleared?.hasWaitingExperience == true &&
                    isSameCustomer(pending.personGeneration, pending.installId)
                ) {
                    dispatchWebSurfaceReturnBestEffort(
                        NuxWebSurfaceReturn(
                            sessionId = cleared.sessionId,
                            authoredExperienceId = cleared.authoredExperienceId,
                            experienceId = cleared.experienceId,
                            cancelled = true,
                            person = cleared.personGeneration,
                        ),
                    )
                }
            } else {
                releaseWaitingExperiencePreservingPending(
                    pending = pending,
                    authoredExperienceIdOverride = null,
                )
            }
            if (throwOnError) throw error
            Log.d(LOG_TAG, "Foreground web session status check failed", error)
            return null
        } catch (error: Throwable) {
            releaseWaitingExperiencePreservingPending(
                pending = pending,
                authoredExperienceIdOverride = null,
            )
            if (throwOnError) throw error
            Log.d(LOG_TAG, "Foreground web session status check failed", error)
            return null
        }

        // Wait if an incoming `/r/<token>` redemption started while status polling was in flight.
        waitForActiveRedemptions()
        coroutineContext.ensureActive()
        if (!isSameCustomer(pending.personGeneration, pending.installId)) {
            clearPendingMatching(pending.sessionId)
            return null
        }

        val stillPending = synchronized(stateLock) {
            val current = pendingSession
            if (current != null && current.sessionId == pending.sessionId) current else null
        } ?: return status

        // Redeem any minted claim token first (covers COMPLETED, CANCELLED with claim,
        // and EXPIRED/active within the server's paid-recovery window).
        val claimToken = status.claimToken?.trim()?.takeIf { it.isNotEmpty() }
        if (claimToken != null) {
            try {
                redeemClaimInternal(
                    rawToken = claimToken,
                    expectedPersonGeneration = pending.personGeneration,
                    reconcilingSessionId = pending.sessionId,
                )
                return status
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: WebFunnelException) {
                if (error.isRetryable) {
                    Log.d(LOG_TAG, "Web session claim redemption deferred; retaining recovery tracking", error)
                    releaseWaitingExperiencePreservingPending(
                        pending = pending,
                        authoredExperienceIdOverride = status.authoredExperienceId,
                    )
                    if (throwOnError) throw error
                    return status
                }
                // Permanent claim failure (e.g., 409 claim_already_redeemed, 410 claim_expired):
                // settle any still-owned wait using the authoritative status payload on SDK-owned `scope`.
                waitForActiveRedemptions()
                coroutineContext.ensureActive()
                val ownedAfterError = clearPendingMatching(pending.sessionId) ?: return status
                val settlementJob = scope.launch {
                    if (status.status == WebSessionLifecycleStatus.COMPLETED) {
                        refreshFeaturesBestEffort()
                        if (isSameCustomer(pending.personGeneration, pending.installId)) {
                            val hasRoute = !status.returnRoute.isNullOrEmpty()
                            if (hasRoute || ownedAfterError.hasWaitingExperience) {
                                dispatchWebSurfaceReturnBestEffort(
                                    NuxWebSurfaceReturn(
                                        sessionId = pending.sessionId,
                                        authoredExperienceId = status.authoredExperienceId ?: ownedAfterError.authoredExperienceId,
                                        experienceId = ownedAfterError.experienceId,
                                        returnRoute = if (hasRoute) status.returnRoute else null,
                                        returnParams = if (hasRoute) status.returnParams.orEmpty() else emptyMap(),
                                        returnMode = status.returnMode ?: WebReturnMode.REPLACE,
                                        persistedState = if (hasRoute) status.persistedState.orEmpty() else emptyMap(),
                                        cancelled = !hasRoute,
                                        person = pending.personGeneration,
                                    ),
                                )
                            }
                        }
                    } else if (ownedAfterError.hasWaitingExperience &&
                        isSameCustomer(pending.personGeneration, pending.installId)
                    ) {
                        dispatchWebSurfaceReturnBestEffort(
                            NuxWebSurfaceReturn(
                                sessionId = pending.sessionId,
                                authoredExperienceId = status.authoredExperienceId ?: ownedAfterError.authoredExperienceId,
                                experienceId = ownedAfterError.experienceId,
                                cancelled = true,
                                person = pending.personGeneration,
                            ),
                        )
                    }
                }
                settlementJob.join()
                return status
            } catch (error: Throwable) {
                Log.d(LOG_TAG, "Web session claim redemption failed transiently; retaining recovery tracking", error)
                releaseWaitingExperiencePreservingPending(
                    pending = pending,
                    authoredExperienceIdOverride = status.authoredExperienceId,
                )
                if (throwOnError) throw error
                return status
            }
        }

        when (status.status) {
            WebSessionLifecycleStatus.COMPLETED -> {
                clearPendingMatching(pending.sessionId)
                val settlementJob = scope.launch {
                    refreshFeaturesBestEffort()
                    if (isSameCustomer(pending.personGeneration, pending.installId)) {
                        val hasRoute = !status.returnRoute.isNullOrEmpty()
                        if (hasRoute || stillPending.hasWaitingExperience) {
                            dispatchWebSurfaceReturnBestEffort(
                                NuxWebSurfaceReturn(
                                    sessionId = pending.sessionId,
                                    authoredExperienceId = status.authoredExperienceId ?: stillPending.authoredExperienceId,
                                    experienceId = stillPending.experienceId,
                                    returnRoute = if (hasRoute) status.returnRoute else null,
                                    returnParams = if (hasRoute) status.returnParams.orEmpty() else emptyMap(),
                                    returnMode = status.returnMode ?: WebReturnMode.REPLACE,
                                    persistedState = if (hasRoute) status.persistedState.orEmpty() else emptyMap(),
                                    cancelled = !hasRoute,
                                    person = pending.personGeneration,
                                ),
                            )
                        }
                    }
                }
                settlementJob.join()
            }

            WebSessionLifecycleStatus.CANCELLED,
            WebSessionLifecycleStatus.EXPIRED,
            -> {
                clearPendingMatching(pending.sessionId)
                if (stillPending.hasWaitingExperience) {
                    val settlementJob = scope.launch {
                        if (isSameCustomer(pending.personGeneration, pending.installId)) {
                            dispatchWebSurfaceReturnBestEffort(
                                NuxWebSurfaceReturn(
                                    sessionId = pending.sessionId,
                                    authoredExperienceId = status.authoredExperienceId ?: stillPending.authoredExperienceId,
                                    experienceId = stillPending.experienceId,
                                    cancelled = true,
                                    person = pending.personGeneration,
                                ),
                            )
                        }
                    }
                    settlementJob.join()
                }
            }

            WebSessionLifecycleStatus.PREPARED,
            WebSessionLifecycleStatus.OPENED,
            -> {
                // Release any waiting native Experience on manual foreground return while retaining
                // passive pending tracking until `reconcileUntilMillis` or a terminal server status
                // (entry URL expiry does not preclude paid-recovery claim minting).
                val shouldCancelMachine = synchronized(stateLock) {
                    val current = pendingSession
                    if (current != null && current.sessionId == pending.sessionId && current.hasWaitingExperience) {
                        pendingSession = current.copy(hasWaitingExperience = false)
                        true
                    } else {
                        false
                    }
                }
                if (shouldCancelMachine) {
                    val settlementJob = scope.launch {
                        if (isSameCustomer(pending.personGeneration, pending.installId)) {
                            dispatchWebSurfaceReturnBestEffort(
                                NuxWebSurfaceReturn(
                                    sessionId = pending.sessionId,
                                    authoredExperienceId = status.authoredExperienceId ?: stillPending.authoredExperienceId,
                                    experienceId = stillPending.experienceId,
                                    cancelled = true,
                                    person = pending.personGeneration,
                                ),
                            )
                        }
                    }
                    settlementJob.join()
                }
            }
        }

        return status
    }

    private suspend fun fetchStatusWithBoundedRetry(
        pending: PendingWebSession,
        distinctId: String,
    ): WebSessionStatus {
        return try {
            api.getWebSessionStatus(
                sessionId = pending.sessionId,
                distinctId = distinctId,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: WebFunnelException) {
            if (error.statusCode == 404 || error.statusCode == 410 || !pending.hasWaitingExperience) {
                throw error
            }
            retryStatusOnce(pending, distinctId)
        } catch (error: Throwable) {
            if (!pending.hasWaitingExperience) throw error
            retryStatusOnce(pending, distinctId)
        }
    }

    private suspend fun retryStatusOnce(
        pending: PendingWebSession,
        distinctId: String,
    ): WebSessionStatus {
        val hasRedemption = synchronized(stateLock) { activeRedemptionCount > 0 }
        if (!hasRedemption && foregroundStatusRetryDelayMillis > 0L) {
            sleepMillis(foregroundStatusRetryDelayMillis)
        }
        waitForActiveRedemptions()
        coroutineContext.ensureActive()
        if (stopped.get()) throw CancellationException("Nuxie SDK is shutting down.")
        val stillOwned = synchronized(stateLock) { pendingSession?.sessionId == pending.sessionId }
        if (!stillOwned) throw CancellationException("Pending web session replaced during status retry.")
        return api.getWebSessionStatus(
            sessionId = pending.sessionId,
            distinctId = distinctId,
        )
    }

    private suspend fun releaseWaitingExperiencePreservingPending(
        pending: PendingWebSession,
        authoredExperienceIdOverride: String?,
    ) {
        waitForActiveRedemptions()
        coroutineContext.ensureActive()
        if (!isSameCustomer(pending.personGeneration, pending.installId)) return
        val released = synchronized(stateLock) {
            val current = pendingSession
            if (current != null && current.sessionId == pending.sessionId && current.hasWaitingExperience) {
                pendingSession = current.copy(hasWaitingExperience = false)
                current
            } else {
                null
            }
        } ?: return
        dispatchWebSurfaceReturnBestEffort(
            NuxWebSurfaceReturn(
                sessionId = released.sessionId,
                authoredExperienceId = authoredExperienceIdOverride ?: released.authoredExperienceId,
                experienceId = released.experienceId,
                cancelled = true,
                person = released.personGeneration,
            ),
        )
    }

    suspend fun handleIdentityChanged() {
        val pendingToCancel: PendingWebSession?
        val idleWaiters: List<CompletableDeferred<Unit>>
        synchronized(stateLock) {
            pendingToCancel = pendingSession
            pendingSession = null
            preStagedSessions.clear()
            reconciliationJob?.cancel()
            reconciliationJob = null
            reconcilingSessionId = null
            idleWaiters = ArrayList(redemptionIdleWaiters)
            redemptionIdleWaiters.clear()
        }
        idleWaiters.forEach { it.complete(Unit) }

        // Release any active native web wait (for example when an anonymous user signs in while
        // preserving `personGeneration` so `NuxHost` keeps existing records mounted).
        if (pendingToCancel != null && pendingToCancel.hasWaitingExperience) {
            dispatchWebSurfaceReturnBestEffort(
                NuxWebSurfaceReturn(
                    sessionId = pendingToCancel.sessionId,
                    authoredExperienceId = pendingToCancel.authoredExperienceId,
                    experienceId = pendingToCancel.experienceId,
                    cancelled = true,
                    person = pendingToCancel.personGeneration,
                ),
            )
        }
    }

    fun stop() {
        stopped.set(true)
        val idleWaiters: List<CompletableDeferred<Unit>>
        synchronized(stateLock) {
            pendingSession = null
            preStagedSessions.clear()
            reconciliationJob?.cancel()
            reconciliationJob = null
            reconcilingSessionId = null
            idleWaiters = ArrayList(redemptionIdleWaiters)
            redemptionIdleWaiters.clear()
        }
        idleWaiters.forEach { it.complete(Unit) }
    }

    // MARK: - Pre-stage Cache

    private fun storePrestagedSession(
        request: WebSessionRequest,
        scope: WebSessionScope,
        session: WebSession,
    ) {
        synchronized(stateLock) {
            preStagedSessions.removeAll { entry ->
                (entry.request == request && entry.scope == scope) ||
                    entry.session.sessionId == session.sessionId
            }
            preStagedSessions.add(PrestageEntry(request = request, scope = scope, session = session))
            if (preStagedSessions.size > MAX_PRESTAGE_CACHE_SIZE) {
                val excess = preStagedSessions.size - MAX_PRESTAGE_CACHE_SIZE
                repeat(excess) { preStagedSessions.removeAt(0) }
            }
        }
    }

    private fun takePrestagedSession(
        matching: WebSessionRequest,
        scope: WebSessionScope,
        adjustedNowMillis: Long,
    ): WebSession? {
        val minExpiryMillis = adjustedNowMillis + MIN_PRESTAGE_REMAINING_LIFETIME_MILLIS
        return synchronized(stateLock) {
            preStagedSessions.removeAll { it.session.expiresAtMillis <= adjustedNowMillis }
            val index = preStagedSessions.indexOfFirst { entry ->
                entry.request == matching &&
                    entry.scope == scope &&
                    entry.session.expiresAtMillis > minExpiryMillis
            }
            if (index >= 0) preStagedSessions.removeAt(index).session else null
        }
    }

    private fun clearPendingMatching(sessionId: String): PendingWebSession? = synchronized(stateLock) {
        val current = pendingSession
        if (current != null && current.sessionId == sessionId) {
            pendingSession = null
            current
        } else {
            null
        }
    }

    private suspend fun notifyClaimFailedIfCurrent(
        error: WebFunnelException,
        expectedIdentity: IdentitySnapshot,
        expectedInstallId: UUID?,
        reconcilingSessionId: String?,
    ) {
        val isStillCurrent: () -> Boolean = {
            !stopped.get() && (reconcilingSessionId == null || synchronized(stateLock) {
                pendingSession?.sessionId == reconcilingSessionId
            })
        }
        if (!isStillCurrent()) return
        val liveIdentity = identity.snapshot()
        if (liveIdentity.personGeneration != expectedIdentity.personGeneration ||
            liveIdentity.distinctId != expectedIdentity.distinctId
        ) {
            return
        }
        if (expectedInstallId != null) {
            val install = syncCoordinator.installState()
            if (stopped.get() || install.isTombstoned || install.installId != expectedInstallId) {
                return
            }
        }
        if (!isStillCurrent()) return
        try {
            onClaimFailed(
                error,
                expectedIdentity.personGeneration,
                expectedIdentity.distinctId,
                expectedInstallId,
                isStillCurrent,
            )
        } catch (cancelled: CancellationException) {
            coroutineContext.ensureActive()
            Log.w(LOG_TAG, "Web claim failure listener callback threw CancellationException", cancelled)
        } catch (callbackError: Throwable) {
            Log.w(LOG_TAG, "Web claim failure listener callback threw", callbackError)
        }
    }

    private suspend fun isSameCustomer(expectedPersonGeneration: Long, expectedInstallId: UUID): Boolean {
        if (stopped.get()) return false
        val install = syncCoordinator.installState()
        return !stopped.get() &&
            identity.snapshot().personGeneration == expectedPersonGeneration &&
            install.installId == expectedInstallId &&
            !install.isTombstoned
    }

    private suspend fun refreshFeaturesBestEffort() {
        try {
            features.refreshFeatures(forceFullSync = true)
        } catch (_: CancellationException) {
            // Non-fatal for already settled sessions.
        } catch (error: Throwable) {
            Log.w(LOG_TAG, "Web session reconciliation feature refresh failed", error)
        }
    }

    private suspend fun dispatchWebSurfaceReturnBestEffort(webReturn: NuxWebSurfaceReturn) {
        try {
            onWebSurfaceReturn(webReturn)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            Log.w(LOG_TAG, "Web surface return dispatch failed", error)
        }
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

    private fun validateWebSessionRequest(request: WebSessionRequest): WebSessionRequest {
        val authoredExperienceId = request.authoredExperienceId?.let { raw ->
            val trimmed = raw.trim()
            if (!WebClaimUrlParser.isSafeSegment(trimmed)) {
                throw WebFunnelException(
                    code = "invalid_request",
                    message = "authoredExperienceId must be 1 to 128 ASCII letters, digits, hyphens, or underscores.",
                    isRetryable = false,
                )
            }
            trimmed
        }
        val experienceId = request.experienceId?.let { raw ->
            val trimmed = raw.trim()
            if (!WebClaimUrlParser.isSafeSegment(trimmed)) {
                throw WebFunnelException(
                    code = "invalid_request",
                    message = "experienceId must be 1 to 128 ASCII letters, digits, hyphens, or underscores.",
                    isRetryable = false,
                )
            }
            trimmed
        }
        val experienceVersionId = request.experienceVersionId?.let { raw ->
            val trimmed = raw.trim()
            if (!WebClaimUrlParser.isSafeSegment(trimmed)) {
                throw WebFunnelException(
                    code = "invalid_request",
                    message = "experienceVersionId must be 1 to 128 ASCII letters, digits, hyphens, or underscores.",
                    isRetryable = false,
                )
            }
            trimmed
        }
        val targetRoute = request.targetRoute?.let { raw ->
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.length > 256) {
                throw WebFunnelException(
                    code = "invalid_request",
                    message = "targetRoute must be 1 to 256 characters when provided.",
                    isRetryable = false,
                )
            }
            trimmed
        }
        val targetParams = request.targetParams?.let { params ->
            val normalized = LinkedHashMap<String, String>(params.size)
            for ((key, value) in params) {
                if (key.isEmpty() || value.length > 500) {
                    throw WebFunnelException(
                        code = "invalid_request",
                        message = "targetParams keys must be non-empty and values at most 500 characters.",
                        isRetryable = false,
                    )
                }
                normalized[key] = value
            }
            normalized
        }
        val targetQuery = request.targetQuery?.let { raw ->
            if (raw.length > 2048) {
                throw WebFunnelException(
                    code = "invalid_request",
                    message = "targetQuery must be at most 2048 characters when provided.",
                    isRetryable = false,
                )
            }
            raw
        }
        val productId = request.productId?.let { raw ->
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.length > 256) {
                throw WebFunnelException(
                    code = "invalid_request",
                    message = "productId must be 1 to 256 characters when provided.",
                    isRetryable = false,
                )
            }
            trimmed
        }
        if (targetRoute == null && productId == null) {
            throw WebFunnelException(
                code = "invalid_request",
                message = "Either targetRoute or productId is required to prepare a web session.",
                isRetryable = false,
            )
        }
        if (targetRoute != null && authoredExperienceId == null && experienceId == null) {
            throw WebFunnelException(
                code = "invalid_request",
                message = "authoredExperienceId or experienceId is required when targetRoute is specified.",
                isRetryable = false,
            )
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
        val persistedState = request.persistedState?.let { snapshotPersistedStateMap(it, depth = 0) }
        return WebSessionRequest(
            authoredExperienceId = authoredExperienceId,
            experienceId = experienceId,
            experienceVersionId = experienceVersionId,
            targetRoute = targetRoute,
            targetParams = targetParams,
            targetQuery = targetQuery,
            persistedState = persistedState,
            productId = productId,
            locale = locale,
            customerEmail = customerEmail,
        )
    }

    private fun snapshotPersistedStateMap(
        source: Map<String, Any?>,
        depth: Int,
    ): Map<String, Any?> {
        if (depth > MAX_PERSISTED_STATE_DEPTH) {
            throw WebFunnelException(
                code = "invalid_request",
                message = "persistedState exceeds maximum nesting depth.",
                isRetryable = false,
            )
        }
        val copy = LinkedHashMap<String, Any?>(source.size)
        for ((key, value) in source) {
            copy[key] = snapshotPersistedStateValue(value, depth + 1)
        }
        return copy
    }

    private fun snapshotPersistedStateValue(
        value: Any?,
        depth: Int,
    ): Any? {
        if (depth > MAX_PERSISTED_STATE_DEPTH) {
            throw WebFunnelException(
                code = "invalid_request",
                message = "persistedState exceeds maximum nesting depth.",
                isRetryable = false,
            )
        }
        return when (value) {
            null, is Boolean, is String, is Number -> value
            is Collection<*> -> value.map { snapshotPersistedStateValue(it, depth + 1) }
            is Array<*> -> value.map { snapshotPersistedStateValue(it, depth + 1) }
            is Map<*, *> -> {
                val nested = LinkedHashMap<String, Any?>(value.size)
                for ((k, v) in value) {
                    val key = k as? String ?: throw WebFunnelException(
                        code = "invalid_request",
                        message = "persistedState map keys must be strings.",
                        isRetryable = false,
                    )
                    nested[key] = snapshotPersistedStateValue(v, depth + 1)
                }
                nested
            }
            else -> value
        }
    }

    internal companion object {
        const val LOG_TAG = "Nuxie"
        const val MAX_CLAIM_RETRIES = 2
        const val MIN_RETRY_DELAY_MILLIS = 100L
        const val MAX_RETRY_DELAY_MILLIS = 30_000L
        const val SESSION_RECONCILIATION_LIFETIME_MILLIS = 45L * 60L * 1_000L
        const val DEFAULT_FOREGROUND_RECONCILE_GRACE_MILLIS = 500L
        const val DEFAULT_FOREGROUND_STATUS_RETRY_DELAY_MILLIS = 1_000L
        const val MIN_PRESTAGE_REMAINING_LIFETIME_MILLIS = 30_000L
        const val MAX_PRESTAGE_CACHE_SIZE = 8
        const val MAX_PERSISTED_STATE_DEPTH = 64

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
            is NuxieSyncApiError.SignedInCustomerRequired -> WebFunnelException(
                code = "signed_in_customer_required",
                message = error.detail,
                statusCode = 401,
                isRetryable = false,
                cause = error,
            )
            is NuxieSyncApiError.IdentityProofRequired -> WebFunnelException(
                code = "identity_proof_required",
                message = error.detail,
                statusCode = 401,
                isRetryable = false,
                cause = error,
            )
            is NuxieSyncApiError.InvalidIdentityProof -> WebFunnelException(
                code = "invalid_identity_proof",
                message = error.detail,
                statusCode = 401,
                isRetryable = false,
                cause = error,
            )
            is NuxieSyncApiError.CustomDataAccessDenied -> WebFunnelException(
                code = "sdk_custom_record_access_denied",
                message = error.detail,
                statusCode = 403,
                isRetryable = false,
                cause = error,
            )
            is NuxieSyncApiError.DraftSnapshotUnavailable -> WebFunnelException(
                code = "draft_snapshot_sdk_custom_data_unavailable",
                message = error.detail,
                statusCode = 503,
                retryAfterMillis = error.retryAfterMillis,
                isRetryable = true,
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

        fun defaultOpenWebSessionUrl(activity: Activity, url: String): Boolean {
            val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
            return try {
                CustomTabsIntent.Builder().build().launchUrl(activity, uri)
                true
            } catch (_: ActivityNotFoundException) {
                launchExternalBrowserFallback(activity, uri)
            } catch (_: SecurityException) {
                launchExternalBrowserFallback(activity, uri)
            } catch (error: Throwable) {
                Log.w(LOG_TAG, "Custom Tabs launch failed for web session", error)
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
                Log.w(LOG_TAG, "Failed to launch external browser for web session", error)
                false
            }
        }
    }
}
