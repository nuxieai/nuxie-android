package ai.nuxie.sdk.nux

import ai.nuxie.sdk.runtime.NativeSemanticAction
import ai.nuxie.sdk.runtime.NativeSemanticNode
import ai.nuxie.sdk.runtime.NativeSemanticRole
import ai.nuxie.sdk.runtime.NativeSemanticScrollRegion
import ai.nuxie.sdk.runtime.NativeSemanticState
import ai.nuxie.sdk.runtime.NuxieSemanticTree
import android.app.Activity
import android.os.Build
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import android.widget.Button
import android.widget.FrameLayout
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w400dp-h800dp-mdpi")
class NuxMachineAccessibilityProviderTest {

    private fun makeSurface(activity: Activity): AndroidNuxPageSurfaceView {
        val surface = AndroidNuxPageSurfaceView(
            context = activity,
            shown = NuxMachineShown(journey = 1L, instance = 1L),
            onSurfaceAvailable = { _, _, _, _, _ -> },
            onSurfaceSizeChanged = { _, _, _, _ -> },
            onSurfaceDestroyed = {},
            onPointers = { _, _ -> },
        )
        activity.setContentView(surface, FrameLayout.LayoutParams(400, 800))
        surface.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
        )
        surface.layout(0, 0, 400, 800)
        return surface
    }

    @Test
    fun virtualTreeProjectsHeadingsTextButtonsStatesAndFlattensUnlabeledContainers() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val surface = makeSurface(activity)
        val actions = mutableListOf<Triple<UUID, Long, Int>>()
        val provider = NuxMachineAccessibilityProvider(
            host = surface,
            isInteractive = { true },
            onSemanticAction = { captureId, nodeId, action ->
                actions.add(Triple(captureId, nodeId, action))
                true
            },
        )
        surface.accessibilityProvider = provider

        val tree = NuxieSemanticTree(
            renderRevision = 1L,
            treeVersion = 1L,
            nodes = listOf(
                // Unlabeled GROUP root with engine-style parentId = 0 should normalize and flatten.
                NativeSemanticNode(
                    id = 1L, parentId = 0, siblingIndex = 0,
                    role = NativeSemanticRole.GROUP, stateFlags = 0, traitFlags = 0,
                    headingLevel = 0, actions = 0,
                    minX = 0f, minY = 0f, maxX = 400f, maxY = 800f,
                    label = "", value = "", hint = "",
                ),
                NativeSemanticNode(
                    id = 2L, parentId = 1, siblingIndex = 0,
                    role = NativeSemanticRole.TEXT, stateFlags = 0, traitFlags = 0,
                    headingLevel = 1, actions = 0,
                    minX = 20f, minY = 20f, maxX = 380f, maxY = 60f,
                    label = "Welcome to Nux", value = "", hint = "",
                ),
                NativeSemanticNode(
                    id = 3L, parentId = 1, siblingIndex = 1,
                    role = NativeSemanticRole.TEXT, stateFlags = 0, traitFlags = 0,
                    headingLevel = 0, actions = 0,
                    minX = 20f, minY = 80f, maxX = 380f, maxY = 120f,
                    label = "Count is 0", value = "", hint = "",
                ),
                NativeSemanticNode(
                    id = 4L, parentId = 1, siblingIndex = 2,
                    role = NativeSemanticRole.BUTTON, stateFlags = 0, traitFlags = 0,
                    headingLevel = 0, actions = NativeSemanticAction.TAP_BIT,
                    minX = 20f, minY = 140f, maxX = 240f, maxY = 200f,
                    label = "Activate button", value = "", hint = "",
                ),
                NativeSemanticNode(
                    id = 5L, parentId = 1, siblingIndex = 3,
                    role = NativeSemanticRole.CHECKBOX, stateFlags = NativeSemanticState.CHECKED, traitFlags = 0,
                    headingLevel = 0, actions = NativeSemanticAction.TAP_BIT,
                    minX = 20f, minY = 220f, maxX = 240f, maxY = 270f,
                    label = "Accept terms", value = "", hint = "",
                ),
                NativeSemanticNode(
                    id = 6L, parentId = 1, siblingIndex = 4,
                    role = NativeSemanticRole.BUTTON, stateFlags = NativeSemanticState.DISABLED, traitFlags = 0,
                    headingLevel = 0, actions = NativeSemanticAction.TAP_BIT,
                    minX = 20f, minY = 290f, maxX = 240f, maxY = 340f,
                    label = "Unavailable", value = "", hint = "",
                ),
                NativeSemanticNode(
                    id = 7L, parentId = 1, siblingIndex = 5,
                    role = NativeSemanticRole.SLIDER, stateFlags = 0, traitFlags = 0,
                    headingLevel = 0, actions = NativeSemanticAction.INCREASE_BIT or NativeSemanticAction.DECREASE_BIT,
                    minX = 20f, minY = 360f, maxX = 360f, maxY = 410f,
                    label = "Volume", value = "50%", hint = "",
                ),
                NativeSemanticNode(
                    id = 8L, parentId = 1, siblingIndex = 6,
                    role = NativeSemanticRole.TEXT, stateFlags = NativeSemanticState.HIDDEN, traitFlags = 0,
                    headingLevel = 0, actions = 0,
                    minX = 20f, minY = 420f, maxX = 200f, maxY = 460f,
                    label = "Hidden", value = "", hint = "",
                ),
            ),
        )
        val captureId = UUID.randomUUID()
        provider.publish(captureId, tree)

        val hostInfo = provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)
        assertNotNull(hostInfo)
        assertFalse(hostInfo!!.isFocusable)
        assertFalse(hostInfo.isClickable)
        assertEquals(6, hostInfo.childCount)
        assertEquals(listOf(2L, 3L, 4L, 5L, 6L, 7L), provider.readingOrderNodeIds)

        val headingInfo = provider.createAccessibilityNodeInfo(provider.virtualIdForNode(2L)!!)!!
        assertEquals("Welcome to Nux", headingInfo.text.toString())
        if (Build.VERSION.SDK_INT >= 28) {
            assertTrue(headingInfo.isHeading)
        }
        assertFalse(headingInfo.isClickable)

        val textInfo = provider.createAccessibilityNodeInfo(provider.virtualIdForNode(3L)!!)!!
        assertEquals("Count is 0", textInfo.text.toString())
        if (Build.VERSION.SDK_INT >= 28) {
            assertFalse(textInfo.isHeading)
        }

        val buttonVid = provider.virtualIdForNode(4L)!!
        val buttonInfo = provider.createAccessibilityNodeInfo(buttonVid)!!
        assertEquals("Activate button", buttonInfo.text.toString())
        assertEquals("android.widget.Button", buttonInfo.className.toString())
        assertTrue(buttonInfo.isClickable)
        assertTrue(buttonInfo.isEnabled)
        assertTrue(buttonInfo.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })

        val checkboxInfo = provider.createAccessibilityNodeInfo(provider.virtualIdForNode(5L)!!)!!
        assertTrue(checkboxInfo.isCheckable)
        assertTrue(checkboxInfo.isChecked)

        val disabledVid = provider.virtualIdForNode(6L)!!
        val disabledInfo = provider.createAccessibilityNodeInfo(disabledVid)!!
        assertFalse(disabledInfo.isEnabled)
        assertFalse(disabledInfo.isClickable)
        assertFalse(provider.performAction(disabledVid, AccessibilityNodeInfo.ACTION_CLICK, null))

        val sliderVid = provider.virtualIdForNode(7L)!!
        val sliderInfo = provider.createAccessibilityNodeInfo(sliderVid)!!
        assertEquals("android.widget.SeekBar", sliderInfo.className.toString())
        assertTrue(sliderInfo.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD })
        assertTrue(sliderInfo.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD })

        assertNull(provider.virtualIdForNode(1L))
        assertNull(provider.virtualIdForNode(8L))

        assertTrue(provider.performAction(buttonVid, AccessibilityNodeInfo.ACTION_CLICK, null))
        assertTrue(provider.performAction(sliderVid, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
        assertTrue(provider.performAction(sliderVid, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null))
        assertEquals(
            listOf(
                Triple(captureId, 4L, NativeSemanticAction.TAP),
                Triple(captureId, 7L, NativeSemanticAction.INCREASE),
                Triple(captureId, 7L, NativeSemanticAction.DECREASE),
            ),
            actions,
        )
    }

    @Test
    fun interleavesNativeIslandControlsInAuthoredReadingOrder() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val surface = makeSurface(activity)
        val nativeButton = Button(activity)
        var installedDecorator: ((AccessibilityNodeInfo) -> Unit)? = null
        val provider = NuxMachineAccessibilityProvider(
            host = surface,
            isInteractive = { true },
            applyNativeDecorator = { view, decorator ->
                if (view === nativeButton) installedDecorator = decorator
            },
        )
        val tree = NuxieSemanticTree(
            renderRevision = 1L,
            treeVersion = 1L,
            nodes = listOf(
                NativeSemanticNode(
                    id = 1L, parentId = -1, siblingIndex = 0,
                    role = NativeSemanticRole.TEXT, stateFlags = 0, traitFlags = 0,
                    headingLevel = 1, actions = 0,
                    minX = 0f, minY = 0f, maxX = 200f, maxY = 40f,
                    label = "Title", value = "", hint = "",
                ),
                NativeSemanticNode(
                    id = 2L, parentId = -1, siblingIndex = 1,
                    role = NativeSemanticRole.BUTTON, stateFlags = 0, traitFlags = 0,
                    headingLevel = 0, actions = NativeSemanticAction.TAP_BIT,
                    minX = 0f, minY = 50f, maxX = 200f, maxY = 100f,
                    label = "Native button", value = "", hint = "",
                ),
                NativeSemanticNode(
                    id = 3L, parentId = -1, siblingIndex = 2,
                    role = NativeSemanticRole.BUTTON, stateFlags = 0, traitFlags = 0,
                    headingLevel = 0, actions = NativeSemanticAction.TAP_BIT,
                    minX = 0f, minY = 110f, maxX = 200f, maxY = 160f,
                    label = "Drawn button", value = "", hint = "",
                ),
            ),
        )
        provider.publish(UUID.randomUUID(), tree, nativeControls = mapOf(2L to nativeButton))

        assertEquals(listOf(1L, 2L, 3L), provider.readingOrderNodeIds)
        assertEquals(2, provider.virtualEntryCount)
        assertNull(provider.virtualIdForNode(2L))
        assertNotNull(installedDecorator)
    }

    @Test
    fun offScreenScrollRegionNodeRemainsExposedAndScrollActionsDispatch() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val surface = makeSurface(activity)
        val focusEvents = mutableListOf<Pair<Long?, Boolean>>()
        val scrollActions = mutableListOf<Pair<Int, Long>>()
        val provider = NuxMachineAccessibilityProvider(
            host = surface,
            isInteractive = { true },
            onFocusChanged = { node, focused, _ -> focusEvents.add(node?.id to focused) },
            onScrollAction = { action, node, _ ->
                scrollActions.add(action to node.id)
                true
            },
        )
        val tree = NuxieSemanticTree(
            renderRevision = 1L,
            treeVersion = 1L,
            nodes = listOf(
                NativeSemanticNode(
                    id = 10L, parentId = -1, siblingIndex = 0,
                    role = NativeSemanticRole.BUTTON, stateFlags = 0, traitFlags = 0,
                    headingLevel = 0, actions = NativeSemanticAction.TAP_BIT,
                    minX = 20f, minY = 950f, maxX = 240f, maxY = 1010f,
                    label = "Below fold", value = "", hint = "",
                    scrollRegion = 0,
                ),
            ),
            scrollRegions = listOf(
                NativeSemanticScrollRegion(
                    id = 0,
                    parent = -1,
                    minX = 0f,
                    minY = 0f,
                    maxX = 400f,
                    maxY = 800f,
                    canScroll = NuxMachineScrollRegion.TOWARD_BOTTOM,
                    hasPosition = true,
                    scrollX = 0f,
                    scrollY = 0f,
                    rangeX = 0f,
                    rangeY = 600f,
                ),
            ),
        )
        provider.publish(UUID.randomUUID(), tree)
        val vid = provider.virtualIdForNode(10L)!!
        val info = provider.createAccessibilityNodeInfo(vid)
        assertNotNull(info)
        assertFalse(info!!.isVisibleToUser)
        assertTrue(info.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD })
        assertTrue(provider.performAction(vid, AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null))
        assertEquals(listOf(10L to true), focusEvents)
        assertTrue(provider.performAction(vid, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
        assertEquals(listOf(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD to 10L), scrollActions)
    }

    @Test
    fun androidNuxPageViewManagesAccessibilityVisibilityAndDispatchesSemanticActions() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val shown = NuxMachineShown(journey = 1L, instance = 42L)
        val presented = NuxMachinePresented(
            shown = shown,
            route = "welcome",
            presentation = NuxMachinePresentation.COVER,
        )
        val requested = mutableListOf<NuxMachineShown>()
        val actions = mutableListOf<Triple<UUID, Long, Int>>()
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
            presented = presented,
            initialAssets = NuxMachineAssets.Ready,
            contentView = surface,
            onSemanticAction = { _, captureId, nodeId, action ->
                actions.add(Triple(captureId, nodeId, action))
            },
            onSemanticsRequested = { requested.add(it) },
        )
        activity.setContentView(pageView, FrameLayout.LayoutParams(400, 800))
        pageView.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
        )
        pageView.layout(0, 0, 400, 800)

        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, pageView.importantForAccessibility)
        assertEquals(
            View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
            pageView.contentContainer.importantForAccessibility,
        )

        pageView.reachable = true
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, pageView.contentContainer.importantForAccessibility)

        val provider = surface.accessibilityNodeProvider as NuxMachineAccessibilityProvider
        provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)
        assertEquals(listOf(shown), requested)

        val captureId = UUID.randomUUID()
        val tree = NuxieSemanticTree(
            renderRevision = 1L,
            treeVersion = 1L,
            nodes = listOf(
                NativeSemanticNode(
                    id = 5L, parentId = 0, siblingIndex = 0,
                    role = NativeSemanticRole.BUTTON, stateFlags = 0, traitFlags = 0,
                    headingLevel = 0, actions = NativeSemanticAction.TAP_BIT,
                    minX = 20f, minY = 20f, maxX = 220f, maxY = 80f,
                    label = "Activate button", value = "", hint = "",
                ),
            ),
        )
        pageView.applySemantics(NuxMachinePageSemantics(captureId = captureId, tree = tree))
        val buttonVid = provider.virtualIdForNode(5L)!!
        assertTrue(provider.performAction(buttonVid, AccessibilityNodeInfo.ACTION_CLICK, null))
        assertEquals(listOf(Triple(captureId, 5L, NativeSemanticAction.TAP)), actions)

        // Loading overlay hides underlying page content from TalkBack and retires virtual nodes.
        pageView.applyAssets(NuxMachineAssets.Waiting(emptyList()))
        assertEquals(
            View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
            pageView.contentContainer.importantForAccessibility,
        )
        assertEquals(0, provider.virtualEntryCount)

        // Returning to Ready restores visibility and cached virtual nodes.
        pageView.applyAssets(NuxMachineAssets.Ready)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, pageView.contentContainer.importantForAccessibility)
        assertEquals(1, provider.virtualEntryCount)
    }

    @Test
    fun scrollViewportClipsVisibilityAndNativeControlsAdvertiseDiscoverableScrollActions() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val surface = makeSurface(activity)
        val shown = NuxMachineShown(journey = 1L, instance = 1L)
        val nativeBtn = NuxMachineIslandButton(activity, NuxMachineIslandId(shown, "1:1")) { _, done -> done() }
        val nativeSlider = NuxMachineIslandSlider(activity, NuxMachineIslandId(shown, "1:2")) { _, done -> done() }
        val scrollEvents = mutableListOf<Pair<Long, Int>>()
        nativeBtn.onAccessibilityScroll = { id, action ->
            scrollEvents.add(id to action)
            true
        }
        nativeSlider.onAccessibilityScroll = { id, action ->
            scrollEvents.add(id to action)
            true
        }
        nativeBtn.applyPresentedSemantics(20L, "Native item")
        nativeSlider.applyPresentedSemantics(21L, "Volume slider")
        assertEquals(20L, nativeBtn.semanticNodeId)
        assertEquals("Native item", nativeBtn.contentDescription.toString())

        val provider = NuxMachineAccessibilityProvider(
            host = surface,
            isInteractive = { true },
            applyNativeDecorator = { view, decorator ->
                (view as? NuxMachinePlatformControlView)?.accessibilityNodeDecorator = decorator
            },
        )
        val scrollRegion = NativeSemanticScrollRegion(
            id = 0,
            parent = -1,
            minX = 0f,
            minY = 0f,
            maxX = 400f,
            maxY = 200f,
            canScroll = NuxMachineScrollRegion.TOWARD_BOTTOM,
            hasPosition = true,
            scrollX = 0f,
            scrollY = 0f,
            rangeX = 0f,
            rangeY = 600f,
        )
        val tree = NuxieSemanticTree(
            renderRevision = 1L,
            treeVersion = 1L,
            nodes = listOf(
                // Inside surface bounds (y=260..320) but scrolled outside scrollRegion viewport (maxY=200)!
                NativeSemanticNode(
                    id = 19L, parentId = -1, siblingIndex = 0,
                    role = NativeSemanticRole.BUTTON, stateFlags = 0, traitFlags = 0,
                    headingLevel = 0, actions = NativeSemanticAction.TAP_BIT,
                    minX = 20f, minY = 260f, maxX = 200f, maxY = 320f,
                    label = "Clipped by viewport", value = "", hint = "",
                    scrollRegion = 0,
                ),
                NativeSemanticNode(
                    id = 20L, parentId = -1, siblingIndex = 1,
                    role = NativeSemanticRole.BUTTON, stateFlags = 0, traitFlags = 0,
                    headingLevel = 0, actions = NativeSemanticAction.TAP_BIT,
                    minX = 20f, minY = 20f, maxX = 200f, maxY = 70f,
                    label = "Native item", value = "", hint = "",
                    scrollRegion = 0,
                ),
                NativeSemanticNode(
                    id = 21L, parentId = -1, siblingIndex = 2,
                    role = NativeSemanticRole.SLIDER, stateFlags = 0, traitFlags = 0,
                    headingLevel = 0, actions = NativeSemanticAction.INCREASE_BIT or NativeSemanticAction.DECREASE_BIT,
                    minX = 20f, minY = 80f, maxX = 200f, maxY = 130f,
                    label = "Volume slider", value = "50%", hint = "",
                    scrollRegion = 0,
                ),
            ),
            scrollRegions = listOf(scrollRegion),
        )
        provider.publish(
            UUID.randomUUID(),
            tree,
            nativeControls = mapOf(20L to nativeBtn, 21L to nativeSlider),
        )

        // Clipped node stays exposed for reveal, but is NOT visibleInScreen because scroll viewport ends at y=200.
        val clippedInfo = provider.createAccessibilityNodeInfo(provider.virtualIdForNode(19L)!!)!!
        assertFalse(clippedInfo.isVisibleToUser)
        assertTrue(clippedInfo.isScrollable)

        // Native button inside scroll region gets isScrollable + ACTION_SCROLL_FORWARD + directional scroll.
        val btnInfo = AccessibilityNodeInfo.obtain()
        nativeBtn.onInitializeAccessibilityNodeInfo(btnInfo)
        assertTrue(btnInfo.isScrollable)
        assertTrue(btnInfo.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD })
        assertTrue(nativeBtn.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
        assertEquals(listOf(20L to AccessibilityNodeInfo.ACTION_SCROLL_FORWARD), scrollEvents)

        // Native SeekBar slider does NOT intercept ACTION_SCROLL_FORWARD for region paging (preserves SeekBar adjustment!),
        // while directional ACTION_SCROLL_DOWN still pages the enclosing scroll region.
        scrollEvents.clear()
        val sliderInfo = AccessibilityNodeInfo.obtain()
        nativeSlider.onInitializeAccessibilityNodeInfo(sliderInfo)
        assertTrue(sliderInfo.isScrollable)
        assertTrue(sliderInfo.actionList.any { it.id == android.R.id.accessibilityActionScrollDown })
        nativeSlider.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null)
        assertTrue("SeekBar must not forward ACTION_SCROLL_FORWARD to region paging", scrollEvents.isEmpty())
        assertTrue(nativeSlider.performAccessibilityAction(android.R.id.accessibilityActionScrollDown, null))
        assertEquals(listOf(21L to android.R.id.accessibilityActionScrollDown), scrollEvents)
    }
}
