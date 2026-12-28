package ai.nuxie.sdk.runtime

import ai.nuxie.sdk.nux.NuxClock
import ai.nuxie.sdk.nux.NuxEventValue
import ai.nuxie.sdk.nux.NuxMachineAskedResult
import ai.nuxie.sdk.nux.NuxMachineCallArrivalJson
import ai.nuxie.sdk.nux.NuxMachineCallAsk
import ai.nuxie.sdk.nux.NuxMachineCallID
import ai.nuxie.sdk.nux.NuxMachineControlEvent
import ai.nuxie.sdk.nux.NuxMachineEnvironment
import ai.nuxie.sdk.nux.NuxMachineError
import ai.nuxie.sdk.nux.NuxMachineFailure
import ai.nuxie.sdk.nux.NuxMachineHeldCopy
import ai.nuxie.sdk.nux.NuxMachineHostFault
import ai.nuxie.sdk.nux.NuxMachinePlan
import ai.nuxie.sdk.nux.NuxMachinePlanStart
import ai.nuxie.sdk.nux.NuxMachinePresented
import ai.nuxie.sdk.nux.NuxMachineReply
import ai.nuxie.sdk.nux.NuxMachineReportSaid
import ai.nuxie.sdk.nux.NuxMachineSaidKind
import ai.nuxie.sdk.nux.NuxMachineScreenPlace
import ai.nuxie.sdk.nux.NuxMachineSession
import ai.nuxie.sdk.nux.NuxMachineSessionFactory
import ai.nuxie.sdk.nux.NuxMachineShown
import ai.nuxie.sdk.nux.NuxMachineSwipeGesture
import ai.nuxie.sdk.nux.NuxMachineSwipeWould
import ai.nuxie.sdk.nux.NuxMachineSystemBars
import ai.nuxie.sdk.nux.NuxMachineTold
import ai.nuxie.sdk.nux.NuxMachineTrack
import ai.nuxie.sdk.nux.NuxMachineValue
import ai.nuxie.sdk.webfunnel.WebReturnMode
import java.util.concurrent.atomic.AtomicReference

/**
 * Low-level native call seam backing [NuxMachineNativeSession], allowing pure-JVM
 * unit tests to verify every marshaling and status-mapping rule without requiring
 * a native `.so`, while production delegates directly to [NuxMachineNativeBridge].
 */
internal interface NuxMachineNativeApi {
    val isAvailable: Boolean
    val isSceneWriterTableComplete: Boolean
    val supportsScenePress: Boolean
    val supportsSceneScreenAssets: Boolean get() = false
    val supportsStartEntryServerReadsReady: Boolean get() = true
    val supportsPresentationSettled: Boolean get() = false

    fun planOpen(
        plan: ByteArray,
        planNameOut: LongArray,
        refusalsOut: Array<String?>,
        statusOut: IntArray,
    ): Long {
        statusOut[0] = NUX_MACHINE_JNI_UNAVAILABLE
        return 0L
    }

    fun planFree(planHandle: Long): Int = NUX_MACHINE_JNI_UNAVAILABLE

    fun planStartEvents(
        planHandle: Long,
        statusOut: IntArray,
    ): Array<NativeMachinePlanStartEvent>? {
        statusOut[0] = NUX_MACHINE_JNI_UNAVAILABLE
        return null
    }

    fun planStartEntryRequiresServerAnswers(
        planHandle: Long,
        startIndex: Int,
        statusOut: IntArray,
    ): Boolean {
        statusOut[0] = NUX_MACHINE_JNI_UNAVAILABLE
        return true
    }

    fun sessionOpen(
        plan: ByteArray,
        planNameOut: LongArray,
        refusalsOut: Array<String?>,
        statusOut: IntArray,
    ): Long

    fun sessionOpenPlan(
        planHandle: Long,
        planNameOut: LongArray,
        refusalsOut: Array<String?>,
        statusOut: IntArray,
    ): Long {
        statusOut[0] = NUX_MACHINE_JNI_UNAVAILABLE
        return 0L
    }

    fun sessionOpenStandalone(
        plan: ByteArray,
        planNameOut: LongArray,
        refusalsOut: Array<String?>,
        statusOut: IntArray,
    ): Long {
        statusOut[0] = NUX_MACHINE_JNI_UNAVAILABLE
        return 0L
    }

    fun sessionOpenPlanStandalone(
        planHandle: Long,
        planNameOut: LongArray,
        refusalsOut: Array<String?>,
        statusOut: IntArray,
    ): Long {
        statusOut[0] = NUX_MACHINE_JNI_UNAVAILABLE
        return 0L
    }

    fun takeRoundRefusal(handle: Long, refusalStatusOut: IntArray): Int = NUX_MACHINE_JNI_UNAVAILABLE

    fun resume(handle: Long, nowMillis: Long, resumedOut: BooleanArray): Int = NUX_MACHINE_JNI_UNAVAILABLE

    fun resourceInfos(handle: Long, statusOut: IntArray): Array<NativeMachineResourceInfo>? {
        statusOut[0] = NUX_MACHINE_JNI_UNAVAILABLE
        return null
    }

    fun setResource(
        handle: Long,
        nameUtf8: ByteArray,
        valueKind: Int,
        booleanValue: Boolean,
        numberValue: Double,
        textUtf8: ByteArray?,
        nowMillis: Long,
    ): Int = NUX_MACHINE_JNI_UNAVAILABLE

    fun setResourceJson(
        handle: Long,
        nameUtf8: ByteArray,
        jsonUtf8: ByteArray,
        nowMillis: Long,
    ): Int = NUX_MACHINE_JNI_UNAVAILABLE

