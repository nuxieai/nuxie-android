package ai.nuxie.sdk.runtime

import ai.nuxie.sdk.logging.NuxieLog as Log
import java.io.File

/**
 * JNI binding surface over `libnux_machine_capi` compiled into
 * `libnuxie_runtime_android.so` (and into `libnux_machine_android_host` for
 * host JVM `-Xcheck:jni` qualification).
 *
 * Strictly confined to `ai.nuxie.sdk.runtime` by the `:runtime:boundary` rule.
 * When `libnux_machine_capi` is absent (for example, in pure-JVM unit tests or
 * before the native library is packaged), [isAvailable] cleanly returns `false`.
 */
internal object NuxMachineNativeBridge {
    private const val LOG_TAG = "Nuxie"
    private const val ANDROID_LIBRARY = "nuxie_runtime_android"
    private const val HOST_MACHINE_JNI_PROPERTY = "nux.machine.jni.lib"
    private const val HOST_MACHINE_CAPI_PROPERTY = "nux.machine.capi.lib"
    private const val HOST_RUNTIME_CAPI_PROPERTY = "nuxie.runtime.capi.lib"
    private const val HOST_MACHINE_CAPI_ENV = "NUX_HOST_MACHINE_CAPI_LIB"

    val isAvailable: Boolean by lazy {
        val loaded = if (isAndroidRuntime()) {
            loadAndroidBridge()
        } else {
            loadHostBridge()
        }
        if (!loaded) false else runCatching { nativeIsAvailable() }.getOrDefault(false)
    }

    val isSceneWriterTableComplete: Boolean
        get() = isAvailable && runCatching { nativeSceneWriterTableComplete() }.getOrDefault(false)

    val supportsScenePress: Boolean
        get() = isAvailable && runCatching { nativeSupportsScenePress() }.getOrDefault(false)

    val supportsSceneScreenAssets: Boolean
        get() = isAvailable && runCatching { nativeSupportsSceneScreenAssets() }.getOrDefault(false)

    val supportsStartEntryServerReadsReady: Boolean
        get() = isAvailable && runCatching { nativeSupportsStartEntryServerReadsReady() }.getOrDefault(false)

    val supportsPresentationSettled: Boolean
        get() = isAvailable && runCatching { nativeSupportsPresentationSettled() }.getOrDefault(false)

    private fun isAndroidRuntime(): Boolean =
        System.getProperty("java.runtime.name") == "Android Runtime" ||
            System.getProperty("java.vm.name") == "Dalvik"

    private fun loadAndroidBridge(): Boolean = try {
        System.loadLibrary(ANDROID_LIBRARY)
        true
    } catch (error: UnsatisfiedLinkError) {
        Log.i(
            LOG_TAG,
            "Nuxie machine native bridge unavailable; Nux Experiences will stay disabled.",
            error,
        )
        false
    }

    private fun loadHostBridge(): Boolean {
        val jniLib = System.getProperty(HOST_MACHINE_JNI_PROPERTY)
            ?.takeIf(String::isNotBlank)
            ?.let(::File)
            ?.canonicalFile
            ?: return false
        if (!jniLib.isFile) return false
        return try {
            System.load(jniLib.path)
            val capiPath = System.getProperty(HOST_MACHINE_CAPI_PROPERTY)
                ?.takeIf(String::isNotBlank)
                ?: System.getenv(HOST_MACHINE_CAPI_ENV)?.takeIf(String::isNotBlank)
            if (capiPath != null && !capiPath.endsWith(".a")) {
                val capiFile = File(capiPath).canonicalFile
                if (capiFile.isFile) {
                    nativeLoadMachineLibrary(capiFile.path)
                }
            }
            val runtimePath = System.getProperty(HOST_RUNTIME_CAPI_PROPERTY)
                ?.takeIf(String::isNotBlank)
            if (runtimePath != null) {
                val runtimeFile = File(runtimePath).canonicalFile
                if (runtimeFile.isFile) {
                    nativeLoadRuntimeLibrary(runtimeFile.path)
                }
            }
            true
        } catch (error: UnsatisfiedLinkError) {
            Log.i(LOG_TAG, "Host Nux machine JNI bridge could not load.", error)
            false
        }
    }

    external fun nativeLoadMachineLibrary(path: String): Boolean
    external fun nativeLoadRuntimeLibrary(path: String): Boolean
    external fun nativeIsAvailable(): Boolean
    external fun nativeSceneWriterTableComplete(): Boolean
    external fun nativeSupportsScenePress(): Boolean
    external fun nativeSupportsSceneScreenAssets(): Boolean
    external fun nativeSupportsStartEntryServerReadsReady(): Boolean
    external fun nativeSupportsPresentationSettled(): Boolean

