package ai.nuxie.sdk.primer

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
class PrimerMachineScreenReaderScrollTest {

    @Test
    fun geometryPageStepShownPageAndRestDetectionFollowContract() {
        val outer = PrimerMachineScrollRegion(
            parent = null,
            bounds = RectF(0f, 0f, 300f, 500f),
            canScroll = PrimerMachineScrollRegion.TOWARD_BOTTOM,
            scrollX = 0f,
            scrollY = 0f,
            rangeWidth = 0f,
            rangeHeight = 1_000f,
        )
        val inner = PrimerMachineScrollRegion(
            parent = 0,
            bounds = RectF(0f, 100f, 300f, 300f),
            canScroll = PrimerMachineScrollRegion.TOWARD_RIGHT,
            scrollX = 0f,
            scrollY = 0f,
            rangeWidth = 600f,
            rangeHeight = 0f,
        )
        val visibleNode = PrimerMachineSemanticNode(id = 1L, bounds = RectF(10f, 120f, 100f, 180f), scrollRegion = 1)
        val clippedNode = PrimerMachineSemanticNode(id = 2L, bounds = RectF(10f, 320f, 100f, 380f), scrollRegion = 1)
        val regions = listOf(outer, inner)

        assertEquals(listOf(1, 0), PrimerMachineScreenReaderScroll.regions(visibleNode, regions))
        assertTrue(PrimerMachineScreenReaderScroll.isShown(visibleNode, regions))
        assertFalse(PrimerMachineScreenReaderScroll.isShown(clippedNode, regions))

        // Cycle safety in malformed region parent graph.
        val cyclic = listOf(
            PrimerMachineScrollRegion(parent = 1, bounds = RectF(0f, 0f, 100f, 100f)),
            PrimerMachineScrollRegion(parent = 0, bounds = RectF(0f, 0f, 100f, 100f)),
        )
        assertEquals(listOf(0, 1), PrimerMachineScreenReaderScroll.regions(PrimerMachineSemanticNode(3L, RectF(), scrollRegion = 0), cyclic))

        // Page step & shownPage edge cases.
        assertEquals(152f, PrimerMachineScreenReaderScroll.pageStep(200f), 0.001f)
        assertEquals(30f, PrimerMachineScreenReaderScroll.pageStep(60f), 0.001f)
        assertEquals(1f, PrimerMachineScreenReaderScroll.pageStep(0f), 0.001f)
        assertEquals(1 to 4, PrimerMachineScreenReaderScroll.shownPage(0f, 450f, 200f))
        assertEquals(4 to 4, PrimerMachineScreenReaderScroll.shownPage(449.6f, 450f, 200f))
        assertNull(PrimerMachineScreenReaderScroll.shownPage(0f, Float.POSITIVE_INFINITY, 200f))
        assertNull(PrimerMachineScreenReaderScroll.shownPage(0f, -1f, 200f))

        // Onward picks inner horizontal region first since inner can scroll right; downward picks outer.
        assertEquals(
            PrimerMachineScrollDirection.SHOW_RIGHT,
            PrimerMachineScreenReaderScroll.onward(forward = true, node = visibleNode, regions = regions),
        )
        val downMove = PrimerMachineScreenReaderScroll.page(PrimerMachineScrollDirection.SHOW_BELOW, visibleNode, regions)
        assertEquals(Triple(0, 0f, -452f), downMove)

        // Rest detection: settled is always rest; otherwise requires STILL_FRAMES+1 samples with < 0.5 move.
        assertTrue(PrimerMachineScreenReaderScroll.isAtRest(settled = true, frames = emptyList()))
        val stillSamples = List(4) {
            PrimerMachineRestSample(listOf(PrimerMachineScrollPosition(0f, 10f)), node = 1L, box = RectF(0f, 10f, 100f, 50f))
        }
        assertTrue(PrimerMachineScreenReaderScroll.isAtRest(settled = false, frames = stillSamples))
        val creeping = listOf(
            PrimerMachineRestSample(listOf(PrimerMachineScrollPosition(0f, 10f)), node = 1L, box = RectF(0f, 10.0f, 100f, 50.0f)),
            PrimerMachineRestSample(listOf(PrimerMachineScrollPosition(0f, 10f)), node = 1L, box = RectF(0f, 10.2f, 100f, 50.2f)),
            PrimerMachineRestSample(listOf(PrimerMachineScrollPosition(0f, 10f)), node = 1L, box = RectF(0f, 10.4f, 100f, 50.4f)),
            PrimerMachineRestSample(listOf(PrimerMachineScrollPosition(0f, 10f)), node = 1L, box = RectF(0f, 10.6f, 100f, 50.6f)),
        )
        assertFalse(PrimerMachineScreenReaderScroll.isAtRest(settled = false, frames = creeping))
    }