    fun sessionFree(handle: Long): Int
    fun startEvents(handle: Long, statusOut: IntArray): Array<NativeMachineStartEvent>?
    fun startEntryClientReads(handle: Long, startIndex: Int, statusOut: IntArray): IntArray? =
        IntArray(0).also { statusOut[0] = NUX_MACHINE_OK }
    fun startEntrySurface(handle: Long, startIndex: Int, statusOut: IntArray): Int =
        NUX_MACHINE_ENTRY_SURFACE_CLIENT.also { statusOut[0] = NUX_MACHINE_OK }
    fun startEntryRequiresServerAnswers(
        handle: Long,
        startIndex: Int,
        statusOut: IntArray,
    ): Boolean {
        statusOut[0] = NUX_MACHINE_JNI_UNAVAILABLE
        return true
    }
    fun startEntryServerReadsReady(
        handle: Long,
        startIndex: Int,
        statusOut: IntArray,
    ): Boolean {
        statusOut[0] = NUX_MACHINE_JNI_UNAVAILABLE
        return false
    }
    fun recordOpen(handle: Long, statusOut: IntArray): Boolean
    fun isWaitingWebSurface(handle: Long, statusOut: IntArray): Boolean =
        false.also { statusOut[0] = NUX_MACHINE_OK }
    fun webSurfaceResume(
        handle: Long,
        routeUtf8: ByteArray,
        paramsUtf8: Array<ByteArray>,
        stateJsonUtf8: ByteArray,
        mode: Int,
        nowMillis: Long,
    ): Int = NUX_MACHINE_NO_RECORD
    fun webSurfaceCancel(handle: Long, nowMillis: Long): Int = NUX_MACHINE_NO_RECORD
    fun setClock(handle: Long, callback: NativeMachineClockCallback, nowMillis: Long): Int
    fun setOnline(handle: Long, online: Boolean, nowMillis: Long): Int
    fun setClear(handle: Long, clear: Boolean, nowMillis: Long): Int
    fun setPresence(handle: Long, here: Boolean, nowMillis: Long): Int
    fun setEnvironment(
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

    fun setPlace(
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

    fun setNow(handle: Long, nowMillis: Long): Int
    fun startWith(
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

    fun declinedReason(handle: Long, statusOut: IntArray): Int
    fun closed(handle: Long, instance: Long, nowMillis: Long): Int
    fun hostFault(handle: Long, code: Int): Int
    fun reply(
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

    fun wake(handle: Long, nowMillis: Long): Int
    fun copy(handle: Long, bytes: ByteArray, nowMillis: Long): Int
    fun navigateWould(handle: Long, addressUtf8: ByteArray, statusOut: IntArray): Boolean
    fun navigate(handle: Long, addressUtf8: ByteArray, nowMillis: Long, statusOut: IntArray): Boolean
    fun swipeWould(handle: Long, index: Int, gesture: Int, statusOut: IntArray): Int
    fun swipe(handle: Long, index: Int, gesture: Int, nowMillis: Long, statusOut: IntArray): Int
    fun restore(handle: Long, bytes: ByteArray): Int
    fun disk(handle: Long, statusOut: IntArray): ByteArray?
    fun reached(handle: Long): Int
    fun say(handle: Long): Int
    fun reportCount(handle: Long, statusOut: IntArray): Int
    fun reportSaid(
        handle: Long,
        index: Int,
        numberOut: LongArray,
        kindOut: IntArray,
        statusOut: IntArray,
    ): ByteArray?
    fun heldCopy(
        handle: Long,
        hasCopyOut: BooleanArray,
        recordOut: LongArray,
        generationOut: IntArray,
        hasEntryOut: BooleanArray,
        entryOut: IntArray,
    ): Int
    fun takenNumber(handle: Long, takenNumber: Long): Int
    fun askIfCurrent(handle: Long, asksOut: BooleanArray, statusOut: IntArray): ByteArray?
    fun answer(handle: Long, bytes: ByteArray): Int
    fun callAskCount(handle: Long, statusOut: IntArray): Int
    fun callAsk(handle: Long, index: Int, idOut: LongArray, statusOut: IntArray): ByteArray?
    fun callArrivalJson(
        handle: Long,
        record: Long,
        generation: Int,
        counter: Long,
        outPair: Array<String?>,
    ): Int
    fun asked(
        handle: Long,
        record: Long,
        generation: Int,
        counter: Long,
        bytes: ByteArray,
        nowMillis: Long,
        answeredOut: IntArray,
    ): Int

    fun tracks(handle: Long, statusOut: IntArray): Array<NativeMachineTrack>?
    fun readEffects(handle: Long, statusOut: IntArray): Array<NativeMachineEffect>?
    fun readPresented(handle: Long, statusOut: IntArray): Array<NativeMachinePresented>?
    fun sceneRecords(handle: Long, statusOut: IntArray): ByteArray?
    fun sceneRecordsEmpty(handle: Long, statusOut: IntArray): Boolean {
        val bytes = sceneRecords(handle, statusOut)
        return statusOut[0] == NUX_MACHINE_OK && (bytes == null || bytes.isEmpty())
    }
    fun sceneArtboard(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int
    fun sceneCanvas(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int
    fun sceneSystemBars(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int {
        statusOut[0] = NUX_MACHINE_JNI_UNAVAILABLE
        return -1
    }
    fun sceneAssets(handle: Long, statusOut: IntArray): Array<NativeMachineSceneAsset>?
    fun sceneScreenAssets(
        handle: Long,
        routeUtf8: ByteArray,
        statusOut: IntArray,
    ): IntArray? {
        statusOut[0] = NUX_MACHINE_JNI_UNAVAILABLE
        return null
    }
    fun sceneHoldsWrites(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Boolean
    fun sceneAttachDriver(sessionHandle: Long, journey: Long, instance: Long, playerHandle: Long): Int
    fun scenePress(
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

    fun sceneSwipe(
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

    fun sceneControl(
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

    fun scenePageList(handle: Long, statusOut: IntArray): String?
    fun sceneRowKey(handle: Long, journey: Long, instance: Long, statusOut: IntArray): ByteArray?
    fun sceneRowPhase(handle: Long, journey: Long, instance: Long, phase: Int, heldOut: BooleanArray): Int
    fun sceneRowHalf(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int
    fun sceneRowStep(handle: Long, journey: Long, instance: Long, statusOut: IntArray): NativeMachineRowStep?
    fun sceneRowBegun(handle: Long, journey: Long, instance: Long, nowMillis: Long): Int
    fun sceneRowLeft(handle: Long, journey: Long, instance: Long): Int
    fun sceneIslands(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Array<NativeMachineIsland>?
    fun sceneIslandState(
        handle: Long,
        journey: Long,
        instance: Long,
        index: Int,
        statusOut: IntArray,
    ): NativeMachineIslandState? = null.also { statusOut[0] = NUX_MACHINE_JNI_UNAVAILABLE }

    fun sceneDrawnFields(
        handle: Long,
        journey: Long,
        instance: Long,
        statusOut: IntArray,
    ): Array<NativeMachineDrawnField>? = emptyArray<NativeMachineDrawnField>().also {
        statusOut[0] = NUX_MACHINE_OK
    }

    fun sceneSlide(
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
    ): Int = NUX_MACHINE_JNI_UNAVAILABLE

    fun presentationBeginInteractive(
        handle: Long,
        journey: Long,
        instance: Long,
        gesture: Int,
        startedOut: BooleanArray,
    ): Int = NUX_MACHINE_JNI_UNAVAILABLE

    fun presentationScrub(
        handle: Long,
        journey: Long,
        instance: Long,
        progress: Float,
    ): Int = NUX_MACHINE_JNI_UNAVAILABLE

    fun presentationRelease(
        handle: Long,
        journey: Long,
        instance: Long,
        commit: Boolean,
        velocity: Float,
    ): Int = NUX_MACHINE_JNI_UNAVAILABLE

    fun presentationForceSettleInteractive(
        handle: Long,
    ): Int = NUX_MACHINE_JNI_UNAVAILABLE

    fun presentationBeginNativeInteractive(
        handle: Long,
        journey: Long,
        instance: Long,
    ): Int = NUX_MACHINE_JNI_UNAVAILABLE

    fun presentationEndNativeInteractive(
        handle: Long,
        journey: Long,
        instance: Long,
    ): Int = NUX_MACHINE_JNI_UNAVAILABLE

    fun presentationSettled(
        handle: Long,
        journey: Long,
        instance: Long,
        nowMillis: Long,
    ): Int = NUX_MACHINE_JNI_UNAVAILABLE

    fun slot(
        handle: Long,
        nameUtf8: ByteArray,
        statusOut: IntArray,
    ): NativeMachineSlotValue? {
        statusOut[0] = NUX_MACHINE_JNI_UNAVAILABLE
        return null
    }
}

internal object JniNuxMachineNativeApi : NuxMachineNativeApi {
    override val isAvailable: Boolean get() = NuxMachineNativeBridge.isAvailable
    override val isSceneWriterTableComplete: Boolean get() = NuxMachineNativeBridge.isSceneWriterTableComplete
    override val supportsScenePress: Boolean get() = NuxMachineNativeBridge.supportsScenePress
    override val supportsSceneScreenAssets: Boolean get() = NuxMachineNativeBridge.supportsSceneScreenAssets
    override val supportsStartEntryServerReadsReady: Boolean
        get() = NuxMachineNativeBridge.supportsStartEntryServerReadsReady
    override val supportsPresentationSettled: Boolean
        get() = NuxMachineNativeBridge.supportsPresentationSettled

    override fun planOpen(
        plan: ByteArray,
        planNameOut: LongArray,
        refusalsOut: Array<String?>,
        statusOut: IntArray,
    ): Long = NuxMachineNativeBridge.nativePlanOpen(plan, planNameOut, refusalsOut, statusOut)

    override fun planFree(planHandle: Long): Int = NuxMachineNativeBridge.nativePlanFree(planHandle)

    override fun planStartEvents(
        planHandle: Long,
        statusOut: IntArray,
    ): Array<NativeMachinePlanStartEvent>? =
        NuxMachineNativeBridge.nativePlanStartEvents(planHandle, statusOut)

    override fun planStartEntryRequiresServerAnswers(
        planHandle: Long,
        startIndex: Int,
        statusOut: IntArray,
    ): Boolean = NuxMachineNativeBridge.nativePlanStartEntryRequiresServerAnswers(
        planHandle, startIndex, statusOut,
    )

    override fun sessionOpen(
        plan: ByteArray,
        planNameOut: LongArray,
        refusalsOut: Array<String?>,
        statusOut: IntArray,
    ): Long = NuxMachineNativeBridge.nativeSessionOpen(plan, planNameOut, refusalsOut, statusOut)

    override fun sessionOpenPlan(
        planHandle: Long,
        planNameOut: LongArray,
        refusalsOut: Array<String?>,
        statusOut: IntArray,
    ): Long = NuxMachineNativeBridge.nativeSessionOpenPlan(planHandle, planNameOut, refusalsOut, statusOut)

    override fun sessionOpenStandalone(
        plan: ByteArray,
        planNameOut: LongArray,
        refusalsOut: Array<String?>,
        statusOut: IntArray,
    ): Long = NuxMachineNativeBridge.nativeSessionOpenStandalone(plan, planNameOut, refusalsOut, statusOut)

    override fun sessionOpenPlanStandalone(
        planHandle: Long,
        planNameOut: LongArray,
        refusalsOut: Array<String?>,
        statusOut: IntArray,
    ): Long = NuxMachineNativeBridge.nativeSessionOpenPlanStandalone(
        planHandle, planNameOut, refusalsOut, statusOut,
    )

    override fun takeRoundRefusal(handle: Long, refusalStatusOut: IntArray): Int =
        NuxMachineNativeBridge.nativeTakeRoundRefusal(handle, refusalStatusOut)

    override fun resume(handle: Long, nowMillis: Long, resumedOut: BooleanArray): Int =
        NuxMachineNativeBridge.nativeResume(handle, nowMillis, resumedOut)

    override fun resourceInfos(handle: Long, statusOut: IntArray): Array<NativeMachineResourceInfo>? =
        NuxMachineNativeBridge.nativeResourceInfos(handle, statusOut)

    override fun setResource(
        handle: Long,
        nameUtf8: ByteArray,
        valueKind: Int,
        booleanValue: Boolean,
        numberValue: Double,
        textUtf8: ByteArray?,
        nowMillis: Long,
    ): Int = NuxMachineNativeBridge.nativeSetResource(
        handle, nameUtf8, valueKind, booleanValue, numberValue, textUtf8, nowMillis,
    )

    override fun setResourceJson(
        handle: Long,
        nameUtf8: ByteArray,
        jsonUtf8: ByteArray,
        nowMillis: Long,
    ): Int = NuxMachineNativeBridge.nativeSetResourceJson(handle, nameUtf8, jsonUtf8, nowMillis)

    override fun sessionFree(handle: Long): Int = NuxMachineNativeBridge.nativeSessionFree(handle)
    override fun startEvents(handle: Long, statusOut: IntArray): Array<NativeMachineStartEvent>? =
        NuxMachineNativeBridge.nativeStartEvents(handle, statusOut)

    override fun startEntryClientReads(handle: Long, startIndex: Int, statusOut: IntArray): IntArray? =
        NuxMachineNativeBridge.nativeStartEntryClientReads(handle, startIndex, statusOut)

    override fun startEntrySurface(handle: Long, startIndex: Int, statusOut: IntArray): Int =
        NuxMachineNativeBridge.nativeStartEntrySurface(handle, startIndex, statusOut)

    override fun startEntryRequiresServerAnswers(
        handle: Long,
        startIndex: Int,
        statusOut: IntArray,
    ): Boolean = NuxMachineNativeBridge.nativeStartEntryRequiresServerAnswers(handle, startIndex, statusOut)

    override fun startEntryServerReadsReady(
        handle: Long,
        startIndex: Int,
        statusOut: IntArray,
    ): Boolean = NuxMachineNativeBridge.nativeStartEntryServerReadsReady(handle, startIndex, statusOut)

    override fun recordOpen(handle: Long, statusOut: IntArray): Boolean =
        NuxMachineNativeBridge.nativeRecordOpen(handle, statusOut)

    override fun isWaitingWebSurface(handle: Long, statusOut: IntArray): Boolean =
        NuxMachineNativeBridge.nativeIsWaitingWebSurface(handle, statusOut)

    override fun webSurfaceResume(
        handle: Long,
        routeUtf8: ByteArray,
        paramsUtf8: Array<ByteArray>,
        stateJsonUtf8: ByteArray,
        mode: Int,
        nowMillis: Long,
    ): Int = NuxMachineNativeBridge.nativeWebSurfaceResume(
        handle,
        routeUtf8,
        paramsUtf8,
        stateJsonUtf8,
        mode,
        nowMillis,
    )

    override fun webSurfaceCancel(handle: Long, nowMillis: Long): Int =
        NuxMachineNativeBridge.nativeWebSurfaceCancel(handle, nowMillis)

    override fun setClock(handle: Long, callback: NativeMachineClockCallback, nowMillis: Long): Int =
        NuxMachineNativeBridge.nativeSetClock(handle, callback, nowMillis)

    override fun setOnline(handle: Long, online: Boolean, nowMillis: Long): Int =
        NuxMachineNativeBridge.nativeSetOnline(handle, online, nowMillis)

    override fun setClear(handle: Long, clear: Boolean, nowMillis: Long): Int =
        NuxMachineNativeBridge.nativeSetClear(handle, clear, nowMillis)

    override fun setPresence(handle: Long, here: Boolean, nowMillis: Long): Int =
        NuxMachineNativeBridge.nativeSetPresence(handle, here, nowMillis)

    override fun setEnvironment(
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
    ): Int = NuxMachineNativeBridge.nativeSetEnvironment(
        handle,
        dark,
        platformControls,
        textSize,
        styleSizes,
        styleWeights,
        reduceMotion,
        localeUtf8,
        platformUtf8,
        supportsHaptics,
        nowMillis,
    )

    override fun setPlace(
        handle: Long,
        instance: Long,
        insetTop: Double,
        insetRight: Double,
        insetBottom: Double,
        insetLeft: Double,
        width: Double,
        height: Double,
        nowMillis: Long,
    ): Int = NuxMachineNativeBridge.nativeSetPlace(
        handle, instance, insetTop, insetRight, insetBottom, insetLeft, width, height, nowMillis,
    )

    override fun setNow(handle: Long, nowMillis: Long): Int =
        NuxMachineNativeBridge.nativeSetNow(handle, nowMillis)

    override fun startWith(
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
    ): Int = NuxMachineNativeBridge.nativeStartWith(
        handle, eventUtf8, namesUtf8, kinds, bools, numbers, textsUtf8, nowMillis, declinedOut, droppedOut,
    )

    override fun declinedReason(handle: Long, statusOut: IntArray): Int =
        NuxMachineNativeBridge.nativeDeclinedReason(handle, statusOut)

    override fun closed(handle: Long, instance: Long, nowMillis: Long): Int =
        NuxMachineNativeBridge.nativeClosed(handle, instance, nowMillis)

    override fun hostFault(handle: Long, code: Int): Int =
        NuxMachineNativeBridge.nativeHostFault(handle, code)

    override fun reply(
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
    ): Int = NuxMachineNativeBridge.nativeReply(
        handle, record, generation, counter, kinds, bools, numbers, textsUtf8,
        hasFailure, failureCode, failureReasonUtf8, failureMessageUtf8, nowMillis,
    )

    override fun wake(handle: Long, nowMillis: Long): Int =
        NuxMachineNativeBridge.nativeWake(handle, nowMillis)

    override fun copy(handle: Long, bytes: ByteArray, nowMillis: Long): Int =
        NuxMachineNativeBridge.nativeCopy(handle, bytes, nowMillis)

    override fun navigateWould(handle: Long, addressUtf8: ByteArray, statusOut: IntArray): Boolean =
        NuxMachineNativeBridge.nativeNavigateWould(handle, addressUtf8, statusOut)

    override fun navigate(handle: Long, addressUtf8: ByteArray, nowMillis: Long, statusOut: IntArray): Boolean =
        NuxMachineNativeBridge.nativeNavigate(handle, addressUtf8, nowMillis, statusOut)

    override fun swipeWould(handle: Long, index: Int, gesture: Int, statusOut: IntArray): Int =
        NuxMachineNativeBridge.nativeSwipeWould(handle, index, gesture, statusOut)

    override fun swipe(handle: Long, index: Int, gesture: Int, nowMillis: Long, statusOut: IntArray): Int =
        NuxMachineNativeBridge.nativeSwipe(handle, index, gesture, nowMillis, statusOut)

    override fun restore(handle: Long, bytes: ByteArray): Int =
        NuxMachineNativeBridge.nativeRestore(handle, bytes)

    override fun disk(handle: Long, statusOut: IntArray): ByteArray? =
        NuxMachineNativeBridge.nativeDisk(handle, statusOut)

    override fun reached(handle: Long): Int = NuxMachineNativeBridge.nativeReached(handle)
    override fun say(handle: Long): Int = NuxMachineNativeBridge.nativeSay(handle)
    override fun reportCount(handle: Long, statusOut: IntArray): Int =
        NuxMachineNativeBridge.nativeReportCount(handle, statusOut)

    override fun reportSaid(
        handle: Long,
        index: Int,
        numberOut: LongArray,
        kindOut: IntArray,
        statusOut: IntArray,
    ): ByteArray? = NuxMachineNativeBridge.nativeReportSaid(handle, index, numberOut, kindOut, statusOut)

    override fun heldCopy(
        handle: Long,
        hasCopyOut: BooleanArray,
        recordOut: LongArray,
        generationOut: IntArray,
        hasEntryOut: BooleanArray,
        entryOut: IntArray,
    ): Int = NuxMachineNativeBridge.nativeHeldCopy(
        handle, hasCopyOut, recordOut, generationOut, hasEntryOut, entryOut,
    )

    override fun takenNumber(handle: Long, takenNumber: Long): Int =
        NuxMachineNativeBridge.nativeTakenNumber(handle, takenNumber)

    override fun askIfCurrent(handle: Long, asksOut: BooleanArray, statusOut: IntArray): ByteArray? =
        NuxMachineNativeBridge.nativeAskIfCurrent(handle, asksOut, statusOut)

    override fun answer(handle: Long, bytes: ByteArray): Int =
        NuxMachineNativeBridge.nativeAnswer(handle, bytes)

    override fun callAskCount(handle: Long, statusOut: IntArray): Int =
        NuxMachineNativeBridge.nativeCallAskCount(handle, statusOut)

    override fun callAsk(handle: Long, index: Int, idOut: LongArray, statusOut: IntArray): ByteArray? =
        NuxMachineNativeBridge.nativeCallAsk(handle, index, idOut, statusOut)

    override fun callArrivalJson(
        handle: Long,
        record: Long,
        generation: Int,
        counter: Long,
        outPair: Array<String?>,
    ): Int = NuxMachineNativeBridge.nativeCallArrivalJson(handle, record, generation, counter, outPair)

    override fun asked(
        handle: Long,
        record: Long,
        generation: Int,
        counter: Long,
        bytes: ByteArray,
        nowMillis: Long,
        answeredOut: IntArray,
    ): Int = NuxMachineNativeBridge.nativeAsked(handle, record, generation, counter, bytes, nowMillis, answeredOut)

    override fun tracks(handle: Long, statusOut: IntArray): Array<NativeMachineTrack>? =
        NuxMachineNativeBridge.nativeTracks(handle, statusOut)

    override fun readEffects(handle: Long, statusOut: IntArray): Array<NativeMachineEffect>? =
        NuxMachineNativeBridge.nativeReadEffects(handle, statusOut)

    override fun readPresented(handle: Long, statusOut: IntArray): Array<NativeMachinePresented>? =
        NuxMachineNativeBridge.nativeReadPresented(handle, statusOut)

    override fun sceneRecords(handle: Long, statusOut: IntArray): ByteArray? =
        NuxMachineNativeBridge.nativeSceneRecords(handle, statusOut)

    override fun sceneRecordsEmpty(handle: Long, statusOut: IntArray): Boolean =
        NuxMachineNativeBridge.nativeSceneRecordsEmpty(handle, statusOut)

    override fun sceneArtboard(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int =
        NuxMachineNativeBridge.nativeSceneArtboard(handle, journey, instance, statusOut)

    override fun sceneCanvas(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int =
        NuxMachineNativeBridge.nativeSceneCanvas(handle, journey, instance, statusOut)

    override fun sceneSystemBars(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int =
        NuxMachineNativeBridge.nativeSceneSystemBars(handle, journey, instance, statusOut)

    override fun sceneAssets(handle: Long, statusOut: IntArray): Array<NativeMachineSceneAsset>? =
        NuxMachineNativeBridge.nativeSceneAssets(handle, statusOut)

    override fun sceneScreenAssets(
        handle: Long,
        routeUtf8: ByteArray,
        statusOut: IntArray,
    ): IntArray? = NuxMachineNativeBridge.nativeSceneScreenAssets(handle, routeUtf8, statusOut)

    override fun sceneHoldsWrites(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Boolean =
        NuxMachineNativeBridge.nativeSceneHoldsWrites(handle, journey, instance, statusOut)

    override fun sceneAttachDriver(
        sessionHandle: Long,
        journey: Long,
        instance: Long,
        playerHandle: Long,
    ): Int = NuxMachineNativeBridge.nativeSceneAttachDriver(sessionHandle, journey, instance, playerHandle)

    override fun scenePress(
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
    ): Int = NuxMachineNativeBridge.nativeScenePress(
        handle, journey, instance, objectKind, localId, createdId,
        pathArtboards, pathLocals, rowKeyArtboards, rowKeyHosts, rowKeyBytes, nowMillis,
    )

    override fun sceneSwipe(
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
    ): Int = NuxMachineNativeBridge.nativeSceneSwipe(
        handle, journey, instance, objectKind, localId, createdId,
        pathArtboards, pathLocals, rowKeyArtboards, rowKeyHosts, rowKeyBytes, direction, nowMillis,
    )

    override fun sceneControl(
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
    ): Int = NuxMachineNativeBridge.nativeSceneControl(
        handle, journey, instance, objectKind, localId, createdId,
        pathArtboards, pathLocals, rowKeyArtboards, rowKeyHosts, rowKeyBytes, event, textUtf8, nowMillis,
    )

    override fun scenePageList(handle: Long, statusOut: IntArray): String? =
        NuxMachineNativeBridge.nativeScenePageList(handle, statusOut)

    override fun sceneRowKey(handle: Long, journey: Long, instance: Long, statusOut: IntArray): ByteArray? =
        NuxMachineNativeBridge.nativeSceneRowKey(handle, journey, instance, statusOut)

    override fun sceneRowPhase(
        handle: Long,
        journey: Long,
        instance: Long,
        phase: Int,
        heldOut: BooleanArray,
    ): Int = NuxMachineNativeBridge.nativeSceneRowPhase(handle, journey, instance, phase, heldOut)

    override fun sceneRowHalf(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int =
        NuxMachineNativeBridge.nativeSceneRowHalf(handle, journey, instance, statusOut)

    override fun sceneRowStep(
        handle: Long,
        journey: Long,
        instance: Long,
        statusOut: IntArray,
    ): NativeMachineRowStep? = NuxMachineNativeBridge.nativeSceneRowStep(handle, journey, instance, statusOut)

    override fun sceneRowBegun(handle: Long, journey: Long, instance: Long, nowMillis: Long): Int =
        NuxMachineNativeBridge.nativeSceneRowBegun(handle, journey, instance, nowMillis)

    override fun sceneRowLeft(handle: Long, journey: Long, instance: Long): Int =
        NuxMachineNativeBridge.nativeSceneRowLeft(handle, journey, instance)

    override fun sceneIslands(
        handle: Long,
        journey: Long,
        instance: Long,
        statusOut: IntArray,
    ): Array<NativeMachineIsland>? =
        NuxMachineNativeBridge.nativeSceneIslands(handle, journey, instance, statusOut)

    override fun sceneIslandState(
        handle: Long,
        journey: Long,
        instance: Long,
        index: Int,
        statusOut: IntArray,
    ): NativeMachineIslandState? =
        NuxMachineNativeBridge.nativeSceneIslandState(handle, journey, instance, index, statusOut)

    override fun sceneDrawnFields(
        handle: Long,
        journey: Long,
        instance: Long,
        statusOut: IntArray,
    ): Array<NativeMachineDrawnField>? =
        NuxMachineNativeBridge.nativeSceneDrawnFields(handle, journey, instance, statusOut)

    override fun sceneSlide(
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
    ): Int = NuxMachineNativeBridge.nativeSceneSlide(
        handle, journey, instance, objectKind, localId, createdId,
        pathArtboards, pathLocals, rowKeyArtboards, rowKeyHosts, rowKeyBytes, normalized, nowMillis,
    )

    override fun presentationBeginInteractive(
        handle: Long,
        journey: Long,
        instance: Long,
        gesture: Int,
        startedOut: BooleanArray,
    ): Int = NuxMachineNativeBridge.nativePresentationBeginInteractive(
        handle, journey, instance, gesture, startedOut,
    )

    override fun presentationScrub(
        handle: Long,
        journey: Long,
        instance: Long,
        progress: Float,
    ): Int = NuxMachineNativeBridge.nativePresentationScrub(handle, journey, instance, progress)

    override fun presentationRelease(
        handle: Long,
        journey: Long,
        instance: Long,
        commit: Boolean,
        velocity: Float,
    ): Int = NuxMachineNativeBridge.nativePresentationRelease(handle, journey, instance, commit, velocity)

    override fun presentationForceSettleInteractive(
        handle: Long,
    ): Int = NuxMachineNativeBridge.nativePresentationForceSettleInteractive(handle)

    override fun presentationBeginNativeInteractive(
        handle: Long,
        journey: Long,
        instance: Long,
    ): Int = NuxMachineNativeBridge.nativePresentationBeginNativeInteractive(handle, journey, instance)

    override fun presentationEndNativeInteractive(
        handle: Long,
        journey: Long,
        instance: Long,
    ): Int = NuxMachineNativeBridge.nativePresentationEndNativeInteractive(handle, journey, instance)

    override fun presentationSettled(
        handle: Long,
        journey: Long,
        instance: Long,
        nowMillis: Long,
    ): Int = NuxMachineNativeBridge.nativePresentationSettled(handle, journey, instance, nowMillis)

    override fun slot(
        handle: Long,
        nameUtf8: ByteArray,
        statusOut: IntArray,
    ): NativeMachineSlotValue? = NuxMachineNativeBridge.nativeSlot(handle, nameUtf8, statusOut)
}

/** Boundary-safe availability probe usable from `ai.nuxie.sdk.nux` / `ai.nuxie.sdk.core`. */
internal object NuxMachineNativeAvailability {
    val isAvailable: Boolean get() = NuxMachineNativeBridge.isAvailable
    val isSceneWriterTableComplete: Boolean get() = NuxMachineNativeBridge.isSceneWriterTableComplete
    val supportsScenePress: Boolean get() = NuxMachineNativeBridge.supportsScenePress
    val supportsSceneScreenAssets: Boolean get() = NuxMachineNativeBridge.supportsSceneScreenAssets
    val supportsPresentationSettled: Boolean get() = NuxMachineNativeBridge.supportsPresentationSettled
    val isRuntimeReady: Boolean
        get() = isAvailable && isSceneWriterTableComplete && NuxieRuntime.shared.isAvailable
}

/**
 * Native `ed25519-dalek` verification seam exposed from `ai.nuxie.sdk.runtime`
 * (API 23+ uniform native crypto without requiring JCA Ed25519). Returns `null`
 * when `libnux_machine_capi` is unavailable (e.g. pure-JVM unit tests) so callers
 * can fall back to the strict pure-Kotlin RFC 8032 verifier.
 */
internal object NuxMachineNativeCrypto {
    fun verifyEd25519StrictOrNull(
        message: ByteArray,
        signature: ByteArray,
        publicKey: ByteArray,
    ): Boolean? {
        if (!NuxMachineNativeBridge.isAvailable) return null
        return when (NuxMachineNativeBridge.nativeVerifyEd25519Strict(message, signature, publicKey)) {
            NUX_MACHINE_OK -> true
            NUX_MACHINE_SIGNATURE_INVALID,
            NUX_MACHINE_KEY_INVALID,
            NUX_MACHINE_NULL_ARGUMENT -> false
            NUX_MACHINE_JNI_UNAVAILABLE -> null
            else -> false
        }
    }

    /**
     * Returns matched pinned key index (`>= 0`) on valid signature, `-1` on invalid
     * signature / malformed envelope / key mismatch, or `null` when native verification
     * is unavailable.
     */
    fun verifyManifestSignatureOrNull(
        manifestBytes: ByteArray,
        signatureJsonBytes: ByteArray,
        keyIdsUtf8: Array<ByteArray?>,
        publicKeys32: Array<ByteArray>,
    ): Int? {
        if (!NuxMachineNativeBridge.isAvailable) return null
        val matchedOut = intArrayOf(-1)
        return when (
            NuxMachineNativeBridge.nativeVerifyManifestSignature(
                manifestBytes,
                signatureJsonBytes,
                keyIdsUtf8,
                publicKeys32,
                matchedOut,
            )
        ) {
            NUX_MACHINE_OK -> matchedOut[0].takeIf { it >= 0 } ?: -1
            NUX_MACHINE_SIGNATURE_INVALID,
            NUX_MACHINE_KEY_INVALID,
            NUX_MACHINE_NULL_ARGUMENT -> -1
            NUX_MACHINE_JNI_UNAVAILABLE -> null
            else -> -1
        }
    }
}

/** Result of `nux_machine_start_with`. */
internal sealed class NuxMachineStartOutcome {
    data class Started(val rows: List<NuxieMachineEffectRow>, val dropped: String) : NuxMachineStartOutcome()
    data class Declined(val reason: String, val isWrong: Boolean) : NuxMachineStartOutcome()
}

/**
 * Concrete [NuxMachineSession] backed by the native C ABI (`libnux_machine_capi`).
 * Confined to one thread at a time per `nux_machine.h` ownership rule 2.
 */
internal class NuxMachineNativeSession internal constructor(
    handle: Long,
    val planName: Long,
    private val api: NuxMachineNativeApi = JniNuxMachineNativeApi,
) : NuxMachineSession {

    private var handle: Long = handle
    private val toldRef = AtomicReference(NuxMachineTold())

    @Volatile
    internal var hasEnvironment: Boolean = false
        private set
    private var capturingDeliveryEffects: Boolean = false
    private val capturedDeliveryEffects = mutableListOf<NuxieMachineEffectRow>()

    override val told: NuxMachineTold
        get() = toldRef.get()

    /**
     * Runs [block] while recording only the effect rows produced by mutating
     * deliveries executed inside [block], never replaying stale rows left by an
     * earlier delivery after read-only queries (`recordOpen`, `callArrival`, etc.).
     */
    internal fun <T> captureDeliveryEffects(block: () -> T): Pair<T, List<NuxieMachineEffectRow>> {
        capturedDeliveryEffects.clear()
        capturingDeliveryEffects = true
        return try {
            val value = block()
            value to capturedDeliveryEffects.toList()
        } catch (fault: NuxMachineError.Fault) {
            if (capturedDeliveryEffects.isNotEmpty()) {
                throw NuxMachineError.Fault(
                    message = fault.message ?: "Machine faulted",
                    rows = capturedDeliveryEffects.toList() + fault.rows,
                )
            }
            throw fault
        } finally {
            capturingDeliveryEffects = false
            capturedDeliveryEffects.clear()
        }
    }

    private fun finishDeliveryStatus(status: Int, op: String): List<NuxieMachineEffectRow> {
        if (status == NUX_MACHINE_OK) {
            val rows = readEffects()
            if (capturingDeliveryEffects) {
                capturedDeliveryEffects.addAll(rows)
            }
            return rows
        }
        if (status == NUX_MACHINE_FAULTED) {
            val left = runCatching { readEffects() }.getOrElse { emptyList() }
            throw NuxMachineError.Fault("Machine faulted during $op", rows = left)
        }
        checkStatus(status, op)
        return emptyList()
    }

    private fun requireHandle(): Long {
        val current = handle
        if (current == 0L) throw NuxMachineError.Ended("Nux machine session is closed")
        return current
    }

    /** Resumes an open standalone checkpoint restored via [restore]. */
    fun resume(nowMillis: Long): Pair<Boolean, List<NuxieMachineEffectRow>> {
        val resumedOut = booleanArrayOf(false)
        val status = api.resume(requireHandle(), nowMillis, resumedOut)
        val rows = finishDeliveryStatus(status, "resume")
        return resumedOut[0] to rows
    }

    /** Lists every `resource` declared by the plan (`nux_machine_resource_count/info`). */
    fun resources(): List<NuxMachineResourceInfo> {
        val statusOut = intArrayOf(NUX_MACHINE_OK)
        val raw = api.resourceInfos(requireHandle(), statusOut)
        checkStatus(statusOut[0], "resources")
        return raw.orEmpty().map { info ->
            NuxMachineResourceInfo(
                name = info.name,
                valueKind = info.valueKind,
                optional = info.optional,
                isServer = info.place == NUX_MACHINE_PLACE_SERVER,
                hostSettable = info.hostSettable,
            )
        }
    }

    /** Sets a scalar host-supplied `resource client` (`nux_machine_set_resource`). */
    fun setResource(name: String, value: NuxMachineValue, nowMillis: Long): List<NuxieMachineEffectRow> {
        val kind: Int
        var boolVal = false
        var numVal = 0.0
        var textBytes: ByteArray? = null
        when (value) {
            is NuxMachineValue.NothingValue -> kind = NUX_MACHINE_VALUE_NONE
            is NuxMachineValue.BoolValue -> {
                kind = NUX_MACHINE_VALUE_BOOLEAN
                boolVal = value.value
            }
            is NuxMachineValue.NumberValue -> {
                kind = NUX_MACHINE_VALUE_NUMBER
                numVal = value.value
            }
            is NuxMachineValue.TextValue -> {
                kind = NUX_MACHINE_VALUE_TEXT
                textBytes = value.value.encodeToByteArray()
            }
            is NuxMachineValue.EnumValue -> {
                kind = NUX_MACHINE_VALUE_ENUM
                textBytes = value.name.encodeToByteArray()
            }
            is NuxMachineValue.DurationValue,
            is NuxMachineValue.MomentValue,
            is NuxMachineValue.ListValue,
            is NuxMachineValue.ShapeValue -> {
                throw NuxMachineError.ResourceDoesNotFit(
                    "Non-scalar resource '$name' must be set via setResourceJson",
                )
            }
        }
        val status = api.setResource(
            handle = requireHandle(),
            nameUtf8 = name.encodeToByteArray(),
            valueKind = kind,
            booleanValue = boolVal,
            numberValue = numVal,
            textUtf8 = textBytes,
            nowMillis = nowMillis,
        )
        return finishDeliveryStatus(status, "setResource")
    }

    /** Sets any host-supplied `resource client` from UTF-8 JSON (`nux_machine_set_resource_json`). */
    fun setResourceJson(name: String, json: String, nowMillis: Long): List<NuxieMachineEffectRow> {
        val status = api.setResourceJson(
            handle = requireHandle(),
            nameUtf8 = name.encodeToByteArray(),
            jsonUtf8 = json.encodeToByteArray(),
            nowMillis = nowMillis,
        )
        return finishDeliveryStatus(status, "setResourceJson")
    }

    /**
     * Reads and clears the last non-fatal refusal recorded during a driver round
     * (`nux_machine_take_round_refusal`), returning `null` when no refusal occurred.
     */
    fun takeRoundRefusal(): Int? {
        val out = intArrayOf(NUX_MACHINE_OK)
        val status = api.takeRoundRefusal(requireHandle(), out)
        checkStatus(status, "takeRoundRefusal")
        return out[0].takeIf { it != NUX_MACHINE_OK }
    }

    override fun startEvents(): Set<String> {
        val status = intArrayOf(NUX_MACHINE_OK)
        val raw = api.startEvents(requireHandle(), status)
        checkStatus(status[0], "startEvents")
        return raw.orEmpty()
            .filter {
                it.place == NUX_MACHINE_PLACE_CLIENT &&
                    it.entrySurface == NUX_MACHINE_ENTRY_SURFACE_CLIENT
            }
            .mapTo(LinkedHashSet()) { it.event }
    }

    override fun startEventServerGates(): Map<String, Boolean> {
        val status = intArrayOf(NUX_MACHINE_OK)
        val entries = api.startEvents(requireHandle(), status)
        checkStatus(status[0], "startEvents")
        val list = entries.orEmpty()
        // Any plan declaring a server-placed start entry must wait for live server currency
        // before launching locally so a client-triggered start never races an active server copy.
        val hasServerPlacedStart = list.any { it.place == NUX_MACHINE_PLACE_SERVER }
        val result = LinkedHashMap<String, Boolean>()
        for (index in list.indices) {
            val entry = list[index]
            if (entry.place == NUX_MACHINE_PLACE_CLIENT &&
                entry.entrySurface == NUX_MACHINE_ENTRY_SURFACE_CLIENT
            ) {
                val requires = if (hasServerPlacedStart || result[entry.event] == true) {
                    true
                } else {
                    startEntryRequiresServerAnswers(index)
                }
                result[entry.event] = requires
            }
        }
        return result
    }

    override fun requiresServerGateOnStart(): Boolean {
        val gates = startEventServerGates()
        // Fail closed when a plan declares no client-surface event start entries.
        return gates.isEmpty() || gates.values.any { it }
    }

    override fun requiresServerGateOnStart(event: String): Boolean {
        val gates = startEventServerGates()
        // Fail closed when no client-surface start entry matches [event].
        return gates[event] ?: true
    }

    /**
     * Returns whether the [startIndex]-th event start entry may depend on server answers
     * (`nux_machine_start_entry_requires_server_answers`). Fails closed (`true`) when
     * the runtime ABI does not export the symbol (`NUX_MACHINE_JNI_UNAVAILABLE`).
     */
    fun startEntryRequiresServerAnswers(startIndex: Int): Boolean {
        if (startIndex < 0) {
            throw NuxMachineError.Fault(
                "Nux machine startEntryRequiresServerAnswers failed with status=$NUX_MACHINE_OUT_OF_RANGE",
            )
        }
        val status = intArrayOf(NUX_MACHINE_OK)
        val requires = api.startEntryRequiresServerAnswers(requireHandle(), startIndex, status)
        if (status[0] == NUX_MACHINE_JNI_UNAVAILABLE) {
            return true
        }
        checkStatus(status[0], "startEntryRequiresServerAnswers")
        return requires
    }

    override fun supportsScreenAssetScoping(): Boolean {
        if (!api.supportsSceneScreenAssets) return false
        return runCatching { sceneRecordsEmpty() }.getOrDefault(false)
    }

    /**
     * Returns whether every server answer / server read required to start the [startIndex]-th
     * event start entry is currently satisfied (`nux_machine_start_entry_server_reads_ready`).
     * Returns `null` when the loaded runtime does not export the symbol
     * (`NUX_MACHINE_JNI_UNAVAILABLE`, e.g., `nux-android-v0.14.0`).
     */
    override fun startEntryServerReadsReady(startIndex: Int): Boolean? {
        if (startIndex < 0) {
            throw NuxMachineError.Fault(
                "Nux machine startEntryServerReadsReady failed with status=$NUX_MACHINE_OUT_OF_RANGE",
            )
        }
        val handle = requireHandle()
        if (!api.supportsStartEntryServerReadsReady) {
            return null
        }
        val status = intArrayOf(NUX_MACHINE_OK)
        val ready = api.startEntryServerReadsReady(handle, startIndex, status)
        if (status[0] == NUX_MACHINE_JNI_UNAVAILABLE) {
            return null
        }
        checkStatus(status[0], "startEntryServerReadsReady")
        return ready
    }

    override fun startEventServerReadsReady(event: String): Boolean? {
        val handle = requireHandle()
        if (!api.supportsStartEntryServerReadsReady) {
            return null
        }
        val status = intArrayOf(NUX_MACHINE_OK)
        val entries = api.startEvents(handle, status)
        checkStatus(status[0], "startEvents")
        val list = entries.orEmpty()
        var matched = false
        var allReady = true
        for (index in list.indices) {
            val entry = list[index]
            if (entry.place == NUX_MACHINE_PLACE_CLIENT &&
                entry.entrySurface == NUX_MACHINE_ENTRY_SURFACE_CLIENT &&
                entry.event == event
            ) {
                matched = true
                val ready = startEntryServerReadsReady(index) ?: return null
                if (!ready) {
                    allReady = false
                }
            }
        }
        return if (matched) allReady else null
    }

    override fun startEventServerReadsReadyMap(): Map<String, Boolean>? {
        val handle = requireHandle()
        if (!api.supportsStartEntryServerReadsReady) {
            return null
        }
        val status = intArrayOf(NUX_MACHINE_OK)
        val entries = api.startEvents(handle, status)
        checkStatus(status[0], "startEvents")
        val list = entries.orEmpty()
        val result = LinkedHashMap<String, Boolean>()
        for (index in list.indices) {
            val entry = list[index]
            if (entry.place == NUX_MACHINE_PLACE_CLIENT &&
                entry.entrySurface == NUX_MACHINE_ENTRY_SURFACE_CLIENT
            ) {
                val ready = startEntryServerReadsReady(index) ?: return null
                val previous = result[entry.event]
                result[entry.event] = if (previous == null) ready else (previous && ready)
            }
        }
        return if (result.isEmpty()) null else result
    }

    override fun startEntryClientReads(startIndex: Int): IntArray {
        if (startIndex < 0) {
            throw NuxMachineError.Fault("Nux machine startEntryClientReads failed with status=$NUX_MACHINE_OUT_OF_RANGE")
        }
        val status = intArrayOf(NUX_MACHINE_OK)
        val raw = api.startEntryClientReads(requireHandle(), startIndex, status)
        checkStatus(status[0], "startEntryClientReads")
        return raw?.copyOf() ?: IntArray(0)
    }

    fun startEntrySurface(startIndex: Int): Int {
        if (startIndex < 0) {
            throw NuxMachineError.Fault("Nux machine startEntrySurface failed with status=$NUX_MACHINE_OUT_OF_RANGE")
        }
        val status = intArrayOf(NUX_MACHINE_OK)
        val surface = api.startEntrySurface(requireHandle(), startIndex, status)
        checkStatus(status[0], "startEntrySurface")
        return surface
    }

    /**
     * Collects deduplicated client `wait_reads` across all client-placed start entries
     * matching [event], preserving plan order (`UNIV-6488`).
     */
    fun startClientReadIdsForEvent(event: String): IntArray {
        val status = intArrayOf(NUX_MACHINE_OK)
        val raw = api.startEvents(requireHandle(), status)
        checkStatus(status[0], "startEvents")
        val entries = raw ?: return IntArray(0)
        val collected = LinkedHashSet<Int>()
        for (index in entries.indices) {
            val entry = entries[index]
            if (entry.place == NUX_MACHINE_PLACE_CLIENT &&
                entry.entrySurface == NUX_MACHINE_ENTRY_SURFACE_CLIENT &&
                entry.event == event
            ) {
                for (readId in startEntryClientReads(index)) {
                    collected.add(readId)
                }
            }
        }
        return collected.toIntArray()
    }

    override fun recordOpen(): Boolean {
        val status = intArrayOf(NUX_MACHINE_OK)
        val open = api.recordOpen(requireHandle(), status)
        checkStatus(status[0], "recordOpen")
        return open
    }

    /** Whether this session is currently waiting for a hosted `surface="web"` session to return. */
    fun isWaitingWebSurface(): Boolean {
        val status = intArrayOf(NUX_MACHINE_OK)
        val waiting = api.isWaitingWebSurface(requireHandle(), status)
        checkStatus(status[0], "isWaitingWebSurface")
        return waiting
    }

    /**
     * Delivers a completed web surface return to the waiting native session. Returns `null`
     * without faulting the session when rejected (`VALUE_NOT_CARRIED` or `NO_RECORD`).
     */
    fun webSurfaceResume(
        route: String,
        params: List<String>,
        stateJson: String,
        returnMode: WebReturnMode,
        nowMillis: Long,
    ): List<NuxieMachineEffectRow>? {
        val modeCode = when (returnMode) {
            WebReturnMode.PUSH -> NUX_MACHINE_WEB_RETURN_PUSH
            WebReturnMode.REPLACE -> NUX_MACHINE_WEB_RETURN_REPLACE
            WebReturnMode.GO -> NUX_MACHINE_WEB_RETURN_GO
        }
        val status = api.webSurfaceResume(
            handle = requireHandle(),
            routeUtf8 = route.encodeToByteArray(),
            paramsUtf8 = Array(params.size) { params[it].encodeToByteArray() },
            stateJsonUtf8 = stateJson.encodeToByteArray(),
            mode = modeCode,
            nowMillis = nowMillis,
        )
        if (status == NUX_MACHINE_NO_RECORD || status == NUX_MACHINE_VALUE_NOT_CARRIED) {
            return null
        }
        return finishDeliveryStatus(status, "webSurfaceResume")
    }

    /**
     * Cancels a waiting hosted `surface="web"` handoff and rolls back the transition step.
     * Returns `null` when no record is waiting (`NO_RECORD` or `VALUE_NOT_CARRIED`).
     */
    fun webSurfaceCancel(nowMillis: Long): List<NuxieMachineEffectRow>? {
        val status = api.webSurfaceCancel(requireHandle(), nowMillis)
        if (status == NUX_MACHINE_NO_RECORD || status == NUX_MACHINE_VALUE_NOT_CARRIED) {
            return null
        }
        return finishDeliveryStatus(status, "webSurfaceCancel")
    }

    override fun restore(bytes: ByteArray) {
        checkStatus(api.restore(requireHandle(), bytes), "restore")
    }

    override fun disk(): ByteArray {
        val status = intArrayOf(NUX_MACHINE_OK)
        val bytes = api.disk(requireHandle(), status)
        checkStatus(status[0], "disk")
        return bytes ?: ByteArray(0)
    }

    override fun setClock(clock: NuxClock, nowMillis: Long) {
        setClockWithEffects(clock, nowMillis)
    }

    internal fun setClockWithEffects(clock: NuxClock, nowMillis: Long): List<NuxieMachineEffectRow> {
        val callback = object : NativeMachineClockCallback {
            override fun nextTimeOfDay(afterMillis: Long, hour: Int, minute: Int): Long =
                clock.next(afterMillis, hour, minute) ?: Long.MIN_VALUE
        }
        return finishDeliveryStatus(api.setClock(requireHandle(), callback, nowMillis), "setClock")
    }

    override fun setOnline(online: Boolean, nowMillis: Long) {
        setOnlineWithEffects(online, nowMillis)
    }

    internal fun setOnlineWithEffects(online: Boolean, nowMillis: Long): List<NuxieMachineEffectRow> {
        val rows = finishDeliveryStatus(api.setOnline(requireHandle(), online, nowMillis), "setOnline")
        updateTold { it.copy(online = online) }
        return rows
    }

    override fun setClear(clear: Boolean, nowMillis: Long) {
        setClearWithEffects(clear, nowMillis)
    }

    internal fun setClearWithEffects(clear: Boolean, nowMillis: Long): List<NuxieMachineEffectRow> {
        val rows = finishDeliveryStatus(api.setClear(requireHandle(), clear, nowMillis), "setClear")
        updateTold { it.copy(clear = clear) }
        return rows
    }

    override fun setPresence(here: Boolean, nowMillis: Long) {
        setPresenceWithEffects(here, nowMillis)
    }

    internal fun setPresenceWithEffects(here: Boolean, nowMillis: Long): List<NuxieMachineEffectRow> {
        val rows = finishDeliveryStatus(api.setPresence(requireHandle(), here, nowMillis), "setPresence")
        updateTold { it.copy(here = here) }
        return rows
    }

    override fun setEnvironment(environment: NuxMachineEnvironment, nowMillis: Long) {
        setEnvironmentWithEffects(environment, nowMillis)
    }

    internal fun setEnvironmentWithEffects(
        environment: NuxMachineEnvironment,
        nowMillis: Long,
    ): List<NuxieMachineEffectRow> {
        val status = api.setEnvironment(
            handle = requireHandle(),
            dark = environment.dark,
            platformControls = environment.platformControls,
            textSize = environment.textSize,
            styleSizes = environment.styleSizes.toDoubleArray(),
            styleWeights = environment.styleWeights.toDoubleArray(),
            reduceMotion = environment.reduceMotion,
            localeUtf8 = environment.locale.encodeToByteArray(),
            platformUtf8 = environment.platform.encodeToByteArray(),
            supportsHaptics = environment.supportsHaptics,
            nowMillis = nowMillis,
        )
        val rows = finishDeliveryStatus(status, "setEnvironment")
        hasEnvironment = true
        return rows
    }

    fun setPlace(instance: Long, place: NuxMachineScreenPlace, nowMillis: Long): List<NuxieMachineEffectRow> {
        val status = api.setPlace(
            handle = requireHandle(),
            instance = instance,
            insetTop = place.insetTop.toDouble(),
            insetRight = place.insetRight.toDouble(),
            insetBottom = place.insetBottom.toDouble(),
            insetLeft = place.insetLeft.toDouble(),
            width = place.width.toDouble(),
            height = place.height.toDouble(),
            nowMillis = nowMillis,
        )
        return finishDeliveryStatus(status, "setPlace")
    }

    fun setNow(nowMillis: Long) {
        checkStatus(api.setNow(requireHandle(), nowMillis), "setNow")
    }

    fun startWith(
        event: String,
        values: Map<String, NuxEventValue>,
        nowMillis: Long,
    ): NuxMachineStartOutcome {
        val entries = values.entries.toList()
        val namesUtf8 = Array(entries.size) { entries[it].key.encodeToByteArray() }
        val kinds = IntArray(entries.size)
        val bools = BooleanArray(entries.size)
        val numbers = DoubleArray(entries.size)
        val textsUtf8 = Array(entries.size) { ByteArray(0) }
        for (i in entries.indices) {
            when (val v = entries[i].value) {
                NuxEventValue.NothingValue -> {
                    kinds[i] = NUX_MACHINE_VALUE_NONE
                }
                is NuxEventValue.BoolValue -> {
                    kinds[i] = NUX_MACHINE_VALUE_BOOLEAN
                    bools[i] = v.value
                }
                is NuxEventValue.NumberValue -> {
                    kinds[i] = NUX_MACHINE_VALUE_NUMBER
                    numbers[i] = v.value
                }
                is NuxEventValue.TextValue -> {
                    kinds[i] = NUX_MACHINE_VALUE_TEXT
                    textsUtf8[i] = v.value.encodeToByteArray()
                }
            }
        }
        val declinedOut = arrayOfNulls<String>(1)
        val droppedOut = arrayOfNulls<String>(1)
        val status = api.startWith(
            handle = requireHandle(),
            eventUtf8 = event.encodeToByteArray(),
            namesUtf8 = namesUtf8,
            kinds = kinds,
            bools = bools,
            numbers = numbers,
            textsUtf8 = textsUtf8,
            nowMillis = nowMillis,
            declinedOut = declinedOut,
            droppedOut = droppedOut,
        )
        if (status == NUX_MACHINE_DECLINED) {
            val reasonStatus = intArrayOf(NUX_MACHINE_OK)
            val reasonCode = api.declinedReason(requireHandle(), reasonStatus)
            val isWrong = reasonStatus[0] == NUX_MACHINE_OK && reasonCode >= NUX_MACHINE_DECLINED_WRONG
            return NuxMachineStartOutcome.Declined(
                reason = declinedOut[0].orEmpty(),
                isWrong = isWrong,
            )
        }
        val rows = finishDeliveryStatus(status, "startWith")
        return NuxMachineStartOutcome.Started(
            rows = rows,
            dropped = droppedOut[0].orEmpty(),
        )
    }

    fun copy(bytes: ByteArray, nowMillis: Long): List<NuxieMachineEffectRow> =
        finishDeliveryStatus(api.copy(requireHandle(), bytes, nowMillis), "copy")

    fun wake(nowMillis: Long): List<NuxieMachineEffectRow> =
        finishDeliveryStatus(api.wake(requireHandle(), nowMillis), "wake")

    fun closed(instance: Long, nowMillis: Long): List<NuxieMachineEffectRow> =
        finishDeliveryStatus(api.closed(requireHandle(), instance, nowMillis), "closed")

    fun hostFault(fault: NuxMachineHostFault): List<NuxieMachineEffectRow> {
        val code = when (fault) {
            NuxMachineHostFault.FIRST_FRAME_DEADLINE -> NUX_MACHINE_HOST_FAULT_FIRST_FRAME_DEADLINE
            NuxMachineHostFault.ENGINE_DEADLINE -> NUX_MACHINE_HOST_FAULT_ENGINE_DEADLINE
        }
        var status = api.hostFault(requireHandle(), code)
        if (status == NUX_MACHINE_HOST_FAULT_DOES_NOT_FIT &&
            fault == NuxMachineHostFault.ENGINE_DEADLINE
        ) {
            status = api.hostFault(requireHandle(), NUX_MACHINE_HOST_FAULT_FIRST_FRAME_DEADLINE)
        }
        return finishDeliveryStatus(status, "hostFault")
    }

    fun reply(call: NuxMachineCallID, reply: NuxMachineReply, nowMillis: Long): List<NuxieMachineEffectRow> {
        val status = when (reply) {
            is NuxMachineReply.Failure -> api.reply(
                handle = requireHandle(),
                record = call.record,
                generation = call.generation,
                counter = call.counter,
                kinds = IntArray(0),
                bools = BooleanArray(0),
                numbers = DoubleArray(0),
                textsUtf8 = emptyArray(),
                hasFailure = true,
                failureCode = when (reply.failure.code) {
                    NuxMachineFailure.Code.OFFLINE -> NUX_MACHINE_FAILURE_OFFLINE
                    NuxMachineFailure.Code.TIMEOUT -> NUX_MACHINE_FAILURE_TIMEOUT
                    NuxMachineFailure.Code.REFUSED -> NUX_MACHINE_FAILURE_REFUSED
                    NuxMachineFailure.Code.SHAPE -> NUX_MACHINE_FAILURE_SHAPE
                    NuxMachineFailure.Code.ERROR -> NUX_MACHINE_FAILURE_ERROR
                },
                failureReasonUtf8 = reply.failure.reason.encodeToByteArray(),
                failureMessageUtf8 = reply.failure.message.encodeToByteArray(),
                nowMillis = nowMillis,
            )
            is NuxMachineReply.Purchase -> {
                sendValueReply(call, listOf(NuxMachineValue.EnumValue(reply.status.wireValue)), nowMillis)
            }
            is NuxMachineReply.Answer -> sendValueReply(call, reply.fields, nowMillis)
        }
        return finishDeliveryStatus(status, "reply")
    }

    private fun sendValueReply(
        call: NuxMachineCallID,
        fields: List<NuxMachineValue>,
        nowMillis: Long,
    ): Int {
        val kinds = IntArray(fields.size)
        val bools = BooleanArray(fields.size)
        val numbers = DoubleArray(fields.size)
        val texts = Array(fields.size) { ByteArray(0) }
        for (i in fields.indices) {
            when (val f = fields[i]) {
                is NuxMachineValue.NothingValue -> kinds[i] = NUX_MACHINE_VALUE_NONE
                is NuxMachineValue.BoolValue -> {
                    kinds[i] = NUX_MACHINE_VALUE_BOOLEAN
                    bools[i] = f.value
                }
                is NuxMachineValue.NumberValue -> {
                    kinds[i] = NUX_MACHINE_VALUE_NUMBER
                    numbers[i] = f.value
                }
                is NuxMachineValue.TextValue -> {
                    kinds[i] = NUX_MACHINE_VALUE_TEXT
                    texts[i] = f.value.encodeToByteArray()
                }
                is NuxMachineValue.EnumValue -> {
                    kinds[i] = NUX_MACHINE_VALUE_ENUM
                    texts[i] = f.name.encodeToByteArray()
                }
                is NuxMachineValue.DurationValue -> {
                    kinds[i] = NUX_MACHINE_VALUE_NUMBER
                    numbers[i] = f.milliseconds.toDouble()
                }
                is NuxMachineValue.MomentValue -> {
                    kinds[i] = NUX_MACHINE_VALUE_NUMBER
                    numbers[i] = f.milliseconds.toDouble()
                }
                is NuxMachineValue.ListValue,
                is NuxMachineValue.ShapeValue -> kinds[i] = NUX_MACHINE_VALUE_NONE
            }
        }
        return api.reply(
            handle = requireHandle(),
            record = call.record,
            generation = call.generation,
            counter = call.counter,
            kinds = kinds,
            bools = bools,
            numbers = numbers,
            textsUtf8 = texts,
            hasFailure = false,
            failureCode = 0,
            failureReasonUtf8 = null,
            failureMessageUtf8 = null,
            nowMillis = nowMillis,
        )
    }

    fun swipeWould(index: Int, gesture: NuxMachineSwipeGesture): NuxMachineSwipeWould {
        val status = intArrayOf(NUX_MACHINE_OK)
        val raw = api.swipeWould(requireHandle(), index, gesture.nativeValue(), status)
        checkStatus(status[0], "swipeWould")
        return raw.toSwipeWouldOrNull() ?: NuxMachineSwipeWould.STAYS
    }

    fun swipe(index: Int, gesture: NuxMachineSwipeGesture, nowMillis: Long): Pair<NuxMachineSwipeWould, List<NuxieMachineEffectRow>> {
        val status = intArrayOf(NUX_MACHINE_OK)
        val raw = api.swipe(requireHandle(), index, gesture.nativeValue(), nowMillis, status)
        val would = raw.toSwipeWouldOrNull() ?: NuxMachineSwipeWould.STAYS
        if (status[0] == NUX_MACHINE_OK && would == NuxMachineSwipeWould.STAYS) {
            return would to emptyList()
        }
        val rows = finishDeliveryStatus(status[0], "swipe")
        return would to rows
    }

    fun navigateWould(address: String): Boolean {
        val status = intArrayOf(NUX_MACHINE_OK)
        val takes = api.navigateWould(requireHandle(), address.encodeToByteArray(), status)
        checkStatus(status[0], "navigateWould")
        return takes
    }

    fun navigate(address: String, nowMillis: Long): Pair<Boolean, List<NuxieMachineEffectRow>> {
        val status = intArrayOf(NUX_MACHINE_OK)
        val taken = api.navigate(requireHandle(), address.encodeToByteArray(), nowMillis, status)
        if (status[0] == NUX_MACHINE_OK && !taken) {
            return false to emptyList()
        }
        val rows = finishDeliveryStatus(status[0], "navigate")
        return taken to rows
    }

    override fun askIfCurrent(): ByteArray? {
        val asksOut = booleanArrayOf(false)
        val status = intArrayOf(NUX_MACHINE_OK)
        val bytes = api.askIfCurrent(requireHandle(), asksOut, status)
        checkStatus(status[0], "askIfCurrent")
        return if (asksOut[0]) bytes ?: ByteArray(0) else null
    }

    override fun answer(bytes: ByteArray) {
        finishDeliveryStatus(api.answer(requireHandle(), bytes), "answer")
    }

    override fun reached() {
        checkStatus(api.reached(requireHandle()), "reached")
    }

    override fun say() {
        checkStatus(api.say(requireHandle()), "say")
    }

    override fun reportSaids(): List<NuxMachineReportSaid> {
        val status = intArrayOf(NUX_MACHINE_OK)
        val count = api.reportCount(requireHandle(), status)
        checkStatus(status[0], "reportCount")
        val out = ArrayList<NuxMachineReportSaid>(count)
        val numberOut = LongArray(1)
        val kindOut = IntArray(1)
        for (i in 0 until count) {
            val bytes = api.reportSaid(requireHandle(), i, numberOut, kindOut, status)
            checkStatus(status[0], "reportSaid")
            val kind = NuxMachineSaidKind.fromCKind(kindOut[0])
                ?: throw NuxMachineError.Fault("Unknown Nux machine said kind: ${kindOut[0]}")
            out.add(
                NuxMachineReportSaid(
                    number = numberOut[0].toULong(),
                    kind = kind,
                    bytes = bytes ?: ByteArray(0),
                ),
            )
        }
        return out
    }

    override fun heldCopy(): NuxMachineHeldCopy? {
        val hasCopyOut = booleanArrayOf(false)
        val recordOut = LongArray(1)
        val generationOut = IntArray(1)
        val hasEntryOut = booleanArrayOf(false)
        val entryOut = IntArray(1)
        val status = api.heldCopy(
            requireHandle(),
            hasCopyOut,
            recordOut,
            generationOut,
            hasEntryOut,
            entryOut,
        )
        checkStatus(status, "heldCopy")
        if (!hasCopyOut[0]) return null
        return NuxMachineHeldCopy(
            id = recordOut[0].toULong(),
            generation = generationOut[0].toUInt(),
            entry = if (hasEntryOut[0]) entryOut[0].toUInt() else null,
        )
    }

    override fun taken(through: ULong) {
        finishDeliveryStatus(api.takenNumber(requireHandle(), through.toLong()), "taken")
    }

    override fun callAsks(): List<NuxMachineCallAsk> {
        val status = intArrayOf(NUX_MACHINE_OK)
        val count = api.callAskCount(requireHandle(), status)
        checkStatus(status[0], "callAskCount")
        val out = ArrayList<NuxMachineCallAsk>(count)
        val idOut = LongArray(3)
        for (i in 0 until count) {
            val bytes = api.callAsk(requireHandle(), i, idOut, status)
            checkStatus(status[0], "callAsk")
            val callId = NuxMachineCallID(
                record = idOut[0],
                generation = idOut[1].toInt(),
                counter = idOut[2],
            )
            out.add(NuxMachineCallAsk(callId, bytes ?: ByteArray(0)))
        }
        return out
    }

    override fun callArrivalJson(call: NuxMachineCallID): NuxMachineCallArrivalJson {
        val outPair = arrayOfNulls<String>(2)
        val status = api.callArrivalJson(
            requireHandle(),
            call.record,
            call.generation,
            call.counter,
            outPair,
        )
        checkStatus(status, "callArrivalJson")
        return NuxMachineCallArrivalJson(
            send = outPair[0].orEmpty(),
            argumentsJson = outPair[1] ?: "{}",
        )
    }

    override fun asked(call: NuxMachineCallID, answer: ByteArray, nowMillis: Long): NuxMachineAskedResult {
        val answeredOut = intArrayOf(0)
        val status = api.asked(
            handle = requireHandle(),
            record = call.record,
            generation = call.generation,
            counter = call.counter,
            bytes = answer,
            nowMillis = nowMillis,
            answeredOut = answeredOut,
        )
        if (status == NUX_MACHINE_UNKNOWN_CALL) return NuxMachineAskedResult.UNKNOWN
        val result = when (answeredOut[0]) {
            NUX_MACHINE_ASKED_REPLIED -> NuxMachineAskedResult.REPLIED
            NUX_MACHINE_ASKED_WAITS -> NuxMachineAskedResult.WAITS
            NUX_MACHINE_ASKED_OFFLINE -> NuxMachineAskedResult.OFFLINE
            else -> NuxMachineAskedResult.UNKNOWN
        }
        if (status == NUX_MACHINE_OK &&
            (result == NuxMachineAskedResult.WAITS || result == NuxMachineAskedResult.OFFLINE)
        ) {
            return result
        }
        finishDeliveryStatus(status, "asked")
        return result
    }

    override fun replyOffline(call: NuxMachineCallID, nowMillis: Long) {
        val status = api.reply(
            handle = requireHandle(),
            record = call.record,
            generation = call.generation,
            counter = call.counter,
            kinds = IntArray(0),
            bools = BooleanArray(0),
            numbers = DoubleArray(0),
            textsUtf8 = emptyArray(),
            hasFailure = true,
            failureCode = NUX_MACHINE_FAILURE_OFFLINE,
            failureReasonUtf8 = "offline".encodeToByteArray(),
            failureMessageUtf8 = "offline".encodeToByteArray(),
            nowMillis = nowMillis,
        )
        if (status == NUX_MACHINE_UNKNOWN_CALL) return
        finishDeliveryStatus(status, "replyOffline")
    }

    override fun hostFault(nowMillis: Long) {
        hostFault(NuxMachineHostFault.FIRST_FRAME_DEADLINE, nowMillis)
    }

    override fun hostFault(fault: NuxMachineHostFault, nowMillis: Long) {
        val code = when (fault) {
            NuxMachineHostFault.FIRST_FRAME_DEADLINE -> NUX_MACHINE_HOST_FAULT_FIRST_FRAME_DEADLINE
            NuxMachineHostFault.ENGINE_DEADLINE -> NUX_MACHINE_HOST_FAULT_ENGINE_DEADLINE
        }
        var status = api.hostFault(requireHandle(), code)
        if (status == NUX_MACHINE_HOST_FAULT_DOES_NOT_FIT &&
            fault == NuxMachineHostFault.ENGINE_DEADLINE
        ) {
            status = api.hostFault(requireHandle(), NUX_MACHINE_HOST_FAULT_FIRST_FRAME_DEADLINE)
        }
        if (status == NUX_MACHINE_NO_RECORD || status == NUX_MACHINE_ENDED) return
        finishDeliveryStatus(status, "hostFault")
    }

    override fun tracks(): List<NuxMachineTrack> {
        val status = intArrayOf(NUX_MACHINE_OK)
        val raw = api.tracks(requireHandle(), status)
        checkStatus(status[0], "tracks")
        return raw.orEmpty().map {
            NuxMachineTrack(
                name = it.name,
                properties = it.properties,
                record = it.record,
                generation = it.generation.toLong() and 0xFFFF_FFFFL,
                counter = it.counter,
                atMillis = it.atMillis,
            )
        }
    }

    fun readEffects(): List<NuxieMachineEffectRow> {
        val status = intArrayOf(NUX_MACHINE_OK)
        val raw = api.readEffects(requireHandle(), status)
        checkStatus(status[0], "readEffects")
        return raw.orEmpty().mapNotNull { it.toEffectRow() }
    }

    fun readPresented(): List<NuxMachinePresented> {
        val status = intArrayOf(NUX_MACHINE_OK)
        val raw = api.readPresented(requireHandle(), status)
        checkStatus(status[0], "readPresented")
        return raw.orEmpty().map { item ->
            val presented = item.toPresented()
            presented.copy(systemBars = sceneSystemBars(presented.shown))
        }
    }

    fun sceneRecords(): ByteArray {
        val status = intArrayOf(NUX_MACHINE_OK)
        val bytes = api.sceneRecords(requireHandle(), status)
        checkStatus(status[0], "sceneRecords")
        return bytes ?: ByteArray(0)
    }

    fun sceneRecordsEmpty(): Boolean {
        val status = intArrayOf(NUX_MACHINE_OK)
        val empty = api.sceneRecordsEmpty(requireHandle(), status)
        checkStatus(status[0], "sceneRecordsEmpty")
        return empty
    }

    fun sceneArtboard(shown: NuxMachineShown): Int {
        val status = intArrayOf(NUX_MACHINE_OK)
        val index = api.sceneArtboard(requireHandle(), shown.journey, shown.instance, status)
        checkStatus(status[0], "sceneArtboard")
        return index
    }

    fun sceneCanvas(shown: NuxMachineShown): Int {
        val status = intArrayOf(NUX_MACHINE_OK)
        val argb = api.sceneCanvas(requireHandle(), shown.journey, shown.instance, status)
        if (status[0] == NUX_MACHINE_UNKNOWN_INSTANCE) return 0
        checkStatus(status[0], "sceneCanvas")
        return argb
    }

    fun sceneSystemBars(shown: NuxMachineShown): NuxMachineSystemBars? {
        val status = intArrayOf(NUX_MACHINE_OK)
        val mask = api.sceneSystemBars(requireHandle(), shown.journey, shown.instance, status)
        if (status[0] == NUX_MACHINE_JNI_UNAVAILABLE ||
            status[0] == NUX_MACHINE_UNKNOWN_INSTANCE ||
            status[0] != NUX_MACHINE_OK ||
            mask < 0
        ) {
            return null
        }
        return NuxMachineSystemBars(
            statusLightInk = (mask and 1) != 0,
            statusVisible = (mask and 2) != 0,
            homeLightInk = (mask and 4) != 0,
            homeAutoHide = (mask and 8) != 0,
        )
    }

    fun sceneAssets(): List<NuxieMachineSceneAsset> {
        val status = intArrayOf(NUX_MACHINE_OK)
        val raw = api.sceneAssets(requireHandle(), status)
        checkStatus(status[0], "sceneAssets")
        return raw.orEmpty().mapIndexedNotNull { ordinal, item ->
            when (item.kind) {
                NUX_MACHINE_ASSET_PICTURE -> NuxieMachineSceneAsset.Picture(
                    ordinal = ordinal,
                    path = item.path.orEmpty(),
                    width = item.width,
                    height = item.height,
                )
                NUX_MACHINE_ASSET_FONT -> NuxieMachineSceneAsset.Font(ordinal, item.path.orEmpty())
                NUX_MACHINE_ASSET_PLATFORM_FONT -> NuxieMachineSceneAsset.PlatformFont(ordinal, italic = false)
                NUX_MACHINE_ASSET_PLATFORM_FONT_ITALIC -> NuxieMachineSceneAsset.PlatformFont(ordinal, italic = true)
                NUX_MACHINE_ASSET_VIDEO -> NuxieMachineSceneAsset.Video(ordinal, item.path.orEmpty())
                NUX_MACHINE_ASSET_SCRIPT -> NuxieMachineSceneAsset.Script(ordinal, item.path.orEmpty())
                NUX_MACHINE_ASSET_SHADER -> NuxieMachineSceneAsset.Shader(ordinal, item.path.orEmpty())
                NUX_MACHINE_ASSET_MODEL3D -> NuxieMachineSceneAsset.Model3d(ordinal, item.path.orEmpty())
                NUX_MACHINE_ASSET_AUDIO -> NuxieMachineSceneAsset.Audio(ordinal, item.path.orEmpty())
                else -> null
            }
        }
    }

    /**
     * Returns sorted, deduplicated original global asset ordinals (`0 until sceneAssets().size`)
     * required by [route] (including routes reachable via `Presentation::in_scene()` transitions:
     * `fade`, `none`, and `custom`), via `nux_machine_scene_screen_assets`.
     */
    fun sceneScreenAssets(route: String): IntArray {
        val status = intArrayOf(NUX_MACHINE_OK)
        val raw = api.sceneScreenAssets(requireHandle(), route.encodeToByteArray(), status)
        checkStatus(status[0], "sceneScreenAssets")
        return raw?.copyOf() ?: IntArray(0)
    }

    fun sceneHoldsWrites(shown: NuxMachineShown): Boolean {
        val status = intArrayOf(NUX_MACHINE_OK)
        val holds = api.sceneHoldsWrites(requireHandle(), shown.journey, shown.instance, status)
        if (status[0] == NUX_MACHINE_UNKNOWN_INSTANCE || status[0] == NUX_MACHINE_IN_A_PAGE) return false
        checkStatus(status[0], "sceneHoldsWrites")
        return holds
    }

    fun attachSceneDriver(shown: NuxMachineShown, player: NuxieRuntimePlayer) {
        val status = api.sceneAttachDriver(
            sessionHandle = requireHandle(),
            journey = shown.journey,
            instance = shown.instance,
            playerHandle = player.requireHandle(),
        )
        checkStatus(status, "attachSceneDriver")
    }

    /** Delivers a tap press from `nux_player_step_result_press` (`nux_machine_scene_press`, UNIV-8200). */
    fun scenePress(
        shown: NuxMachineShown,
        sceneObject: NuxieSceneObject,
        nowMillis: Long,
    ): List<NuxieMachineEffectRow> {
        val status = api.scenePress(
            handle = requireHandle(),
            journey = shown.journey,
            instance = shown.instance,
            objectKind = sceneObject.objectKind,
            localId = sceneObject.localId,
            createdId = sceneObject.createdId,
            pathArtboards = IntArray(sceneObject.path.size) { sceneObject.path[it].artboardGlobalId },
            pathLocals = LongArray(sceneObject.path.size) { sceneObject.path[it].localId },
            rowKeyArtboards = IntArray(sceneObject.rowKeys.size) { sceneObject.rowKeys[it].artboardGlobalId },
            rowKeyHosts = LongArray(sceneObject.rowKeys.size) { sceneObject.rowKeys[it].hostLocalId },
            rowKeyBytes = Array(sceneObject.rowKeys.size) { sceneObject.rowKeys[it].key },
            nowMillis = nowMillis,
        )
        if (status == NUX_MACHINE_UNKNOWN_INSTANCE) return emptyList()
        return finishDeliveryStatus(status, "scenePress")
    }

    /** Delivers a committed DragSource swipe from `nux_player_step_result_swipe` (`nux_machine_scene_swipe`). */
    fun sceneSwipe(
        shown: NuxMachineShown,
        sceneObject: NuxieSceneObject,
        direction: NuxiePlayerSwipeDirection,
        nowMillis: Long,
    ): List<NuxieMachineEffectRow> {
        val status = api.sceneSwipe(
            handle = requireHandle(),
            journey = shown.journey,
            instance = shown.instance,
            objectKind = sceneObject.objectKind,
            localId = sceneObject.localId,
            createdId = sceneObject.createdId,
            pathArtboards = IntArray(sceneObject.path.size) { sceneObject.path[it].artboardGlobalId },
            pathLocals = LongArray(sceneObject.path.size) { sceneObject.path[it].localId },
            rowKeyArtboards = IntArray(sceneObject.rowKeys.size) { sceneObject.rowKeys[it].artboardGlobalId },
            rowKeyHosts = LongArray(sceneObject.rowKeys.size) { sceneObject.rowKeys[it].hostLocalId },
            rowKeyBytes = Array(sceneObject.rowKeys.size) { sceneObject.rowKeys[it].key },
            direction = direction.nativeValue,
            nowMillis = nowMillis,
        )
        if (status == NUX_MACHINE_UNKNOWN_INSTANCE) return emptyList()
        return finishDeliveryStatus(status, "sceneSwipe")
    }

    /** Delivers a slider track tap/drag (`nux_machine_scene_slide`). */
    fun sceneSlide(
        shown: NuxMachineShown,
        sceneObject: NuxieSceneObject,
        normalized: Double,
        nowMillis: Long,
    ): List<NuxieMachineEffectRow> {
        val safeNormalized = if (normalized.isFinite()) normalized.coerceIn(0.0, 1.0) else 0.0
        val status = api.sceneSlide(
            handle = requireHandle(),
            journey = shown.journey,
            instance = shown.instance,
            objectKind = sceneObject.objectKind,
            localId = sceneObject.localId,
            createdId = sceneObject.createdId,
            pathArtboards = IntArray(sceneObject.path.size) { sceneObject.path[it].artboardGlobalId },
            pathLocals = LongArray(sceneObject.path.size) { sceneObject.path[it].localId },
            rowKeyArtboards = IntArray(sceneObject.rowKeys.size) { sceneObject.rowKeys[it].artboardGlobalId },
            rowKeyHosts = LongArray(sceneObject.rowKeys.size) { sceneObject.rowKeys[it].hostLocalId },
            rowKeyBytes = Array(sceneObject.rowKeys.size) { sceneObject.rowKeys[it].key },
            normalized = safeNormalized,
            nowMillis = nowMillis,
        )
        if (status == NUX_MACHINE_UNKNOWN_INSTANCE || status == NUX_MACHINE_JNI_UNAVAILABLE) {
            return emptyList()
        }
        return finishDeliveryStatus(status, "sceneSlide")
    }

    /**
     * Delivers a native control act to the machine session. Returns `null`
     * when the presentation is gone (`NUX_MACHINE_UNKNOWN_INSTANCE`) or the target
     * is no longer an island (`NUX_MACHINE_NOT_AN_ISLAND`) so callers drop stale
     * acts without faulting the session.
     */
    fun sceneControl(
        shown: NuxMachineShown,
        field: NuxieSceneObject,
        event: NuxMachineControlEvent,
        text: String?,
        nowMillis: Long,
    ): List<NuxieMachineEffectRow>? {
        val eventCode = when (event) {
            NuxMachineControlEvent.CHANGE -> NUX_MACHINE_CONTROL_CHANGE
            NuxMachineControlEvent.SUBMIT -> NUX_MACHINE_CONTROL_SUBMIT
            NuxMachineControlEvent.PRESS -> NUX_MACHINE_CONTROL_PRESS
            NuxMachineControlEvent.TOGGLE -> NUX_MACHINE_CONTROL_TOGGLE
            NuxMachineControlEvent.SLIDE -> NUX_MACHINE_CONTROL_SLIDE
            NuxMachineControlEvent.SELECT -> NUX_MACHINE_CONTROL_SELECT
            NuxMachineControlEvent.BLUR -> NUX_MACHINE_CONTROL_BLUR
        }
        val textBytes = when (event) {
            NuxMachineControlEvent.CHANGE,
            NuxMachineControlEvent.TOGGLE,
            NuxMachineControlEvent.SLIDE,
            NuxMachineControlEvent.SELECT,
            -> (text ?: "").encodeToByteArray()
            NuxMachineControlEvent.SUBMIT,
            NuxMachineControlEvent.PRESS,
            NuxMachineControlEvent.BLUR,
            -> ByteArray(0)
        }
        val status = api.sceneControl(
            handle = requireHandle(),
            journey = shown.journey,
            instance = shown.instance,
            objectKind = field.objectKind,
            localId = field.localId,
            createdId = field.createdId,
            pathArtboards = IntArray(field.path.size) { field.path[it].artboardGlobalId },
            pathLocals = LongArray(field.path.size) { field.path[it].localId },
            rowKeyArtboards = IntArray(field.rowKeys.size) { field.rowKeys[it].artboardGlobalId },
            rowKeyHosts = LongArray(field.rowKeys.size) { field.rowKeys[it].hostLocalId },
            rowKeyBytes = Array(field.rowKeys.size) { field.rowKeys[it].key },
            event = eventCode,
            textUtf8 = textBytes,
            nowMillis = nowMillis,
        )
        if (status == NUX_MACHINE_UNKNOWN_INSTANCE ||
            status == NUX_MACHINE_NOT_AN_ISLAND ||
            (event == NuxMachineControlEvent.BLUR && status == NUX_MACHINE_CONTROL_DOES_NOT_FIT)
        ) {
            return null
        }
        return finishDeliveryStatus(status, "sceneControl")
    }

    /**
     * Reads all active platform islands declared for [shown] (`nux_machine_scene_island_*`),
     * handling both loaded (`objectKind` 0/1) and command-created (`objectKind` 2) objects.
     */
    fun sceneIslands(shown: NuxMachineShown): List<NuxMachineIsland> {
        val status = intArrayOf(NUX_MACHINE_OK)
        val raw = api.sceneIslands(requireHandle(), shown.journey, shown.instance, status)
        if (status[0] == NUX_MACHINE_UNKNOWN_INSTANCE) return emptyList()
        checkStatus(status[0], "sceneIslands")
        return raw.orEmpty().map { it.toMachineIsland() }
    }

    /** Reads the live evaluated state and options of the platform island at [index]. */
    fun sceneIslandState(shown: NuxMachineShown, index: Int): NuxMachineIslandState? {
        if (index < 0) return null
        val status = intArrayOf(NUX_MACHINE_OK)
        val raw = api.sceneIslandState(requireHandle(), shown.journey, shown.instance, index, status)
        if (status[0] == NUX_MACHINE_UNKNOWN_INSTANCE ||
            status[0] == NUX_MACHINE_OUT_OF_RANGE ||
            status[0] == NUX_MACHINE_JNI_UNAVAILABLE
        ) {
            return null
        }
        checkStatus(status[0], "sceneIslandState")
        return raw?.toMachineIslandState()
    }

    /** Reads all active engine-drawn `input` fields (`appearance="custom"`) for [shown]. */
    fun sceneDrawnFields(shown: NuxMachineShown): List<NuxMachineDrawnField> {
        val status = intArrayOf(NUX_MACHINE_OK)
        val raw = api.sceneDrawnFields(requireHandle(), shown.journey, shown.instance, status)
        if (status[0] == NUX_MACHINE_UNKNOWN_INSTANCE ||
            status[0] == NUX_MACHINE_JNI_UNAVAILABLE
        ) {
            return emptyList()
        }
        checkStatus(status[0], "sceneDrawnFields")
        return raw.orEmpty().map { it.toMachineDrawnField() }
    }

    /**
     * Begins (or re-catches mid-settle) a Wake-Beneath Lazy-Commit interactive back or dismiss
     * gesture on an in-scene `"custom"` or `"fade"` route (`nux_machine_presentation_begin_interactive`).
     */
    fun presentationBeginInteractive(
        journey: Long,
        instance: Long,
        gesture: NuxMachineSwipeGesture,
    ): Boolean {
        val started = BooleanArray(1)
        val status = api.presentationBeginInteractive(
            requireHandle(),
            journey,
            instance,
            gesture.nativeValue(),
            started,
        )
        if (status == NUX_MACHINE_UNKNOWN_INSTANCE || status == NUX_MACHINE_JNI_UNAVAILABLE) {
            return false
        }
        checkStatus(status, "presentationBeginInteractive")
        return started[0]
    }

    fun presentationBeginInteractive(
        shown: NuxMachineShown,
        gesture: NuxMachineSwipeGesture,
    ): Boolean = presentationBeginInteractive(shown.journey, shown.instance, gesture)

    /**
     * Drives an active interactive presentation at finger [progress] (`nux_machine_presentation_scrub`).
     */
    fun presentationScrub(journey: Long, instance: Long, progress: Float) {
        if (!progress.isFinite()) return
        val status = api.presentationScrub(requireHandle(), journey, instance, progress)
        if (status == NUX_MACHINE_UNKNOWN_INSTANCE || status == NUX_MACHINE_JNI_UNAVAILABLE) {
            return
        }
        checkStatus(status, "presentationScrub")
    }

    fun presentationScrub(shown: NuxMachineShown, progress: Float) {
        presentationScrub(shown.journey, shown.instance, progress)
    }

    /**
     * Releases an interactively scrubbed presentation to settle via analytical 3-regime damped
     * spring (`nux_machine_presentation_release`).
     */
    fun presentationRelease(journey: Long, instance: Long, commit: Boolean, velocity: Float) {
        if (!velocity.isFinite()) return
        val status = api.presentationRelease(requireHandle(), journey, instance, commit, velocity)
        if (status == NUX_MACHINE_UNKNOWN_INSTANCE || status == NUX_MACHINE_JNI_UNAVAILABLE) {
            return
        }
        checkStatus(status, "presentationRelease")
    }

    fun presentationRelease(shown: NuxMachineShown, commit: Boolean, velocity: Float) {
        presentationRelease(shown.journey, shown.instance, commit, velocity)
    }

    /** Force-settles any active interactive presentation (backgrounding / teardown). */
    fun presentationForceSettleInteractive() {
        val status = api.presentationForceSettleInteractive(requireHandle())
        if (status == NUX_MACHINE_JNI_UNAVAILABLE) return
        checkStatus(status, "presentationForceSettleInteractive")
    }

    /** Begins a native platform interactive transition fence (predictive back / sheet drag). */
    fun presentationBeginNativeInteractive(shown: NuxMachineShown) {
        val status = api.presentationBeginNativeInteractive(requireHandle(), shown.journey, shown.instance)
        if (status == NUX_MACHINE_UNKNOWN_INSTANCE || status == NUX_MACHINE_JNI_UNAVAILABLE) return
        checkStatus(status, "presentationBeginNativeInteractive")
    }

    /** Ends a native platform interactive transition fence and flushes queued external events. */
    fun presentationEndNativeInteractive(shown: NuxMachineShown) {
        val status = api.presentationEndNativeInteractive(requireHandle(), shown.journey, shown.instance)
        if (status == NUX_MACHINE_UNKNOWN_INSTANCE || status == NUX_MACHINE_JNI_UNAVAILABLE) return
        checkStatus(status, "presentationEndNativeInteractive")
    }

    /** Whether the linked `nux-machine-capi` binary exports `nux_machine_presentation_settled`. */
    val supportsPresentationSettled: Boolean
        get() = api.supportsPresentationSettled

    /**
     * Reports that the native presentation for `(journey, instance)` has settled on screen
     * (`nux_machine_presentation_settled`), flipping `e.presented` to `true` and dispatching
     * the route's `presentationend=` action at most once per mounted instance; stale,
     * non-native, or duplicate calls are no-ops.
     *
     * Returns any effect rows produced by `presentationend=` (and any drained descendants),
     * or `null` when the linked runtime predates `nux_machine_presentation_settled` or the
     * target instance / open record is no longer live.
     */
    fun presentationSettled(
        journey: Long,
        instance: Long,
        nowMillis: Long,
    ): List<NuxieMachineEffectRow>? {
        if (!api.supportsPresentationSettled) return null
        val status = api.presentationSettled(requireHandle(), journey, instance, nowMillis)
        if (status == NUX_MACHINE_JNI_UNAVAILABLE ||
            status == NUX_MACHINE_UNKNOWN_INSTANCE ||
            status == NUX_MACHINE_NO_RECORD
        ) {
            return null
        }
        return finishDeliveryStatus(status, "presentationSettled")
    }

    fun presentationSettled(
        shown: NuxMachineShown,
        nowMillis: Long,
    ): List<NuxieMachineEffectRow>? = presentationSettled(shown.journey, shown.instance, nowMillis)

    /** Reads a root scalar slot or derive by name (`nux_machine_slot`). */
    fun slot(name: String): NuxMachineValue {
        val statusOut = intArrayOf(NUX_MACHINE_OK)
        val raw = api.slot(requireHandle(), name.encodeToByteArray(), statusOut)
        checkStatus(statusOut[0], "slot($name)")
        if (raw == null) {
            throw NuxMachineError.Fault("slot($name) returned null value")
        }
        return when (raw.kind) {
            NUX_MACHINE_VALUE_BOOLEAN -> NuxMachineValue.BoolValue(raw.booleanValue)
            NUX_MACHINE_VALUE_NUMBER -> NuxMachineValue.NumberValue(raw.numberValue)
            NUX_MACHINE_VALUE_TEXT -> NuxMachineValue.TextValue(raw.textValue.orEmpty())
            NUX_MACHINE_VALUE_ENUM -> NuxMachineValue.EnumValue(raw.textValue.orEmpty())
            NUX_MACHINE_VALUE_NONE -> NuxMachineValue.NothingValue
            else -> throw NuxMachineError.Fault("Unsupported slot($name) kind=${raw.kind}")
        }
    }

    override fun close() {
        val current = handle
        if (current == 0L) return
        val status = api.sessionFree(current)
        if (status != NUX_MACHINE_BUSY) {
            handle = 0L
        }
    }

    private fun updateTold(transform: (NuxMachineTold) -> NuxMachineTold) {
        while (true) {
            val current = toldRef.get()
            if (toldRef.compareAndSet(current, transform(current))) return
        }
    }

    private fun NuxMachineSwipeGesture.nativeValue(): Int = when (this) {
        NuxMachineSwipeGesture.DOWN -> 0
        NuxMachineSwipeGesture.BACK -> 1
    }

    companion object {
        fun open(
            plan: ByteArray,
            api: NuxMachineNativeApi = JniNuxMachineNativeApi,
        ): NuxMachineNativeSession = openInternal(plan, standalone = false, api = api)

        fun open(
            plan: NuxMachineNativePlan,
        ): NuxMachineNativeSession = plan.openSession()

        fun openStandalone(
            plan: ByteArray,
            api: NuxMachineNativeApi = JniNuxMachineNativeApi,
        ): NuxMachineNativeSession = openInternal(plan, standalone = true, api = api)

        fun openStandalone(
            plan: NuxMachineNativePlan,
        ): NuxMachineNativeSession = plan.openStandaloneSession()

        internal fun openFromPlanHandle(
            planHandle: Long,
            standalone: Boolean,
            api: NuxMachineNativeApi,
        ): NuxMachineNativeSession {
            if (!api.isAvailable) {
                throw NuxMachineError.Fault("libnux_machine_capi is unavailable")
            }
            val planNameOut = LongArray(1)
            val refusalsOut = arrayOfNulls<String>(1)
            val statusOut = intArrayOf(NUX_MACHINE_OK)
            val handle = if (standalone) {
                api.sessionOpenPlanStandalone(planHandle, planNameOut, refusalsOut, statusOut)
            } else {
                api.sessionOpenPlan(planHandle, planNameOut, refusalsOut, statusOut)
            }
            val opName = if (standalone) "sessionOpenPlanStandalone" else "sessionOpenPlan"
            if (statusOut[0] == NUX_MACHINE_REFUSED) {
                throw NuxMachineError.BytesRefused(
                    refusalsOut[0]?.takeIf(String::isNotBlank) ?: "Nux machine refused plan",
                )
            }
            checkStatus(statusOut[0], opName)
            if (handle == 0L) throw NuxMachineError.Fault("$opName returned null handle")
            return NuxMachineNativeSession(handle, planNameOut[0], api)
        }

        private fun openInternal(
            plan: ByteArray,
            standalone: Boolean,
            api: NuxMachineNativeApi,
        ): NuxMachineNativeSession {
            if (!api.isAvailable) {
                throw NuxMachineError.Fault("libnux_machine_capi is unavailable")
            }
            val planNameOut = LongArray(1)
            val refusalsOut = arrayOfNulls<String>(1)
            val statusOut = intArrayOf(NUX_MACHINE_OK)
            val handle = if (standalone) {
                api.sessionOpenStandalone(plan, planNameOut, refusalsOut, statusOut)
            } else {
                api.sessionOpen(plan, planNameOut, refusalsOut, statusOut)
            }
            val opName = if (standalone) "sessionOpenStandalone" else "sessionOpen"
            if (statusOut[0] == NUX_MACHINE_REFUSED) {
                throw NuxMachineError.BytesRefused(
                    refusalsOut[0]?.takeIf(String::isNotBlank) ?: "Nux machine refused plan",
                )
            }
            checkStatus(statusOut[0], opName)
            if (handle == 0L) throw NuxMachineError.Fault("$opName returned null handle")
            return NuxMachineNativeSession(handle, planNameOut[0], api)
        }

        internal fun checkDeliveryStatus(status: Int, op: String) {
            if (status == NUX_MACHINE_OK) return
            checkStatus(status, op)
        }

        internal fun roundRefusalCodeName(status: Int): String = when (status) {
            NUX_MACHINE_REFUSED -> "refused"
            NUX_MACHINE_DECLINED -> "declined"
            NUX_MACHINE_ENDED -> "ended"
            NUX_MACHINE_NO_RECORD -> "no_record"
            NUX_MACHINE_SERVER_UNAVAILABLE -> "server_unavailable"
            NUX_MACHINE_UNKNOWN_RESOURCE -> "unknown_resource"
            NUX_MACHINE_RESOURCE_DOES_NOT_FIT -> "resource_does_not_fit"
            NUX_MACHINE_REPLY_DOES_NOT_FIT -> "reply_does_not_fit"
            NUX_MACHINE_BYTES_REFUSED -> "bytes_refused"
            NUX_MACHINE_DISK_REFUSED -> "disk_refused"
            NUX_MACHINE_NOT_A_PLAN -> "not_a_plan"
            else -> "status_$status"
        }

        internal fun checkStatus(status: Int, op: String) {
            when (status) {
                NUX_MACHINE_OK -> return
                NUX_MACHINE_ENDED -> throw NuxMachineError.Ended("Nux machine ended during $op")
                NUX_MACHINE_UNKNOWN_CALL -> throw NuxMachineError.UnknownCall("Unknown call during $op")
                NUX_MACHINE_NO_RECORD -> throw NuxMachineError.NoRecord("No record open during $op")
                NUX_MACHINE_BYTES_REFUSED,
                NUX_MACHINE_DISK_REFUSED,
                NUX_MACHINE_REFUSED -> throw NuxMachineError.BytesRefused("Machine refused bytes during $op (status=$status)")
                NUX_MACHINE_SERVER_UNAVAILABLE -> throw NuxMachineError.ServerUnavailable("Standalone session refused server operation during $op")
                NUX_MACHINE_UNKNOWN_RESOURCE -> throw NuxMachineError.UnknownResource("Unknown resource during $op")
                NUX_MACHINE_RESOURCE_DOES_NOT_FIT -> throw NuxMachineError.ResourceDoesNotFit("Resource value does not fit during $op")
                NUX_MACHINE_FAULTED -> throw NuxMachineError.Fault("Machine faulted during $op")
                NUX_MACHINE_JNI_UNAVAILABLE -> throw NuxMachineError.Fault("Native Nux machine bridge unavailable during $op")
                else -> throw NuxMachineError.Fault("Nux machine $op failed with status=$status")
            }
        }
    }
}

/**
 * Thread-safe wrapper over an immutable decoded native `NuxMachinePlan` handle
 * (`nux_machine_plan_open` / `nux_machine_plan_free`). Synchronizes handle access
 * and teardown so `nux_machine_plan_free` can never race with concurrent readers
 * or session opens (`NUX_MACHINE_BUSY`). Sessions spawned via [openSession] or
 * [openStandaloneSession] retain their own native `Arc<Plan>` and safely outlive
 * [close].
 */
internal class NuxMachineNativePlan private constructor(
    private var handle: Long,
    override val planName: Long,
    private val api: NuxMachineNativeApi,
) : NuxMachinePlan {
    private val lock = Any()

    private inline fun <T> withHandle(block: (Long) -> T): T = synchronized(lock) {
        val current = handle
        if (current == 0L) {
            throw NuxMachineError.Ended("Nux machine plan is closed")
        }
        block(current)
    }

    override fun startEvents(): List<NuxMachinePlanStart> = withHandle { current ->
        val status = intArrayOf(NUX_MACHINE_OK)
        val raw = api.planStartEvents(current, status)
        NuxMachineNativeSession.checkStatus(status[0], "planStartEvents")
        raw.orEmpty().map { item ->
            NuxMachinePlanStart(
                event = item.event,
                isServer = item.place == NUX_MACHINE_PLACE_SERVER,
                requiresServerAnswers = item.requiresServerAnswers,
            )
        }
    }

    override fun startEntryRequiresServerAnswers(startIndex: Int): Boolean = withHandle { current ->
        if (startIndex < 0) {
            throw NuxMachineError.Fault(
                "Nux machine planStartEntryRequiresServerAnswers failed with status=$NUX_MACHINE_OUT_OF_RANGE",
            )
        }
        val status = intArrayOf(NUX_MACHINE_OK)
        val requires = api.planStartEntryRequiresServerAnswers(current, startIndex, status)
        if (status[0] == NUX_MACHINE_JNI_UNAVAILABLE) {
            return@withHandle true
        }
        NuxMachineNativeSession.checkStatus(status[0], "planStartEntryRequiresServerAnswers")
        requires
    }

    override fun openSession(): NuxMachineNativeSession = withHandle { current ->
        NuxMachineNativeSession.openFromPlanHandle(current, standalone = false, api = api)
    }

    override fun openStandaloneSession(): NuxMachineNativeSession = withHandle { current ->
        NuxMachineNativeSession.openFromPlanHandle(current, standalone = true, api = api)
    }

    override fun close() {
        synchronized(lock) {
            val current = handle
            if (current == 0L) return
            val status = api.planFree(current)
            if (status != NUX_MACHINE_BUSY) {
                handle = 0L
            }
        }
    }

    companion object {
        fun open(
            plan: ByteArray,
            api: NuxMachineNativeApi = JniNuxMachineNativeApi,
        ): NuxMachineNativePlan = openInternal(plan, api, nullOnUnavailable = false)
            ?: throw NuxMachineError.Fault("Native Nux machine bridge unavailable during planOpen")

        fun openOrNullIfUnavailable(
            plan: ByteArray,
            api: NuxMachineNativeApi = JniNuxMachineNativeApi,
        ): NuxMachineNativePlan? = openInternal(plan, api, nullOnUnavailable = true)

        private fun openInternal(
            plan: ByteArray,
            api: NuxMachineNativeApi,
            nullOnUnavailable: Boolean,
        ): NuxMachineNativePlan? {
            if (!api.isAvailable) {
                if (nullOnUnavailable) return null
                throw NuxMachineError.Fault("libnux_machine_capi is unavailable")
            }
            val planNameOut = LongArray(1)
            val refusalsOut = arrayOfNulls<String>(1)
            val statusOut = intArrayOf(NUX_MACHINE_OK)
            val handle = api.planOpen(plan, planNameOut, refusalsOut, statusOut)
            if (statusOut[0] == NUX_MACHINE_JNI_UNAVAILABLE && nullOnUnavailable) {
                return null
            }
            if (statusOut[0] == NUX_MACHINE_REFUSED) {
                throw NuxMachineError.BytesRefused(
                    refusalsOut[0]?.takeIf(String::isNotBlank) ?: "Nux machine refused plan",
                )
            }
            NuxMachineNativeSession.checkStatus(statusOut[0], "planOpen")
            if (handle == 0L) throw NuxMachineError.Fault("planOpen returned null handle")
            return NuxMachineNativePlan(handle, planNameOut[0], api)
        }
    }
}

/** [NuxMachineSessionFactory] opening real native [NuxMachineNativeSession]s. */
internal class NuxMachineNativeSessionFactory(
    private val api: NuxMachineNativeApi = JniNuxMachineNativeApi,
) : NuxMachineSessionFactory {
    override val supportsScreenAssetScopingRuntime: Boolean
        get() = api.supportsSceneScreenAssets

    override fun open(plan: ByteArray): NuxMachineSession =
        NuxMachineNativeSession.open(plan, api)

    override fun openPlan(plan: ByteArray): NuxMachinePlan? =
        NuxMachineNativePlan.openOrNullIfUnavailable(plan, api)

    fun openStandalone(plan: ByteArray): NuxMachineNativeSession =
        NuxMachineNativeSession.openStandalone(plan, api)
}
