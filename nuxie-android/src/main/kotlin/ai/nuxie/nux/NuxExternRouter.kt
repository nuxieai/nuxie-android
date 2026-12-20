package ai.nuxie.nux

import ai.nuxie.sdk.nux.NuxMachineCall
import ai.nuxie.sdk.nux.NuxMachineFailure
import ai.nuxie.sdk.nux.NuxMachineReply
import ai.nuxie.sdk.nux.NuxMachineStore
import ai.nuxie.sdk.nux.NuxMachineValue
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/**
 * Thread-safe `(library, name)` extern call router enforcing strict dispatch priority:
 * 0. Trust policy gate ([allowsHostExterns]) — refuses all client externs when `false`.
 * 1. Developer-registered custom handlers strictly scoped to `(library, name)`.
 * 2. Built-in standalone adapters (`nux/app` via [NuxAppAdapter], `nux/store` via [NuxStoreDelegate],
 *    `nux/health` via [NuxHealthAdapter], `nux/auth` via [NuxAuthAdapter], `nux/system` via [NuxSystemAdapter]).
 * 3. Structured `refused` / `unhandled_extern` failure (never faults the session).
 */
internal class NuxExternRouter(
    sendHandlers: Map<NuxExternKey, NuxExternHandler> = emptyMap(),
    sourceHandlers: Map<NuxExternKey, NuxExternHandler> = emptyMap(),
    app: NuxAppAdapter? = null,
    store: NuxStoreDelegate? = null,
    health: NuxHealthAdapter? = null,
    auth: NuxAuthAdapter? = null,
    system: NuxSystemAdapter? = null,
    permissionIncludesCanPrompt: Boolean = true,
) {
    private data class Snapshot(
        val send: Map<NuxExternKey, NuxExternHandler>,
        val source: Map<NuxExternKey, NuxExternHandler>,
        val app: NuxAppAdapter?,
        val store: NuxStoreDelegate?,
        val health: NuxHealthAdapter?,
        val auth: NuxAuthAdapter?,
        val system: NuxSystemAdapter?,
        val permissionIncludesCanPrompt: Boolean,
    )

    private val lock = Any()
    private var sendHandlers: Map<NuxExternKey, NuxExternHandler> = sendHandlers.toMap()
    private var sourceHandlers: Map<NuxExternKey, NuxExternHandler> = sourceHandlers.toMap()
    private var appAdapter: NuxAppAdapter? = app
    private var storeDelegate: NuxStoreDelegate? = store
    private var healthAdapter: NuxHealthAdapter? = health
    private var authAdapter: NuxAuthAdapter? = auth
    private var systemAdapter: NuxSystemAdapter? = system
    private var permissionIncludesCanPrompt: Boolean = permissionIncludesCanPrompt

    fun setPermissionIncludesCanPrompt(value: Boolean) {
        synchronized(lock) {
            this.permissionIncludesCanPrompt = value
        }
    }

    fun update(
        sendHandlers: Map<NuxExternKey, NuxExternHandler>,
        sourceHandlers: Map<NuxExternKey, NuxExternHandler>,
        app: NuxAppAdapter?,
        store: NuxStoreDelegate?,
    ) {
        synchronized(lock) {
            this.sendHandlers = sendHandlers.toMap()
            this.sourceHandlers = sourceHandlers.toMap()
            this.appAdapter = app
            this.storeDelegate = store
        }
    }

    fun update(
        sendHandlers: Map<NuxExternKey, NuxExternHandler>,
        sourceHandlers: Map<NuxExternKey, NuxExternHandler>,
        app: NuxAppAdapter?,
        store: NuxStoreDelegate?,
        health: NuxHealthAdapter?,
        auth: NuxAuthAdapter?,
        system: NuxSystemAdapter?,
    ) {
        synchronized(lock) {
            this.sendHandlers = sendHandlers.toMap()
            this.sourceHandlers = sourceHandlers.toMap()
            this.appAdapter = app
            this.storeDelegate = store
            this.healthAdapter = health
            this.authAdapter = auth
            this.systemAdapter = system
        }
    }

    fun updateHandlers(
        sendHandlers: Map<NuxExternKey, NuxExternHandler>,
        sourceHandlers: Map<NuxExternKey, NuxExternHandler>,
    ) {
        synchronized(lock) {
            this.sendHandlers = sendHandlers.toMap()
            this.sourceHandlers = sourceHandlers.toMap()
        }
    }

    private fun snapshot(): Snapshot = synchronized(lock) {
        Snapshot(
            send = sendHandlers,
            source = sourceHandlers,
            app = appAdapter,
            store = storeDelegate,
            health = healthAdapter,
            auth = authAdapter,
            system = systemAdapter,
            permissionIncludesCanPrompt = permissionIncludesCanPrompt,
        )
    }

    /** Routes a single client extern call and returns its structured [NuxExternResult]. */
    suspend fun route(call: NuxExternCall, allowsHostExterns: Boolean): NuxExternResult {
        if (!allowsHostExterns) {
            return NuxExternResult.Failure(
                code = NuxFailureCode.REFUSED,
                reason = "untrusted_feature",
                message = "Host extern calls are disabled by trust policy",
            )
        }

        val current = snapshot()
        val key = call.key

        // 1. Developer custom handler strictly keyed on (library, name).
        val customHandler = if (call.awaited) {
            current.source[key] ?: current.send[key]
        } else {
            current.send[key] ?: current.source[key]
        }
        if (customHandler != null) {
            return try {
                customHandler.handle(call.arguments)
            } catch (timeout: TimeoutCancellationException) {
                NuxExternResult.Failure(
                    code = NuxFailureCode.TIMEOUT,
                    reason = "timeout",
                    message = timeout.message ?: "Extern handler timed out",
                )
            } catch (cancelled: CancellationException) {
                if (!currentCoroutineContext().isActive) {
                    throw cancelled
                }
                NuxExternResult.Failure(
                    code = NuxFailureCode.ERROR,
                    reason = "handler_cancelled",
                    message = cancelled.message ?: "Extern handler was cancelled",
                )
            } catch (error: Throwable) {
                mapErrorToFailure(error)
            }
        }

        // 2. Built-in standalone adapters: `nux/app`, `nux/store`, `nux/health`, `nux/auth`, `nux/system`.
        if (call.library == "nux/app" && current.app != null) {
            routeAppCall(call, current.app, current.permissionIncludesCanPrompt)?.let { return it }
        }
        if (call.library == "nux/store" && current.store != null) {
            routeStoreCall(call, current.store)?.let { return it }
        }
        if (call.library == "nux/health" && current.health != null) {
            routeHealthCall(call, current.health)?.let { return it }
        }
        if (call.library == "nux/auth" && current.auth != null) {
            routeAuthCall(call, current.auth)?.let { return it }
        }
        if (call.library == "nux/system" && current.system != null) {
            routeSystemCall(call, current.system)?.let { return it }
        }

        // 3. Unhandled extern: structured refusal rather than runtime fault.
        return NuxExternResult.Failure(
            code = NuxFailureCode.REFUSED,
            reason = "unhandled_extern",
            message = "No host handler registered for extern '${key.displayName}'",
        )
    }

    /**
     * Produces a [ai.nuxie.sdk.nux.NuxMachineEdge] `callHandler` lambda bridging
     * machine calls through this standalone router.
     */
    fun makeMachineCallHandler(
        allowsHostExterns: Boolean,
    ): suspend (NuxMachineCall) -> NuxMachineReply = { machineCall ->
        val args = LinkedHashMap<String, NuxValue>(machineCall.arguments.size)
        for (field in machineCall.arguments) {
            args[field.name] = NuxValue.fromMachineValue(field.value)
        }
        val call = NuxExternCall(
            library = machineCall.library,
            name = machineCall.externName,
            awaited = machineCall.awaited,
            arguments = args,
        )
        val result = route(call, allowsHostExterns = allowsHostExterns)
        toMachineReply(result)
    }

    companion object {
        private suspend fun routeAppCall(
            call: NuxExternCall,
            app: NuxAppAdapter,
            permissionIncludesCanPrompt: Boolean,
        ): NuxExternResult? {
            return when (call.name) {
                "open_link" -> {
                    val rawUrl = (call.arguments["url"] as? NuxValue.StringValue)?.value
                        ?: if (call.arguments.size == 1) {
                            (call.arguments.values.firstOrNull() as? NuxValue.StringValue)?.value
                        } else {
                            null
                        }
                    val validUrl = NuxDefaultAppAdapter.validatedLinkUrl(rawUrl)
                        ?: return NuxExternResult.Failure(
                            code = NuxFailureCode.REFUSED,
                            reason = "invalid-url",
                            message = "The link URL is invalid.",
                        )
                    val opened = try {
                        app.openLink(validUrl)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        return mapErrorToFailure(error)
                    }
                    if (opened) {
                        // `library/nux/app.pr`: `send client open_link(url: string)` has void return.
                        NuxExternResult.Ok(null)
                    } else {
                        NuxExternResult.Failure(
                            code = NuxFailureCode.REFUSED,
                            reason = "open-link-failed",
                            message = "The link could not be opened.",
                        )
                    }
                }
                "openAppSettings" -> {
                    val section = NuxAppSettingsSection.fromWire(
                        (call.arguments["section"] as? NuxValue.StringValue)?.value,
                    )
                    try {
                        NuxExternResult.Fields(listOf(NuxValue.Bool(app.openAppSettings(section))))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        mapErrorToFailure(error)
                    }
                }
                "notificationStatus" -> runPermissionCall(permissionIncludesCanPrompt) { app.notificationStatus() }
                "requestNotificationPermission" -> {
                    val provisional = (call.arguments["provisional"] as? NuxValue.Bool)?.value ?: false
                    runPermissionCall(permissionIncludesCanPrompt) { app.requestNotificationPermission(provisional) }
                }
                "trackingStatus" -> runPermissionCall(permissionIncludesCanPrompt) { app.trackingStatus() }
                "requestTrackingPermission" -> runPermissionCall(permissionIncludesCanPrompt) { app.requestTrackingPermission() }
                "cameraStatus" -> runPermissionCall { app.cameraStatus() }
                "requestCameraPermission" -> runPermissionCall { app.requestCameraPermission() }
                "microphoneStatus" -> runPermissionCall { app.microphoneStatus() }
                "requestMicrophonePermission" -> runPermissionCall { app.requestMicrophonePermission() }
                "photosStatus" -> runLimitedPermissionCall { app.photosStatus() }
                "requestPhotosPermission" -> runLimitedPermissionCall { app.requestPhotosPermission() }
                "photosAddOnlyStatus" -> runPermissionCall { app.photosAddOnlyStatus() }
                "requestPhotosAddOnlyPermission" -> runPermissionCall { app.requestPhotosAddOnlyPermission() }
                "locationStatus" -> runLocationPermissionCall { app.locationStatus() }
                "requestLocationPermission" -> {
                    val rawAcc = (call.arguments["accuracy"] as? NuxValue.StringValue)?.value
                    val accuracy = NuxLocationAccuracy.entries.firstOrNull { it.wireValue == rawAcc }
                    runLocationPermissionCall { app.requestLocationPermission(accuracy) }
                }
                "requestBackgroundLocationPermission" -> runLocationPermissionCall {
                    app.requestBackgroundLocationPermission()
                }
                "contactsStatus" -> runLimitedPermissionCall { app.contactsStatus() }
                "requestContactsPermission" -> runLimitedPermissionCall { app.requestContactsPermission() }
                "calendarStatus" -> {
                    val access = NuxCalendarAccess.fromWire(
                        (call.arguments["access"] as? NuxValue.StringValue)?.value,
                    )
                    runPermissionCall { app.calendarStatus(access) }
                }
                "requestCalendarPermission" -> {
                    val access = NuxCalendarAccess.fromWire(
                        (call.arguments["access"] as? NuxValue.StringValue)?.value,
                    )
                    runPermissionCall { app.requestCalendarPermission(access) }
                }
                "remindersStatus" -> runPermissionCall { app.remindersStatus() }
                "requestRemindersPermission" -> runPermissionCall { app.requestRemindersPermission() }
                "bluetoothStatus" -> runPermissionCall { app.bluetoothStatus() }
                "requestBluetoothPermission" -> runPermissionCall { app.requestBluetoothPermission() }
                "motionStatus" -> runPermissionCall { app.motionStatus() }
                "requestMotionPermission" -> runPermissionCall { app.requestMotionPermission() }
                "localNetworkStatus" -> runPermissionCall { app.localNetworkStatus() }
                "requestLocalNetworkPermission" -> runPermissionCall { app.requestLocalNetworkPermission() }
                "speechRecognitionStatus" -> runPermissionCall { app.speechRecognitionStatus() }
                "requestSpeechRecognitionPermission" -> runPermissionCall { app.requestSpeechRecognitionPermission() }
                "screenTimeStatus" -> runPermissionCall { app.screenTimeStatus() }
                "requestScreenTimePermission" -> runPermissionCall { app.requestScreenTimePermission() }
                "exactAlarmStatus" -> runPermissionCall { app.exactAlarmStatus() }
                "requestExactAlarmPermission" -> runPermissionCall { app.requestExactAlarmPermission() }
                "batteryOptimizationStatus" -> runPermissionCall { app.batteryOptimizationStatus() }
                "requestIgnoreBatteryOptimizations" -> runPermissionCall { app.requestIgnoreBatteryOptimizations() }
                "usageAccessStatus" -> runPermissionCall { app.usageAccessStatus() }
                "requestUsageAccessPermission" -> runPermissionCall { app.requestUsageAccessPermission() }
                "overlayStatus" -> runPermissionCall { app.overlayStatus() }
                "requestOverlayPermission" -> runPermissionCall { app.requestOverlayPermission() }
                else -> null
            }
        }

        private suspend fun runPermissionCall(
            includeCanPrompt: Boolean = true,
            block: suspend () -> NuxPermissionStatus,
        ): NuxExternResult = try {
            val status = block()
            if (includeCanPrompt) {
                NuxExternResult.Fields(status.orderedPrimerFields())
            } else {
                NuxExternResult.Fields(listOf(NuxValue.StringValue(status.state.wireValue)))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            mapErrorToFailure(error)
        }

        private suspend fun runLimitedPermissionCall(block: suspend () -> NuxLimitedPermissionStatus): NuxExternResult = try {
            NuxExternResult.Fields(block().orderedPrimerFields())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            mapErrorToFailure(error)
        }

        private suspend fun runLocationPermissionCall(block: suspend () -> NuxLocationPermissionStatus): NuxExternResult = try {
            NuxExternResult.Fields(block().orderedPrimerFields())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            mapErrorToFailure(error)
        }

        private suspend fun routeStoreCall(call: NuxExternCall, store: NuxStoreDelegate): NuxExternResult? {
            return when (call.name) {
                "product" -> {
                    val id = (call.arguments["android"] as? NuxValue.StringValue)?.value
                    if (id.isNullOrEmpty()) {
                        return NuxExternResult.Failure(
                            code = NuxFailureCode.REFUSED,
                            reason = "no-product",
                            message = "no Google Play product is named",
                        )
                    }
                    try {
                        val product = store.product(id)
                            ?: return NuxExternResult.Failure(
                                code = NuxFailureCode.REFUSED,
                                reason = "no-product",
                                message = "Google Play has no product $id",
                            )
                        NuxExternResult.Fields(product.orderedPrimerFields())
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        mapStoreErrorToFailure(error)
                    }
                }
                "has" -> {
                    val id = extractHasIdentifier(call.arguments)
                        ?: return NuxExternResult.Failure(
                            code = NuxFailureCode.REFUSED,
                            reason = "no-product",
                            message = "no entitlement or product is named",
                        )
                    try {
                        NuxExternResult.Ok(NuxValue.Bool(store.has(id)))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        mapStoreErrorToFailure(error)
                    }
                }
                "purchase" -> {
                    val productRecord = call.arguments["product"] as? NuxValue.Record
                    val id = (productRecord?.fields?.get("id") as? NuxValue.StringValue)?.value
                    if (id.isNullOrEmpty()) {
                        return NuxExternResult.Failure(
                            code = NuxFailureCode.REFUSED,
                            reason = "no-product",
                            message = "the purchase names no product",
                        )
                    }
                    try {
                        val status = store.purchase(id)
                        NuxExternResult.Fields(listOf(NuxValue.StringValue(status.wireValue)))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        mapStoreErrorToFailure(error)
                    }
                }
                "restore" -> {
                    try {
                        val status = store.restore()
                        NuxExternResult.Fields(listOf(NuxValue.StringValue(status.wireValue)))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        mapStoreErrorToFailure(error)
                    }
                }
                "requestReview" -> {
                    try {
                        val outcome = store.requestReview()
                        NuxExternResult.Fields(listOf(NuxValue.StringValue(outcome.wireValue)))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        mapStoreErrorToFailure(error)
                    }
                }
                "manageSubscriptions" -> {
                    val productId = (call.arguments["product_id"] as? NuxValue.StringValue)?.value
                    try {
                        val outcome = store.manageSubscriptions(productId)
                        NuxExternResult.Fields(listOf(NuxValue.StringValue(outcome.wireValue)))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        mapStoreErrorToFailure(error)
                    }
                }
                "redeemOfferCode" -> {
                    try {
                        val outcome = store.redeemOfferCode()
                        NuxExternResult.Fields(listOf(NuxValue.StringValue(outcome.wireValue)))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        mapStoreErrorToFailure(error)
                    }
                }
                else -> null
            }
        }

        private suspend fun routeHealthCall(
            call: NuxExternCall,
            health: NuxHealthAdapter,
        ): NuxExternResult? {
            return when (call.name) {
                "healthAvailability" -> try {
                    NuxExternResult.Fields(health.healthAvailability().orderedPrimerFields())
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    mapErrorToFailure(error)
                }
                "requestHealthAccess" -> {
                    val read = extractHealthTypes(call.arguments["read"])
                    val write = extractHealthTypes(call.arguments["write"])
                    try {
                        NuxExternResult.Fields(health.requestHealthAccess(read, write).orderedPrimerFields())
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        mapErrorToFailure(error)
                    }
                }
                else -> null
            }
        }

        private fun extractHealthTypes(value: NuxValue?): List<NuxHealthDataType> {
            val list = (value as? NuxValue.ListValue)?.items ?: return emptyList()
            return list.mapNotNull { item ->
                val raw = (item as? NuxValue.StringValue)?.value ?: return@mapNotNull null
                NuxHealthDataType.fromWire(raw)
            }
        }

        private suspend fun routeAuthCall(
            call: NuxExternCall,
            auth: NuxAuthAdapter,
        ): NuxExternResult? {
            return when (call.name) {
                "biometricCapability" -> try {
                    NuxExternResult.Fields(auth.biometricCapability().orderedPrimerFields())
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    mapErrorToFailure(error)
                }
                "signInWithApple" -> {
                    val scopes = ((call.arguments["scopes"] as? NuxValue.ListValue)?.items ?: emptyList())
                        .mapNotNull { item ->
                            val raw = (item as? NuxValue.StringValue)?.value ?: return@mapNotNull null
                            NuxAuthScope.fromWire(raw)
                        }
                    try {
                        NuxExternResult.Fields(auth.signInWithApple(scopes).orderedPrimerFields())
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        mapErrorToFailure(error)
                    }
                }
                "signInWithGoogle" -> {
                    val autoSelect = (call.arguments["auto_select"] as? NuxValue.Bool)?.value ?: false
                    try {
                        NuxExternResult.Fields(auth.signInWithGoogle(autoSelect).orderedPrimerFields())
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        mapErrorToFailure(error)
                    }
                }
                "authenticatePasskey" -> {
                    val challenge = (call.arguments["challenge"] as? NuxValue.StringValue)?.value
                        ?.takeIf { it.isNotEmpty() }
                    try {
                        NuxExternResult.Fields(auth.authenticatePasskey(challenge).orderedPrimerFields())
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        mapErrorToFailure(error)
                    }
                }
                "authenticateWeb" -> {
                    val rawUrl = (call.arguments["url"] as? NuxValue.StringValue)?.value
                    val validUrl = NuxDefaultAuthAdapter.validatedAuthUrl(rawUrl)
                    val scheme = (call.arguments["callback_scheme"] as? NuxValue.StringValue)?.value?.trim()
                    if (validUrl == null || scheme.isNullOrEmpty()) {
                        return NuxExternResult.Fields(
                            NuxWebAuthResult(NuxWebAuthStatus.FAILED, null).orderedPrimerFields(),
                        )
                    }
                    val ephemeral = (call.arguments["ephemeral"] as? NuxValue.Bool)?.value ?: false
                    try {
                        NuxExternResult.Fields(
                            auth.authenticateWeb(validUrl, scheme, ephemeral).orderedPrimerFields(),
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        mapErrorToFailure(error)
                    }
                }
                "authenticateBiometric" -> {
                    val reason = (call.arguments["reason"] as? NuxValue.StringValue)?.value.orEmpty()
                    val allowPasscode = (call.arguments["allow_passcode"] as? NuxValue.Bool)?.value ?: true
                    try {
                        val status = auth.authenticateBiometric(reason, allowPasscode)
                        NuxExternResult.Fields(listOf(NuxValue.StringValue(status.wireValue)))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        mapErrorToFailure(error)
                    }
                }
                else -> null
            }
        }

        private suspend fun routeSystemCall(
            call: NuxExternCall,
            system: NuxSystemAdapter,
        ): NuxExternResult? {
            return when (call.name) {
                "share" -> {
                    val text = (call.arguments["text"] as? NuxValue.StringValue)?.value
                    val url = (call.arguments["url"] as? NuxValue.StringValue)?.value
                        ?.let(NuxDefaultAppAdapter::validatedLinkUrl)
                    val title = (call.arguments["title"] as? NuxValue.StringValue)?.value
                    try {
                        NuxExternResult.Fields(system.share(text, url, title).orderedPrimerFields())
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        mapErrorToFailure(error)
                    }
                }
                "pickMedia" -> {
                    val kind = NuxMediaPickKind.fromWire(
                        (call.arguments["kind"] as? NuxValue.StringValue)?.value,
                    ) ?: NuxMediaPickKind.IMAGES
                    val rawLimit = (call.arguments["limit"] as? NuxValue.Number)?.value
                    val limit = if (rawLimit != null && rawLimit.isFinite()) {
                        val clamped = rawLimit.coerceIn(1.0, 100.0)
                        kotlin.math.floor(clamped + 0.5).toInt().coerceIn(1, 100)
                    } else {
                        1
                    }
                    try {
                        NuxExternResult.Fields(system.pickMedia(kind, limit).orderedPrimerFields())
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        mapErrorToFailure(error)
                    }
                }
                "pickContact" -> try {
                    NuxExternResult.Fields(system.pickContact().orderedPrimerFields())
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    mapErrorToFailure(error)
                }
                else -> null
            }
        }

        private fun extractHasIdentifier(arguments: Map<String, NuxValue>): String? {
            for (key in listOf("android", "entitlement", "product", "id", "name")) {
                val value = (arguments[key] as? NuxValue.StringValue)?.value
                if (!value.isNullOrEmpty()) return value
            }
            if (arguments.size == 1) {
                val only = (arguments.values.firstOrNull() as? NuxValue.StringValue)?.value
                if (!only.isNullOrEmpty()) return only
            }
            return null
        }

        private fun mapStoreErrorToFailure(error: Throwable): NuxExternResult = when (error) {
            is NuxStoreError.Offline -> NuxExternResult.Failure(
                code = NuxFailureCode.OFFLINE,
                reason = "offline",
                message = error.message ?: "You're offline.",
            )
            is NuxStoreError.Timeout -> NuxExternResult.Failure(
                code = NuxFailureCode.TIMEOUT,
                reason = "timeout",
                message = error.message ?: "The store did not answer in time.",
            )
            is NuxStoreError.Other -> NuxExternResult.Failure(
                code = NuxFailureCode.ERROR,
                reason = "store",
                message = error.detail,
            )
            else -> mapErrorToFailure(error)
        }

        private fun mapErrorToFailure(error: Throwable): NuxExternResult = when (error) {
            is NuxError.Offline -> NuxExternResult.Failure(
                code = NuxFailureCode.OFFLINE,
                reason = "offline",
                message = error.detail,
            )
            is NuxError.UntrustedFeature -> NuxExternResult.Failure(
                code = NuxFailureCode.REFUSED,
                reason = "untrusted_feature",
                message = error.message ?: error.feature,
            )
            is UnknownHostException -> NuxExternResult.Failure(
                code = NuxFailureCode.OFFLINE,
                reason = "offline",
                message = error.message ?: "Network unreachable",
            )
            is SocketTimeoutException -> NuxExternResult.Failure(
                code = NuxFailureCode.TIMEOUT,
                reason = "timeout",
                message = error.message ?: "Operation timed out",
            )
            else -> NuxExternResult.Failure(
                code = NuxFailureCode.ERROR,
                reason = "handler_error",
                message = error.message ?: error.toString(),
            )
        }

        internal fun toMachineReply(result: NuxExternResult): NuxMachineReply = when (result) {
            is NuxExternResult.Ok -> {
                val value = result.value
                if (value == null) {
                    NuxMachineReply.Answer(emptyList())
                } else if (value is NuxValue.Record) {
                    when {
                        value.fields.isEmpty() -> NuxMachineReply.Answer(emptyList())
                        value.fields.size == 1 -> {
                            val (key, fieldValue) = value.fields.entries.first()
                            val scalar = toScalarMachineValue(fieldValue)
                            if (scalar != null) {
                                NuxMachineReply.Answer(listOf(scalar))
                            } else {
                                NuxMachineReply.Failure(
                                    NuxMachineFailure(
                                        code = NuxMachineFailure.Code.SHAPE,
                                        reason = "unsupported_reply_value",
                                        message = "Extern reply field '$key' is not a scalar Primer reply value",
                                    ),
                                )
                            }
                        }
                        else -> NuxMachineReply.Failure(
                            NuxMachineFailure(
                                code = NuxMachineFailure.Code.SHAPE,
                                reason = "unordered_record_reply",
                                message = "Multi-field shape replies must use NuxExternResult.Fields([...]) in declaration order",
                            ),
                        )
                    }
                } else {
                    val scalar = toScalarMachineValue(value)
                    if (scalar != null) {
                        NuxMachineReply.Answer(listOf(scalar))
                    } else {
                        NuxMachineReply.Failure(
                            NuxMachineFailure(
                                code = NuxMachineFailure.Code.SHAPE,
                                reason = "unsupported_reply_value",
                                message = "Extern reply value is not a scalar Primer reply value",
                            ),
                        )
                    }
                }
            }
            is NuxExternResult.Fields -> {
                val encoded = ArrayList<NuxMachineValue>(result.values.size)
                for ((index, item) in result.values.withIndex()) {
                    val scalar = toScalarMachineValue(item)
                        ?: return NuxMachineReply.Failure(
                            NuxMachineFailure(
                                code = NuxMachineFailure.Code.SHAPE,
                                reason = "unsupported_reply_value",
                                message = "Extern reply field at index $index is not a scalar Primer reply value",
                            ),
                        )
                    encoded.add(scalar)
                }
                NuxMachineReply.Answer(encoded)
            }
            is NuxExternResult.Failure -> NuxMachineReply.Failure(
                NuxMachineFailure(
                    code = result.code.toMachineCode(),
                    reason = result.reason,
                    message = result.message,
                ),
            )
        }

        private fun toScalarMachineValue(value: NuxValue): NuxMachineValue? = when (value) {
            NuxValue.Null -> NuxMachineValue.NothingValue
            is NuxValue.Bool -> NuxMachineValue.BoolValue(value.value)
            is NuxValue.Number -> if (value.value.isFinite()) NuxMachineValue.NumberValue(value.value) else null
            is NuxValue.StringValue -> NuxMachineValue.TextValue(value.value)
            is NuxValue.DurationMillis,
            is NuxValue.MomentMillis,
            is NuxValue.ListValue,
            is NuxValue.Record,
            -> null
        }
    }
}

/**
 * Fallback [NuxMachineStore] handed to [ai.nuxie.sdk.nux.NuxMachineEdge] when
 * standalone [NuxExternRouter] intercepts all client calls.
 */
internal object NuxStandaloneFallbackStore : NuxMachineStore {
    override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> {
        val label = NuxExternKey(library = call.library, name = call.externName).displayName
        return CompletableDeferred(
            NuxMachineReply.Failure(
                NuxMachineFailure(
                    code = NuxMachineFailure.Code.REFUSED,
                    reason = "unhandled_extern",
                    message = "No host handler registered for extern '$label'",
                ),
            ),
        )
    }
}
