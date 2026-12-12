package ai.nuxie.sdk.primer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrimerMachineSheetStateTest {

    private fun shown(instance: Long, journey: Long = 1L) = PrimerMachineShown(journey = journey, instance = instance)

    private fun page(
        instance: Long,
        presentation: PrimerMachinePresentation,
        route: String = "screen_$instance",
        page: PrimerMachineShown = shown(instance),
    ) = PrimerMachinePresented(
        shown = shown(instance),
        route = route,
        presentation = presentation,
        page = page,
    )

    @Test
    fun cutGroupsPushesIntoSegmentsStartsNewSegmentsOnSheetAndCoverAndIgnoresInPageRows() {
        val p1 = page(1, PrimerMachinePresentation.PUSH)
        val p2 = page(2, PrimerMachinePresentation.PUSH)
        val fadeRow = page(3, PrimerMachinePresentation.FADE, page = shown(2))
        val sheet = page(4, PrimerMachinePresentation.SHEET)
        val sheetPush = page(5, PrimerMachinePresentation.PUSH)
        val cover = page(6, PrimerMachinePresentation.COVER)

        val segments = PrimerMachineSheetState.cut(listOf(p1, p2, fadeRow, sheet, sheetPush, cover))
        assertEquals(3, segments.size)
        assertEquals(listOf(p1, p2), segments[0])
        assertEquals(listOf(sheet, sheetPush), segments[1])
        assertEquals(listOf(cover), segments[2])
    }

    @Test
    fun syncPresentsPushesReplacesAndDismissesOneTransitionAtATime() {
        val state = PrimerMachineSheetState()
        assertTrue(state.handle(PrimerMachineSheetState.Event.Started).isEmpty())

        val p1 = page(1, PrimerMachinePresentation.PUSH)
        val p2 = page(2, PrimerMachinePresentation.PUSH)
        val sheet = page(3, PrimerMachinePresentation.SHEET)

        // Present first segment (p1).
        val e1 = state.handle(
            PrimerMachineSheetState.Event.Report(PrimerMachineEdgeReport.Delivered(listOf(p1), emptyList())),
        )
        assertEquals(listOf(PrimerMachineSheetState.Effect.Present(listOf(p1), over = null)), e1)
        assertTrue(state.wantsPage)
        assertEquals(shown(1), state.reachable)

        // While p1 is ARRIVING, reporting [p1, p2, sheet] waits until Presented(1).
        assertTrue(
            state.handle(
                PrimerMachineSheetState.Event.Report(PrimerMachineEdgeReport.Delivered(listOf(p1, p2, sheet), emptyList())),
            ).isEmpty(),
        )

        // Presented(1) -> SetPages(1, [p1, p2]) first!
        val e2 = state.handle(PrimerMachineSheetState.Event.Presented(shown(1)))
        assertEquals(listOf(PrimerMachineSheetState.Effect.SetPages(shown(1), listOf(p1, p2))), e2)

        // PagesChanged(1) -> now Present([sheet], over = 1)!
        val e3 = state.handle(PrimerMachineSheetState.Event.PagesChanged(shown(1)))
        assertEquals(listOf(PrimerMachineSheetState.Effect.Present(listOf(sheet), over = shown(1))), e3)
        assertEquals(shown(3), state.reachable)
        assertTrue(state.handle(PrimerMachineSheetState.Event.Presented(shown(3))).isEmpty())

        // Replace first segment's push root [p1, p2] with [p4] and drop sheet -> Dismiss(3) first, then SetPages(1, [p4])!
        val p4 = page(4, PrimerMachinePresentation.PUSH)
        val e4 = state.handle(
            PrimerMachineSheetState.Event.Report(PrimerMachineEdgeReport.Delivered(listOf(p4), emptyList())),
        )
        assertEquals(listOf(PrimerMachineSheetState.Effect.Dismiss(shown(3))), e4)
        // Reachable falls back to segment 0's top (p2) while sheet is LEAVING.
        assertEquals(shown(2), state.reachable)

        val e5 = state.handle(PrimerMachineSheetState.Event.Dismissed(shown(3)))
        assertEquals(listOf(PrimerMachineSheetState.Effect.SetPages(shown(1), listOf(p4))), e5)
        assertTrue(state.handle(PrimerMachineSheetState.Event.PagesChanged(shown(1))).isEmpty())
        assertEquals(shown(4), state.reachable)
    }

    @Test
    fun sheetSwipeDownAndEdgeSwipeBackHoldRePresentationUntilSwipeDelivered() {
        val state = PrimerMachineSheetState()
        state.handle(PrimerMachineSheetState.Event.Started)

        val p1 = page(1, PrimerMachinePresentation.COVER)
        val p2 = page(2, PrimerMachinePresentation.PUSH)
        val sheet = page(3, PrimerMachinePresentation.SHEET)
        state.handle(PrimerMachineSheetState.Event.Report(PrimerMachineEdgeReport.Delivered(listOf(p1, p2), emptyList())))
        state.handle(PrimerMachineSheetState.Event.Presented(shown(1)))

        // Refused edge swipe delivers BACK gesture while page stays up.
        assertEquals(
            listOf(PrimerMachineSheetState.Effect.Swipe(shown(2), PrimerMachineSwipeGesture.BACK)),
            state.handle(PrimerMachineSheetState.Event.EdgeSwipeRefused(shown(2))),
        )

        // Cancelled edge swipe delivers nothing and returns segment to UP.
        assertTrue(state.handle(PrimerMachineSheetState.Event.EdgeSwipeBegan(shown(2))).isEmpty())
        assertTrue(state.handle(PrimerMachineSheetState.Event.EdgeSwipeEnded(shown(2), completed = false)).isEmpty())
        assertEquals(PrimerMachineSheetState.Phase.UP, state.segments.single().phase)

        // Completed edge swipe pops p2, emits Swipe(2, BACK), and holds re-pushing p2 until SwipeDelivered(2).
        assertTrue(state.handle(PrimerMachineSheetState.Event.EdgeSwipeBegan(shown(2))).isEmpty())
        assertEquals(
            listOf(PrimerMachineSheetState.Effect.Swipe(shown(2), PrimerMachineSwipeGesture.BACK)),
            state.handle(PrimerMachineSheetState.Event.EdgeSwipeEnded(shown(2), completed = true)),
        )
        assertEquals(listOf(shown(2)), state.closing)

        // Machine kept p2; once SwipeDelivered(2) arrives, sync pushes p2 back!
        assertEquals(
            listOf(PrimerMachineSheetState.Effect.SetPages(shown(1), listOf(p1, p2))),
            state.handle(PrimerMachineSheetState.Event.SwipeDelivered(shown(2))),
        )
        state.handle(PrimerMachineSheetState.Event.PagesChanged(shown(1)))

        // Present sheet over segment 1, then swipe it down natively.
        state.handle(PrimerMachineSheetState.Event.Report(PrimerMachineEdgeReport.Delivered(listOf(p1, p2, sheet), emptyList())))
        state.handle(PrimerMachineSheetState.Event.Presented(shown(3)))
        assertTrue(state.handle(PrimerMachineSheetState.Event.SwipeBegan(shown(3))).isEmpty())
        assertEquals(
            listOf(PrimerMachineSheetState.Effect.Swipe(shown(3), PrimerMachineSwipeGesture.DOWN)),
            state.handle(PrimerMachineSheetState.Event.SwipeEnded(shown(3), completed = true)),
        )
        assertEquals(1, state.segments.size)
        // Machine removed sheet in its report -> closing clears and sheet is NOT re-presented.
        assertTrue(
            state.handle(
                PrimerMachineSheetState.Event.Report(PrimerMachineEdgeReport.Delivered(listOf(p1, p2), emptyList())),
            ).isEmpty(),
        )
        assertTrue(state.closing.isEmpty())
    }

    @Test
    fun blockedHoldsFirstSegmentOnlyAndUnblockingPresentsImmediately() {
        val state = PrimerMachineSheetState()
        state.handle(PrimerMachineSheetState.Event.Started)
        state.handle(PrimerMachineSheetState.Event.Blocked(true))

        val p1 = page(1, PrimerMachinePresentation.COVER)
        val sheet = page(2, PrimerMachinePresentation.SHEET)
        assertTrue(
            state.handle(PrimerMachineSheetState.Event.Report(PrimerMachineEdgeReport.Delivered(listOf(p1), emptyList()))).isEmpty(),
        )
        assertTrue(state.wantsPage)
        assertTrue(state.segments.isEmpty())

        // Unblocking immediately presents p1.
        assertEquals(
            listOf(PrimerMachineSheetState.Effect.Present(listOf(p1), over = null)),
            state.handle(PrimerMachineSheetState.Event.Blocked(false)),
        )
        state.handle(PrimerMachineSheetState.Event.Presented(shown(1)))

        // Re-blocking does NOT prevent an already-up record from presenting a child sheet over p1!
        state.handle(PrimerMachineSheetState.Event.Blocked(true))
        assertEquals(
            listOf(PrimerMachineSheetState.Effect.Present(listOf(sheet), over = shown(1))),
            state.handle(PrimerMachineSheetState.Event.Report(PrimerMachineEdgeReport.Delivered(listOf(p1, sheet), emptyList()))),
        )
    }

    @Test
    fun wakesAssetsRecoveryDeclinedAndSingleShotReleaseFollowContract() {
        // Declined start releases immediately with no segments.
        val declined = PrimerMachineSheetState()
        assertEquals(
            listOf(PrimerMachineSheetState.Effect.Stop(null), PrimerMachineSheetState.Effect.Release),
            declined.handle(PrimerMachineSheetState.Event.Report(PrimerMachineEdgeReport.NotStarted("once"))),
        )
        assertEquals(PrimerMachineSheetState.Record.Declined, declined.record)
        assertTrue(declined.released)

        // Open record: wake scheduling, asset failures -> refresh & exitTapped, and fault release once dismissed.
        val state = PrimerMachineSheetState()
        state.handle(PrimerMachineSheetState.Event.Started)
        val p1 = page(1, PrimerMachinePresentation.COVER)
        val failedAssets = PrimerMachineAssets.Failed(
            listOf(PrimerMachineAssetFailure("assets/hero.png", PrimerMachineAssetFailureReason.OFFLINE)),
        )
        val delivered = state.handle(
            PrimerMachineSheetState.Event.Report(
                PrimerMachineEdgeReport.Delivered(
                    shown = listOf(p1),
                    rows = listOf(
                        PrimerMachineHostRow.WakeAt(5_000L),
                        PrimerMachineHostRow.Assets(failedAssets),
                    ),
                ),
            ),
        )
        assertEquals(
            listOf(
                PrimerMachineSheetState.Effect.Schedule(5_000L),
                PrimerMachineSheetState.Effect.Assets(failedAssets),
                PrimerMachineSheetState.Effect.Present(listOf(p1), over = null),
            ),
            delivered,
        )
        state.handle(PrimerMachineSheetState.Event.Presented(shown(1)))

        assertNull(state.dueWake(4_999L))
        assertEquals(5_000L, state.dueWake(5_000L))
        assertEquals(listOf(PrimerMachineSheetState.Effect.Schedule(null)), state.handle(PrimerMachineSheetState.Event.WakeTaken(5_000L)))
        assertEquals(listOf(PrimerMachineSheetState.Effect.Refresh), state.handle(PrimerMachineSheetState.Event.RefreshTapped))
        assertEquals(
            listOf(PrimerMachineSheetState.Effect.HostFault(PrimerMachineHostFault.FIRST_FRAME_DEADLINE)),
            state.handle(PrimerMachineSheetState.Event.ExitTapped),
        )

        // Fault stops and dismisses p1; Release fires ONLY after Dismissed(1), and only once!
        val fault = PrimerMachineEdgeFault("machine.fault", "deadline")
        val faultEffects = state.handle(PrimerMachineSheetState.Event.Report(PrimerMachineEdgeReport.Fault(fault)))
        assertEquals(
            listOf(
                PrimerMachineSheetState.Effect.Schedule(null),
                PrimerMachineSheetState.Effect.Stop(fault),
                PrimerMachineSheetState.Effect.Dismiss(shown(1)),
            ),
            faultEffects,
        )
        assertFalse(state.released)

        // Second fault while dismissing is ignored (first fault stands).
        assertTrue(state.handle(PrimerMachineSheetState.Event.HostFault(PrimerMachineEdgeFault("other", "ignored"))).isEmpty())
        assertEquals(PrimerMachineSheetState.Record.Faulted(fault), state.record)

        // Dismissed(1) completes teardown and emits Release exactly once.
        assertEquals(
            listOf(PrimerMachineSheetState.Effect.Release),
            state.handle(PrimerMachineSheetState.Event.Dismissed(shown(1))),
        )
        assertTrue(state.released)
        assertTrue(state.handle(PrimerMachineSheetState.Event.Dismissed(shown(1))).isEmpty())
    }

    @Test
    fun toldPlacesDeduplicatesUnchangedPlacesAndPrunesGonePresentations() {
        val told = PrimerMachineToldPlaces()
        val p1 = shown(1)
        val p2 = shown(2)
        val place1 = PrimerMachineScreenPlace(390f, 844f, 47f, 34f, 0f, 0f)
        val place2 = PrimerMachineScreenPlace(390f, 600f, 0f, 34f, 0f, 0f)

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
        val state = PrimerMachineSheetState()
        state.handle(PrimerMachineSheetState.Event.Started)
        val p1 = page(1, PrimerMachinePresentation.COVER)
        val bad = page(2, PrimerMachinePresentation.UNKNOWN, route = "mystery")
        state.handle(PrimerMachineSheetState.Event.Report(PrimerMachineEdgeReport.Delivered(listOf(p1), emptyList())))
        state.handle(PrimerMachineSheetState.Event.Presented(shown(1)))

        val effects = state.handle(
            PrimerMachineSheetState.Event.Report(PrimerMachineEdgeReport.Delivered(listOf(p1, bad), emptyList())),
        )
        assertTrue(state.record is PrimerMachineSheetState.Record.Faulted)
        assertEquals("edge.unsupported-presentation", (state.record as PrimerMachineSheetState.Record.Faulted).fault.code)
        assertTrue(effects.any { it is PrimerMachineSheetState.Effect.Stop && it.fault?.code == "edge.unsupported-presentation" })
        assertTrue(effects.contains(PrimerMachineSheetState.Effect.Dismiss(shown(1))))
        assertEquals(listOf(PrimerMachineSheetState.Effect.Release), state.handle(PrimerMachineSheetState.Event.Dismissed(shown(1))))
    }
}