    @Test
    fun scrollingStateMachineHandlesRevealHeldTapPagingAnnouncementAndDetach() {
        val scrolling = PrimerMachineScreenReaderScrolling()
        val region = PrimerMachineScrollRegion(
            bounds = RectF(0f, 0f, 300f, 200f),
            canScroll = PrimerMachineScrollRegion.TOWARD_BOTTOM,
            scrollX = 0f,
            scrollY = 0f,
            rangeWidth = 0f,
            rangeHeight = 400f,
        )
        val clippedButton = PrimerMachineSemanticNode(
            id = 42L,
            bounds = RectF(10f, 350f, 110f, 390f),
            actions = PrimerMachineSemanticNode.ACTION_TAP_BIT,
            scrollRegion = 0,
        )
        val revealedButton = clippedButton.copy(bounds = RectF(10f, 50f, 110f, 90f))
        val cap1 = PrimerMachineSemanticCapture(UUID.randomUUID(), listOf(clippedButton), listOf(region))
        val cap2 = PrimerMachineSemanticCapture(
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
        assertEquals(listOf(PrimerMachineScrollRequest.Reveal(cap1.id, 42L)), frame1.scrolls)
        assertNull(frame1.tap)

        // Reveal moved -> settling until settled drawn frame.
        scrolling.ended(
            listOf(PrimerMachineScrolled(frame1.scrolls.single(), PrimerMachineScrollOutcome.MOVED)),
            settled = false,
            drawn = cap1,
        )
        assertEquals(42L, scrolling.settling)
        assertEquals(emptyList<PrimerMachineScrollRequest>(), scrolling.take(cap1).scrolls)

        // Settled with revealed button -> next take delivers the held semantic tap!
        scrolling.ended(emptyList(), settled = true, drawn = cap2)
        val frame2 = scrolling.take(cap2)
        assertTrue(frame2.scrolls.isEmpty())
        assertEquals(PrimerMachineSemanticTap(cap2.id, 42L), frame2.tap)

        // Page down -> emits Page request -> MOVED -> next drawn frame produces "Page 2 of 4".
        scrolling.page(PrimerMachineScrollDirection.SHOW_BELOW, 42L)
        val frame3 = scrolling.take(cap1)
        val pageReq = frame3.scrolls.single() as PrimerMachineScrollRequest.Page
        val announcement = scrolling.ended(
            listOf(PrimerMachineScrolled(pageReq, PrimerMachineScrollOutcome.MOVED)),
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
        val immediateTaps = mutableListOf<PrimerMachineSemanticTap>()
        var frameRequests = 0
        val bridge = AndroidPrimerScreenReaderScrollBridge(
            requestFrame = { frameRequests += 1 },
            onImmediateTap = { immediateTaps.add(it) },
            announce = { _, text -> announced.add(text) },
        )
        val region = PrimerMachineScrollRegion(
            bounds = RectF(0f, 0f, 300f, 200f),
            canScroll = PrimerMachineScrollRegion.TOWARD_BOTTOM,
            scrollX = 0f,
            scrollY = 0f,
            rangeWidth = 0f,
            rangeHeight = 400f,
        )
        val visible = PrimerMachineSemanticNode(
            id = 7L,
            bounds = RectF(10f, 20f, 100f, 60f),
            actions = PrimerMachineSemanticNode.ACTION_TAP_BIT,
            scrollRegion = 0,
        )
        val capture = PrimerMachineSemanticCapture(UUID.randomUUID(), listOf(visible), listOf(region))

        // Immediate activate on visible node fires onImmediateTap.
        assertTrue(bridge.performActivate(visible, capture))
        assertEquals(listOf(PrimerMachineSemanticTap(capture.id, 7L)), immediateTaps)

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
            scrolled = listOf(PrimerMachineScrolled(req, PrimerMachineScrollOutcome.MOVED)),
            settled = true,
            drawn = after,
        )
        assertEquals(listOf("Page 2 of 4"), announced)
        assertTrue(frameRequests >= 2)
    }
}