    external fun nativePlanOpen(
        plan: ByteArray,
        planNameOut: LongArray,
        refusalsOut: Array<String?>,
        statusOut: IntArray,
    ): Long

    external fun nativePlanFree(planHandle: Long): Int

    external fun nativePlanStartEvents(
        planHandle: Long,
        statusOut: IntArray,
    ): Array<NativeMachinePlanStartEvent>?

    external fun nativePlanStartEntryRequiresServerAnswers(
        planHandle: Long,
        startIndex: Int,
        statusOut: IntArray,
    ): Boolean

    external fun nativeSessionOpen(
        plan: ByteArray,
        planNameOut: LongArray,
        refusalsOut: Array<String?>,
        statusOut: IntArray,
    ): Long

    external fun nativeSessionOpenPlan(
        planHandle: Long,
        planNameOut: LongArray,
        refusalsOut: Array<String?>,
        statusOut: IntArray,
    ): Long

    external fun nativeSessionOpenStandalone(
        plan: ByteArray,
        planNameOut: LongArray,
        refusalsOut: Array<String?>,
        statusOut: IntArray,
    ): Long

    external fun nativeSessionOpenPlanStandalone(
        planHandle: Long,
        planNameOut: LongArray,
        refusalsOut: Array<String?>,
        statusOut: IntArray,
    ): Long

    external fun nativeTakeRoundRefusal(handle: Long, refusalStatusOut: IntArray): Int
    external fun nativeResume(handle: Long, nowMillis: Long, resumedOut: BooleanArray): Int

    external fun nativeSessionFree(handle: Long): Int

    external fun nativeStartEvents(handle: Long, statusOut: IntArray): Array<NativeMachineStartEvent>?
    external fun nativeStartEntryClientReads(handle: Long, startIndex: Int, statusOut: IntArray): IntArray?
    external fun nativeStartEntrySurface(handle: Long, startIndex: Int, statusOut: IntArray): Int
    external fun nativeStartEntryRequiresServerAnswers(
        handle: Long,
        startIndex: Int,
        statusOut: IntArray,
    ): Boolean
    external fun nativeStartEntryServerReadsReady(
        handle: Long,
        startIndex: Int,
        statusOut: IntArray,
    ): Boolean
    external fun nativeRecordOpen(handle: Long, statusOut: IntArray): Boolean
    external fun nativeIsWaitingWebSurface(handle: Long, statusOut: IntArray): Boolean
    external fun nativeWebSurfaceResume(
        handle: Long,
        routeUtf8: ByteArray,
        paramsUtf8: Array<ByteArray>,
        stateJsonUtf8: ByteArray,
        mode: Int,
        nowMillis: Long,
    ): Int
    external fun nativeWebSurfaceCancel(handle: Long, nowMillis: Long): Int

    external fun nativeSetClock(
        handle: Long,
        callback: NativeMachineClockCallback,
        nowMillis: Long,
    ): Int

    external fun nativeSetOnline(handle: Long, online: Boolean, nowMillis: Long): Int
    external fun nativeSetClear(handle: Long, clear: Boolean, nowMillis: Long): Int
    external fun nativeSetPresence(handle: Long, here: Boolean, nowMillis: Long): Int

    external fun nativeSetEnvironment(
        handle: Long,
        dark: Boolean,
        platformControls: Boolean,
        textSize: Double,
        styleSizes: DoubleArray,
        styleWeights: DoubleArray,
        reduceMotion: Boolean,
        localeUtf8: ByteArray,
        platformUtf8: ByteArray,
        supportsHaptics: Boolean,
        nowMillis: Long,
    ): Int

    external fun nativeSetPlace(
        handle: Long,
        instance: Long,
        insetTop: Double,
        insetRight: Double,
        insetBottom: Double,
        insetLeft: Double,
        width: Double,
        height: Double,
        nowMillis: Long,
    ): Int

    external fun nativeSetNow(handle: Long, nowMillis: Long): Int

    external fun nativeStartWith(
        handle: Long,
        eventUtf8: ByteArray,
        namesUtf8: Array<ByteArray>,
        kinds: IntArray,
        bools: BooleanArray,
        numbers: DoubleArray,
        textsUtf8: Array<ByteArray>,
        nowMillis: Long,
        declinedOut: Array<String?>,
        droppedOut: Array<String?>,
    ): Int

    external fun nativeDeclinedReason(handle: Long, statusOut: IntArray): Int
    external fun nativeClosed(handle: Long, instance: Long, nowMillis: Long): Int
    external fun nativeHostFault(handle: Long, code: Int): Int

