package ai.nuxie.sdk.nux

import android.graphics.RectF
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class NuxMachineScreenReaderScrollTest {

    @Test
    fun geometryPageStepShownPageAndRestDetectionFollowContract() {
        val outer = NuxMachineScrollRegion(
            parent = null,
            bounds = RectF(0f, 0f, 300f, 500f),
            canScroll = NuxMachineScrollRegion.TOWARD_BOTTOM,
            scrollX = 0f,
            scrollY = 0f,
            rangeWidth = 0f,
            rangeHeight = 1_000f,
        )
        val inner = NuxMachineScrollRegion(
            parent = 0,
            bounds = RectF(0f, 100f, 300f, 300f),
            canScroll = NuxMachineScrollRegion.TOWARD_RIGHT,
            scrollX = 0f,
            scrollY = 0f,
            rangeWidth = 600f,
            rangeHeight = 0f,
        )
        val visibleNode = NuxMachineSemanticNode(id = 1L, bounds = RectF(10f, 120f, 100f, 180f), scrollRegion = 1)
        val clippedNode = NuxMachineSemanticNode(id = 2L, bounds = RectF(10f, 320f, 100f, 380f), scrollRegion = 1)
        val regions = listOf(outer, inner)

        assertEquals(listOf(1, 0), NuxMachineScreenReaderScroll.regions(visibleNode, regions))
        assertTrue(NuxMachineScreenReaderScroll.isShown(visibleNode, regions))
        assertFalse(NuxMachineScreenReaderScroll.isShown(clippedNode, regions))

        // Cycle safety in malformed region parent graph.
        val cyclic = listOf(
            NuxMachineScrollRegion(parent = 1, bounds = RectF(0f, 0f, 100f, 100f)),
            NuxMachineScrollRegion(parent = 0, bounds = RectF(0f, 0f, 100f, 100f)),
        )
        assertEquals(listOf(0, 1), NuxMachineScreenReaderScroll.regions(NuxMachineSemanticNode(3L, RectF(), scrollRegion = 0), cyclic))

        // Page step & shownPage edge cases.
        assertEquals(152f, NuxMachineScreenReaderScroll.pageStep(200f), 0.001f)
        assertEquals(30f, NuxMachineScreenReaderScroll.pageStep(60f), 0.001f)
        assertEquals(1f, NuxMachineScreenReaderScroll.pageStep(0f), 0.001f)
        assertEquals(1 to 4, NuxMachineScreenReaderScroll.shownPage(0f, 450f, 200f))
        assertEquals(4 to 4, NuxMachineScreenReaderScroll.shownPage(449.6f, 450f, 200f))
        assertNull(NuxMachineScreenReaderScroll.shownPage(0f, Float.POSITIVE_INFINITY, 200f))
        assertNull(NuxMachineScreenReaderScroll.shownPage(0f, -1f, 200f))

        // Onward picks inner horizontal region first since inner can scroll right; downward picks outer.
        assertEquals(
            NuxMachineScrollDirection.SHOW_RIGHT,
            NuxMachineScreenReaderScroll.onward(forward = true, node = visibleNode, regions = regions),
        )
        val downMove = NuxMachineScreenReaderScroll.page(NuxMachineScrollDirection.SHOW_BELOW, visibleNode, regions)
        assertEquals(Triple(0, 0f, -452f), downMove)

        // Rest detection: settled is always rest; otherwise requires STILL_FRAMES+1 samples with < 0.5 move.
        assertTrue(NuxMachineScreenReaderScroll.isAtRest(settled = true, frames = emptyList()))
        val stillSamples = List(4) {
            NuxMachineRestSample(listOf(NuxMachineScrollPosition(0f, 10f)), node = 1L, box = RectF(0f, 10f, 100f, 50f))
        }
        assertTrue(NuxMachineScreenReaderScroll.isAtRest(settled = false, frames = stillSamples))
        val creeping = listOf(
            NuxMachineRestSample(listOf(NuxMachineScrollPosition(0f, 10f)), node = 1L, box = RectF(0f, 10.0f, 100f, 50.0f)),
            NuxMachineRestSample(listOf(NuxMachineScrollPosition(0f, 10f)), node = 1L, box = RectF(0f, 10.2f, 100f, 50.2f)),
            NuxMachineRestSample(listOf(NuxMachineScrollPosition(0f, 10f)), node = 1L, box = RectF(0f, 10.4f, 100f, 50.4f)),
            NuxMachineRestSample(listOf(NuxMachineScrollPosition(0f, 10f)), node = 1L, box = RectF(0f, 10.6f, 100f, 50.6f)),
        )
        assertFalse(NuxMachineScreenReaderScroll.isAtRest(settled = false, frames = creeping))
    }

    @Test
    fun scrollingStateMachineHandlesRevealHeldTapPagingAnnouncementAndDetach() {
        val scrolling = NuxMachineScreenReaderScrolling()
        val region = NuxMachineScrollRegion(
            bounds = RectF(0f, 0f, 300f, 200f),
            canScroll = NuxMachineScrollRegion.TOWARD_BOTTOM,
            scrollX = 0f,
            scrollY = 0f,
            rangeWidth = 0f,
            rangeHeight = 400f,
        )
        val clippedButton = NuxMachineSemanticNode(
            id = 42L,
            bounds = RectF(10f, 350f, 110f, 390f),
            actions = NuxMachineSemanticNode.ACTION_TAP_BIT,
            scrollRegion = 0,
        )
        val revealedButton = clippedButton.copy(bounds = RectF(10f, 50f, 110f, 90f))
        val cap1 = NuxMachineSemanticCapture(UUID.randomUUID(), listOf(clippedButton), listOf(region))
        val cap2 = NuxMachineSemanticCapture(
            UUID.randomUUID(),
            listOf(revealedButton),
            listOf(region.copy(scrollY = 152f)),
        )

        // Establish initial rest via settled drawn frame.
        scrolling.ended(emptyList(), settled = true, drawn = cap1)
        assertTrue(scrolling.atRest)

        // Hold tap on clipped button -> reveals first, then taps once revealed and settled!
        assertTrue(scrolling.holdTap(42L))
        assertFalse(scrolling.holdTap(42L)) // duplicate rejected
        val frame1 = scrolling.take(cap1)
        assertEquals(listOf(NuxMachineScrollRequest.Reveal(cap1.id, 42L)), frame1.scrolls)
        assertNull(frame1.tap)

        // Reveal moved -> settling until settled drawn frame.
        scrolling.ended(
            listOf(NuxMachineScrolled(frame1.scrolls.single(), NuxMachineScrollOutcome.MOVED)),
            settled = false,
            drawn = cap1,
        )
        assertEquals(42L, scrolling.settling)
        assertEquals(emptyList<NuxMachineScrollRequest>(), scrolling.take(cap1).scrolls)

        // Settled with revealed button -> next take delivers the held semantic tap!
        scrolling.ended(emptyList(), settled = true, drawn = cap2)
        val frame2 = scrolling.take(cap2)
        assertTrue(frame2.scrolls.isEmpty())
        assertEquals(NuxMachineSemanticTap(cap2.id, 42L), frame2.tap)

        // Page down -> emits Page request -> MOVED -> next drawn frame produces "Page 2 of 4".
        scrolling.page(NuxMachineScrollDirection.SHOW_BELOW, 42L)
        val frame3 = scrolling.take(cap1)
        val pageReq = frame3.scrolls.single() as NuxMachineScrollRequest.Page
        val announcement = scrolling.ended(
            listOf(NuxMachineScrolled(pageReq, NuxMachineScrollOutcome.MOVED)),
            settled = true,
            drawn = cap2,
        )
        assertNotNull(announcement)
        assertEquals("Page 2 of 4", announcement?.line)

        // Detach clears everything.
        scrolling.focus(42L)
        assertTrue(scrolling.wantsFrames)
        scrolling.detach()
        assertFalse(scrolling.wantsFrames)
        assertNull(scrolling.target)
        assertNull(scrolling.heldTap)
    }

    @Test
    fun androidTalkBackBridgeTranslatesScrollFocusActivateAndAnnounces() {
        val context = RuntimeEnvironment.getApplication()
        val hostView = View(context)
        val announced = mutableListOf<String>()
        val immediateTaps = mutableListOf<NuxMachineSemanticTap>()
        var frameRequests = 0
        val bridge = AndroidNuxScreenReaderScrollBridge(
            requestFrame = { frameRequests += 1 },
            onImmediateTap = { immediateTaps.add(it) },
            announce = { _, text -> announced.add(text) },
        )
        val region = NuxMachineScrollRegion(
            bounds = RectF(0f, 0f, 300f, 200f),
            canScroll = NuxMachineScrollRegion.TOWARD_BOTTOM,
            scrollX = 0f,
            scrollY = 0f,
            rangeWidth = 0f,
            rangeHeight = 400f,
        )
        val visible = NuxMachineSemanticNode(
            id = 7L,
            bounds = RectF(10f, 20f, 100f, 60f),
            actions = NuxMachineSemanticNode.ACTION_TAP_BIT,
            scrollRegion = 0,
        )
        val capture = NuxMachineSemanticCapture(UUID.randomUUID(), listOf(visible), listOf(region))

        // Immediate activate on visible node fires onImmediateTap.
        assertTrue(bridge.performActivate(visible, capture))
        assertEquals(listOf(NuxMachineSemanticTap(capture.id, 7L)), immediateTaps)

        // P3 #14: Directional scroll action when no region can scroll that way returns false without requesting a frame.
        val requestsBefore = frameRequests
        assertFalse(
            bridge.performScrollAction(android.R.id.accessibilityActionScrollUp, visible, capture),
        )
        assertEquals(requestsBefore, frameRequests)
        assertNull(bridge.state().askedPage)

        // ACTION_SCROLL_FORWARD pages down and announces after moved drawn frame.
        assertTrue(bridge.performScrollAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, visible, capture))
        val req = bridge.state().take(capture).scrolls.single()
        val after = capture.copy(id = UUID.randomUUID(), scrollRegions = listOf(region.copy(scrollY = 152f)))
        bridge.onFrameEnded(
            hostView = hostView,
            scrolled = listOf(NuxMachineScrolled(req, NuxMachineScrollOutcome.MOVED)),
            settled = true,
            drawn = after,
        )
        assertEquals(listOf("Page 2 of 4"), announced)
        assertTrue(frameRequests >= 2)
    }

    @Test
    fun scrollDirectionBitPositionsMatchNativeCAbi() {
        assertEquals(1 shl 0, NuxMachineScrollRegion.TOWARD_TOP)
        assertEquals(1 shl 1, NuxMachineScrollRegion.TOWARD_BOTTOM)
        assertEquals(1 shl 2, NuxMachineScrollRegion.TOWARD_LEFT)
        assertEquals(1 shl 3, NuxMachineScrollRegion.TOWARD_RIGHT)
    }
}
