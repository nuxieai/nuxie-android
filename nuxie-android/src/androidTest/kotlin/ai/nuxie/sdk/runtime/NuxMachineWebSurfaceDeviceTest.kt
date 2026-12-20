package ai.nuxie.sdk.runtime

import ai.nuxie.sdk.nux.NuxMachineError
import ai.nuxie.sdk.webfunnel.WebReturnMode
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Live Android device JNI qualification against the pinned `nux-machine-v0.13.0`
 * `libnux_machine_capi.so` library packaged in the SDK AAR.
 */
class NuxMachineWebSurfaceDeviceTest {

    @Test
    fun loadsPinnedV013MachineLibraryWithRequiredWebSurfaceSymbolsAndExercisesEntrypoints() {
        assertTrue(
            "Expected NuxMachineNativeBridge to load libnux_machine_capi.so with all required v0.13.0 web-surface symbols",
            NuxMachineNativeBridge.isAvailable,
        )

        val planBytes = InstrumentationRegistry.getInstrumentation()
            .context
            .assets
            .open("nux/prmp-v35-plan.bin")
            .use { it.readBytes() }
        assertTrue("Expected non-empty PRMP v35 compiled plan fixture", planBytes.isNotEmpty())

        val session = NuxMachineNativeSession.open(planBytes)
        try {
            val events = session.startEvents()
            assertEquals(setOf("opened"), events)
            assertEquals(NUX_MACHINE_ENTRY_SURFACE_CLIENT, session.startEntrySurface(0))
            try {
                session.startEntrySurface(1)
                fail("Expected out-of-range startEntrySurface(1) to fail")
            } catch (error: NuxMachineError.Fault) {
                assertTrue(error.message.orEmpty().contains("status=$NUX_MACHINE_OUT_OF_RANGE"))
            }
            assertFalse(session.isWaitingWebSurface())

            // Exercise web-surface C entrypoints before any record is open (returns NO_RECORD -> null).
            assertNull(session.webSurfaceCancel(1_000L))
            assertNull(
                session.webSurfaceResume(
                    route = "counter",
                    params = emptyList(),
                    stateJson = "{}",
                    returnMode = WebReturnMode.REPLACE,
                    nowMillis = 1_000L,
                ),
            )

            // Start a real record on the pinned v0.13.0 machine library and verify live entrypoints.
            val started = session.startWith("opened", emptyMap(), 1_100L)
            assertTrue("Expected opened event to start record, got $started", started is NuxMachineStartOutcome.Started)
            assertTrue(session.recordOpen())
            assertFalse(session.isWaitingWebSurface())

            // Not waiting on a web surface -> cancel returns null non-fatally.
            assertNull(session.webSurfaceCancel(1_200L))

            // Invalid arity and unknown routes are rejected non-fatally without faulting the session.
            assertNull(
                session.webSurfaceResume(
                    route = "counter",
                    params = listOf("unexpected_param"),
                    stateJson = "{}",
                    returnMode = WebReturnMode.REPLACE,
                    nowMillis = 1_300L,
                ),
            )
            assertNull(
                session.webSurfaceResume(
                    route = "unknown_route",
                    params = emptyList(),
                    stateJson = "{}",
                    returnMode = WebReturnMode.REPLACE,
                    nowMillis = 1_350L,
                ),
            )
            assertTrue(session.recordOpen())

            // Valid native target route resumes live across PUSH, REPLACE, and GO return modes.
            assertEquals(listOf("counter"), session.readPresented().map { it.route })

            val pushRows = session.webSurfaceResume(
                route = "counter",
                params = emptyList(),
                stateJson = "",
                returnMode = WebReturnMode.PUSH,
                nowMillis = 1_400L,
            )
            assertNotNull("Expected live v0.13.0 PUSH resume to emit effect rows", pushRows)
            assertTrue(pushRows!!.any { it is NuxieMachineEffectRow.Present && it.route == "counter" })
            assertEquals(listOf("counter", "counter"), session.readPresented().map { it.route })

            val replaceRows = session.webSurfaceResume(
                route = "counter",
                params = emptyList(),
                stateJson = "{}",
                returnMode = WebReturnMode.REPLACE,
                nowMillis = 1_500L,
            )
            assertNotNull("Expected live v0.13.0 REPLACE resume to emit effect rows", replaceRows)
            assertTrue("Expected REPLACE to pop previous top instance, got $replaceRows", replaceRows!!.any { it is NuxieMachineEffectRow.Pop })
            assertTrue("Expected REPLACE to present counter, got $replaceRows", replaceRows.any { it is NuxieMachineEffectRow.Present && it.route == "counter" })
            assertEquals(listOf("counter", "counter"), session.readPresented().map { it.route })

            val goRows = session.webSurfaceResume(
                route = "counter",
                params = emptyList(),
                stateJson = "{}",
                returnMode = WebReturnMode.GO,
                nowMillis = 1_600L,
            )
            assertNotNull("Expected live v0.13.0 GO resume to emit effect rows", goRows)
            assertTrue("Expected GO resume to return live rows, got $goRows", goRows!!.isNotEmpty())
            assertEquals("counter", session.readPresented().last().route)
            assertFalse(session.isWaitingWebSurface())
            assertTrue(session.recordOpen())
        } finally {
            session.close()
        }
    }
}