    external fun nativeReply(
        handle: Long,
        record: Long,
        generation: Int,
        counter: Long,
        kinds: IntArray,
        bools: BooleanArray,
        numbers: DoubleArray,
        textsUtf8: Array<ByteArray>,
        hasFailure: Boolean,
        failureCode: Int,
        failureReasonUtf8: ByteArray?,
        failureMessageUtf8: ByteArray?,
        nowMillis: Long,
    ): Int

    external fun nativeWake(handle: Long, nowMillis: Long): Int
    external fun nativeCopy(handle: Long, bytes: ByteArray, nowMillis: Long): Int
    external fun nativeNavigateWould(handle: Long, addressUtf8: ByteArray, statusOut: IntArray): Boolean
    external fun nativeNavigate(handle: Long, addressUtf8: ByteArray, nowMillis: Long, statusOut: IntArray): Boolean
    external fun nativeSwipeWould(handle: Long, index: Int, gesture: Int, statusOut: IntArray): Int
    external fun nativeSwipe(handle: Long, index: Int, gesture: Int, nowMillis: Long, statusOut: IntArray): Int

    external fun nativeRestore(handle: Long, bytes: ByteArray): Int
    external fun nativeDisk(handle: Long, statusOut: IntArray): ByteArray?
    external fun nativeReached(handle: Long): Int
    external fun nativeSay(handle: Long): Int
    external fun nativeReportCount(handle: Long, statusOut: IntArray): Int
    external fun nativeReportSaid(
        handle: Long,
        index: Int,
        numberOut: LongArray,
        kindOut: IntArray,
        statusOut: IntArray,
    ): ByteArray?
    external fun nativeHeldCopy(
        handle: Long,
        hasCopyOut: BooleanArray,
        recordOut: LongArray,
        generationOut: IntArray,
        hasEntryOut: BooleanArray,
        entryOut: IntArray,
    ): Int
    external fun nativeTakenNumber(handle: Long, takenNumber: Long): Int
    external fun nativeAskIfCurrent(handle: Long, asksOut: BooleanArray, statusOut: IntArray): ByteArray?
    external fun nativeAnswer(handle: Long, bytes: ByteArray): Int
    external fun nativeCallAskCount(handle: Long, statusOut: IntArray): Int
    external fun nativeCallAsk(handle: Long, index: Int, idOut: LongArray, statusOut: IntArray): ByteArray?
    external fun nativeCallArrivalJson(
        handle: Long,
        record: Long,
        generation: Int,
        counter: Long,
        outPair: Array<String?>,
    ): Int

    external fun nativeAsked(
        handle: Long,
        record: Long,
        generation: Int,
        counter: Long,
        bytes: ByteArray,
        nowMillis: Long,
        answeredOut: IntArray,
    ): Int

    external fun nativeTracks(handle: Long, statusOut: IntArray): Array<NativeMachineTrack>?

    external fun nativeReadEffects(handle: Long, statusOut: IntArray): Array<NativeMachineEffect>?
    external fun nativeReadPresented(handle: Long, statusOut: IntArray): Array<NativeMachinePresented>?

