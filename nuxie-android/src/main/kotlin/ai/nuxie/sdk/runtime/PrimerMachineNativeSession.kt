package ai.nuxie.sdk.runtime

import ai.nuxie.sdk.primer.PrimerClock
import ai.nuxie.sdk.primer.PrimerEventValue
import ai.nuxie.sdk.primer.PrimerMachineAskedResult
import ai.nuxie.sdk.primer.PrimerMachineCallArrivalJson
import ai.nuxie.sdk.primer.PrimerMachineCallAsk
import ai.nuxie.sdk.primer.PrimerMachineCallID
import ai.nuxie.sdk.primer.PrimerMachineControlEvent
import ai.nuxie.sdk.primer.PrimerMachineEnvironment
import ai.nuxie.sdk.primer.PrimerMachineError
import ai.nuxie.sdk.primer.PrimerMachineFailure
import ai.nuxie.sdk.primer.PrimerMachineHeldCopy
import ai.nuxie.sdk.primer.PrimerMachineHostFault
import ai.nuxie.sdk.primer.PrimerMachinePresented
import ai.nuxie.sdk.primer.PrimerMachineReply
import ai.nuxie.sdk.primer.PrimerMachineReportSaid
import ai.nuxie.sdk.primer.PrimerMachineSaidKind
import ai.nuxie.sdk.primer.PrimerMachineScreenPlace
import ai.nuxie.sdk.primer.PrimerMachineSession
import ai.nuxie.sdk.primer.PrimerMachineSessionFactory
import ai.nuxie.sdk.primer.PrimerMachineShown
import ai.nuxie.sdk.primer.PrimerMachineSwipeGesture
import ai.nuxie.sdk.primer.PrimerMachineSwipeWould
import ai.nuxie.sdk.primer.PrimerMachineTold
import ai.nuxie.sdk.primer.PrimerMachineTrack
import ai.nuxie.sdk.primer.PrimerMachineValue
import java.util.concurrent.atomic.AtomicReference

/**
 * Low-level native call seam backing [PrimerMachineNativeSession], allowing pure-JVM
 * unit tests to verify every marshaling and status-mapping rule without requiring
 * a native `.so`, while production delegates directly to [PrimerMachineNativeBridge].
 */
internal interface PrimerMachineNativeApi {
    val isAvailable: Boolean
    val isSceneWriterTableComplete: Boolean
    val supportsScenePress: Boolean

    fun sessionOpen(
        plan: ByteArray,
        views: ByteArray,
        planNameOut: LongArray,
        refusalsOut: Array<String?>,
        statusOut: IntArray,
    ): Long

    fun sessionFree(handle: Long): Int
    fun startEvents(handle: Long, statusOut: IntArray): Array<NativeMachineStartEvent>?
    fun startEntryClientReads(handle: Long, startIndex: Int, statusOut: IntArray): IntArray? =
        IntArray(0).also { statusOut[0] = PRIMER_MACHINE_OK }
    fun recordOpen(handle: Long, statusOut: IntArray): Boolean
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
    fun sceneArtboard(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int
    fun sceneCanvas(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int
    fun sceneAssets(handle: Long, statusOut: IntArray): Array<NativeMachineSceneAsset>?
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
    ): NativeMachineIslandState? = null.also { statusOut[0] = PRIMER_MACHINE_JNI_UNAVAILABLE }

    fun sceneDrawnFields(
        handle: Long,
        journey: Long,
        instance: Long,
        statusOut: IntArray,
    ): Array<NativeMachineDrawnField>? = emptyArray<NativeMachineDrawnField>().also {
        statusOut[0] = PRIMER_MACHINE_OK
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
    ): Int = PRIMER_MACHINE_JNI_UNAVAILABLE

    fun moveScrub(
        handle: Long,
        journey: Long,
        instance: Long,
        progress: Float,
    ): Int = PRIMER_MACHINE_JNI_UNAVAILABLE

    fun moveRelease(
        handle: Long,
        journey: Long,
        instance: Long,
        commit: Boolean,
        velocity: Float,
    ): Int = PRIMER_MACHINE_JNI_UNAVAILABLE
}

internal object JniPrimerMachineNativeApi : PrimerMachineNativeApi {
    override val isAvailable: Boolean get() = PrimerMachineNativeBridge.isAvailable
    override val isSceneWriterTableComplete: Boolean get() = PrimerMachineNativeBridge.isSceneWriterTableComplete
    override val supportsScenePress: Boolean get() = PrimerMachineNativeBridge.supportsScenePress

    override fun sessionOpen(
        plan: ByteArray,
        views: ByteArray,
        planNameOut: LongArray,
        refusalsOut: Array<String?>,
        statusOut: IntArray,
    ): Long = PrimerMachineNativeBridge.nativeSessionOpen(plan, views, planNameOut, refusalsOut, statusOut)

    override fun sessionFree(handle: Long): Int = PrimerMachineNativeBridge.nativeSessionFree(handle)
    override fun startEvents(handle: Long, statusOut: IntArray): Array<NativeMachineStartEvent>? =
        PrimerMachineNativeBridge.nativeStartEvents(handle, statusOut)

    override fun startEntryClientReads(handle: Long, startIndex: Int, statusOut: IntArray): IntArray? =
        PrimerMachineNativeBridge.nativeStartEntryClientReads(handle, startIndex, statusOut)

    override fun recordOpen(handle: Long, statusOut: IntArray): Boolean =
        PrimerMachineNativeBridge.nativeRecordOpen(handle, statusOut)

    override fun setClock(handle: Long, callback: NativeMachineClockCallback, nowMillis: Long): Int =
        PrimerMachineNativeBridge.nativeSetClock(handle, callback, nowMillis)

    override fun setOnline(handle: Long, online: Boolean, nowMillis: Long): Int =
        PrimerMachineNativeBridge.nativeSetOnline(handle, online, nowMillis)

    override fun setClear(handle: Long, clear: Boolean, nowMillis: Long): Int =
        PrimerMachineNativeBridge.nativeSetClear(handle, clear, nowMillis)

