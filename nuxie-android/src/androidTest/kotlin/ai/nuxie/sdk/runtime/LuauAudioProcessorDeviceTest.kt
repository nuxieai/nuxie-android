package ai.nuxie.sdk.runtime

import ai.nuxie.nux.NuxConfiguration
import ai.nuxie.nux.NuxLoader
import ai.nuxie.nux.NuxSource
import ai.nuxie.nux.NuxStandaloneFallbackStore
import ai.nuxie.nux.NuxSurfaceView
import ai.nuxie.nux.NuxTrustPolicy
import ai.nuxie.sdk.nux.AndroidAudioProcessorSink
import ai.nuxie.sdk.nux.AndroidNuxPlatformFonts
import ai.nuxie.sdk.nux.NuxMachineEdge
import ai.nuxie.sdk.nux.NuxMachineEdgeFault
import ai.nuxie.sdk.nux.NuxMachineEdgeReport
import ai.nuxie.sdk.nux.NuxMachinePageSemantics
import ai.nuxie.sdk.nux.NuxMachineShown
import ai.nuxie.sdk.nux.Scene3dAudioBackend
import ai.nuxie.sdk.nux.Scene3dAudioPlayer
import android.app.UiAutomation
import android.content.Context
import android.content.Intent
import android.graphics.SurfaceTexture
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.view.Surface
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end Android device qualification for live Luau synthesized audio
 * (`Audio.start(...)` -> `nux_player_audio_processor_*` / `nux_audio_mixer_*`
 * -> native AAudio / AudioTrack output sink, UNIV-9145).
 */
@SdkSuppress(minSdkVersion = 26)
class LuauAudioProcessorDeviceTest {

    private fun copyAssetToCache(assetPath: String, fileName: String): File {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val outFile = File(instrumentation.targetContext.cacheDir, fileName)
        instrumentation.context.assets.open(assetPath).use { input ->
            outFile.outputStream().use { output -> input.copyTo(output) }
        }
        return outFile
    }

