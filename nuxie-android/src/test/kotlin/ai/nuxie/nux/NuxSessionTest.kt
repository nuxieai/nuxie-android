package ai.nuxie.nux

import ai.nuxie.sdk.nux.NuxClock
import ai.nuxie.sdk.nux.NuxEventValue
import ai.nuxie.sdk.runtime.NUX_MACHINE_OK
import ai.nuxie.sdk.runtime.NUX_MACHINE_PLACE_CLIENT
import ai.nuxie.sdk.runtime.NUX_MACHINE_PLACE_SERVER
import ai.nuxie.sdk.runtime.NUX_MACHINE_RESOURCE_DOES_NOT_FIT
import ai.nuxie.sdk.runtime.NUX_MACHINE_ROW_CALL
import ai.nuxie.sdk.runtime.NUX_MACHINE_ROW_DISMISS
import ai.nuxie.sdk.runtime.NUX_MACHINE_ROW_END
import ai.nuxie.sdk.runtime.NUX_MACHINE_ROW_WAKE_AT
import ai.nuxie.sdk.runtime.NUX_MACHINE_SERVER_UNAVAILABLE
import ai.nuxie.sdk.runtime.NUX_MACHINE_UNKNOWN_RESOURCE
import ai.nuxie.sdk.runtime.NUX_MACHINE_VALUE_NUMBER
import ai.nuxie.sdk.runtime.NUX_MACHINE_VALUE_TEXT
import ai.nuxie.sdk.runtime.NativeMachineArgument
import ai.nuxie.sdk.runtime.NativeMachineClockCallback
import ai.nuxie.sdk.runtime.NativeMachineEffect
import ai.nuxie.sdk.runtime.NativeMachineIsland
import ai.nuxie.sdk.runtime.NativeMachinePresented
import ai.nuxie.sdk.runtime.NativeMachineResourceInfo
import ai.nuxie.sdk.runtime.NativeMachineRowStep
import ai.nuxie.sdk.runtime.NativeMachineSceneAsset
import ai.nuxie.sdk.runtime.NativeMachineStartEvent
import ai.nuxie.sdk.runtime.NativeMachineTrack
import ai.nuxie.sdk.runtime.NuxMachineNativeApi
import ai.nuxie.sdk.runtime.NuxMachineNativeSession
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class NuxSessionTest {

    @Test
    fun resolveStartEventAndEncodeEventValuesEnforceRules() {
        assertEquals("explicit", NuxSession.resolveStartEvent("explicit", listOf("a", "b")))
        assertEquals("only_one", NuxSession.resolveStartEvent(null, listOf("only_one")))
        assertEquals("\$app_opened", NuxSession.resolveStartEvent(null, listOf("foo", "\$app_opened")))
        assertEquals("app_opened", NuxSession.resolveStartEvent(null, listOf("foo", "app_opened")))

        try {
            NuxSession.resolveStartEvent(null, emptyList())
            fail("Expected StartFailed for empty declared events")
        } catch (_: NuxError.StartFailed) {
        }
        try {
            NuxSession.resolveStartEvent(null, listOf("first", "second"))
            fail("Expected StartFailed for ambiguous declared events")
        } catch (_: NuxError.StartFailed) {
        }

        val encoded = NuxSession.encodeEventValues(
            mapOf(
                "z" to NuxValue.Null,
                "a" to NuxValue.Bool(true),
                "m" to NuxValue.Number(42.0),
                "s" to NuxValue.StringValue("hi"),
            ),
        )
        assertEquals(listOf("a", "m", "s", "z"), encoded.keys.toList())
        assertEquals(NuxEventValue.BoolValue(true), encoded["a"])
        assertEquals(NuxEventValue.NumberValue(42.0), encoded["m"])
        assertEquals(NuxEventValue.TextValue("hi"), encoded["s"])
        assertEquals(NuxEventValue.NothingValue, encoded["z"])

        try {
            NuxSession.encodeEventValues(mapOf("bad" to NuxValue.Number(Double.NaN)))
            fail("Expected InvalidValue for NaN start arg")
        } catch (_: NuxError.InvalidValue) {
        }
        try {
            NuxSession.encodeEventValues(mapOf("bad" to NuxValue.list(1, 2)))
            fail("Expected InvalidValue for non-scalar start arg")
        } catch (_: NuxError.InvalidValue) {
        }
    }

    @Test
    fun sessionLifecycleAppliesInitialAndReactiveResourcesAndClosesNativeHandle() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val bundle = loadSignedTestBundle()
        val api = ScriptedStandaloneMachineApi(
            starts = arrayOf(
                NativeMachineStartEvent("launch", NUX_MACHINE_PLACE_CLIENT),
                NativeMachineStartEvent("server_only", NUX_MACHINE_PLACE_SERVER),
            ),
            resources = arrayOf(
                NativeMachineResourceInfo("theme", NUX_MACHINE_VALUE_TEXT, false, NUX_MACHINE_PLACE_CLIENT, hostSettable = true),
                NativeMachineResourceInfo("count", NUX_MACHINE_VALUE_NUMBER, false, NUX_MACHINE_PLACE_CLIENT, hostSettable = true),
                NativeMachineResourceInfo("device", NUX_MACHINE_VALUE_TEXT, false, NUX_MACHINE_PLACE_CLIENT, hostSettable = false),
            ),
        )

        val outcomes = mutableListOf<NuxOutcome>()
        val session = createSession(
            bundle = bundle,
            api = api,
            configuration = NuxConfiguration(
                resources = mapOf(
                    "theme" to NuxValue.StringValue("light"),
                    "count" to NuxValue.Number(1.0),
                ),
                colorScheme = NuxColorSchemeMode.DARK,
                onOutcome = { outcomes.add(it) },
            ),
            dispatcher = dispatcher,
            initialOnline = false,
        )

        assertEquals(listOf("launch"), session.declaredClientStartEvents)
        assertEquals(listOf("theme", "count"), session.declaredResourceNames)

        // Pre-start setResource overrides configuration.resources
        session.setResourceForTesting("theme", NuxValue.StringValue("dark"), nowMillis = 1_000L)
        session.startForTesting(nowMillis = 1_000L)
        testScheduler.advanceUntilIdle()

        assertTrue(session.isOpen)
        assertEquals("android", api.lastEnvironmentPlatform)
        assertEquals(true, api.lastEnvironmentDark)
        assertEquals(0, api.diskCallCount)
        assertEquals(false, api.lastOnline)
        assertEquals(true, api.lastClear)
        assertTrue(api.clockSetCount > 0)
        assertEquals("\"dark\"", api.resourceValues["theme"])
        assertEquals("1", api.resourceValues["count"])
        assertEquals("launch", api.startedEvent)

        // Unknown / bad-shape / server-unavailable resource throws NuxError.MachineFault WITHOUT faulting the session
        api.rejectedResources["unknown_key"] = NUX_MACHINE_UNKNOWN_RESOURCE
        api.rejectedResources["bad_shape"] = NUX_MACHINE_RESOURCE_DOES_NOT_FIT
        api.rejectedResources["server_key"] = NUX_MACHINE_SERVER_UNAVAILABLE
        try {
            session.setResourceForTesting("unknown_key", NuxValue.Bool(true), nowMillis = 1_100L)
            fail("Expected MachineFault on unknown resource")
        } catch (err: NuxError.MachineFault) {
            assertEquals("machine.unknown_resource", err.code)
        }
        try {
            session.setResourceForTesting("bad_shape", NuxValue.Bool(true), nowMillis = 1_150L)
            fail("Expected MachineFault on bad shape")
        } catch (err: NuxError.MachineFault) {
            assertEquals("machine.resource_does_not_fit", err.code)
        }
        try {
            session.setResourceForTesting("server_key", NuxValue.Bool(true), nowMillis = 1_175L)
            fail("Expected MachineFault on server_unavailable resource")
        } catch (err: NuxError.MachineFault) {
            assertEquals("machine.server_unavailable", err.code)
        }

        // Session is still healthy and accepts valid reactive updates (and diffs unchanged keys)
        assertTrue(session.isOpen)
        assertNull(session.outcome)
        val beforeWrites = api.setResourceCalls.size
        session.setResources(
            mapOf(
                "theme" to NuxValue.StringValue("dark"), // unchanged -> skipped
                "count" to NuxValue.Number(2.0), // changed -> applied
            ),
        )
        assertEquals(beforeWrites + 1, api.setResourceCalls.size)
        assertEquals("2", api.resourceValues["count"])

        // Round refusal query
        api.nextRoundRefusal = NUX_MACHINE_RESOURCE_DOES_NOT_FIT
        assertEquals("resource_does_not_fit", session.takeRoundRefusal())
        assertNull(session.takeRoundRefusal())

        // Trigger normal End via next resource update
        api.onNextSetResourceEffects = listOf(endEffect(endingCode = 0))
        session.setResourceForTesting("count", NuxValue.Number(3.0), nowMillis = 1_200L)
        testScheduler.advanceUntilIdle()

        assertFalse(session.isOpen)
        assertEquals(listOf<NuxOutcome>(NuxOutcome.Exited), outcomes)
        assertEquals(NuxOutcome.Exited, session.outcome)
        assertTrue(api.sessionFreed)
    }

    @Test
    fun sessionRoutesAwaitedAndFireAndForgetExternsAndEnforcesTrustPolicy() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val bundle = loadSignedTestBundle()
        val replyReceived = CompletableDeferred<Unit>()
        val fireAndForgetSeen = CompletableDeferred<String>()

        val api = ScriptedStandaloneMachineApi(
            starts = arrayOf(NativeMachineStartEvent("go", NUX_MACHINE_PLACE_CLIENT)),
        )
        api.onStartEffects = listOf(
            callEffect(
                counter = 1L,
                library = "acme/api",
                externName = "fetch_badge",
                awaited = true,
                args = arrayOf(textArg("sku", "pro")),
            ),
            callEffect(
                counter = 2L,
                library = "acme/api",
                externName = "log_impression",
                awaited = false,
                args = arrayOf(textArg("screen", "welcome")),
            ),
        )
        api.onReplyCallback = { counter, reply ->
            if (counter == 1L) {
                assertEquals(false, reply.hasFailure)
                assertEquals(listOf("gold"), reply.texts)
                replyReceived.complete(Unit)
            }
        }

        val session = createSession(
            bundle = bundle,
            api = api,
            configuration = NuxConfiguration(
                sourceHandlers = mapOf(
                    NuxExternKey("acme/api", "fetch_badge") to NuxExternHandler { args ->
                        assertEquals(NuxValue.StringValue("pro"), args["sku"])
                        NuxExternResult.Ok(NuxValue.StringValue("gold"))
                    },
                ),
                sendHandlers = mapOf(
                    NuxExternKey("acme/api", "log_impression") to NuxExternHandler { args ->
                        fireAndForgetSeen.complete((args["screen"] as NuxValue.StringValue).value)
                        NuxExternResult.Ok(null)
                    },
                ),
            ),
            dispatcher = dispatcher,
        )

        session.startForTesting(nowMillis = 2_000L)
        testScheduler.advanceUntilIdle()
        withTimeout(5_000L) {
            replyReceived.await()
            assertEquals("welcome", fireAndForgetSeen.await())
        }
        session.closeAsync()
        assertTrue(api.sessionFreed)

        // Verify UnsignedRemoteUnsafe refuses host externs with REFUSED / untrusted_feature
        val untrustedBundle = loadBundleWithTrust(NuxTrustPolicy.UnsignedRemoteUnsafe)
        val untrustedReply = CompletableDeferred<ScriptedStandaloneMachineApi.RecordedReply>()
        val api2 = ScriptedStandaloneMachineApi(
            starts = arrayOf(NativeMachineStartEvent("go", NUX_MACHINE_PLACE_CLIENT)),
        )
        api2.onStartEffects = listOf(
            callEffect(counter = 10L, library = "acme/api", externName = "fetch_badge", awaited = true),
        )
        api2.onReplyCallback = { _, reply -> untrustedReply.complete(reply) }
        var handlerInvoked = false
        val session2 = createSession(
            bundle = untrustedBundle,
            api = api2,
            configuration = NuxConfiguration(
                sourceHandlers = mapOf(
                    NuxExternKey("acme/api", "fetch_badge") to NuxExternHandler {
                        handlerInvoked = true
                        NuxExternResult.Ok(NuxValue.StringValue("should-not-run"))
                    },
                ),
            ),
            dispatcher = dispatcher,
        )
        session2.startForTesting(nowMillis = 3_000L)
        testScheduler.advanceUntilIdle()
        val captured = withTimeout(5_000L) { untrustedReply.await() }
        assertFalse(handlerInvoked)
        assertTrue(captured.hasFailure)
        assertEquals("untrusted_feature", captured.failureReason)
        session2.closeAsync()
    }

    @Test
    fun checkpointPersistsAcrossCloseResumesBeforeStartValidationAndDeletesOnDismiss() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dir = Files.createTempDirectory("nux-session-persist").toFile()
        try {
            val checkpointFile = File(dir, "checkpoint.bin")
            val bundle = loadSignedTestBundle()

            // Launch 1: starts with explicit event and writes disk bytes
            val api1 = ScriptedStandaloneMachineApi(
                starts = arrayOf(
                    NativeMachineStartEvent("alpha", NUX_MACHINE_PLACE_CLIENT),
                    NativeMachineStartEvent("beta", NUX_MACHINE_PLACE_CLIENT),
                ),
                diskBytes = byteArrayOf(0x11, 0x22, 0x33),
            )
            val s1 = createSession(
                bundle = bundle,
                api = api1,
                configuration = NuxConfiguration(
                    startEvent = "alpha",
                    persistenceFile = checkpointFile,
                ),
                dispatcher = dispatcher,
            )
            s1.startForTesting(nowMillis = 5_000L)
            testScheduler.advanceUntilIdle()
            assertTrue(checkpointFile.isFile)
            assertArrayEquals(byteArrayOf(0x11, 0x22, 0x33), checkpointFile.readBytes())

            // closeAsync preserves checkpoint on disk; calling dismiss() on an already-closed
            // session MUST NOT delete a checkpoint written by a later session!
            s1.closeAsync()
            assertTrue(checkpointFile.isFile)
            assertTrue(api1.sessionFreed)
            s1.dismiss(reason = "late_after_close")
            assertTrue("Closed session dismiss() must not delete checkpoint", checkpointFile.isFile)

            // Launch 2: NO explicit startEvent despite ambiguous starts ("alpha", "beta") —
            // resume() runs BEFORE fresh-start validation and succeeds!
            val api2 = ScriptedStandaloneMachineApi(
                starts = arrayOf(
                    NativeMachineStartEvent("alpha", NUX_MACHINE_PLACE_CLIENT),
                    NativeMachineStartEvent("beta", NUX_MACHINE_PLACE_CLIENT),
                ),
                diskBytes = byteArrayOf(0x44, 0x55),
                presented = arrayOf(
                    presentedScreen(1L, 100L, "home"),
                    presentedScreen(1L, 200L, "sheet"),
                ),
            )
            val s2Outcomes = mutableListOf<NuxOutcome>()
            val s2 = createSession(
                bundle = bundle,
                api = api2,
                configuration = NuxConfiguration(
                    persistenceFile = checkpointFile,
                    onOutcome = { s2Outcomes.add(it) },
                ),
                dispatcher = dispatcher,
            )
            s2.startForTesting(nowMillis = 6_000L)
            testScheduler.advanceUntilIdle()

            assertArrayEquals(byteArrayOf(0x11, 0x22, 0x33), api2.restoredBytes)
            assertTrue(api2.resumeCalled)
            assertNull(api2.startedEvent)

            // Explicit dismiss retires and deletes checkpoint WITHOUT faulting on disk write
            api2.onClosedEffects = listOf(dismissEffect("machine_reason"), endEffect(endingCode = 1))
            s2.dismiss(reason = "host_dismissed")
            testScheduler.advanceUntilIdle()

            assertFalse(checkpointFile.exists())
            assertEquals(listOf<NuxOutcome>(NuxOutcome.Dismissed("host_dismissed")), s2Outcomes)
            assertTrue(api2.closedCalled)
            assertEquals(200L, api2.lastClosedInstance)
            assertTrue(api2.sessionFreed)

            // Repeated dismiss() on an already-dismissed session must NOT delete a newer checkpoint
            checkpointFile.writeBytes(byteArrayOf(0x77, 0x88.toByte()))
            s2.dismiss(reason = "duplicate")
            assertTrue(checkpointFile.isFile)
            assertArrayEquals(byteArrayOf(0x77, 0x88.toByte()), checkpointFile.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun endurance250StepsWithResourcesWakesExternsAndCheckpoints() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dir = Files.createTempDirectory("nux-session-endurance").toFile()
        try {
            val checkpointFile = File(dir, "endurance.bin")
            val bundle = loadSignedTestBundle()
            val externCount = AtomicInteger(0)
            val replyCounter = AtomicInteger(0)

            val api = ScriptedStandaloneMachineApi(
                starts = arrayOf(NativeMachineStartEvent("run", NUX_MACHINE_PLACE_CLIENT)),
                resources = arrayOf(
                    NativeMachineResourceInfo("step", NUX_MACHINE_VALUE_NUMBER, false, NUX_MACHINE_PLACE_CLIENT, hostSettable = true),
                ),
            )
            api.onReplyCallback = { _, _ -> replyCounter.incrementAndGet() }

            val session = createSession(
                bundle = bundle,
                api = api,
                configuration = NuxConfiguration(
                    persistenceFile = checkpointFile,
                    sourceHandlers = mapOf(
                        NuxExternKey("acme/endurance", "ping") to NuxExternHandler { args ->
                            val idx = (args["i"] as NuxValue.Number).value.toInt()
                            externCount.incrementAndGet()
                            NuxExternResult.Ok(NuxValue.Number((idx * 2).toDouble()))
                        },
                    ),
                ),
                dispatcher = dispatcher,
            )

            session.startForTesting(nowMillis = 10_000L)
            testScheduler.advanceUntilIdle()

            for (step in 1..250) {
                val now = 10_000L + step * 100L
                api.diskBytes = byteArrayOf((step and 0xFF).toByte(), ((step ushr 8) and 0xFF).toByte())
                val effects = mutableListOf<NativeMachineEffect>()
                if (step % 5 == 0) {
                    effects.add(wakeAtEffect(now + 50L))
                }
                if (step % 10 == 0) {
                    effects.add(
                        callEffect(
                            counter = step.toLong(),
                            library = "acme/endurance",
                            externName = "ping",
                            awaited = true,
                            args = arrayOf(numberArg("i", step.toDouble())),
                        ),
                    )
                }
                api.onNextSetResourceEffects = effects
                session.setResourceForTesting("step", NuxValue.Number(step.toDouble()), nowMillis = now)
                testScheduler.advanceUntilIdle()
                if (step % 5 == 0) {
                    assertEquals(now + 50L, session.nextWakeAtMillis)
                    session.driveWakeForTesting(nowMillis = now + 50L)
                    testScheduler.advanceUntilIdle()
                    assertNull(session.nextWakeAtMillis)
                }
            }

            assertEquals(25, externCount.get())
            assertEquals(25, replyCounter.get())
            assertEquals(50, api.wakeCallCount)
            assertTrue(checkpointFile.isFile)
            assertArrayEquals(byteArrayOf((250 and 0xFF).toByte(), 0), checkpointFile.readBytes())
            assertTrue(session.isOpen)

            api.onNextSetResourceEffects = listOf(dismissEffect("done"), endEffect(endingCode = 0))
            session.setResourceForTesting("step", NuxValue.Number(251.0), nowMillis = 99_000L)
            testScheduler.advanceUntilIdle()

            assertFalse(session.isOpen)
            assertEquals(NuxOutcome.Dismissed("done"), session.outcome)
            assertTrue(api.sessionFreed)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun dismissalStateClearsWhenFreshScreenPresentedBeforeEnd() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val bundle = loadSignedTestBundle()
        val api = ScriptedStandaloneMachineApi(
            starts = arrayOf(NativeMachineStartEvent("go", NUX_MACHINE_PLACE_CLIENT)),
            resources = arrayOf(
                NativeMachineResourceInfo("phase", NUX_MACHINE_VALUE_NUMBER, false, NUX_MACHINE_PLACE_CLIENT, hostSettable = true),
            ),
        )
        val session = createSession(bundle = bundle, api = api, configuration = NuxConfiguration(), dispatcher = dispatcher)
        session.startForTesting(nowMillis = 1_000L)

        // Delivery 1 emits Dismiss("old") without End
        api.onNextSetResourceEffects = listOf(dismissEffect("old"))
        session.setResourceForTesting("phase", NuxValue.Number(1.0), nowMillis = 1_100L)

        // Delivery 2 presents a fresh screen without Dismiss/End -> clears prior dismissal
        api.presented = arrayOf(presentedScreen(1L, 2L, "next"))
        api.onNextSetResourceEffects = emptyList()
        session.setResourceForTesting("phase", NuxValue.Number(2.0), nowMillis = 1_200L)

        // Delivery 3 emits End -> Exited (NOT Dismissed("old"))
        api.presented = emptyArray()
        api.onNextSetResourceEffects = listOf(endEffect(endingCode = 0))
        session.setResourceForTesting("phase", NuxValue.Number(3.0), nowMillis = 1_300L)
        testScheduler.advanceUntilIdle()

        assertEquals(NuxOutcome.Exited, session.outcome)
    }

    @Test
    fun unawaitedSendPrecedingEndStillExecutesAndOverdueWakeRunsBeforeAsyncReply() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val bundle = loadSignedTestBundle()

        // 1. Unawaited send followed immediately by End survives terminal edge teardown
        val unawaitedFinished = CompletableDeferred<String>()
        val api1 = ScriptedStandaloneMachineApi(
            starts = arrayOf(NativeMachineStartEvent("go", NUX_MACHINE_PLACE_CLIENT)),
        )
        api1.onStartEffects = listOf(
            callEffect(
                counter = 1L,
                library = "acme/api",
                externName = "fire_and_forget",
                awaited = false,
                args = arrayOf(textArg("msg", "survived")),
            ),
            endEffect(endingCode = 0),
        )
        val s1 = createSession(
            bundle = bundle,
            api = api1,
            configuration = NuxConfiguration(
                sendHandlers = mapOf(
                    NuxExternKey("acme/api", "fire_and_forget") to NuxExternHandler { args ->
                        delay(20L)
                        unawaitedFinished.complete((args["msg"] as NuxValue.StringValue).value)
                        NuxExternResult.Ok(null)
                    },
                ),
            ),
            dispatcher = dispatcher,
        )
        s1.startForTesting(nowMillis = 1_000L)
        testScheduler.advanceUntilIdle()
        assertEquals(NuxOutcome.Exited, s1.outcome)
        assertEquals("survived", unawaitedFinished.await())

        // 2. Overdue wake runs BEFORE an asynchronous awaited extern reply is delivered
        var clockNow = 10_000L
        val eventsOrder = mutableListOf<String>()
        val allowHandlerFinish = CompletableDeferred<Unit>()
        val replyDone = CompletableDeferred<Unit>()
        val api2 = ScriptedStandaloneMachineApi(
            starts = arrayOf(NativeMachineStartEvent("go", NUX_MACHINE_PLACE_CLIENT)),
        )
        api2.onStartEffects = listOf(
            wakeAtEffect(10_500L),
            callEffect(counter = 2L, library = "acme/api", externName = "slow", awaited = true),
        )
        api2.onWakeCallback = { eventsOrder.add("wake@$it") }
        api2.onReplyCallback = { _, _ ->
            eventsOrder.add("reply")
            replyDone.complete(Unit)
        }
        val s2 = NuxSession(
            bundle = bundle,
            configuration = NuxConfiguration(
                sourceHandlers = mapOf(
                    NuxExternKey("acme/api", "slow") to NuxExternHandler {
                        allowHandlerFinish.await()
                        NuxExternResult.Ok(NuxValue.StringValue("ok"))
                    },
                ),
            ),
            context = null,
            sessionOpener = { planBytes -> NuxMachineNativeSession.openStandalone(planBytes, api2) },
            clockMillis = { clockNow },
            presenterDispatcher = dispatcher,
            workDispatcher = dispatcher,
            worldMonitorFactory = { _, _, _ ->
                object : NuxWorldMonitorHandle {
                    override fun startAndReadInitialOnline(): Boolean = true
                    override fun stop() {}
                }
            },
        )
        // Start using wall-clock mode (manualClockActive = false) so overdue wake catch-up runs
        s2.start()
        testScheduler.runCurrent()
        // Advance wall clock past 10_500L without letting wake timer sleep finish first
        clockNow = 11_000L
        allowHandlerFinish.complete(Unit)
        testScheduler.advanceUntilIdle()
        replyDone.await()
        assertEquals(listOf("wake@10500", "reply"), eventsOrder)
        s2.closeAsync()
    }

    @Test
    fun awaitedHandlerTimeoutDeliversStructuredTimeoutReply() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val bundle = loadSignedTestBundle()
        val capturedReply = CompletableDeferred<ScriptedStandaloneMachineApi.RecordedReply>()
        val api = ScriptedStandaloneMachineApi(
            starts = arrayOf(NativeMachineStartEvent("go", NUX_MACHINE_PLACE_CLIENT)),
        )
        api.onStartEffects = listOf(
            callEffect(counter = 7L, library = "acme/api", externName = "timed", awaited = true),
        )
        api.onReplyCallback = { _, reply -> capturedReply.complete(reply) }

        val session = createSession(
            bundle = bundle,
            api = api,
            configuration = NuxConfiguration(
                sourceHandlers = mapOf(
                    NuxExternKey("acme/api", "timed") to NuxExternHandler {
                        withTimeout(50L) {
                            delay(5_000L)
                            NuxExternResult.Ok(null)
                        }
                    },
                ),
            ),
            dispatcher = dispatcher,
        )
        session.startForTesting(nowMillis = 1_000L)
        testScheduler.advanceUntilIdle()
        val reply = capturedReply.await()
        assertTrue(reply.hasFailure)
        assertEquals("timeout", reply.failureReason)
        session.closeAsync()
    }

    @Test
    fun synchronousCloseSerializesNativeTeardownAndStopsStartupMonitor() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val bundle = loadSignedTestBundle()
        val api = ScriptedStandaloneMachineApi(
            starts = arrayOf(NativeMachineStartEvent("go", NUX_MACHINE_PLACE_CLIENT)),
        )
        var monitorStopped = false
        lateinit var session: NuxSession
        session = NuxSession(
            bundle = bundle,
            configuration = NuxConfiguration(),
            context = null,
            sessionOpener = { planBytes -> NuxMachineNativeSession.openStandalone(planBytes, api) },
            clockMillis = { 10_000L },
            presenterDispatcher = dispatcher,
            workDispatcher = dispatcher,
            worldMonitorFactory = { _, _, _ ->
                object : NuxWorldMonitorHandle {
                    override fun startAndReadInitialOnline(): Boolean {
                        // Simulate synchronous close() racing while startup monitor initializes
                        session.close()
                        return true
                    }
                    override fun stop() {
                        monitorStopped = true
                    }
                }
            },
        )
        session.startForTesting(nowMillis = 1_000L)
        testScheduler.advanceUntilIdle()

        assertTrue(monitorStopped)
        assertNull(api.startedEvent)
        assertTrue(api.sessionFreed)
    }

    // MARK: - Helpers

    private suspend fun loadSignedTestBundle(): NuxLoadedBundle {
        val archiveBytes = requireNotNull(
            javaClass.classLoader?.getResourceAsStream("nux/producer-signed-bundle.nux"),
        ).use { it.readBytes() }
        val publicKeyText = requireNotNull(
            javaClass.classLoader?.getResourceAsStream("nux/producer-public-key.txt"),
        ).bufferedReader().use { it.readText().trim() }
        val tempFile = Files.createTempFile("nux-session-signed", ".nux").toFile()
        tempFile.deleteOnExit()
        tempFile.writeBytes(archiveBytes)
        val loader = NuxLoader()
        return loader.load(
            NuxSource.Archive(
                file = tempFile,
                trust = NuxTrustPolicy.Signed(
                    publicKeys = listOf(NuxPublicKey.parse(publicKeyText, id = "test-k1")),
                    bundleId = "com.nuxie.test.signed",
                ),
            ),
        )
    }

    private suspend fun loadBundleWithTrust(trust: NuxTrustPolicy): NuxLoadedBundle {
        val archiveBytes = requireNotNull(
            javaClass.classLoader?.getResourceAsStream("nux/producer-signed-bundle.nux"),
        ).use { it.readBytes() }
        val tempFile = Files.createTempFile("nux-session-trust", ".nux").toFile()
        tempFile.deleteOnExit()
        tempFile.writeBytes(archiveBytes)
        val loader = NuxLoader()
        return loader.load(NuxSource.Archive(file = tempFile, trust = trust))
    }

    private fun createSession(
        bundle: NuxLoadedBundle,
        api: ScriptedStandaloneMachineApi,
        configuration: NuxConfiguration,
        dispatcher: CoroutineDispatcher,
        initialOnline: Boolean = true,
    ): NuxSession = NuxSession(
        bundle = bundle,
        configuration = configuration,
        context = null,
        sessionOpener = { planBytes -> NuxMachineNativeSession.openStandalone(planBytes, api) },
        clockMillis = { 10_000L },
        presenterDispatcher = dispatcher,
        workDispatcher = dispatcher,
        worldMonitorFactory = { _, _, _ ->
            object : NuxWorldMonitorHandle {
                override fun startAndReadInitialOnline(): Boolean = initialOnline
                override fun stop() {}
            }
        },
    )

    private fun textArg(name: String, value: String) = NativeMachineArgument(
        name = name,
        kind = NUX_MACHINE_VALUE_TEXT,
        booleanValue = false,
        numberValue = 0.0,
        milliseconds = 0L,
        textValue = value,
        childrenCount = 0,
    )

    private fun numberArg(name: String, value: Double) = NativeMachineArgument(
        name = name,
        kind = NUX_MACHINE_VALUE_NUMBER,
        booleanValue = false,
        numberValue = value,
        milliseconds = 0L,
        textValue = "",
        childrenCount = 0,
    )

    private fun callEffect(
        counter: Long,
        library: String?,
        externName: String,
        awaited: Boolean,
        args: Array<NativeMachineArgument> = emptyArray(),
    ) = NativeMachineEffect(
        kind = NUX_MACHINE_ROW_CALL,
        route = null,
        instance = 0L,
        presentation = 0,
        hasReason = false,
        reason = null,
        callRecord = 1L,
        callGeneration = 0,
        callCounter = counter,
        externName = externName,
        awaited = awaited,
        place = NUX_MACHINE_PLACE_CLIENT,
        hasMoment = false,
        momentMillis = 0L,
        endOrNoteCode = 0,
        arguments = args,
        library = library,
    )

    private fun dismissEffect(reason: String?) = NativeMachineEffect(
        kind = NUX_MACHINE_ROW_DISMISS,
        route = null,
        instance = 0L,
        presentation = 0,
        hasReason = reason != null,
        reason = reason,
        callRecord = 0L,
        callGeneration = 0,
        callCounter = 0L,
        externName = null,
        awaited = false,
        place = NUX_MACHINE_PLACE_CLIENT,
        hasMoment = false,
        momentMillis = 0L,
        endOrNoteCode = 0,
        arguments = emptyArray(),
    )

    private fun endEffect(endingCode: Int) = NativeMachineEffect(
        kind = NUX_MACHINE_ROW_END,
        route = null,
        instance = 0L,
        presentation = 0,
        hasReason = false,
        reason = null,
        callRecord = 0L,
        callGeneration = 0,
        callCounter = 0L,
        externName = null,
        awaited = false,
        place = NUX_MACHINE_PLACE_CLIENT,
        hasMoment = false,
        momentMillis = 0L,
        endOrNoteCode = endingCode,
        arguments = emptyArray(),
    )

    private fun wakeAtEffect(momentMillis: Long?) = NativeMachineEffect(
        kind = NUX_MACHINE_ROW_WAKE_AT,
        route = null,
        instance = 0L,
        presentation = 0,
        hasReason = false,
        reason = null,
        callRecord = 0L,
        callGeneration = 0,
        callCounter = 0L,
        externName = null,
        awaited = false,
        place = NUX_MACHINE_PLACE_CLIENT,
        hasMoment = momentMillis != null,
        momentMillis = momentMillis ?: 0L,
        endOrNoteCode = 0,
        arguments = emptyArray(),
    )

    private fun presentedScreen(journey: Long, instance: Long, route: String) = NativeMachinePresented(
        journey = journey,
        instance = instance,
        route = route,
        presentation = 0,
        detents = emptyArray(),
        swipePolicyKind = 0,
        swipeControl = null,
        swipeDownWould = 0,
        swipeBackWould = 0,
        pageJourney = journey,
        pageInstance = instance,
    )

    private class ScriptedStandaloneMachineApi(
        private val starts: Array<NativeMachineStartEvent> = emptyArray(),
        private val resources: Array<NativeMachineResourceInfo> = emptyArray(),
        var diskBytes: ByteArray = byteArrayOf(1),
        var presented: Array<NativeMachinePresented> = emptyArray(),
    ) : NuxMachineNativeApi {

        data class RecordedReply(
            val hasFailure: Boolean,
            val failureCode: Int,
            val failureReason: String?,
            val texts: List<String>,
        )

        override val isAvailable: Boolean = true
        override val isSceneWriterTableComplete: Boolean = true
        override val supportsScenePress: Boolean = true

        var sessionFreed = false
        var clockSetCount = 0
        var lastEnvironmentPlatform: String? = null
        var lastEnvironmentDark: Boolean? = null
        var diskCallCount = 0
        var lastOnline: Boolean? = null
        var lastClear: Boolean? = null
        var startedEvent: String? = null
        var restoredBytes: ByteArray? = null
        var resumeCalled = false
        var closedCalled = false
        var lastClosedInstance: Long? = null
        var wakeCallCount = 0
        var nextRoundRefusal: Int? = null
        val resourceValues = LinkedHashMap<String, String>()
        val setResourceCalls = mutableListOf<Pair<String, String>>()
        val rejectedResources = HashMap<String, Int>()
        var onStartEffects: List<NativeMachineEffect> = emptyList()
        var onNextSetResourceEffects: List<NativeMachineEffect> = emptyList()
        var onClosedEffects: List<NativeMachineEffect> = emptyList()
        var onReplyCallback: ((Long, RecordedReply) -> Unit)? = null
        var onWakeCallback: ((Long) -> Unit)? = null

        private var pendingEffects: Array<NativeMachineEffect> = emptyArray()

        override fun sessionOpen(plan: ByteArray, planNameOut: LongArray, refusalsOut: Array<String?>, statusOut: IntArray): Long {
            statusOut[0] = NUX_MACHINE_OK
            planNameOut[0] = 1L
            return 100L
        }

        override fun sessionOpenStandalone(plan: ByteArray, planNameOut: LongArray, refusalsOut: Array<String?>, statusOut: IntArray): Long {
            statusOut[0] = NUX_MACHINE_OK
            planNameOut[0] = 1L
            return 101L
        }

        override fun takeRoundRefusal(handle: Long, refusalStatusOut: IntArray): Int {
            refusalStatusOut[0] = nextRoundRefusal ?: NUX_MACHINE_OK
            nextRoundRefusal = null
            return NUX_MACHINE_OK
        }

        override fun resume(handle: Long, nowMillis: Long, resumedOut: BooleanArray): Int {
            resumeCalled = true
            resumedOut[0] = restoredBytes != null
            pendingEffects = emptyArray()
            return NUX_MACHINE_OK
        }

        override fun resourceInfos(handle: Long, statusOut: IntArray): Array<NativeMachineResourceInfo> {
            statusOut[0] = NUX_MACHINE_OK
            return resources
        }

        override fun setResourceJson(handle: Long, nameUtf8: ByteArray, jsonUtf8: ByteArray, nowMillis: Long): Int {
            val name = nameUtf8.decodeToString()
            val json = jsonUtf8.decodeToString()
            rejectedResources[name]?.let { return it }
            resourceValues[name] = json
            setResourceCalls.add(name to json)
            pendingEffects = onNextSetResourceEffects.toTypedArray()
            onNextSetResourceEffects = emptyList()
            return NUX_MACHINE_OK
        }

        override fun sessionFree(handle: Long): Int {
            sessionFreed = true
            return NUX_MACHINE_OK
        }

        override fun startEvents(handle: Long, statusOut: IntArray): Array<NativeMachineStartEvent> {
            statusOut[0] = NUX_MACHINE_OK
            return starts
        }

        override fun recordOpen(handle: Long, statusOut: IntArray): Boolean {
            statusOut[0] = NUX_MACHINE_OK
            return startedEvent != null || resumeCalled
        }

        override fun setClock(handle: Long, callback: NativeMachineClockCallback, nowMillis: Long): Int {
            clockSetCount++
            pendingEffects = emptyArray()
            return NUX_MACHINE_OK
        }

        override fun setOnline(handle: Long, online: Boolean, nowMillis: Long): Int {
            lastOnline = online
            pendingEffects = emptyArray()
            return NUX_MACHINE_OK
        }

        override fun setClear(handle: Long, clear: Boolean, nowMillis: Long): Int {
            lastClear = clear
            pendingEffects = emptyArray()
            return NUX_MACHINE_OK
        }

        override fun setPresence(handle: Long, here: Boolean, nowMillis: Long): Int {
            pendingEffects = emptyArray()
            return NUX_MACHINE_OK
        }

        override fun setEnvironment(
            handle: Long,
            dark: Boolean,
            platformControls: Boolean,
            textSize: Double,
            styleSizes: DoubleArray,
            styleWeights: DoubleArray,
            reduceMotion: Boolean,
            localeUtf8: ByteArray,
            platformUtf8: ByteArray,
            supportsHaptics: Boolean,
            nowMillis: Long,
        ): Int {
            lastEnvironmentDark = dark
            lastEnvironmentPlatform = platformUtf8.decodeToString()
            pendingEffects = emptyArray()
            return NUX_MACHINE_OK
        }

        override fun setPlace(
            handle: Long,
            instance: Long,
            insetTop: Double,
            insetRight: Double,
            insetBottom: Double,
            insetLeft: Double,
            width: Double,
            height: Double,
            nowMillis: Long,
        ): Int = NUX_MACHINE_OK

        override fun setNow(handle: Long, nowMillis: Long): Int = NUX_MACHINE_OK

        override fun startWith(
            handle: Long,
            eventUtf8: ByteArray,
            namesUtf8: Array<ByteArray>,
            kinds: IntArray,
            bools: BooleanArray,
            numbers: DoubleArray,
            textsUtf8: Array<ByteArray>,
            nowMillis: Long,
            declinedOut: Array<String?>,
            droppedOut: Array<String?>,
        ): Int {
            startedEvent = eventUtf8.decodeToString()
            pendingEffects = onStartEffects.toTypedArray()
            return NUX_MACHINE_OK
        }

        override fun declinedReason(handle: Long, statusOut: IntArray): Int = 0

        override fun closed(handle: Long, instance: Long, nowMillis: Long): Int {
            closedCalled = true
            lastClosedInstance = instance
            pendingEffects = onClosedEffects.toTypedArray()
            return NUX_MACHINE_OK
        }

        override fun hostFault(handle: Long, code: Int): Int = NUX_MACHINE_OK

        override fun reply(
            handle: Long,
            record: Long,
            generation: Int,
            counter: Long,
            kinds: IntArray,
            bools: BooleanArray,
            numbers: DoubleArray,
            textsUtf8: Array<ByteArray>,
            hasFailure: Boolean,
            failureCode: Int,
            failureReasonUtf8: ByteArray?,
            failureMessageUtf8: ByteArray?,
            nowMillis: Long,
        ): Int {
            pendingEffects = emptyArray()
            onReplyCallback?.invoke(
                counter,
                RecordedReply(
                    hasFailure = hasFailure,
                    failureCode = failureCode,
                    failureReason = failureReasonUtf8?.decodeToString(),
                    texts = textsUtf8.map { it.decodeToString() },
                ),
            )
            return NUX_MACHINE_OK
        }

        override fun wake(handle: Long, nowMillis: Long): Int {
            wakeCallCount++
            pendingEffects = emptyArray()
            onWakeCallback?.invoke(nowMillis)
            return NUX_MACHINE_OK
        }

        override fun copy(handle: Long, bytes: ByteArray, nowMillis: Long): Int = NUX_MACHINE_OK
        override fun navigateWould(handle: Long, addressUtf8: ByteArray, statusOut: IntArray): Boolean = false
        override fun navigate(handle: Long, addressUtf8: ByteArray, nowMillis: Long, statusOut: IntArray): Boolean = false
        override fun swipeWould(handle: Long, index: Int, gesture: Int, statusOut: IntArray): Int = 0
        override fun swipe(handle: Long, index: Int, gesture: Int, nowMillis: Long, statusOut: IntArray): Int = 0

        override fun restore(handle: Long, bytes: ByteArray): Int {
            restoredBytes = bytes.copyOf()
            return NUX_MACHINE_OK
        }

        override fun disk(handle: Long, statusOut: IntArray): ByteArray {
            diskCallCount++
            statusOut[0] = NUX_MACHINE_OK
            return diskBytes
        }

        override fun reached(handle: Long): Int = NUX_MACHINE_OK
        override fun say(handle: Long): Int = NUX_MACHINE_OK
        override fun reportCount(handle: Long, statusOut: IntArray): Int = 0
        override fun reportSaid(handle: Long, index: Int, numberOut: LongArray, kindOut: IntArray, statusOut: IntArray): ByteArray? = null
        override fun heldCopy(handle: Long, hasCopyOut: BooleanArray, recordOut: LongArray, generationOut: IntArray, hasEntryOut: BooleanArray, entryOut: IntArray): Int = NUX_MACHINE_OK
        override fun takenNumber(handle: Long, takenNumber: Long): Int = NUX_MACHINE_OK
        override fun askIfCurrent(handle: Long, asksOut: BooleanArray, statusOut: IntArray): ByteArray? = null
        override fun answer(handle: Long, bytes: ByteArray): Int = NUX_MACHINE_OK
        override fun callAskCount(handle: Long, statusOut: IntArray): Int = 0
        override fun callAsk(handle: Long, index: Int, idOut: LongArray, statusOut: IntArray): ByteArray? = null
        override fun callArrivalJson(handle: Long, record: Long, generation: Int, counter: Long, outPair: Array<String?>): Int = NUX_MACHINE_OK
        override fun asked(handle: Long, record: Long, generation: Int, counter: Long, bytes: ByteArray, nowMillis: Long, answeredOut: IntArray): Int = NUX_MACHINE_OK
        override fun tracks(handle: Long, statusOut: IntArray): Array<NativeMachineTrack> = emptyArray()

        override fun readEffects(handle: Long, statusOut: IntArray): Array<NativeMachineEffect> {
            statusOut[0] = NUX_MACHINE_OK
            val snapshot = pendingEffects
            pendingEffects = emptyArray()
            return snapshot
        }

        override fun readPresented(handle: Long, statusOut: IntArray): Array<NativeMachinePresented> {
            statusOut[0] = NUX_MACHINE_OK
            return presented
        }

        override fun sceneRecords(handle: Long, statusOut: IntArray): ByteArray = ByteArray(0)
        override fun sceneArtboard(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int = 0
        override fun sceneCanvas(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int = 0
        override fun sceneAssets(handle: Long, statusOut: IntArray): Array<NativeMachineSceneAsset> = emptyArray()
        override fun sceneHoldsWrites(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Boolean = false
        override fun sceneAttachDriver(sessionHandle: Long, journey: Long, instance: Long, playerHandle: Long): Int = NUX_MACHINE_OK
        override fun scenePress(handle: Long, journey: Long, instance: Long, objectKind: Int, localId: Long, createdId: Long, pathArtboards: IntArray, pathLocals: LongArray, rowKeyArtboards: IntArray, rowKeyHosts: LongArray, rowKeyBytes: Array<ByteArray>, nowMillis: Long): Int = NUX_MACHINE_OK
        override fun sceneSwipe(handle: Long, journey: Long, instance: Long, objectKind: Int, localId: Long, createdId: Long, pathArtboards: IntArray, pathLocals: LongArray, rowKeyArtboards: IntArray, rowKeyHosts: LongArray, rowKeyBytes: Array<ByteArray>, direction: Int, nowMillis: Long): Int = NUX_MACHINE_OK
        override fun sceneControl(handle: Long, journey: Long, instance: Long, objectKind: Int, localId: Long, createdId: Long, pathArtboards: IntArray, pathLocals: LongArray, rowKeyArtboards: IntArray, rowKeyHosts: LongArray, rowKeyBytes: Array<ByteArray>, event: Int, textUtf8: ByteArray, nowMillis: Long): Int = NUX_MACHINE_OK
        override fun scenePageList(handle: Long, statusOut: IntArray): String? = null
        override fun sceneRowKey(handle: Long, journey: Long, instance: Long, statusOut: IntArray): ByteArray? = null
        override fun sceneRowPhase(handle: Long, journey: Long, instance: Long, phase: Int, heldOut: BooleanArray): Int = NUX_MACHINE_OK
        override fun sceneRowHalf(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int = 0
        override fun sceneRowStep(handle: Long, journey: Long, instance: Long, statusOut: IntArray): NativeMachineRowStep? = null
        override fun sceneRowBegun(handle: Long, journey: Long, instance: Long, nowMillis: Long): Int = NUX_MACHINE_OK
        override fun sceneRowLeft(handle: Long, journey: Long, instance: Long): Int = NUX_MACHINE_OK
        override fun sceneIslands(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Array<NativeMachineIsland> = emptyArray()
    }
}