    override fun setPresence(handle: Long, here: Boolean, nowMillis: Long): Int =
        PrimerMachineNativeBridge.nativeSetPresence(handle, here, nowMillis)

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
        nowMillis: Long,
    ): Int = PrimerMachineNativeBridge.nativeSetEnvironment(
        handle,
        dark,
        platformControls,
        textSize,
        styleSizes,
        styleWeights,
        reduceMotion,
        localeUtf8,
        platformUtf8,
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
    ): Int = PrimerMachineNativeBridge.nativeSetPlace(
        handle, instance, insetTop, insetRight, insetBottom, insetLeft, width, height, nowMillis,
    )

    override fun setNow(handle: Long, nowMillis: Long): Int =
        PrimerMachineNativeBridge.nativeSetNow(handle, nowMillis)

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
    ): Int = PrimerMachineNativeBridge.nativeStartWith(
        handle, eventUtf8, namesUtf8, kinds, bools, numbers, textsUtf8, nowMillis, declinedOut, droppedOut,
    )

    override fun declinedReason(handle: Long, statusOut: IntArray): Int =
        PrimerMachineNativeBridge.nativeDeclinedReason(handle, statusOut)

    override fun closed(handle: Long, instance: Long, nowMillis: Long): Int =
        PrimerMachineNativeBridge.nativeClosed(handle, instance, nowMillis)

    override fun hostFault(handle: Long, code: Int): Int =
        PrimerMachineNativeBridge.nativeHostFault(handle, code)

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
    ): Int = PrimerMachineNativeBridge.nativeReply(
        handle, record, generation, counter, kinds, bools, numbers, textsUtf8,
        hasFailure, failureCode, failureReasonUtf8, failureMessageUtf8, nowMillis,
    )

    override fun wake(handle: Long, nowMillis: Long): Int =
        PrimerMachineNativeBridge.nativeWake(handle, nowMillis)

    override fun copy(handle: Long, bytes: ByteArray, nowMillis: Long): Int =
        PrimerMachineNativeBridge.nativeCopy(handle, bytes, nowMillis)

    override fun navigateWould(handle: Long, addressUtf8: ByteArray, statusOut: IntArray): Boolean =
        PrimerMachineNativeBridge.nativeNavigateWould(handle, addressUtf8, statusOut)

    override fun navigate(handle: Long, addressUtf8: ByteArray, nowMillis: Long, statusOut: IntArray): Boolean =
        PrimerMachineNativeBridge.nativeNavigate(handle, addressUtf8, nowMillis, statusOut)

    override fun swipeWould(handle: Long, index: Int, gesture: Int, statusOut: IntArray): Int =
        PrimerMachineNativeBridge.nativeSwipeWould(handle, index, gesture, statusOut)

    override fun swipe(handle: Long, index: Int, gesture: Int, nowMillis: Long, statusOut: IntArray): Int =
        PrimerMachineNativeBridge.nativeSwipe(handle, index, gesture, nowMillis, statusOut)

    override fun restore(handle: Long, bytes: ByteArray): Int =
        PrimerMachineNativeBridge.nativeRestore(handle, bytes)

    override fun disk(handle: Long, statusOut: IntArray): ByteArray? =
        PrimerMachineNativeBridge.nativeDisk(handle, statusOut)

    override fun reached(handle: Long): Int = PrimerMachineNativeBridge.nativeReached(handle)
    override fun say(handle: Long): Int = PrimerMachineNativeBridge.nativeSay(handle)
    override fun reportCount(handle: Long, statusOut: IntArray): Int =
        PrimerMachineNativeBridge.nativeReportCount(handle, statusOut)

    override fun reportSaid(
        handle: Long,
        index: Int,
        numberOut: LongArray,
        kindOut: IntArray,
        statusOut: IntArray,
    ): ByteArray? = PrimerMachineNativeBridge.nativeReportSaid(handle, index, numberOut, kindOut, statusOut)

    override fun heldCopy(
        handle: Long,
        hasCopyOut: BooleanArray,
        recordOut: LongArray,
        generationOut: IntArray,
        hasEntryOut: BooleanArray,
        entryOut: IntArray,
    ): Int = PrimerMachineNativeBridge.nativeHeldCopy(
        handle, hasCopyOut, recordOut, generationOut, hasEntryOut, entryOut,
    )

    override fun takenNumber(handle: Long, takenNumber: Long): Int =
        PrimerMachineNativeBridge.nativeTakenNumber(handle, takenNumber)

    override fun askIfCurrent(handle: Long, asksOut: BooleanArray, statusOut: IntArray): ByteArray? =
        PrimerMachineNativeBridge.nativeAskIfCurrent(handle, asksOut, statusOut)

    override fun answer(handle: Long, bytes: ByteArray): Int =
        PrimerMachineNativeBridge.nativeAnswer(handle, bytes)

    override fun callAskCount(handle: Long, statusOut: IntArray): Int =
        PrimerMachineNativeBridge.nativeCallAskCount(handle, statusOut)

    override fun callAsk(handle: Long, index: Int, idOut: LongArray, statusOut: IntArray): ByteArray? =
        PrimerMachineNativeBridge.nativeCallAsk(handle, index, idOut, statusOut)

    override fun callArrivalJson(
        handle: Long,
        record: Long,
        generation: Int,
        counter: Long,
        outPair: Array<String?>,
    ): Int = PrimerMachineNativeBridge.nativeCallArrivalJson(handle, record, generation, counter, outPair)

    override fun asked(
        handle: Long,
        record: Long,
        generation: Int,
        counter: Long,
        bytes: ByteArray,
        nowMillis: Long,
        answeredOut: IntArray,
    ): Int = PrimerMachineNativeBridge.nativeAsked(handle, record, generation, counter, bytes, nowMillis, answeredOut)

    override fun tracks(handle: Long, statusOut: IntArray): Array<NativeMachineTrack>? =
        PrimerMachineNativeBridge.nativeTracks(handle, statusOut)

    override fun readEffects(handle: Long, statusOut: IntArray): Array<NativeMachineEffect>? =
        PrimerMachineNativeBridge.nativeReadEffects(handle, statusOut)

    override fun readPresented(handle: Long, statusOut: IntArray): Array<NativeMachinePresented>? =
        PrimerMachineNativeBridge.nativeReadPresented(handle, statusOut)

    override fun sceneRecords(handle: Long, statusOut: IntArray): ByteArray? =
        PrimerMachineNativeBridge.nativeSceneRecords(handle, statusOut)

    override fun sceneArtboard(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int =
        PrimerMachineNativeBridge.nativeSceneArtboard(handle, journey, instance, statusOut)

    override fun sceneCanvas(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int =
        PrimerMachineNativeBridge.nativeSceneCanvas(handle, journey, instance, statusOut)

    override fun sceneAssets(handle: Long, statusOut: IntArray): Array<NativeMachineSceneAsset>? =
        PrimerMachineNativeBridge.nativeSceneAssets(handle, statusOut)

    override fun sceneHoldsWrites(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Boolean =
        PrimerMachineNativeBridge.nativeSceneHoldsWrites(handle, journey, instance, statusOut)

    override fun sceneAttachDriver(
        sessionHandle: Long,
        journey: Long,
        instance: Long,
        playerHandle: Long,
    ): Int = PrimerMachineNativeBridge.nativeSceneAttachDriver(sessionHandle, journey, instance, playerHandle)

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
    ): Int = PrimerMachineNativeBridge.nativeScenePress(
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
    ): Int = PrimerMachineNativeBridge.nativeSceneSwipe(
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
    ): Int = PrimerMachineNativeBridge.nativeSceneControl(
        handle, journey, instance, objectKind, localId, createdId,
        pathArtboards, pathLocals, rowKeyArtboards, rowKeyHosts, rowKeyBytes, event, textUtf8, nowMillis,
    )

    override fun scenePageList(handle: Long, statusOut: IntArray): String? =
        PrimerMachineNativeBridge.nativeScenePageList(handle, statusOut)

    override fun sceneRowKey(handle: Long, journey: Long, instance: Long, statusOut: IntArray): ByteArray? =
        PrimerMachineNativeBridge.nativeSceneRowKey(handle, journey, instance, statusOut)

    override fun sceneRowPhase(
        handle: Long,
        journey: Long,
        instance: Long,
        phase: Int,
        heldOut: BooleanArray,
    ): Int = PrimerMachineNativeBridge.nativeSceneRowPhase(handle, journey, instance, phase, heldOut)

    override fun sceneRowHalf(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int =
        PrimerMachineNativeBridge.nativeSceneRowHalf(handle, journey, instance, statusOut)

    override fun sceneRowStep(
        handle: Long,
        journey: Long,
        instance: Long,
        statusOut: IntArray,
    ): NativeMachineRowStep? = PrimerMachineNativeBridge.nativeSceneRowStep(handle, journey, instance, statusOut)

    override fun sceneRowBegun(handle: Long, journey: Long, instance: Long, nowMillis: Long): Int =
        PrimerMachineNativeBridge.nativeSceneRowBegun(handle, journey, instance, nowMillis)

    override fun sceneRowLeft(handle: Long, journey: Long, instance: Long): Int =
        PrimerMachineNativeBridge.nativeSceneRowLeft(handle, journey, instance)

    override fun sceneIslands(
        handle: Long,
        journey: Long,
        instance: Long,
        statusOut: IntArray,
    ): Array<NativeMachineIsland>? =
        PrimerMachineNativeBridge.nativeSceneIslands(handle, journey, instance, statusOut)

    override fun sceneIslandState(
        handle: Long,
        journey: Long,
        instance: Long,
        index: Int,
        statusOut: IntArray,
    ): NativeMachineIslandState? =
        PrimerMachineNativeBridge.nativeSceneIslandState(handle, journey, instance, index, statusOut)

    override fun sceneDrawnFields(
        handle: Long,
        journey: Long,
        instance: Long,
        statusOut: IntArray,
    ): Array<NativeMachineDrawnField>? =
        PrimerMachineNativeBridge.nativeSceneDrawnFields(handle, journey, instance, statusOut)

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
    ): Int = PrimerMachineNativeBridge.nativeSceneSlide(
        handle, journey, instance, objectKind, localId, createdId,
        pathArtboards, pathLocals, rowKeyArtboards, rowKeyHosts, rowKeyBytes, normalized, nowMillis,
    )

    override fun moveScrub(
        handle: Long,
        journey: Long,
        instance: Long,
        progress: Float,
    ): Int = PrimerMachineNativeBridge.nativeMoveScrub(handle, journey, instance, progress)

    override fun moveRelease(
        handle: Long,
        journey: Long,
        instance: Long,
        commit: Boolean,
        velocity: Float,
    ): Int = PrimerMachineNativeBridge.nativeMoveRelease(handle, journey, instance, commit, velocity)
}

/** Boundary-safe availability probe usable from `ai.nuxie.sdk.primer` / `ai.nuxie.sdk.core`. */
internal object PrimerMachineNativeAvailability {
    val isAvailable: Boolean get() = PrimerMachineNativeBridge.isAvailable
    val isSceneWriterTableComplete: Boolean get() = PrimerMachineNativeBridge.isSceneWriterTableComplete
    val supportsScenePress: Boolean get() = PrimerMachineNativeBridge.supportsScenePress
    val isRuntimeReady: Boolean
        get() = isAvailable && isSceneWriterTableComplete && NuxieRuntime.shared.isAvailable
}

/** Result of `nux_machine_start_with`. */
internal sealed class PrimerMachineStartOutcome {
    data class Started(val rows: List<NuxieMachineEffectRow>, val dropped: String) : PrimerMachineStartOutcome()
    data class Declined(val reason: String, val isWrong: Boolean) : PrimerMachineStartOutcome()
}

/**
 * Concrete [PrimerMachineSession] backed by the native C ABI (`libnux_machine_capi`).
 * Confined to one thread at a time per `nux_machine.h` ownership rule 2.
 */
internal class PrimerMachineNativeSession internal constructor(
    handle: Long,
    val planName: Long,
    private val api: PrimerMachineNativeApi = JniPrimerMachineNativeApi,
) : PrimerMachineSession {

    private var handle: Long = handle
    private val toldRef = AtomicReference(PrimerMachineTold())
    private var capturingDeliveryEffects: Boolean = false
    private val capturedDeliveryEffects = mutableListOf<NuxieMachineEffectRow>()

    override val told: PrimerMachineTold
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
        } catch (fault: PrimerMachineError.Fault) {
            if (capturedDeliveryEffects.isNotEmpty()) {
                throw PrimerMachineError.Fault(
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
        if (status == PRIMER_MACHINE_OK || status == PRIMER_MACHINE_TOO_MUCH_UNSAID) {
            val rows = readEffects()
            if (capturingDeliveryEffects) {
                capturedDeliveryEffects.addAll(rows)
            }
            return rows
        }
        if (status == PRIMER_MACHINE_FAULTED) {
            val left = runCatching { readEffects() }.getOrElse { emptyList() }
            throw PrimerMachineError.Fault("Machine faulted during $op", rows = left)
        }
        checkStatus(status, op)
        return emptyList()
    }

    private fun requireHandle(): Long {
        val current = handle
        if (current == 0L) throw PrimerMachineError.Ended("Nux machine session is closed")
        return current
    }

    override fun startEvents(): Set<String> {
        val status = intArrayOf(PRIMER_MACHINE_OK)
        val raw = api.startEvents(requireHandle(), status)
        checkStatus(status[0], "startEvents")
        return raw.orEmpty()
            .filter { it.place == PRIMER_MACHINE_PLACE_CLIENT }
            .mapTo(LinkedHashSet()) { it.event }
    }

    override fun startEntryClientReads(startIndex: Int): IntArray {
        if (startIndex < 0) {
            throw PrimerMachineError.Fault("Nux machine startEntryClientReads failed with status=$PRIMER_MACHINE_OUT_OF_RANGE")
        }
        val status = intArrayOf(PRIMER_MACHINE_OK)
        val raw = api.startEntryClientReads(requireHandle(), startIndex, status)
        checkStatus(status[0], "startEntryClientReads")
        return raw?.copyOf() ?: IntArray(0)
    }

    /**
     * Collects deduplicated client `wait_reads` across all client-placed start entries
     * matching [event], preserving plan order (`UNIV-6488`).
     */
    fun startClientReadIdsForEvent(event: String): IntArray {
        val status = intArrayOf(PRIMER_MACHINE_OK)
        val raw = api.startEvents(requireHandle(), status)
        checkStatus(status[0], "startEvents")
        val entries = raw ?: return IntArray(0)
        val collected = LinkedHashSet<Int>()
        for (index in entries.indices) {
            val entry = entries[index]
            if (entry.place == PRIMER_MACHINE_PLACE_CLIENT && entry.event == event) {
                for (readId in startEntryClientReads(index)) {
                    collected.add(readId)
                }
            }
        }
        return collected.toIntArray()
    }

    override fun recordOpen(): Boolean {
        val status = intArrayOf(PRIMER_MACHINE_OK)
        val open = api.recordOpen(requireHandle(), status)
        checkStatus(status[0], "recordOpen")
        return open
    }

    override fun restore(bytes: ByteArray) {
        checkStatus(api.restore(requireHandle(), bytes), "restore")
    }

    override fun disk(): ByteArray {
        val status = intArrayOf(PRIMER_MACHINE_OK)
        val bytes = api.disk(requireHandle(), status)
        checkStatus(status[0], "disk")
        return bytes ?: ByteArray(0)
    }

    override fun setClock(clock: PrimerClock, nowMillis: Long) {
        setClockWithEffects(clock, nowMillis)
    }

    internal fun setClockWithEffects(clock: PrimerClock, nowMillis: Long): List<NuxieMachineEffectRow> {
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

    fun setEnvironment(environment: PrimerMachineEnvironment, nowMillis: Long): List<NuxieMachineEffectRow> {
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
            nowMillis = nowMillis,
        )
        return finishDeliveryStatus(status, "setEnvironment")
    }

    fun setPlace(instance: Long, place: PrimerMachineScreenPlace, nowMillis: Long): List<NuxieMachineEffectRow> {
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
        values: Map<String, PrimerEventValue>,
        nowMillis: Long,
    ): PrimerMachineStartOutcome {
        val entries = values.entries.toList()
        val namesUtf8 = Array(entries.size) { entries[it].key.encodeToByteArray() }
        val kinds = IntArray(entries.size)
        val bools = BooleanArray(entries.size)
        val numbers = DoubleArray(entries.size)
        val textsUtf8 = Array(entries.size) { ByteArray(0) }
        for (i in entries.indices) {
            when (val v = entries[i].value) {
                is PrimerEventValue.BoolValue -> {
                    kinds[i] = PRIMER_MACHINE_VALUE_BOOLEAN
                    bools[i] = v.value
                }
                is PrimerEventValue.NumberValue -> {
                    kinds[i] = PRIMER_MACHINE_VALUE_NUMBER
                    numbers[i] = v.value
                }
                is PrimerEventValue.TextValue -> {
                    kinds[i] = PRIMER_MACHINE_VALUE_TEXT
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
        if (status == PRIMER_MACHINE_DECLINED) {
            val reasonStatus = intArrayOf(PRIMER_MACHINE_OK)
            val reasonCode = api.declinedReason(requireHandle(), reasonStatus)
            val isWrong = reasonStatus[0] == PRIMER_MACHINE_OK && reasonCode >= PRIMER_MACHINE_DECLINED_WRONG
            return PrimerMachineStartOutcome.Declined(
                reason = declinedOut[0].orEmpty(),
                isWrong = isWrong,
            )
        }
        val rows = finishDeliveryStatus(status, "startWith")
        return PrimerMachineStartOutcome.Started(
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

    fun hostFault(fault: PrimerMachineHostFault): List<NuxieMachineEffectRow> {
        val code = when (fault) {
            PrimerMachineHostFault.FIRST_FRAME_DEADLINE -> PRIMER_MACHINE_HOST_FAULT_FIRST_FRAME_DEADLINE
            PrimerMachineHostFault.ENGINE_DEADLINE -> PRIMER_MACHINE_HOST_FAULT_ENGINE_DEADLINE
        }
        var status = api.hostFault(requireHandle(), code)
        if (status == PRIMER_MACHINE_HOST_FAULT_DOES_NOT_FIT &&
            fault == PrimerMachineHostFault.ENGINE_DEADLINE
        ) {
            status = api.hostFault(requireHandle(), PRIMER_MACHINE_HOST_FAULT_FIRST_FRAME_DEADLINE)
        }
        return finishDeliveryStatus(status, "hostFault")
    }

    fun reply(call: PrimerMachineCallID, reply: PrimerMachineReply, nowMillis: Long): List<NuxieMachineEffectRow> {
        val status = when (reply) {
            is PrimerMachineReply.Failure -> api.reply(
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
                    PrimerMachineFailure.Code.OFFLINE -> PRIMER_MACHINE_FAILURE_OFFLINE
                    PrimerMachineFailure.Code.TIMEOUT -> PRIMER_MACHINE_FAILURE_TIMEOUT
                    PrimerMachineFailure.Code.REFUSED -> PRIMER_MACHINE_FAILURE_REFUSED
                    PrimerMachineFailure.Code.ERROR -> PRIMER_MACHINE_FAILURE_ERROR
                },
                failureReasonUtf8 = reply.failure.reason.encodeToByteArray(),
                failureMessageUtf8 = reply.failure.message.encodeToByteArray(),
                nowMillis = nowMillis,
            )
            is PrimerMachineReply.Purchase -> {
                sendValueReply(call, listOf(PrimerMachineValue.EnumValue(reply.status.wireValue)), nowMillis)
            }
            is PrimerMachineReply.Answer -> sendValueReply(call, reply.fields, nowMillis)
        }
        return finishDeliveryStatus(status, "reply")
    }

    private fun sendValueReply(
        call: PrimerMachineCallID,
        fields: List<PrimerMachineValue>,
        nowMillis: Long,
    ): Int {
        val kinds = IntArray(fields.size)
        val bools = BooleanArray(fields.size)
        val numbers = DoubleArray(fields.size)
        val texts = Array(fields.size) { ByteArray(0) }
        for (i in fields.indices) {
            when (val f = fields[i]) {
                is PrimerMachineValue.NothingValue -> kinds[i] = PRIMER_MACHINE_VALUE_NONE
                is PrimerMachineValue.BoolValue -> {
                    kinds[i] = PRIMER_MACHINE_VALUE_BOOLEAN
                    bools[i] = f.value
                }
                is PrimerMachineValue.NumberValue -> {
                    kinds[i] = PRIMER_MACHINE_VALUE_NUMBER
                    numbers[i] = f.value
                }
                is PrimerMachineValue.TextValue -> {
                    kinds[i] = PRIMER_MACHINE_VALUE_TEXT
                    texts[i] = f.value.encodeToByteArray()
                }
                is PrimerMachineValue.EnumValue -> {
                    kinds[i] = PRIMER_MACHINE_VALUE_ENUM
                    texts[i] = f.name.encodeToByteArray()
                }
                is PrimerMachineValue.ShapeValue -> kinds[i] = PRIMER_MACHINE_VALUE_NONE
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

    fun swipeWould(index: Int, gesture: PrimerMachineSwipeGesture): PrimerMachineSwipeWould {
        val status = intArrayOf(PRIMER_MACHINE_OK)
        val raw = api.swipeWould(requireHandle(), index, gesture.nativeValue(), status)
        checkStatus(status[0], "swipeWould")
        return raw.toSwipeWouldOrNull() ?: PrimerMachineSwipeWould.STAYS
    }

    fun swipe(index: Int, gesture: PrimerMachineSwipeGesture, nowMillis: Long): Pair<PrimerMachineSwipeWould, List<NuxieMachineEffectRow>> {
        val status = intArrayOf(PRIMER_MACHINE_OK)
        val raw = api.swipe(requireHandle(), index, gesture.nativeValue(), nowMillis, status)
        val would = raw.toSwipeWouldOrNull() ?: PrimerMachineSwipeWould.STAYS
        if (status[0] == PRIMER_MACHINE_OK && would == PrimerMachineSwipeWould.STAYS) {
            return would to emptyList()
        }
        val rows = finishDeliveryStatus(status[0], "swipe")
        return would to rows
    }

    fun navigateWould(address: String): Boolean {
        val status = intArrayOf(PRIMER_MACHINE_OK)
        val takes = api.navigateWould(requireHandle(), address.encodeToByteArray(), status)
        checkStatus(status[0], "navigateWould")
        return takes
    }

    fun navigate(address: String, nowMillis: Long): Pair<Boolean, List<NuxieMachineEffectRow>> {
        val status = intArrayOf(PRIMER_MACHINE_OK)
        val taken = api.navigate(requireHandle(), address.encodeToByteArray(), nowMillis, status)
        if (status[0] == PRIMER_MACHINE_OK && !taken) {
            return false to emptyList()
        }
        val rows = finishDeliveryStatus(status[0], "navigate")
        return taken to rows
    }

    override fun askIfCurrent(): ByteArray? {
        val asksOut = booleanArrayOf(false)
        val status = intArrayOf(PRIMER_MACHINE_OK)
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

    override fun reportSaids(): List<PrimerMachineReportSaid> {
        val status = intArrayOf(PRIMER_MACHINE_OK)
        val count = api.reportCount(requireHandle(), status)
        checkStatus(status[0], "reportCount")
        val out = ArrayList<PrimerMachineReportSaid>(count)
        val numberOut = LongArray(1)
        val kindOut = IntArray(1)
        for (i in 0 until count) {
            val bytes = api.reportSaid(requireHandle(), i, numberOut, kindOut, status)
            checkStatus(status[0], "reportSaid")
            val kind = PrimerMachineSaidKind.fromCKind(kindOut[0])
                ?: throw PrimerMachineError.Fault("Unknown Nux machine said kind: ${kindOut[0]}")
            out.add(
                PrimerMachineReportSaid(
                    number = numberOut[0].toULong(),
                    kind = kind,
                    bytes = bytes ?: ByteArray(0),
                ),
            )
        }
        return out
    }

    override fun heldCopy(): PrimerMachineHeldCopy? {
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
        return PrimerMachineHeldCopy(
            id = recordOut[0].toULong(),
            generation = generationOut[0].toUInt(),
            entry = if (hasEntryOut[0]) entryOut[0].toUInt() else null,
        )
    }

    override fun taken(through: ULong) {
        finishDeliveryStatus(api.takenNumber(requireHandle(), through.toLong()), "taken")
    }

    override fun callAsks(): List<PrimerMachineCallAsk> {
        val status = intArrayOf(PRIMER_MACHINE_OK)
        val count = api.callAskCount(requireHandle(), status)
        checkStatus(status[0], "callAskCount")
        val out = ArrayList<PrimerMachineCallAsk>(count)
        val idOut = LongArray(3)
        for (i in 0 until count) {
            val bytes = api.callAsk(requireHandle(), i, idOut, status)
            checkStatus(status[0], "callAsk")
            val callId = PrimerMachineCallID(
                record = idOut[0],
                generation = idOut[1].toInt(),
                counter = idOut[2],
            )
            out.add(PrimerMachineCallAsk(callId, bytes ?: ByteArray(0)))
        }
        return out
    }

    override fun callArrivalJson(call: PrimerMachineCallID): PrimerMachineCallArrivalJson {
        val outPair = arrayOfNulls<String>(2)
        val status = api.callArrivalJson(
            requireHandle(),
            call.record,
            call.generation,
            call.counter,
            outPair,
        )
        checkStatus(status, "callArrivalJson")
        return PrimerMachineCallArrivalJson(
            send = outPair[0].orEmpty(),
            argumentsJson = outPair[1] ?: "{}",
        )
    }

    override fun asked(call: PrimerMachineCallID, answer: ByteArray, nowMillis: Long): PrimerMachineAskedResult {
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
        if (status == PRIMER_MACHINE_UNKNOWN_CALL) return PrimerMachineAskedResult.UNKNOWN
        val result = when (answeredOut[0]) {
            PRIMER_MACHINE_ASKED_REPLIED -> PrimerMachineAskedResult.REPLIED
            PRIMER_MACHINE_ASKED_WAITS -> PrimerMachineAskedResult.WAITS
            PRIMER_MACHINE_ASKED_OFFLINE -> PrimerMachineAskedResult.OFFLINE
            else -> PrimerMachineAskedResult.UNKNOWN
        }
        if (status == PRIMER_MACHINE_OK &&
            (result == PrimerMachineAskedResult.WAITS || result == PrimerMachineAskedResult.OFFLINE)
        ) {
            return result
        }
        finishDeliveryStatus(status, "asked")
        return result
    }

    override fun replyOffline(call: PrimerMachineCallID, nowMillis: Long) {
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
            failureCode = PRIMER_MACHINE_FAILURE_OFFLINE,
            failureReasonUtf8 = "offline".encodeToByteArray(),
            failureMessageUtf8 = "offline".encodeToByteArray(),
            nowMillis = nowMillis,
        )
        if (status == PRIMER_MACHINE_UNKNOWN_CALL) return
        finishDeliveryStatus(status, "replyOffline")
    }

    override fun hostFault(nowMillis: Long) {
        hostFault(PrimerMachineHostFault.FIRST_FRAME_DEADLINE, nowMillis)
    }

    override fun hostFault(fault: PrimerMachineHostFault, nowMillis: Long) {
        val code = when (fault) {
            PrimerMachineHostFault.FIRST_FRAME_DEADLINE -> PRIMER_MACHINE_HOST_FAULT_FIRST_FRAME_DEADLINE
            PrimerMachineHostFault.ENGINE_DEADLINE -> PRIMER_MACHINE_HOST_FAULT_ENGINE_DEADLINE
        }
        var status = api.hostFault(requireHandle(), code)
        if (status == PRIMER_MACHINE_HOST_FAULT_DOES_NOT_FIT &&
            fault == PrimerMachineHostFault.ENGINE_DEADLINE
        ) {
            status = api.hostFault(requireHandle(), PRIMER_MACHINE_HOST_FAULT_FIRST_FRAME_DEADLINE)
        }
        if (status == PRIMER_MACHINE_NO_RECORD || status == PRIMER_MACHINE_ENDED) return
        finishDeliveryStatus(status, "hostFault")
    }

    override fun tracks(): List<PrimerMachineTrack> {
        val status = intArrayOf(PRIMER_MACHINE_OK)
        val raw = api.tracks(requireHandle(), status)
        checkStatus(status[0], "tracks")
        return raw.orEmpty().map {
            PrimerMachineTrack(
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
        val status = intArrayOf(PRIMER_MACHINE_OK)
        val raw = api.readEffects(requireHandle(), status)
        checkStatus(status[0], "readEffects")
        return raw.orEmpty().mapNotNull { it.toEffectRow() }
    }

    fun readPresented(): List<PrimerMachinePresented> {
        val status = intArrayOf(PRIMER_MACHINE_OK)
        val raw = api.readPresented(requireHandle(), status)
        checkStatus(status[0], "readPresented")
        return raw.orEmpty().map { it.toPresented() }
    }

    fun sceneRecords(): ByteArray {
        val status = intArrayOf(PRIMER_MACHINE_OK)
        val bytes = api.sceneRecords(requireHandle(), status)
        checkStatus(status[0], "sceneRecords")
        return bytes ?: ByteArray(0)
    }

    fun sceneArtboard(shown: PrimerMachineShown): Int {
        val status = intArrayOf(PRIMER_MACHINE_OK)
        val index = api.sceneArtboard(requireHandle(), shown.journey, shown.instance, status)
        checkStatus(status[0], "sceneArtboard")
        return index
    }

    fun sceneCanvas(shown: PrimerMachineShown): Int {
        val status = intArrayOf(PRIMER_MACHINE_OK)
        val argb = api.sceneCanvas(requireHandle(), shown.journey, shown.instance, status)
        if (status[0] == PRIMER_MACHINE_UNKNOWN_INSTANCE) return 0
        checkStatus(status[0], "sceneCanvas")
        return argb
    }

    fun sceneAssets(): List<NuxieMachineSceneAsset> {
        val status = intArrayOf(PRIMER_MACHINE_OK)
        val raw = api.sceneAssets(requireHandle(), status)
        checkStatus(status[0], "sceneAssets")
        return raw.orEmpty().mapIndexedNotNull { ordinal, item ->
            when (item.kind) {
                PRIMER_MACHINE_ASSET_PICTURE -> NuxieMachineSceneAsset.Picture(ordinal, item.path.orEmpty())
                PRIMER_MACHINE_ASSET_FONT -> NuxieMachineSceneAsset.Font(ordinal, item.path.orEmpty())
                PRIMER_MACHINE_ASSET_PLATFORM_FONT -> NuxieMachineSceneAsset.PlatformFont(ordinal, italic = false)
                PRIMER_MACHINE_ASSET_PLATFORM_FONT_ITALIC -> NuxieMachineSceneAsset.PlatformFont(ordinal, italic = true)
                PRIMER_MACHINE_ASSET_VIDEO -> NuxieMachineSceneAsset.Video(ordinal, item.path.orEmpty())
                PRIMER_MACHINE_ASSET_SCRIPT -> NuxieMachineSceneAsset.Script(ordinal, item.path.orEmpty())
                PRIMER_MACHINE_ASSET_SHADER -> NuxieMachineSceneAsset.Shader(ordinal, item.path.orEmpty())
                PRIMER_MACHINE_ASSET_MODEL3D -> NuxieMachineSceneAsset.Model3d(ordinal, item.path.orEmpty())
                else -> null
            }
        }
    }

    fun sceneHoldsWrites(shown: PrimerMachineShown): Boolean {
        val status = intArrayOf(PRIMER_MACHINE_OK)
        val holds = api.sceneHoldsWrites(requireHandle(), shown.journey, shown.instance, status)
        if (status[0] == PRIMER_MACHINE_UNKNOWN_INSTANCE || status[0] == PRIMER_MACHINE_IN_A_PAGE) return false
        checkStatus(status[0], "sceneHoldsWrites")
        return holds
    }

    fun attachSceneDriver(shown: PrimerMachineShown, player: NuxieRuntimePlayer) {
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
        shown: PrimerMachineShown,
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
        if (status == PRIMER_MACHINE_UNKNOWN_INSTANCE) return emptyList()
        return finishDeliveryStatus(status, "scenePress")
    }

    /** Delivers a committed DragSource swipe from `nux_player_step_result_swipe` (`nux_machine_scene_swipe`). */
    fun sceneSwipe(
        shown: PrimerMachineShown,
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
        if (status == PRIMER_MACHINE_UNKNOWN_INSTANCE) return emptyList()
        return finishDeliveryStatus(status, "sceneSwipe")
    }

    /** Delivers a slider track tap/drag (`primer_machine_scene_slide`). */
    fun sceneSlide(
        shown: PrimerMachineShown,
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
        if (status == PRIMER_MACHINE_UNKNOWN_INSTANCE || status == PRIMER_MACHINE_JNI_UNAVAILABLE) {
            return emptyList()
        }
        return finishDeliveryStatus(status, "sceneSlide")
    }

    /**
     * Delivers a native control act to the machine session. Returns `null`
     * when the presentation is gone (`PRIMER_MACHINE_UNKNOWN_INSTANCE`) or the target
     * is no longer an island (`PRIMER_MACHINE_NOT_AN_ISLAND`) so callers drop stale
     * acts without faulting the session.
     */
    fun sceneControl(
        shown: PrimerMachineShown,
        field: NuxieSceneObject,
        event: PrimerMachineControlEvent,
        text: String?,
        nowMillis: Long,
    ): List<NuxieMachineEffectRow>? {
        val eventCode = when (event) {
            PrimerMachineControlEvent.CHANGE -> PRIMER_MACHINE_CONTROL_CHANGE
            PrimerMachineControlEvent.SUBMIT -> PRIMER_MACHINE_CONTROL_SUBMIT
            PrimerMachineControlEvent.PRESS -> PRIMER_MACHINE_CONTROL_PRESS
            PrimerMachineControlEvent.TOGGLE -> PRIMER_MACHINE_CONTROL_TOGGLE
            PrimerMachineControlEvent.SLIDE -> PRIMER_MACHINE_CONTROL_SLIDE
            PrimerMachineControlEvent.SELECT -> PRIMER_MACHINE_CONTROL_SELECT
        }
        val textBytes = when (event) {
            PrimerMachineControlEvent.CHANGE,
            PrimerMachineControlEvent.TOGGLE,
            PrimerMachineControlEvent.SLIDE,
            PrimerMachineControlEvent.SELECT,
            -> (text ?: "").encodeToByteArray()
            PrimerMachineControlEvent.SUBMIT,
            PrimerMachineControlEvent.PRESS,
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
        if (status == PRIMER_MACHINE_UNKNOWN_INSTANCE || status == PRIMER_MACHINE_NOT_AN_ISLAND) {
            return null
        }
        return finishDeliveryStatus(status, "sceneControl")
    }

    /**
     * Reads all active platform islands declared for [shown] (`primer_machine_scene_island_*`),
     * handling both loaded (`objectKind` 0/1) and command-created (`objectKind` 2) objects.
     */
    fun sceneIslands(shown: PrimerMachineShown): List<PrimerMachineIsland> {
        val status = intArrayOf(PRIMER_MACHINE_OK)
        val raw = api.sceneIslands(requireHandle(), shown.journey, shown.instance, status)
        if (status[0] == PRIMER_MACHINE_UNKNOWN_INSTANCE) return emptyList()
        checkStatus(status[0], "sceneIslands")
        return raw.orEmpty().map { it.toMachineIsland() }
    }

    /** Reads the live evaluated state and options of the platform island at [index]. */
    fun sceneIslandState(shown: PrimerMachineShown, index: Int): PrimerMachineIslandState? {
        if (index < 0) return null
        val status = intArrayOf(PRIMER_MACHINE_OK)
        val raw = api.sceneIslandState(requireHandle(), shown.journey, shown.instance, index, status)
        if (status[0] == PRIMER_MACHINE_UNKNOWN_INSTANCE ||
            status[0] == PRIMER_MACHINE_OUT_OF_RANGE ||
            status[0] == PRIMER_MACHINE_JNI_UNAVAILABLE
        ) {
            return null
        }
        checkStatus(status[0], "sceneIslandState")
        return raw?.toMachineIslandState()
    }

    /** Reads all active engine-drawn `input` fields (`appearance="custom"`) for [shown]. */
    fun sceneDrawnFields(shown: PrimerMachineShown): List<PrimerMachineDrawnField> {
        val status = intArrayOf(PRIMER_MACHINE_OK)
        val raw = api.sceneDrawnFields(requireHandle(), shown.journey, shown.instance, status)
        if (status[0] == PRIMER_MACHINE_UNKNOWN_INSTANCE ||
            status[0] == PRIMER_MACHINE_JNI_UNAVAILABLE
        ) {
            return emptyList()
        }
        checkStatus(status[0], "sceneDrawnFields")
        return raw.orEmpty().map { it.toMachineDrawnField() }
    }

    /**
     * Drives an active `move` transition interactively at finger [progress] in `[0.0, 1.0]`
     * (`primer_machine_move_scrub`). Non-finite inputs, stale instances, and older runtimes
     * lacking `primer_machine_move_scrub` return cleanly as no-ops.
     */
    fun moveScrub(journey: Long, instance: Long, progress: Float) {
        if (!progress.isFinite()) return
        val status = api.moveScrub(requireHandle(), journey, instance, progress)
        if (status == PRIMER_MACHINE_UNKNOWN_INSTANCE || status == PRIMER_MACHINE_JNI_UNAVAILABLE) {
            return
        }
        checkStatus(status, "moveScrub")
    }

    fun moveScrub(shown: PrimerMachineShown, progress: Float) {
        moveScrub(shown.journey, shown.instance, progress)
    }

    /**
     * Releases an interactively scrubbed `move` transition to settle toward `1.0`
     * ([commit] == `true`) or back to `0.0` ([commit] == `false`) with release [velocity]
     * (`primer_machine_move_release`). Non-finite inputs, stale instances, and older runtimes
     * lacking `primer_machine_move_release` return cleanly as no-ops.
     */
    fun moveRelease(journey: Long, instance: Long, commit: Boolean, velocity: Float) {
        if (!velocity.isFinite()) return
        val status = api.moveRelease(requireHandle(), journey, instance, commit, velocity)
        if (status == PRIMER_MACHINE_UNKNOWN_INSTANCE || status == PRIMER_MACHINE_JNI_UNAVAILABLE) {
            return
        }
        checkStatus(status, "moveRelease")
    }

    fun moveRelease(shown: PrimerMachineShown, commit: Boolean, velocity: Float) {
        moveRelease(shown.journey, shown.instance, commit, velocity)
    }

    override fun close() {
        val current = handle
        if (current == 0L) return
        val status = api.sessionFree(current)
        if (status != PRIMER_MACHINE_BUSY) {
            handle = 0L
        }
    }

    private fun updateTold(transform: (PrimerMachineTold) -> PrimerMachineTold) {
        while (true) {
            val current = toldRef.get()
            if (toldRef.compareAndSet(current, transform(current))) return
        }
    }

    private fun PrimerMachineSwipeGesture.nativeValue(): Int = when (this) {
        PrimerMachineSwipeGesture.DOWN -> 0
        PrimerMachineSwipeGesture.BACK -> 1
    }

    companion object {
        fun open(
            plan: ByteArray,
            views: ByteArray,
            api: PrimerMachineNativeApi = JniPrimerMachineNativeApi,
        ): PrimerMachineNativeSession {
            if (!api.isAvailable) {
                throw PrimerMachineError.Fault("libnux_machine_capi is unavailable")
            }
            val planNameOut = LongArray(1)
            val refusalsOut = arrayOfNulls<String>(1)
            val statusOut = intArrayOf(PRIMER_MACHINE_OK)
            val handle = api.sessionOpen(plan, views, planNameOut, refusalsOut, statusOut)
            if (statusOut[0] == PRIMER_MACHINE_REFUSED) {
                throw PrimerMachineError.BytesRefused(
                    refusalsOut[0]?.takeIf(String::isNotBlank) ?: "Nux machine refused plan/views",
                )
            }
            checkStatus(statusOut[0], "sessionOpen")
            if (handle == 0L) throw PrimerMachineError.Fault("nux_machine_session_open returned null handle")
            return PrimerMachineNativeSession(handle, planNameOut[0], api)
        }

        internal fun checkDeliveryStatus(status: Int, op: String) {
            if (status == PRIMER_MACHINE_OK || status == PRIMER_MACHINE_TOO_MUCH_UNSAID) return
            checkStatus(status, op)
        }

        internal fun checkStatus(status: Int, op: String) {
            when (status) {
                PRIMER_MACHINE_OK -> return
                PRIMER_MACHINE_ENDED -> throw PrimerMachineError.Ended("Nux machine ended during $op")
                PRIMER_MACHINE_UNKNOWN_CALL -> throw PrimerMachineError.UnknownCall("Unknown call during $op")
                PRIMER_MACHINE_NO_RECORD -> throw PrimerMachineError.NoRecord("No record open during $op")
                PRIMER_MACHINE_BYTES_REFUSED,
                PRIMER_MACHINE_DISK_REFUSED,
                PRIMER_MACHINE_REFUSED -> throw PrimerMachineError.BytesRefused("Machine refused bytes during $op (status=$status)")
                PRIMER_MACHINE_FAULTED -> throw PrimerMachineError.Fault("Machine faulted during $op")
                PRIMER_MACHINE_JNI_UNAVAILABLE -> throw PrimerMachineError.Fault("Native Nux machine bridge unavailable during $op")
                else -> throw PrimerMachineError.Fault("Nux machine $op failed with status=$status")
            }
        }
    }
}

/** [PrimerMachineSessionFactory] opening real native [PrimerMachineNativeSession]s. */
internal class PrimerMachineNativeSessionFactory(
    private val api: PrimerMachineNativeApi = JniPrimerMachineNativeApi,
) : PrimerMachineSessionFactory {
    override fun open(plan: ByteArray, views: ByteArray): PrimerMachineSession =
        PrimerMachineNativeSession.open(plan, views, api)
}
