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

        // Presented(1) -> PresentationSettled([1]) first, then SetPages(1, [p1, p2])!
        val e2 = state.handle(NuxMachineSheetState.Event.Presented(shown(1)))
        assertEquals(
            listOf(
                NuxMachineSheetState.Effect.PresentationSettled(listOf(shown(1))),
                NuxMachineSheetState.Effect.SetPages(shown(1), listOf(p1, p2)),
            ),
            e2,
        )

        // PagesChanged(1) -> PresentationSettled([2]) first, then Present([sheet], over = 1)!
        val e3 = state.handle(NuxMachineSheetState.Event.PagesChanged(shown(1)))
        assertEquals(
            listOf(
                NuxMachineSheetState.Effect.PresentationSettled(listOf(shown(2))),
                NuxMachineSheetState.Effect.Present(listOf(sheet), over = shown(1)),
            ),
            e3,
        )
        assertEquals(shown(3), state.reachable)
        assertEquals(
            listOf(NuxMachineSheetState.Effect.PresentationSettled(listOf(shown(3)))),
            state.handle(NuxMachineSheetState.Event.Presented(shown(3))),
        )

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
        assertEquals(
            listOf(NuxMachineSheetState.Effect.PresentationSettled(listOf(shown(4)))),
            state.handle(NuxMachineSheetState.Event.PagesChanged(shown(1))),
        )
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
    fun wakesAssetsRecoveryDeclinedAndSingleShotReleaseFollowStateRules() {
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

        // Dismissed(1) completes teardown and emits Release only once.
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

    @Test
    fun presentationSettledFiresOnceForAllEntryZeroModes() {
        val modes = listOf(
            NuxMachinePresentation.COVER,
            NuxMachinePresentation.SHEET,
            NuxMachinePresentation.PUSH,
            NuxMachinePresentation.CUSTOM,
            NuxMachinePresentation.FADE,
            NuxMachinePresentation.NONE,
        )
        for ((index, mode) in modes.withIndex()) {
            val state = NuxMachineSheetState()
            state.handle(NuxMachineSheetState.Event.Started)
            val entry = page((index + 1).toLong(), mode)
            assertEquals(
                listOf(NuxMachineSheetState.Effect.Present(listOf(entry), over = null)),
                state.handle(NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(listOf(entry), emptyList()))),
            )
            assertEquals(listOf(entry.shown), state.segments.single().arrivingPages)
            assertEquals(
                listOf(NuxMachineSheetState.Effect.PresentationSettled(listOf(entry.shown))),
                state.handle(NuxMachineSheetState.Event.Presented(entry.shown)),
            )
            assertTrue(state.segments.single().arrivingPages.isEmpty())
            // Duplicate / late Presented must be a no-op.
            assertTrue(state.handle(NuxMachineSheetState.Event.Presented(entry.shown)).isEmpty())
        }
    }

    @Test
    fun presentationSettledNeverRefiresOnPopDetentUpdateOrSwipeKeptRepresentation() {
        val state = NuxMachineSheetState()
        state.handle(NuxMachineSheetState.Event.Started)

        val root = page(1, NuxMachinePresentation.COVER)
        val pushed = page(2, NuxMachinePresentation.PUSH)
        val sheet = page(3, NuxMachinePresentation.SHEET)

        // Multi-page initial open settles [root, pushed] bottom-to-top once.
        assertEquals(
            listOf(NuxMachineSheetState.Effect.Present(listOf(root, pushed), over = null)),
            state.handle(NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(listOf(root, pushed), emptyList()))),
        )
        assertEquals(
            listOf(NuxMachineSheetState.Effect.PresentationSettled(listOf(root.shown, pushed.shown))),
            state.handle(NuxMachineSheetState.Event.Presented(root.shown)),
        )

        // Pop back to [root] -> arrivingPages is empty and PagesChanged emits NO PresentationSettled.
        assertEquals(
            listOf(NuxMachineSheetState.Effect.SetPages(root.shown, listOf(root))),
            state.handle(NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(listOf(root), emptyList()))),
        )
        assertTrue(state.segments.single().arrivingPages.isEmpty())
        assertTrue(state.handle(NuxMachineSheetState.Event.PagesChanged(root.shown)).isEmpty())

        // Present sheet, settle once, then change sheet detents -> NO SetPages, NO PresentationSettled.
        assertEquals(
            listOf(NuxMachineSheetState.Effect.Present(listOf(sheet), over = root.shown)),
            state.handle(NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(listOf(root, sheet), emptyList()))),
        )
        assertEquals(
            listOf(NuxMachineSheetState.Effect.PresentationSettled(listOf(sheet.shown))),
            state.handle(NuxMachineSheetState.Event.Presented(sheet.shown)),
        )
        val resizedSheet = sheet.copy(detents = listOf(NuxMachineDetent.Large))
        assertTrue(
            state.handle(NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(listOf(root, resizedSheet), emptyList()))).isEmpty(),
        )

        // Completed swipe-down that the machine keeps on stack re-presents sheet WITHOUT re-firing PresentationSettled.
        assertTrue(state.handle(NuxMachineSheetState.Event.SwipeBegan(sheet.shown)).isEmpty())
        assertEquals(
            listOf(NuxMachineSheetState.Effect.Swipe(sheet.shown, NuxMachineSwipeGesture.DOWN)),
            state.handle(NuxMachineSheetState.Event.SwipeEnded(sheet.shown, completed = true)),
        )
        assertEquals(
            listOf(NuxMachineSheetState.Effect.Present(listOf(resizedSheet), over = root.shown)),
            state.handle(NuxMachineSheetState.Event.SwipeDelivered(sheet.shown)),
        )
        assertTrue(state.segments.last().arrivingPages.isEmpty())
        assertTrue(state.handle(NuxMachineSheetState.Event.Presented(sheet.shown)).isEmpty())

        // Completed edge-swipe pop kept by machine re-pushes page WITHOUT re-firing PresentationSettled.
        val pushed2 = page(4, NuxMachinePresentation.PUSH)
        state.handle(NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(listOf(root, pushed2), emptyList())))
        state.handle(NuxMachineSheetState.Event.Dismissed(sheet.shown))
        assertEquals(
            listOf(NuxMachineSheetState.Effect.PresentationSettled(listOf(pushed2.shown))),
            state.handle(NuxMachineSheetState.Event.PagesChanged(root.shown)),
        )
        state.handle(NuxMachineSheetState.Event.EdgeSwipeBegan(pushed2.shown))
        state.handle(NuxMachineSheetState.Event.EdgeSwipeEnded(pushed2.shown, completed = true))
        assertEquals(
            listOf(NuxMachineSheetState.Effect.SetPages(root.shown, listOf(root, pushed2))),
            state.handle(NuxMachineSheetState.Event.SwipeDelivered(pushed2.shown)),
        )
        assertTrue(state.segments.single().arrivingPages.isEmpty())
        assertTrue(state.handle(NuxMachineSheetState.Event.PagesChanged(root.shown)).isEmpty())
    }

    @Test
    fun cancelledPagesChangedRestoresPreviousPagesWithoutSettlingAndReconciles() {
        val state = NuxMachineSheetState()
        state.handle(NuxMachineSheetState.Event.Started)

        val root = page(1, NuxMachinePresentation.COVER)
        val child = page(2, NuxMachinePresentation.PUSH)
        state.handle(NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(listOf(root), emptyList())))
        assertEquals(
            listOf(NuxMachineSheetState.Effect.PresentationSettled(listOf(root.shown))),
            state.handle(NuxMachineSheetState.Event.Presented(root.shown)),
        )

        // Start push to [root, child].
        assertEquals(
            listOf(NuxMachineSheetState.Effect.SetPages(root.shown, listOf(root, child))),
            state.handle(NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(listOf(root, child), emptyList()))),
        )

        // Cancelled transition must NOT settle child and must immediately re-issue SetPages to reconcile!
        val cancelledEffects = state.handle(NuxMachineSheetState.Event.PagesChanged(root.shown, cancelled = true))
        assertEquals(
            listOf(NuxMachineSheetState.Effect.SetPages(root.shown, listOf(root, child))),
            cancelledEffects,
        )
        assertEquals(listOf(child.shown), state.segments.single().arrivingPages)

        // Non-cancelled retry settles child once.
        assertEquals(
            listOf(NuxMachineSheetState.Effect.PresentationSettled(listOf(child.shown))),
            state.handle(NuxMachineSheetState.Event.PagesChanged(root.shown, cancelled = false)),
        )
    }

    @Test
    fun dismissedOrEndedBeforePresentOrPagesChangedNeverEmitsPresentationSettled() {
        // Case 1: Removed from wanted while ARRIVING.
        run {
            val state = NuxMachineSheetState()
            state.handle(NuxMachineSheetState.Event.Started)
            val root = page(1, NuxMachinePresentation.COVER)
            state.handle(NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(listOf(root), emptyList())))
            // Removed from wanted before Presented arrives.
            state.handle(NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(emptyList(), emptyList())))
            val effects = state.handle(NuxMachineSheetState.Event.Presented(root.shown))
            assertEquals(listOf(NuxMachineSheetState.Effect.Dismiss(root.shown)), effects)
        }

        // Case 2: Record ended while ARRIVING.
        run {
            val state = NuxMachineSheetState()
            state.handle(NuxMachineSheetState.Event.Started)
            val root = page(1, NuxMachinePresentation.COVER)
            state.handle(NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(listOf(root), emptyList())))
            state.handle(
                NuxMachineSheetState.Event.Report(
                    NuxMachineEdgeReport.Delivered(emptyList(), listOf(NuxMachineHostRow.End(NuxMachineEnding.EXITED))),
                ),
            )
            val effects = state.handle(NuxMachineSheetState.Event.Presented(root.shown))
            assertEquals(listOf(NuxMachineSheetState.Effect.Dismiss(root.shown)), effects)
        }

        // Case 3: Child popped before PagesChanged completes.
        run {
            val state = NuxMachineSheetState()
            state.handle(NuxMachineSheetState.Event.Started)
            val root = page(1, NuxMachinePresentation.COVER)
            val child = page(2, NuxMachinePresentation.PUSH)
            state.handle(NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(listOf(root), emptyList())))
            state.handle(NuxMachineSheetState.Event.Presented(root.shown))
            state.handle(NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(listOf(root, child), emptyList())))
            // Machine pops child back to [root] while SetPages is still in flight.
            state.handle(NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(listOf(root), emptyList())))
            val effects = state.handle(NuxMachineSheetState.Event.PagesChanged(root.shown))
            assertEquals(listOf(NuxMachineSheetState.Effect.SetPages(root.shown, listOf(root))), effects)
        }

        // Case 4: PresentFailed never settles.
        run {
            val state = NuxMachineSheetState()
            state.handle(NuxMachineSheetState.Event.Started)
            val root = page(1, NuxMachinePresentation.COVER)
            state.handle(NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(listOf(root), emptyList())))
            val fault = NuxMachineEdgeFault("edge.no-host", "gone")
            val effects = state.handle(NuxMachineSheetState.Event.PresentFailed(root.shown, fault))
            assertFalse(effects.any { it is NuxMachineSheetState.Effect.PresentationSettled })
        }

        // Case 5: PagesFailed exits Phase.CHANGING, faults without settling, dismisses, and ignores stale callbacks.
        run {
            val state = NuxMachineSheetState()
            state.handle(NuxMachineSheetState.Event.Started)
            val root = page(1, NuxMachinePresentation.COVER)
            val child = page(2, NuxMachinePresentation.PUSH)
            state.handle(NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(listOf(root), emptyList())))
            state.handle(NuxMachineSheetState.Event.Presented(root.shown))
            // Stale PagesFailed while segment is UP must be ignored.
            assertTrue(
                state.handle(
                    NuxMachineSheetState.Event.PagesFailed(root.shown, NuxMachineEdgeFault("edge.no-host", "stale")),
                ).isEmpty(),
            )
            assertTrue(state.record is NuxMachineSheetState.Record.Open)

            // Active SetPages failing faults, dismisses segment, and never settles child.
            state.handle(NuxMachineSheetState.Event.Report(NuxMachineEdgeReport.Delivered(listOf(root, child), emptyList())))
            val fault = NuxMachineEdgeFault("edge.no-host", "missing segment")
            val effects = state.handle(NuxMachineSheetState.Event.PagesFailed(root.shown, fault))
            assertFalse(effects.any { it is NuxMachineSheetState.Effect.PresentationSettled })
            assertTrue(effects.any { it is NuxMachineSheetState.Effect.Stop && it.fault == fault })
            assertTrue(effects.contains(NuxMachineSheetState.Effect.Dismiss(root.shown)))
            assertEquals(listOf(NuxMachineSheetState.Effect.Release), state.handle(NuxMachineSheetState.Event.Dismissed(root.shown)))
        }
    }
}
