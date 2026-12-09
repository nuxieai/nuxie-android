package ai.nuxie.sdk.nux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NuxMachineSheetStateTest {

    private fun shown(instance: Long, journey: Long = 1L) = NuxMachineShown(journey = journey, instance = instance)

    private fun page(
        instance: Long,
        presentation: NuxMachinePresentation,
        route: String = "screen_$instance",
        page: NuxMachineShown = shown(instance),
    ) = NuxMachinePresented(
        shown = shown(instance),
        route = route,
        presentation = presentation,
        page = page,
    )

    @Test
    fun cutGroupsPushesIntoSegmentsStartsNewSegmentsOnSheetAndCoverAndIgnoresInPageRows() {
        val p1 = page(1, NuxMachinePresentation.PUSH)
        val p2 = page(2, NuxMachinePresentation.PUSH)
        val fadeRow = page(3, NuxMachinePresentation.FADE, page = shown(2))
        val sheet = page(4, NuxMachinePresentation.SHEET)
        val sheetPush = page(5, NuxMachinePresentation.PUSH)
        val cover = page(6, NuxMachinePresentation.COVER)

        val segments = NuxMachineSheetState.cut(listOf(p1, p2, fadeRow, sheet, sheetPush, cover))
        assertEquals(3, segments.size)
        assertEquals(listOf(p1, p2), segments[0])
        assertEquals(listOf(sheet, sheetPush), segments[1])
        assertEquals(listOf(cover), segments[2])
    }

    @Test
    fun syncPresentsPushesReplacesAndDismissesOneTransitionAtATime() {
        val state = NuxMachineSheetState()
        assertTrue(state.handle(NuxMachineSheetState.Event.Started).isEmpty())

        val p1 = page(1, NuxMachinePresentation.PUSH)
        val p2 = page(2, NuxMachinePresentation.PUSH)
        val sheet = page(3, NuxMachinePresentation.SHEET)

        // Present first segment (p1).
        val e1 = state.handle(
            NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(listOf(p1), emptyList())),
        )
        assertEquals(listOf(NuxMachineSheetState.Effect.Present(listOf(p1), over = null)), e1)
        assertTrue(state.wantsPage)
        assertEquals(shown(1), state.reachable)

        // While p1 is ARRIVING, reporting [p1, p2, sheet] waits until Presented(1).
        assertTrue(
            state.handle(
                NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(listOf(p1, p2, sheet), emptyList())),
            ).isEmpty(),
        )

        // Presented(1) -> SetPages(1, [p1, p2]) first!
        val e2 = state.handle(NuxMachineSheetState.Event.Presented(shown(1)))
        assertEquals(listOf(NuxMachineSheetState.Effect.SetPages(shown(1), listOf(p1, p2))), e2)

        // PagesChanged(1) -> now Present([sheet], over = 1)!
        val e3 = state.handle(NuxMachineSheetState.Event.PagesChanged(shown(1)))
        assertEquals(listOf(NuxMachineSheetState.Effect.Present(listOf(sheet), over = shown(1))), e3)
        assertEquals(shown(3), state.reachable)
        assertTrue(state.handle(NuxMachineSheetState.Event.Presented(shown(3))).isEmpty())

        // Replace first segment's push root [p1, p2] with [p4] and drop sheet -> Dismiss(3) first, then SetPages(1, [p4])!
        val p4 = page(4, NuxMachinePresentation.PUSH)
        val e4 = state.handle(
            NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(listOf(p4), emptyList())),
        )
        assertEquals(listOf(NuxMachineSheetState.Effect.Dismiss(shown(3))), e4)
        // Reachable falls back to segment 0's top (p2) while sheet is LEAVING.
        assertEquals(shown(2), state.reachable)

        val e5 = state.handle(NuxMachineSheetState.Event.Dismissed(shown(3)))
        assertEquals(listOf(NuxMachineSheetState.Effect.SetPages(shown(1), listOf(p4))), e5)
        assertTrue(state.handle(NuxMachineSheetState.Event.PagesChanged(shown(1))).isEmpty())
        assertEquals(shown(4), state.reachable)
    }

    @Test
    fun sheetSwipeDownAndEdgeSwipeBackHoldRePresentationUntilSwipeDelivered() {
        val state = NuxMachineSheetState()
        state.handle(NuxMachineSheetState.Event.Started)

        val p1 = page(1, NuxMachinePresentation.COVER)
        val p2 = page(2, NuxMachinePresentation.PUSH)
        val sheet = page(3, NuxMachinePresentation.SHEET)
        state.handle(NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(listOf(p1, p2), emptyList())))
        state.handle(NuxMachineSheetState.Event.Presented(shown(1)))

        // Refused edge swipe delivers BACK gesture while page stays up.
        assertEquals(
            listOf(NuxMachineSheetState.Effect.Swipe(shown(2), NuxMachineSwipeGesture.BACK)),
            state.handle(NuxMachineSheetState.Event.EdgeSwipeRefused(shown(2))),
        )

        // Cancelled edge swipe delivers nothing and returns segment to UP.
        assertTrue(state.handle(NuxMachineSheetState.Event.EdgeSwipeBegan(shown(2))).isEmpty())
        assertTrue(state.handle(NuxMachineSheetState.Event.EdgeSwipeEnded(shown(2), completed = false)).isEmpty())
        assertEquals(NuxMachineSheetState.Phase.UP, state.segments.single().phase)

        // Completed edge swipe pops p2, emits Swipe(2, BACK), and holds re-pushing p2 until SwipeDelivered(2).
        assertTrue(state.handle(NuxMachineSheetState.Event.EdgeSwipeBegan(shown(2))).isEmpty())
        assertEquals(
            listOf(NuxMachineSheetState.Effect.Swipe(shown(2), NuxMachineSwipeGesture.BACK)),
            state.handle(NuxMachineSheetState.Event.EdgeSwipeEnded(shown(2), completed = true)),
        )
        assertEquals(listOf(shown(2)), state.closing)

        // Machine kept p2; once SwipeDelivered(2) arrives, sync pushes p2 back!
        assertEquals(
            listOf(NuxMachineSheetState.Effect.SetPages(shown(1), listOf(p1, p2))),
            state.handle(NuxMachineSheetState.Event.SwipeDelivered(shown(2))),
        )
        state.handle(NuxMachineSheetState.Event.PagesChanged(shown(1)))

        // Present sheet over segment 1, then swipe it down natively.
        state.handle(NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(listOf(p1, p2, sheet), emptyList())))
        state.handle(NuxMachineSheetState.Event.Presented(shown(3)))
        assertTrue(state.handle(NuxMachineSheetState.Event.SwipeBegan(shown(3))).isEmpty())
        assertEquals(
            listOf(NuxMachineSheetState.Effect.Swipe(shown(3), NuxMachineSwipeGesture.DOWN)),
            state.handle(NuxMachineSheetState.Event.SwipeEnded(shown(3), completed = true)),
        )
        assertEquals(1, state.segments.size)
        // Machine removed sheet in its report -> closing clears and sheet is NOT re-presented.
        assertTrue(
            state.handle(
                NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(listOf(p1, p2), emptyList())),
            ).isEmpty(),
        )
        assertTrue(state.closing.isEmpty())
    }

    @Test
    fun blockedHoldsFirstSegmentOnlyAndUnblockingPresentsImmediately() {
        val state = NuxMachineSheetState()
        state.handle(NuxMachineSheetState.Event.Started)
        state.handle(NuxMachineSheetState.Event.Blocked(true))

        val p1 = page(1, NuxMachinePresentation.COVER)
        val sheet = page(2, NuxMachinePresentation.SHEET)
        assertTrue(
            state.handle(NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(listOf(p1), emptyList()))).isEmpty(),
        )
        assertTrue(state.wantsPage)
        assertTrue(state.segments.isEmpty())

        // Unblocking immediately presents p1.
        assertEquals(
            listOf(NuxMachineSheetState.Effect.Present(listOf(p1), over = null)),
            state.handle(NuxMachineSheetState.Event.Blocked(false)),
        )
        state.handle(NuxMachineSheetState.Event.Presented(shown(1)))

        // Re-blocking does NOT prevent an already-up record from presenting a child sheet over p1!
        state.handle(NuxMachineSheetState.Event.Blocked(true))
        assertEquals(
            listOf(NuxMachineSheetState.Effect.Present(listOf(sheet), over = shown(1))),
            state.handle(NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(listOf(p1, sheet), emptyList()))),
        )
    }

    @Test
    fun wakesAssetsRecoveryDeclinedAndSingleShotReleaseFollowContract() {
        // Declined start releases immediately with no segments.
        val declined = NuxMachineSheetState()
        assertEquals(
            listOf(NuxMachineSheetState.Effect.Stop(null), NuxMachineSheetState.Effect.Release),
            declined.handle(NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.NotStarted("once"))),
        )
        assertEquals(NuxMachineSheetState.Record.Declined, declined.record)
        assertTrue(declined.released)

        // Open record: wake scheduling, asset failures -> refresh & exitTapped, and fault release once dismissed.
        val state = NuxMachineSheetState()
        state.handle(NuxMachineSheetState.Event.Started)
        val p1 = page(1, NuxMachinePresentation.COVER)
        val failedAssets = NuxMachineAssets.Failed(
            listOf(NuxMachineAssetFailure("assets/hero.png", NuxMachineAssetFailureReason.OFFLINE)),
        )
        val delivered = state.handle(
            NuxMachineSheetState.Event.Report(
                NuxMachineEdgeReport.Delivered(
                    shown = listOf(p1),
                    rows = listOf(
                        NuxMachineHostRow.WakeAt(5_000L),
                        NuxMachineHostRow.Assets(failedAssets),
                    ),
                ),
            ),
        )
        assertEquals(
            listOf(
                NuxMachineSheetState.Effect.Schedule(5_000L),
                NuxMachineSheetState.Effect.Assets(failedAssets),
                NuxMachineSheetState.Effect.Present(listOf(p1), over = null),
            ),
            delivered,
        )
        state.handle(NuxMachineSheetState.Event.Presented(shown(1)))

        assertNull(state.dueWake(4_999L))
        assertEquals(5_000L, state.dueWake(5_000L))
        assertEquals(listOf(NuxMachineSheetState.Effect.Schedule(null)), state.handle(NuxMachineSheetState.Event.WakeTaken(5_000L)))
        assertEquals(listOf(NuxMachineSheetState.Effect.Refresh), state.handle(NuxMachineSheetState.Event.RefreshTapped))
        assertEquals(
            listOf(NuxMachineSheetState.Effect.HostFault(NuxMachineHostFault.FIRST_FRAME_DEADLINE)),
            state.handle(NuxMachineSheetState.Event.ExitTapped),
        )

        // Fault stops and dismisses p1; Release fires ONLY after Dismissed(1), and only once!
        val fault = NuxMachineEdgeFault("machine.fault", "deadline")
        val faultEffects = state.handle(NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Fault(fault)))
        assertEquals(
            listOf(
                NuxMachineSheetState.Effect.Schedule(null),
                NuxMachineSheetState.Effect.Stop(fault),
                NuxMachineSheetState.Effect.Dismiss(shown(1)),
            ),
            faultEffects,
        )
        assertFalse(state.released)

        // Second fault while dismissing is ignored (first fault stands).
        assertTrue(state.handle(NuxMachineSheetState.Event.HostFault(NuxMachineEdgeFault("other", "ignored"))).isEmpty())
        assertEquals(NuxMachineSheetState.Record.Faulted(fault), state.record)

        // Dismissed(1) completes teardown and emits Release exactly once.
        assertEquals(
            listOf(NuxMachineSheetState.Effect.Release),
            state.handle(NuxMachineSheetState.Event.Dismissed(shown(1))),
        )
        assertTrue(state.released)
        assertTrue(state.handle(NuxMachineSheetState.Event.Dismissed(shown(1))).isEmpty())
    }

    @Test
    fun toldPlacesDeduplicatesUnchangedPlacesAndPrunesGonePresentations() {
        val told = NuxMachineToldPlaces()
        val p1 = shown(1)
        val p2 = shown(2)
        val place1 = NuxMachineScreenPlace(390f, 844f, 47f, 34f, 0f, 0f)
        val place2 = NuxMachineScreenPlace(390f, 600f, 0f, 34f, 0f, 0f)

        assertEquals(listOf(p1 to place1), told.changes(listOf(p1 to place1, p2 to null)))
        assertTrue(told.changes(listOf(p1 to place1)).isEmpty())
        assertEquals(listOf(p1 to place2), told.changes(listOf(p1 to place2)))

        told.keep(listOf(p2))
        assertTrue(told.places.isEmpty())
        // Re-adding p1 after pruning tells its place again.
        assertEquals(listOf(p1 to place2), told.changes(listOf(p1 to place2)))
    }

    @Test
    fun unknownPresentationFaultsAndDismissesAlreadyUpSegments() {
        val state = NuxMachineSheetState()
        state.handle(NuxMachineSheetState.Event.Started)
        val p1 = page(1, NuxMachinePresentation.COVER)
        val bad = page(2, NuxMachinePresentation.UNKNOWN, route = "mystery")
        state.handle(NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(listOf(p1), emptyList())))
        state.handle(NuxMachineSheetState.Event.Presented(shown(1)))

        val effects = state.handle(
            NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(listOf(p1, bad), emptyList())),
        )
        assertTrue(state.record is NuxMachineSheetState.Record.Faulted)
        assertEquals("edge.unsupported-presentation", (state.record as NuxMachineSheetState.Record.Faulted).fault.code)
        assertTrue(effects.any { it is NuxMachineSheetState.Effect.Stop && it.fault?.code == "edge.unsupported-presentation" })
        assertTrue(effects.contains(NuxMachineSheetState.Effect.Dismiss(shown(1))))
        assertEquals(listOf(NuxMachineSheetState.Effect.Release), state.handle(NuxMachineSheetState.Event.Dismissed(shown(1))))
    }
}
