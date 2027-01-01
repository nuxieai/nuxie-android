package ai.nuxie.sdk.runtime

import ai.nuxie.nux.NuxConfiguration
import ai.nuxie.nux.NuxSource
import ai.nuxie.nux.NuxSurfaceView
import ai.nuxie.nux.NuxTrustPolicy
import ai.nuxie.sdk.nux.AndroidNuxPageSurfaceView
import ai.nuxie.sdk.nux.AndroidNuxPageView
import ai.nuxie.sdk.nux.NuxMachineAssets
import ai.nuxie.sdk.nux.NuxMachinePageSemantics
import ai.nuxie.sdk.nux.NuxMachinePresentation
import ai.nuxie.sdk.nux.NuxMachinePresented
import ai.nuxie.sdk.nux.NuxMachineShown
import android.app.UiAutomation
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end Android device qualification verifying that [NuxSurfaceView] and
 * [AndroidNuxPageView] expose engine-drawn headings, text, and buttons to
 * Android accessibility services (including TalkBack) and execute semantic
 * button activation on live Vulkan frames.
 */
class NuxMachineTalkBackDeviceTest {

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
    fun experienceExposesTextAndActivatesButtonThroughAccessibilityService() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val holdMillis = args.getString("nuxTalkBackHoldMs")?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val bundleFile = copyAssetToCache("nux/talkback-counter.nux", "talkback-counter.nux")
        val uiAutomation = instrumentation.getUiAutomation(
            UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES,
        )
        val intent = Intent(instrumentation.targetContext, SurfaceCompatibilityHostActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val activity = instrumentation.startActivitySync(intent) as SurfaceCompatibilityHostActivity
        var surfaceView: NuxSurfaceView? = null
        try {
            instrumentation.runOnMainSync {
                val rootLayout = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                }
                val nativeControl = Button(activity).apply {
                    text = "Native Host Control"
                    var clicks = 0
                    setOnClickListener {
                        clicks += 1
                        text = "Native Clicked $clicks"
                    }
                }
                val nuxView = NuxSurfaceView(
                    context = activity,
                    source = NuxSource.Archive(
                        file = bundleFile,
                        trust = NuxTrustPolicy.Development(),
                    ),
                    configuration = NuxConfiguration(),
                )
                surfaceView = nuxView
                rootLayout.addView(
                    nativeControl,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
                rootLayout.addView(
                    nuxView,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        0,
                        1f,
                    ),
                )
                activity.setContentView(rootLayout)
            }
            instrumentation.waitForIdleSync()

            val title = waitForNode(uiAutomation, "Welcome to Nux")
            assertNotNull("Expected engine-drawn text 'Welcome to Nux' in accessibility tree", title)
            val titleBounds = Rect()
            title!!.getBoundsInScreen(titleBounds)
            assertTrue("Expected non-empty screen bounds for title, got $titleBounds", !titleBounds.isEmpty)

            val initialCount = waitForNode(uiAutomation, "Count is 0")
            assertNotNull("Expected engine-drawn text 'Count is 0' in accessibility tree", initialCount)

            val activateButton = waitForNode(uiAutomation, "Activate button")
            assertNotNull("Expected engine-drawn button 'Activate button' in accessibility tree", activateButton)
            assertEquals("android.widget.Button", activateButton!!.className?.toString())
            assertTrue("Expected 'Activate button' to be clickable", activateButton.isClickable)
            assertTrue("Expected 'Activate button' to be enabled", activateButton.isEnabled)
            assertTrue(
                "Expected ACTION_CLICK on 'Activate button'",
                activateButton.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK },
            )

            if (holdMillis > 0L) {
                SystemClock.sleep(holdMillis)
                return
            }

            assertTrue(
                "Expected ACTION_CLICK on 'Activate button' to be accepted",
                activateButton.performAction(AccessibilityNodeInfo.ACTION_CLICK),
            )