    external fun nativeSceneRecords(handle: Long, statusOut: IntArray): ByteArray?
    external fun nativeSceneRecordsEmpty(handle: Long, statusOut: IntArray): Boolean
    external fun nativeSceneArtboard(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int
    external fun nativeSceneCanvas(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int
    external fun nativeSceneSystemBars(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int
    external fun nativeSceneAssets(handle: Long, statusOut: IntArray): Array<NativeMachineSceneAsset>?
    external fun nativeSceneScreenAssets(
        handle: Long,
        routeUtf8: ByteArray,
        statusOut: IntArray,
    ): IntArray?
    external fun nativeSceneHoldsWrites(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Boolean
    external fun nativeSceneAttachDriver(
        sessionHandle: Long,
        journey: Long,
        instance: Long,
        playerHandle: Long,
    ): Int

    external fun nativeScenePress(
        handle: Long,
        journey: Long,
        instance: Long,
        objectKind: Int,
        localId: Long,
        createdId: Long,
        pathArtboards: IntArray,
        pathLocals: LongArray,
        rowKeyArtboards: IntArray,
        rowKeyHosts: LongArray,
        rowKeyBytes: Array<ByteArray>,
        nowMillis: Long,
    ): Int

    external fun nativeSceneSwipe(
        handle: Long,
        journey: Long,
        instance: Long,
        objectKind: Int,
        localId: Long,
        createdId: Long,
        pathArtboards: IntArray,
        pathLocals: LongArray,
        rowKeyArtboards: IntArray,
        rowKeyHosts: LongArray,
        rowKeyBytes: Array<ByteArray>,
        direction: Int,
        nowMillis: Long,
    ): Int

    external fun nativeSceneControl(
        handle: Long,
        journey: Long,
        instance: Long,
        objectKind: Int,
        localId: Long,
        createdId: Long,
        pathArtboards: IntArray,
        pathLocals: LongArray,
        rowKeyArtboards: IntArray,
        rowKeyHosts: LongArray,
        rowKeyBytes: Array<ByteArray>,
        event: Int,
        textUtf8: ByteArray,
        nowMillis: Long,
    ): Int

    external fun nativeScenePageList(handle: Long, statusOut: IntArray): String?
    external fun nativeSceneRowKey(handle: Long, journey: Long, instance: Long, statusOut: IntArray): ByteArray?
    external fun nativeSceneRowPhase(
        handle: Long,
        journey: Long,
        instance: Long,
        phase: Int,
        heldOut: BooleanArray,
    ): Int

    external fun nativeSceneRowHalf(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int
    external fun nativeSceneRowStep(
        handle: Long,
        journey: Long,
        instance: Long,
        statusOut: IntArray,
    ): NativeMachineRowStep?

    external fun nativeSceneRowBegun(handle: Long, journey: Long, instance: Long, nowMillis: Long): Int
    external fun nativeSceneRowLeft(handle: Long, journey: Long, instance: Long): Int
    external fun nativeSceneIslands(
        handle: Long,
        journey: Long,
        instance: Long,
        statusOut: IntArray,
    ): Array<NativeMachineIsland>?

    external fun nativeSceneIslandState(
        handle: Long,
        journey: Long,
        instance: Long,
        index: Int,
        statusOut: IntArray,
    ): NativeMachineIslandState?

    external fun nativeSceneDrawnFields(
        handle: Long,
        journey: Long,
        instance: Long,
        statusOut: IntArray,
    ): Array<NativeMachineDrawnField>?

    external fun nativeSceneSlide(
        handle: Long,
        journey: Long,
        instance: Long,
        objectKind: Int,
        localId: Long,
        createdId: Long,
        pathArtboards: IntArray,
        pathLocals: LongArray,
        rowKeyArtboards: IntArray,
        rowKeyHosts: LongArray,
        rowKeyBytes: Array<ByteArray>,
        normalized: Double,
        nowMillis: Long,
    ): Int

    external fun nativePresentationBeginInteractive(
        handle: Long,
        journey: Long,
        instance: Long,
        gesture: Int,
        startedOut: BooleanArray,
    ): Int

    external fun nativePresentationScrub(
        handle: Long,
        journey: Long,
        instance: Long,
        progress: Float,
    ): Int

    external fun nativePresentationRelease(
        handle: Long,
        journey: Long,
        instance: Long,
        commit: Boolean,
        velocity: Float,
    ): Int

    external fun nativePresentationForceSettleInteractive(
        handle: Long,
    ): Int

    external fun nativePresentationBeginNativeInteractive(
        handle: Long,
        journey: Long,
        instance: Long,
    ): Int

    external fun nativePresentationEndNativeInteractive(
        handle: Long,
        journey: Long,
        instance: Long,
    ): Int

    external fun nativePresentationSettled(
        handle: Long,
        journey: Long,
        instance: Long,
        nowMillis: Long,
    ): Int

    external fun nativeSlot(
        handle: Long,
        nameUtf8: ByteArray,
        statusOut: IntArray,
    ): NativeMachineSlotValue?

    external fun nativeResourceInfos(
        handle: Long,
        statusOut: IntArray,
    ): Array<NativeMachineResourceInfo>?

    external fun nativeSetResource(
        handle: Long,
        nameUtf8: ByteArray,
        valueKind: Int,
        booleanValue: Boolean,
        numberValue: Double,
        textUtf8: ByteArray?,
        nowMillis: Long,
    ): Int

    external fun nativeSetResourceJson(
        handle: Long,
        nameUtf8: ByteArray,
        jsonUtf8: ByteArray,
        nowMillis: Long,
    ): Int

    external fun nativeVerifyEd25519Strict(
        message: ByteArray,
        signature: ByteArray,
        publicKey: ByteArray,
    ): Int

    external fun nativeVerifyManifestSignature(
        manifestBytes: ByteArray,
        signatureJsonBytes: ByteArray,
        keyIdsUtf8: Array<ByteArray?>,
        publicKeys32: Array<ByteArray>,
        matchedIndexOut: IntArray,
    ): Int
}