    private fun findNodeByText(root: AccessibilityNodeInfo?, target: String): AccessibilityNodeInfo? {
        if (root == null) return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.addLast(root)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            val text = current.text?.toString()
            val desc = current.contentDescription?.toString()
            if (text == target || desc == target) {
                return current
            }
            for (i in 0 until current.childCount) {
                current.getChild(i)?.let(queue::addLast)
            }
        }
        return null
    }

    private fun waitForNode(
        uiAutomation: UiAutomation,
        target: String,
        timeoutMillis: Long = 10_000L,
    ): AccessibilityNodeInfo? {
        val deadline = SystemClock.uptimeMillis() + timeoutMillis
        while (SystemClock.uptimeMillis() < deadline) {
            val found = findNodeByText(uiAutomation.rootInActiveWindow, target)
            if (found != null) return found
            SystemClock.sleep(100L)
        }
        return null
    }

    @Test
    fun choirExperiencePlaysLiveSynthesizedAudioEndToEnd() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val preTapDelayMillis = args.getString("nuxChoirPreTapDelayMs")?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val holdMillis = args.getString("nuxChoirHoldMs")?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val bundleFile = copyAssetToCache("nux/choir.nux", "choir-live.nux")
        val uiAutomation = instrumentation.getUiAutomation(
            UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES,
        )
        val audioManager = instrumentation.targetContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val intent = Intent(instrumentation.targetContext, SurfaceCompatibilityHostActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val activity = instrumentation.startActivitySync(intent) as SurfaceCompatibilityHostActivity
        var surfaceView: NuxSurfaceView? = null
        try {
            instrumentation.runOnMainSync {
                val nuxView = NuxSurfaceView(
                    context = activity,
                    source = NuxSource.Archive(
                        file = bundleFile,
                        trust = NuxTrustPolicy.Development(),
                    ),
                    configuration = NuxConfiguration(),
                )
                surfaceView = nuxView
                activity.setContentView(
                    nuxView,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
            }
            instrumentation.waitForIdleSync()

            var singLowButton = waitForNode(uiAutomation, "Sing low")
            assertNotNull("Expected 'Sing low' button in choir.nux accessibility tree", singLowButton)
            if (preTapDelayMillis > 0L) {
                SystemClock.sleep(preTapDelayMillis)
                singLowButton = waitForNode(uiAutomation, "Sing low") ?: singLowButton
            }
            assertTrue(
                "Expected ACTION_CLICK on 'Sing low' to succeed",
                singLowButton!!.performAction(AccessibilityNodeInfo.ACTION_CLICK),
            )
            assertNotNull(
                "Expected tapping 'Sing low' to update choir text to 'Singer 1'",
                waitForNode(uiAutomation, "Singer 1", timeoutMillis = 4_000L),
            )

            // Wait for Android AudioFlinger to report active output from our live AAudio stream.
            val deadline = SystemClock.uptimeMillis() + 4_000L
            var musicActive = false
            while (SystemClock.uptimeMillis() < deadline) {
                if (audioManager.isMusicActive) {
                    musicActive = true
                    break
                }
                SystemClock.sleep(50L)
            }
            assertTrue(
                "Expected AudioManager.isMusicActive == true while choir.nux Luau audio processor is singing",
                musicActive,
            )

            if (holdMillis > 0L) {
                SystemClock.sleep(holdMillis)
            } else {
                SystemClock.sleep(300L)
            }
        } finally {
            instrumentation.runOnMainSync {
                surfaceView?.teardown()
                activity.finish()
            }
            bundleFile.delete()
        }
    }

    @Test
    fun choirMixerSynthesizesNonSilentFinitePcmAndStreamsThroughNativeAAudio() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val runtime = NuxieRuntime.shared
        assertTrue("Expected native Nux runtime to be available", runtime.isAvailable)

        val bundleFile = copyAssetToCache("nux/choir.nux", "choir-pcm.nux")
        val surfaceTexture = SurfaceTexture(0).apply { setDefaultBufferSize(400, 800) }
        val surface = Surface(surfaceTexture)
        val lane = NuxieRuntimeLane()

        val capturedMixer = AtomicReference<NuxAudioProcessorMixer?>(null)
        val latestSemantics = AtomicReference<Pair<NuxMachineShown, NuxMachinePageSemantics>?>(null)
        val lastFault = AtomicReference<NuxMachineEdgeFault?>(null)

        val spyingBackend = object : Scene3dAudioBackend {
            override fun startVoice(
                id: Long,
                path: String,
                bytes: ByteArray,
                volume: Float,
                pitch: Float,
                looping: Boolean,
                muted: Boolean,
                paused: Boolean,
                onEnded: (Long) -> Unit,
            ): Boolean = true

            override fun stopVoice(id: Long) {}
            override fun setMuted(muted: Boolean) {}
            override fun setPaused(paused: Boolean) {}
            override fun invalidateClip(path: String) {}
            override fun release() {}

            override fun attachProcessorMixer(
                id: Long,
                mixer: NuxAudioProcessorMixer,
                muted: Boolean,
                paused: Boolean,
            ): Boolean {
                capturedMixer.set(mixer)
                return true
            }
        }

        val audioPlayer = Scene3dAudioPlayer(
            sampleRate = 48_000,
            enableIdleMonitor = false,
            backend = spyingBackend,
        )
        var edge: NuxMachineEdge? = null
        try {
            val loadedBundle = NuxLoader(context).load(
                NuxSource.Archive(
                    file = bundleFile,
                    trust = NuxTrustPolicy.Development(),
                ),
            )
            val session = NuxMachineNativeSessionFactory().open(loadedBundle.planBytes()) as NuxMachineNativeSession
            val startEvent = session.startEvents().firstOrNull() ?: "start"

            val createdEdge = NuxMachineEdge(
                session = session,
                store = NuxStandaloneFallbackStore,
                byteSource = loadedBundle.asMachineByteSource(),
                keepDisk = null,
                tracked = {},
                serverCall = {},
                onReport = { report ->
                    if (report is NuxMachineEdgeReport.Fault) {
                        lastFault.set(report.fault)
                    }
                },
                runtime = runtime,
                rendererFactory = { w, h -> runtime.newAndroidVulkanRenderer(w, h) },
                ownsCreatedRenderer = true,
                platformFontBytes = AndroidNuxPlatformFonts.shared::load,
                onPageSemantics = { shown, semantics ->
                    latestSemantics.set(shown to semantics)
                },
                isAccessibilityEnabled = { true },
                dispatcher = Dispatchers.Default,
                presenterDispatcher = Dispatchers.Default,
                runtimeDispatcher = lane.asDispatcher(),
                runtimeLane = lane,
                workDispatcher = Dispatchers.Default,
                trustsNativeShaders = loadedBundle.trustsNativeShaders,
                scene3dAudio = audioPlayer,
                renderPages = true,
            )
            edge = createdEdge

            var nowMs = 1_000L
            createdEdge.start(event = startEvent, values = emptyMap(), nowMillis = nowMs)

            // Wait for initial screen presentation & attach offscreen Surface so layout/semantics settle.
            val shown = session.readPresented().firstOrNull { it.isPage }?.shown
            assertNotNull("Expected choir.nux to present an initial page (fault=${lastFault.get()})", shown)
            createdEdge.attachSurface(shown!!, surface, 400, 800, 1f)
            createdEdge.requestSemantics(shown)

            var singLowNodeId: Long? = null
            var captureId: java.util.UUID? = null
            for (frame in 0 until 60) {
                nowMs += 16L
                createdEdge.renderFrame(
                    nowMillis = nowMs,
                    elapsedSeconds = 1.0 / 60.0,
                    monotonicSeconds = nowMs / 1_000.0,
                )
                val pair = latestSemantics.get()
                val node = pair?.second?.tree?.nodes?.firstOrNull {
                    it.label == "Sing low" || it.value == "Sing low"
                }
                if (node != null) {
                    singLowNodeId = node.id
                    captureId = pair.second.captureId
                    break
                }
                SystemClock.sleep(25L)
            }
            assertEquals("Unexpected edge fault before Sing low", null, lastFault.get())
            assertNotNull("Expected 'Sing low' semantic node on choir.nux page", singLowNodeId)

            // Activate 'Sing low' so choir.luau posts a live note to its voice.luau processor.
            createdEdge.queueSemanticAction(
                shown = shown,
                captureId = captureId!!,
                nodeId = singLowNodeId!!,
                action = NativeSemanticAction.TAP,
            )
            repeat(6) {
                nowMs += 16L
                createdEdge.renderFrame(
                    nowMillis = nowMs,
                    elapsedSeconds = 1.0 / 60.0,
                    monotonicSeconds = nowMs / 1_000.0,
                )
                SystemClock.sleep(10L)
            }
            assertTrue(
                "Expected async processor reconciliation to settle",
                audioPlayer.awaitProcessorReconciliationForTesting(2_000L),
            )

            val mixer = capturedMixer.get()
            assertNotNull(
                "Expected NuxMachineEdge to attach a live NuxAudioProcessorMixer for choir.nux",
                mixer,
            )
            assertTrue(
                "Expected active Luau audio processor count > 0, got ${mixer!!.activeCount()}",
                mixer.activeCount() > 0,
            )
            assertEquals(1, audioPlayer.activeProcessorMixerCount)

            // Pull 4096 stereo Float32 frames directly from the retained mixer and verify real audio.
            val chunkFrames = 256
            val channels = 2
            val block = FloatArray(chunkFrames * channels)
            var totalFrames = 0
            var peak = 0f
            var sumSq = 0.0
            repeat(16) {
                val rendered = mixer.renderInterleaved(block, chunkFrames, channels, 48_000)
                assertEquals("Expected full stereo block render", chunkFrames, rendered)
                totalFrames += rendered
                for (sample in block) {
                    assertTrue("Audio sample must be finite, got $sample", sample.isFinite())
                    assertTrue("Audio sample must be clamped to [-1, 1], got $sample", sample in -1.0f..1.0f)
                    val magnitude = abs(sample)
                    if (magnitude > peak) peak = magnitude
                    sumSq += sample.toDouble() * sample.toDouble()
                }
            }
            val rms = sqrt(sumSq / (totalFrames * channels).toDouble()).toFloat()
            assertTrue(
                "Expected audible non-silent synthesized PCM waveform from choir.nux (peak=$peak, rms=$rms)",
                peak > 0.01f && rms > 0.001f,
            )

            // Exercise the real native AAudio stream & AndroidAudioProcessorSink directly.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val rawMixer = mixer.retainRawHandle()
                assertTrue("Expected non-zero retained NuxAudioMixer handle", rawMixer != 0L)
                try {
                    val stream = NuxieRuntimeBridge.nativeAudioStreamOpen(48_000, 2, false)
                    assertTrue("Expected native AAudio stream open to succeed on API >= 26", stream != 0L)
                    try {
                        val actualSr = NuxieRuntimeBridge.nativeAudioStreamActualSampleRate(stream)
                        assertTrue("Expected positive AAudio actual sample rate, got $actualSr", actualSr > 0)
                        assertTrue(NuxieRuntimeBridge.nativeAudioStreamAttachMixer(stream, 1L, rawMixer))
                        SystemClock.sleep(150L)
                        NuxieRuntimeBridge.nativeAudioStreamSetMuted(stream, true)
                        SystemClock.sleep(40L)
                        NuxieRuntimeBridge.nativeAudioStreamSetMuted(stream, false)
                        assertTrue(NuxieRuntimeBridge.nativeAudioStreamSetPaused(stream, true))
                        assertTrue(NuxieRuntimeBridge.nativeAudioStreamSetPaused(stream, false))
                        assertFalse(NuxieRuntimeBridge.nativeAudioStreamNeedsRestart(stream))
                        assertTrue(NuxieRuntimeBridge.nativeAudioStreamDetachMixer(stream, 1L))
                    } finally {
                        NuxieRuntimeBridge.nativeAudioStreamClose(stream)
                    }
                } finally {
                    mixer.releaseRawHandle(rawMixer)
                }
            }

            val sink = AndroidAudioProcessorSink(sampleRate = 48_000)
            try {
                assertTrue(sink.attach(id = 7L, mixer = mixer, muted = false, paused = false))
                SystemClock.sleep(100L)
                sink.setMuted(true)
                sink.setPaused(true)
                sink.setPaused(false)
                sink.setMuted(false)
                sink.detach(7L)
            } finally {
                sink.release()
            }

            // Closing the edge detaches processor mixers and closes the retained handle cleanly.
            createdEdge.close()
            edge = null
            assertEquals(0, audioPlayer.activeProcessorMixerCount)
            assertTrue("Expected retained NuxAudioProcessorMixer to close on edge teardown", mixer.isClosed)
        } finally {
            runCatching { edge?.close() }
            audioPlayer.release()
            surface.release()
            surfaceTexture.release()
            lane.shutdown()
            assertTrue("Runtime lane must drain cleanly", lane.awaitQuiescence(2_000))
            bundleFile.delete()
        }
    }
}
