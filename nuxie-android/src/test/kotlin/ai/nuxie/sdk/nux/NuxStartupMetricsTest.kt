package ai.nuxie.sdk.nux

import ai.nuxie.sdk.runtime.NativeCallResult
import ai.nuxie.sdk.runtime.NativeFocusInput
import ai.nuxie.sdk.runtime.NativeMachinePresented
import ai.nuxie.sdk.runtime.NativeMachineSceneAsset
import ai.nuxie.sdk.runtime.NativePlayerInput
import ai.nuxie.sdk.runtime.NativePlayerPointer
import ai.nuxie.sdk.runtime.NativePlayerStepOutcome
import ai.nuxie.sdk.runtime.NUX_MACHINE_ASSET_PICTURE
import ai.nuxie.sdk.runtime.NuxMachineNativeSession
import ai.nuxie.sdk.runtime.NuxieFocusState
import ai.nuxie.sdk.runtime.NuxieRuntime
import ai.nuxie.sdk.runtime.NuxieRuntimeWindow
import ai.nuxie.sdk.runtime.NuxieTypedRuntimeNative
import ai.nuxie.sdk.runtime.RecordingMachineNativeApi
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NuxStartupMetricsTest {

    @Test
    fun recordsAllStartupSpansFirstWriteWinsAndCountsSyncRoundTripsOnlyBeforePaint() {
        val fakeNanos = AtomicLong(1_000_000_000L)
        val fakeEpoch = AtomicLong(1_700_000_000_000L)
        val metrics = NuxStartupMetrics(
            elapsedNanos = fakeNanos::get,
            epochMillis = fakeEpoch::get,
        )

        // Initially empty.
        val initial = metrics.snapshot()
        assertNull(initial.t0Configure)
        assertNull(initial.tCacheHydrated)
        assertNull(initial.tSyncStarted)
        assertNull(initial.tSyncFinished)
        assertNull(initial.tScreen1Opened)
        assertNull(initial.tFirstVblankPainted)
        assertFalse(initial.warmCacheShimmerShown)
        assertEquals(0, initial.syncRoundTripsBeforePaint)

        // t0 = 1000ms
        metrics.markConfigureStarted()
        // Duplicate configure call must NOT overwrite t0.
        fakeNanos.addAndGet(50_000_000L)
        fakeEpoch.addAndGet(50L)
        metrics.markConfigureStarted()

        // tCacheHydrated = +10ms from original t0 (set explicit nanos to verify first-write-wins)
        metrics.markCacheHydrated(hasWarmCatalog = true, atNanos = 1_010_000_000L)
        metrics.markCacheHydrated(hasWarmCatalog = false, atNanos = 1_999_000_000L)

        // tGfxReady = +12ms from original t0 (first-write-wins)
        metrics.markGfxReady(atNanos = 1_012_000_000L)
        metrics.markGfxReady(atNanos = 1_999_000_000L)

        // Two sync round trips occur before first paint.
        metrics.markSyncStarted(atNanos = 1_015_000_000L)
        metrics.markSyncFinished(atNanos = 1_125_000_000L)
        metrics.markSyncStarted(atNanos = 1_130_000_000L)
        metrics.markSyncFinished(atNanos = 1_200_000_000L)

        // Shimmer shown on warm cache before paint.
        metrics.markShimmerShown()

        // Screen 1 opened and first vblank painted.
        metrics.markScreen1Opened(atNanos = 1_210_000_000L)
        metrics.markScreen1Opened(atNanos = 1_999_000_000L)
        metrics.markFirstVblankPainted(atNanos = 1_240_000_000L)
        metrics.markFirstVblankPainted(atNanos = 2_000_000_000L)

        // Post-paint syncs must NOT increment syncRoundTripsBeforePaint or overwrite tSyncStarted.
        metrics.markSyncStarted(atNanos = 2_500_000_000L)
        metrics.markSyncFinished(atNanos = 2_600_000_000L)

        // Transport protocol recording is first-write-wins and ignores blanks.
        metrics.markTransportProtocol("   ")
        metrics.markTransportProtocol("h3")
        metrics.markTransportProtocol("h1")

        val snap = metrics.snapshot()
        assertEquals("h3", snap.negotiatedProtocol)
        assertEquals(1_000_000_000L, snap.t0Configure)
        assertEquals(1_700_000_000_000L, snap.t0ConfigureEpochMillis)
        assertEquals(1_010_000_000L, snap.tCacheHydrated)
        assertEquals(1_012_000_000L, snap.tGfxReady)
        assertEquals(1_015_000_000L, snap.tSyncStarted)
        assertEquals(1_125_000_000L, snap.tSyncFinished)
        assertEquals(1_210_000_000L, snap.tScreen1Opened)
        assertEquals(1_240_000_000L, snap.tFirstVblankPainted)
        assertTrue(snap.warmCacheShimmerShown)
        assertEquals(2, snap.syncRoundTripsBeforePaint)

        assertEquals(10L, snap.cacheHydrationDurationMillis)
        assertEquals(12L, snap.gfxInitDurationMillis)
        assertEquals(110L, snap.syncDurationMillis)
        assertEquals(210L, snap.screen1OpenDurationMillis)
        assertEquals(240L, snap.firstVblankPaintDurationMillis)
    }

    @Test
    fun coldLaunchShimmerDoesNotSetWarmCacheShimmerShownAndWarmZeroRttRecordsZeroSyncs() {
        val cold = NuxStartupMetrics(elapsedNanos = { 100_000_000L }, epochMillis = { 1000L })
        cold.markConfigureStarted()
        cold.markCacheHydrated(hasWarmCatalog = false)
        cold.markShimmerShown()
        cold.markFirstVblankPainted()
        assertFalse("Cold cache shimmer must not mark warmCacheShimmerShown", cold.snapshot().warmCacheShimmerShown)

        val warmFast = NuxStartupMetrics(elapsedNanos = { 200_000_000L }, epochMillis = { 2000L })
        warmFast.markConfigureStarted()
        warmFast.markCacheHydrated(hasWarmCatalog = true)
        warmFast.markScreen1Opened()
        warmFast.markFirstVblankPainted()
        // Sync arriving after paint must keep syncRoundTripsBeforePaint == 0 and ignore late shimmer.
        warmFast.markShimmerShown()
        warmFast.markSyncStarted()
        warmFast.markSyncFinished()

        val warmSnap = warmFast.snapshot()
        assertFalse(warmSnap.warmCacheShimmerShown)
        assertEquals(0, warmSnap.syncRoundTripsBeforePaint)
        assertNotNull(warmSnap.tFirstVblankPainted)
    }

    @Test
    fun edgeRecordsScreen1OpenedAndFirstVblankPaintedWithoutPrematureWarmShimmer() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val nanos = AtomicLong(10_000_000L)
        val metrics = NuxStartupMetrics(elapsedNanos = { nanos.addAndGet(5_000_000L) })
        metrics.markConfigureStarted()
        metrics.markCacheHydrated(hasWarmCatalog = true)

        val shown = NuxMachineShown(1L, 99L)
        val machineApi = RecordingMachineNativeApi().apply {
            presentedResult = arrayOf(
                NativeMachinePresented(
                    journey = shown.journey,
                    instance = shown.instance,
                    route = "screen_1",
                    presentation = 2,
                    detents = emptyArray(),
                    swipePolicyKind = 0,
                    swipeControl = null,
                    swipeDownWould = 0,
                    swipeBackWould = 0,
                    pageJourney = shown.journey,
                    pageInstance = shown.instance,
                ),
            )
            sceneAssetsResult = arrayOf(
                NativeMachineSceneAsset(NUX_MACHINE_ASSET_PICTURE, "assets/hero.png"),
            )
        }
        val runtimeNative = object : NuxieTypedRuntimeNative {
            override val isAvailable: Boolean = true
            override fun newAndroidVulkanRenderer(pixelWidth: Int, pixelHeight: Int): Long = 10L
            override fun freeRenderer(handle: Long) = Unit
            override fun releaseWindow(handle: Long) = Unit
            override fun attachRendererSurface(rendererHandle: Long, windowHandle: Long): Int = 0
            override fun detachRendererSurface(rendererHandle: Long): Int = 0
            override fun resizeRenderer(rendererHandle: Long, pixelWidth: Int, pixelHeight: Int): Int = 0
            override fun renderAndPresent(
                rendererHandle: Long,
                playerHandle: Long,
                windowHandle: Long,
                clearColor: Int,
                layoutScaleFactor: Float,
            ): Int = 1 // PRESENTED
            override fun newEmptyFile(rendererHandle: Long, width: Float, height: Float): Long = 20L
            override fun registerFileImage(
                fileHandle: Long,
                name: String,
                bytes: ByteArray,
                width: Float,
                height: Float,
            ): Int = 0
            override fun freeFile(handle: Long) = Unit
            override fun newDefaultArtboard(fileHandle: Long): Long = 30L
            override fun freeArtboard(handle: Long) = Unit
            override fun newDefaultPlayer(artboardHandle: Long): Long = 40L
            override fun freePlayer(handle: Long) = Unit
            override fun playerKind(playerHandle: Long): NativeCallResult<Int> = NativeCallResult(0, 1)
            override fun playerFocusState(playerHandle: Long): NativeCallResult<NuxieFocusState> =
                NativeCallResult(0, NuxieFocusState(false, false))
            override fun enableSemantics(playerHandle: Long): Int = 0
            override fun setPlayerLayoutSize(playerHandle: Long, width: Float, height: Float): Int = 0
            override fun stepPlayer(
                playerHandle: Long,
                inputs: List<NativePlayerInput>,
                pointers: List<NativePlayerPointer>,
                elapsedSeconds: Float,
                correlationId: Long,
                textRunNames: List<String>,
                focusInputs: List<NativeFocusInput>,
            ): NativeCallResult<NativePlayerStepOutcome> = NativeCallResult(
                0,
                NativePlayerStepOutcome(false, IntArray(0), emptyArray(), emptyArray(), emptyArray()),
            )
        }
        val runtime = NuxieRuntime(runtimeNative)
        val renderer = runtime.newAndroidVulkanRenderer(390, 844)!!
        val session = NuxMachineNativeSession.open(byteArrayOf(1), machineApi)

        val edge = NuxMachineEdge(
            session = session,
            store = object : NuxMachineStore {
                override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> =
                    CompletableDeferred(NuxMachineReply.Answer(emptyList()))
            },
            byteSource = object : NuxMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = byteArrayOf(1, 2, 3, 4)
            },
            keepDisk = { true },
            tracked = {},
            serverCall = { _ -> },
            onReport = {},
            runtime = runtime,
            rendererProvider = { renderer },
            dispatcher = dispatcher,
            startupMetrics = metrics,
        )

        // Start emits Waiting while fetching assets, then opens Screen 1. Waiting alone
        // must NOT mark warmCacheShimmerShown — only an actual shimmer draw in
        // ExperienceLoadingView records shimmer visibility.
        edge.start("open", emptyMap(), nowMillis = 1_000L)
        advanceUntilIdle()

        val afterOpen = metrics.snapshot()
        assertFalse(
            "Waiting state alone must not mark warmCacheShimmerShown before shimmer paints",
            afterOpen.warmCacheShimmerShown,
        )
        assertNotNull("openPage must record tScreen1Opened", afterOpen.tScreen1Opened)
        assertNull("tFirstVblankPainted must still be null before renderAndPresent", afterOpen.tFirstVblankPainted)

        // Attach window and render first frame -> records tFirstVblankPainted.
        edge.attachWindow(shown, NuxieRuntimeWindow(77L, runtimeNative), 780, 1688, 2f)
        edge.renderFrame(nowMillis = 1_016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016)
        advanceUntilIdle()

        val afterPaint = metrics.snapshot()
        assertNotNull("renderAndPresent(PRESENTED) must record tFirstVblankPainted", afterPaint.tFirstVblankPainted)
        assertTrue(afterPaint.tFirstVblankPainted!! > afterPaint.tScreen1Opened!!)

        edge.close()
        renderer.close()
    }
}