            val updatedCount = waitForNode(uiAutomation, "Count is 1", timeoutMillis = 6_000L)
            assertNotNull(
                "Expected semantic button activation to update engine text to 'Count is 1'",
                updatedCount,
            )
        } finally {
            instrumentation.runOnMainSync {
                surfaceView?.teardown()
                activity.finish()
            }
            bundleFile.delete()
        }
    }

    @Test
    fun headingLevelAndRootParentNormalizationProjectOverAndroidIpc() {
        val runtime = NuxieRuntime.shared
        assertTrue(runtime.isAvailable)
        val commands = NxcbTestBuilder(runtime.sceneCommandSchemaDigest())
            .addSizedLayoutBox(1L, 2L, 360f, 240f)
            .createChild(3L, NxcbTestBuilder.TYPE_SEMANTIC_DATA, 1L)
            .setUnsigned(3L, NxcbTestBuilder.PROP_SEMANTIC_ROLE, NativeSemanticRole.TEXT)
            .setUnsigned(3L, PROP_SEMANTIC_HEADING_LEVEL, 1)
            .setText(3L, NxcbTestBuilder.PROP_SEMANTIC_LABEL, "Section Heading")
            .finish()

        val renderer = checkNotNull(runtime.newAndroidVulkanRenderer(360, 240))
        val typedTree = try {
            val file = checkNotNull(runtime.newEmptyFile(renderer, 360f, 240f))
            try {
                val artboard = checkNotNull(file.newArtboard())
                try {
                    val player = checkNotNull(artboard.newPlayer())
                    try {
                        player.enableSemantics()
                        player.installOneShotSceneCommands(commands)
                        player.setLayoutSize(360f, 240f)
                        player.stepTyped(elapsedSeconds = 0.0)
                        renderer.renderToCpuFrame(player, 0xff000000.toInt(), 1f)
                        val snapshot = player.captureSemantics()
                        try {
                            assertEquals(1, snapshot.tree.nodes.size)
                            assertEquals(-1, snapshot.tree.nodes.single().parentId)
                            assertEquals(1, snapshot.tree.nodes.single().headingLevel)
                            snapshot.tree
                        } finally {
                            snapshot.close()
                        }
                    } finally {
                        player.close()
                    }
                } finally {
                    artboard.close()
                }
            } finally {
                file.close()
            }
        } finally {
            renderer.close()
        }

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val uiAutomation = instrumentation.getUiAutomation(
            UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES,
        )
        val intent = Intent(instrumentation.targetContext, SurfaceCompatibilityHostActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val activity = instrumentation.startActivitySync(intent) as SurfaceCompatibilityHostActivity
        val pageViewRef = AtomicReference<AndroidNuxPageView?>(null)
        try {
            instrumentation.runOnMainSync {
                val shown = NuxMachineShown(journey = 1L, instance = 1L)
                val surface = AndroidNuxPageSurfaceView(
                    context = activity,
                    shown = shown,
                    onSurfaceAvailable = { _, _, _, _, _ -> },
                    onSurfaceSizeChanged = { _, _, _, _ -> },
                    onSurfaceDestroyed = {},
                    onPointers = { _, _ -> },
                )
                val pageView = AndroidNuxPageView(
                    context = activity,
                    presented = NuxMachinePresented(
                        shown = shown,
                        route = "heading",
                        presentation = NuxMachinePresentation.COVER,
                    ),
                    initialAssets = NuxMachineAssets.Ready,
                    contentView = surface,
                )
                pageViewRef.set(pageView)
                activity.setContentView(
                    pageView,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
                pageView.reachable = true
                pageView.applySemantics(
                    NuxMachinePageSemantics(
                        captureId = UUID.randomUUID(),
                        tree = typedTree,
                    ),
                )
            }
            instrumentation.waitForIdleSync()

            val heading = waitForNode(uiAutomation, "Section Heading")
            assertNotNull("Expected heading 'Section Heading' in Android accessibility tree", heading)
            if (Build.VERSION.SDK_INT >= 28) {
                assertTrue("Expected 'Section Heading' to have isHeading=true", heading!!.isHeading)
            }
        } finally {
            instrumentation.runOnMainSync {
                pageViewRef.get()?.dispose()
                activity.finish()
            }
        }
    }

    private companion object {
        const val PROP_SEMANTIC_HEADING_LEVEL = 986
    }
}
