package ai.nuxie.nux.compose

import ai.nuxie.nux.NuxAppAdapter
import ai.nuxie.nux.NuxColorSchemeMode
import ai.nuxie.nux.NuxConfiguration
import ai.nuxie.nux.NuxDefaultAppAdapter
import ai.nuxie.nux.NuxError
import ai.nuxie.nux.NuxExternHandler
import ai.nuxie.nux.NuxExternKey
import ai.nuxie.nux.NuxExternResult
import ai.nuxie.nux.NuxLoadedBundle
import ai.nuxie.nux.NuxOutcome
import ai.nuxie.nux.NuxPlayBillingAdapter
import ai.nuxie.nux.NuxPresentationMode
import ai.nuxie.nux.NuxSource
import ai.nuxie.nux.NuxStoreDelegate
import ai.nuxie.nux.NuxStoreProduct
import ai.nuxie.nux.NuxStorePurchaseStatus
import ai.nuxie.nux.NuxValue
import android.content.Context
import android.view.View
import android.widget.FrameLayout
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReusableContentHost
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
class NuxViewTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun reactiveUpdatesApplyInPlaceWithoutRestartingOrRebindingDefaultAdapters() {
        val recorder = RecordingSurfaceHostFactory()
        var resources by mutableStateOf<Map<String, NuxValue>>(mapOf("name" to NuxValue.StringValue("Ada")))
        var colorScheme by mutableStateOf(NuxColorSchemeMode.LIGHT)
        var outcomeTag by mutableStateOf("first")
        val seenOutcomes = mutableListOf<Pair<String, NuxOutcome>>()
        val viewState = NuxViewState()
        val source = NuxSource.asset("onboarding.nux")

        composeRule.setContent {
            val defaultApp = remember { NuxDefaultAppAdapter() }
            val defaultStore = remember { NuxPlayBillingAdapter() }
            NuxViewInternal(
                spec = NuxComposeSourceSpec.Source(source),
                modifier = Modifier,
                resources = resources,
                startEvent = null,
                startArguments = emptyMap(),
                presentationMode = NuxPresentationMode.AUTOMATIC,
                colorScheme = colorScheme,
                persistenceFile = null,
                loader = null,
                app = defaultApp,
                store = defaultStore,
                sendHandlers = emptyMap(),
                sourceHandlers = emptyMap(),
                state = viewState,
                onOutcome = { outcome -> seenOutcomes.add(outcomeTag to outcome) },
                hostFactory = recorder,
            )
        }

        val host = recorder.singleHost()
        assertEquals(1, host.loadCalls.size)
        assertEquals(source, host.loadCalls.single().first)
        assertEquals(mapOf("name" to NuxValue.StringValue("Ada")), host.loadCalls.single().second.resources)
        assertEquals(0, host.adapterUpdates.size)
        assertEquals(0, host.resourceUpdates.size)
        assertEquals(0, host.colorSchemeUpdates.size)

        // Mutate resources, color scheme, and outcome closure -> must NOT reload or rebind adapters.
        composeRule.runOnIdle {
            resources = mapOf(
                "name" to NuxValue.StringValue("Ada"),
                "tier" to NuxValue.StringValue("pro"),
            )
            colorScheme = NuxColorSchemeMode.DARK
            outcomeTag = "updated"
        }
        composeRule.waitForIdle()

        assertEquals(1, host.loadCalls.size)
        assertEquals(0, host.adapterUpdates.size)
        assertEquals(listOf(mapOf("tier" to NuxValue.StringValue("pro"))), host.resourceUpdates)
        assertEquals(listOf(NuxColorSchemeMode.DARK), host.colorSchemeUpdates)

        // Terminal outcome invokes latest lambda and updates Compose-observable state.outcome.
        composeRule.runOnIdle {
            host.emitOutcome(NuxOutcome.Exited)
        }
        composeRule.waitForIdle()

        assertEquals(NuxOutcome.Exited, viewState.outcome)
        assertEquals(listOf("updated" to NuxOutcome.Exited), seenOutcomes)
    }

    @Test
    fun mountIdentityChangeReloadsAndClearsPreviousOutcome() {
        val recorder = RecordingSurfaceHostFactory()
        var source by mutableStateOf<NuxSource>(NuxSource.asset("v1.nux"))
        var startEvent by mutableStateOf<String?>("opened")
        val viewState = NuxViewState()

        composeRule.setContent {
            NuxViewInternal(
                spec = NuxComposeSourceSpec.Source(source),
                modifier = Modifier,
                resources = emptyMap(),
                startEvent = startEvent,
                startArguments = emptyMap(),
                presentationMode = NuxPresentationMode.AUTOMATIC,
                colorScheme = NuxColorSchemeMode.SYSTEM,
                persistenceFile = null,
                loader = null,
                app = null,
                store = null,
                sendHandlers = emptyMap(),
                sourceHandlers = emptyMap(),
                state = viewState,
                onOutcome = null,
                hostFactory = recorder,
            )
        }

        val host = recorder.singleHost()
        composeRule.runOnIdle { host.emitOutcome(NuxOutcome.Exited) }
        composeRule.waitForIdle()
        assertEquals(NuxOutcome.Exited, viewState.outcome)

        composeRule.runOnIdle {
            source = NuxSource.asset("v2.nux")
            startEvent = "retry"
        }
        composeRule.waitForIdle()

        // Mount identity changes create a fresh host cleanly inside the slot container.
        assertEquals(2, recorder.hosts.size)
        val secondHost = recorder.hosts[1]
        assertEquals(1, host.teardownCount)
        assertEquals(1, secondHost.loadCalls.size)
        assertEquals(NuxSource.asset("v2.nux"), secondHost.loadCalls.single().first)
        assertEquals("retry", secondHost.loadCalls.single().second.startEvent)
        assertNull(viewState.outcome)
    }

    @Test
    fun adapterAndHandlerChangesUpdateInPlace() {
        val recorder = RecordingSurfaceHostFactory()
        val key = NuxExternKey(library = "acme/account", name = "sync")
        val handlerA = NuxExternHandler { NuxExternResult.Ok() }
        val handlerB = NuxExternHandler { NuxExternResult.Ok(NuxValue.Bool(true)) }
        val storeA = StubStoreDelegate()
        val storeB = StubStoreDelegate()
        var sendHandlers by mutableStateOf(mapOf(key to handlerA))
        var store by mutableStateOf<NuxStoreDelegate?>(storeA)

        composeRule.setContent {
            NuxViewInternal(
                spec = NuxComposeSourceSpec.Source(NuxSource.asset("paywall.nux")),
                modifier = Modifier,
                resources = emptyMap(),
                startEvent = null,
                startArguments = emptyMap(),
                presentationMode = NuxPresentationMode.INLINE_ONLY,
                colorScheme = NuxColorSchemeMode.SYSTEM,
                persistenceFile = null,
                loader = null,
                app = null,
                store = store,
                sendHandlers = sendHandlers,
                sourceHandlers = emptyMap(),
                state = rememberNuxViewState(),
                onOutcome = null,
                hostFactory = recorder,
            )
        }

        val host = recorder.singleHost()
        assertEquals(1, host.loadCalls.size)
        assertSame(storeA, host.loadCalls.single().second.store)

        composeRule.runOnIdle {
            sendHandlers = mapOf(key to handlerB)
            store = storeB
        }
        composeRule.waitForIdle()

        assertEquals(1, host.loadCalls.size)
        assertEquals(1, host.adapterUpdates.size)
        assertSame(storeB, host.adapterUpdates.single().store)
        assertSame(handlerB, host.adapterUpdates.single().sendHandlers[key])
    }

    @Test
    fun lifecycleDestroyAndCompositionDisposeTearDownWithoutDismissing() {
        val recorder = RecordingSurfaceHostFactory()
        val owner = TestLifecycleOwner(Lifecycle.State.RESUMED)
        var mounted by mutableStateOf(true)
        val viewState = NuxViewState()

        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                if (mounted) {
                    NuxViewInternal(
                        spec = NuxComposeSourceSpec.Source(NuxSource.asset("flow.nux")),
                        modifier = Modifier,
                        resources = emptyMap(),
                        startEvent = null,
                        startArguments = emptyMap(),
                        presentationMode = NuxPresentationMode.AUTOMATIC,
                        colorScheme = NuxColorSchemeMode.SYSTEM,
                        persistenceFile = File("/tmp/checkpoint-keep.bin"),
                        loader = null,
                        app = null,
                        store = null,
                        sendHandlers = emptyMap(),
                        sourceHandlers = emptyMap(),
                        state = viewState,
                        onOutcome = null,
                        hostFactory = recorder,
                    )
                }
            }
        }

        val host = recorder.singleHost()
        assertEquals(1, host.loadCalls.size)
        assertEquals(0, host.teardownCount)
        assertTrue(viewState.handleBackPress())
        assertNotNull(host.view.parent)

        // Lifecycle ON_DESTROY triggers non-retiring teardown AND detaches surface from container
        // so window reattachment cannot restart a destroyed surface.
        composeRule.runOnIdle {
            owner.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        }
        composeRule.waitForIdle()

        assertEquals(1, host.teardownCount)
        assertEquals(0, host.dismissCalls.size)
        assertNull(host.view.parent)
        assertFalse(viewState.handleBackPress())

        // Leaving composition releases cleanly without duplicating teardown.
        composeRule.runOnIdle {
            mounted = false
        }
        composeRule.waitForIdle()
        assertEquals(1, host.teardownCount)
        assertEquals(0, host.dismissCalls.size)
    }

    @Test
    fun compositionDisposeTearsDownActiveMountWithoutCallingDismiss() {
        val recorder = RecordingSurfaceHostFactory()
        var mounted by mutableStateOf(true)
        val viewState = NuxViewState()

        composeRule.setContent {
            if (mounted) {
                NuxViewInternal(
                    spec = NuxComposeSourceSpec.Source(NuxSource.asset("dispose-only.nux")),
                    modifier = Modifier,
                    resources = emptyMap(),
                    startEvent = null,
                    startArguments = emptyMap(),
                    presentationMode = NuxPresentationMode.AUTOMATIC,
                    colorScheme = NuxColorSchemeMode.SYSTEM,
                    persistenceFile = null,
                    loader = null,
                    app = null,
                    store = null,
                    sendHandlers = emptyMap(),
                    sourceHandlers = emptyMap(),
                    state = viewState,
                    onOutcome = null,
                    hostFactory = recorder,
                )
            }
        }

        val host = recorder.singleHost()
        assertEquals(1, host.loadCalls.size)
        assertEquals(0, host.teardownCount)

        composeRule.runOnIdle { mounted = false }
        composeRule.waitForIdle()

        assertEquals(1, host.teardownCount)
        assertEquals(0, host.dismissCalls.size)
        assertFalse(viewState.handleBackPress())
    }

    @Test
    fun alreadyDestroyedLifecycleDoesNotMountExperience() {
        val recorder = RecordingSurfaceHostFactory()
        val owner = TestLifecycleOwner(Lifecycle.State.INITIALIZED)
        owner.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        owner.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)

        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                NuxViewInternal(
                    spec = NuxComposeSourceSpec.Source(NuxSource.asset("never.nux")),
                    modifier = Modifier,
                    resources = emptyMap(),
                    startEvent = null,
                    startArguments = emptyMap(),
                    presentationMode = NuxPresentationMode.AUTOMATIC,
                    colorScheme = NuxColorSchemeMode.SYSTEM,
                    persistenceFile = null,
                    loader = null,
                    app = null,
                    store = null,
                    sendHandlers = emptyMap(),
                    sourceHandlers = emptyMap(),
                    state = rememberNuxViewState(),
                    onOutcome = null,
                    hostFactory = recorder,
                )
            }
        }

        assertEquals(0, recorder.hosts.size)
    }

    @Test
    fun stateControlsForwardBackPressDismissAndResourcesToHost() = runBlocking {
        val recorder = RecordingSurfaceHostFactory()
        val viewState = NuxViewState()

        composeRule.setContent {
            NuxViewInternal(
                spec = NuxComposeSourceSpec.Source(NuxSource.asset("controls.nux")),
                modifier = Modifier,
                resources = emptyMap(),
                startEvent = null,
                startArguments = emptyMap(),
                presentationMode = NuxPresentationMode.AUTOMATIC,
                colorScheme = NuxColorSchemeMode.SYSTEM,
                persistenceFile = null,
                loader = null,
                app = null,
                store = null,
                sendHandlers = emptyMap(),
                sourceHandlers = emptyMap(),
                state = viewState,
                onOutcome = null,
                hostFactory = recorder,
            )
        }

        val host = recorder.singleHost()
        viewState.setResource("step", NuxValue.Number(2.0))
        assertEquals(listOf(mapOf("step" to NuxValue.Number(2.0))), host.resourceUpdates)
        assertTrue(viewState.handleBackPress())
        viewState.dismiss("user_closed")
        assertEquals(listOf<String?>("user_closed"), host.dismissCalls)
        assertEquals(NuxOutcome.Dismissed("user_closed"), viewState.outcome)
    }

    @Test
    fun publicNuxViewMountsRealNuxSurfaceViewAndDeliversOutcome() {
        var capturedOutcome: NuxOutcome? = null
        val viewState = NuxViewState()

        composeRule.setContent {
            NuxView(
                source = NuxSource.asset("nuxie-compose-nonexistent-${System.nanoTime()}.nux"),
                state = viewState,
                app = null,
                store = null,
                onOutcome = { capturedOutcome = it },
            )
        }

        // Pump async NuxLoader failure onto main looper and verify real NuxSurfaceView integration.
        val deadline = System.currentTimeMillis() + 5_000L
        while (capturedOutcome == null && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            composeRule.waitForIdle()
            if (capturedOutcome == null) {
                Thread.sleep(20L)
            }
        }

        assertNotNull("Expected real NuxSurfaceView to emit load failure outcome", capturedOutcome)
        assertTrue("Expected NuxOutcome.Failed, got $capturedOutcome", capturedOutcome is NuxOutcome.Failed)
        val failed = capturedOutcome as NuxOutcome.Failed
        assertTrue("Expected BundleNotFound or IoError, got ${failed.error}", failed.error is NuxError.BundleNotFound || failed.error is NuxError.IoError)
        assertEquals(capturedOutcome, viewState.outcome)
    }

    @Test
    fun supersededAndDisposedMountOutcomesAreIgnored() {
        val recorder = RecordingSurfaceHostFactory()
        var source by mutableStateOf<NuxSource>(NuxSource.asset("first.nux"))
        var mounted by mutableStateOf(true)
        val viewState = NuxViewState()
        val outcomes = mutableListOf<NuxOutcome>()

        composeRule.setContent {
            if (mounted) {
                NuxViewInternal(
                    spec = NuxComposeSourceSpec.Source(source),
                    modifier = Modifier,
                    resources = emptyMap(),
                    startEvent = null,
                    startArguments = emptyMap(),
                    presentationMode = NuxPresentationMode.AUTOMATIC,
                    colorScheme = NuxColorSchemeMode.SYSTEM,
                    persistenceFile = null,
                    loader = null,
                    app = null,
                    store = null,
                    sendHandlers = emptyMap(),
                    sourceHandlers = emptyMap(),
                    state = viewState,
                    onOutcome = { outcomes.add(it) },
                    hostFactory = recorder,
                )
            }
        }

        val firstHost = recorder.hosts[0]
        val firstCallback = firstHost.loadCalls[0].second.onOutcome!!

        // Replace source -> first mount is superseded; late callback from mount 1 must be ignored.
        composeRule.runOnIdle { source = NuxSource.asset("second.nux") }
        composeRule.waitForIdle()
        val secondHost = recorder.hosts[1]
        val secondCallback = secondHost.loadCalls[0].second.onOutcome!!

        composeRule.runOnIdle { firstCallback(NuxOutcome.Dismissed("stale_from_mount_1")) }
        composeRule.waitForIdle()
        assertNull(viewState.outcome)
        assertTrue(outcomes.isEmpty())

        // Dispose composition -> late callback from mount 2 must also be ignored.
        composeRule.runOnIdle { mounted = false }
        composeRule.waitForIdle()
        composeRule.runOnIdle { secondCallback(NuxOutcome.Dismissed("stale_after_dispose")) }
        composeRule.waitForIdle()
        assertNull(viewState.outcome)
        assertTrue(outcomes.isEmpty())
    }

    @Test
    fun inPlaceMutableStateMapHandlerMutationsTriggerAdapterUpdate() {
        val recorder = RecordingSurfaceHostFactory()
        val key = NuxExternKey(library = "acme/account", name = "sync")
        val handlerA = NuxExternHandler { NuxExternResult.Ok() }
        val handlerB = NuxExternHandler { NuxExternResult.Ok(NuxValue.Bool(true)) }
        val handlers = mutableStateMapOf(key to handlerA)

        composeRule.setContent {
            // Read map entry so Compose subscribes to mutableStateMapOf changes.
            val currentSize = handlers.size
            val _read = handlers[key]
            NuxViewInternal(
                spec = NuxComposeSourceSpec.Source(NuxSource.asset("mutable-map.nux")),
                modifier = Modifier,
                resources = mapOf("count" to NuxValue.Number(currentSize.toDouble())),
                startEvent = null,
                startArguments = emptyMap(),
                presentationMode = NuxPresentationMode.AUTOMATIC,
                colorScheme = NuxColorSchemeMode.SYSTEM,
                persistenceFile = null,
                loader = null,
                app = null,
                store = null,
                sendHandlers = handlers,
                sourceHandlers = emptyMap(),
                state = rememberNuxViewState(),
                onOutcome = null,
                hostFactory = recorder,
            )
        }

        val host = recorder.singleHost()
        assertEquals(0, host.adapterUpdates.size)
        assertSame(handlerA, host.loadCalls.single().second.sendHandlers[key])

        // Mutate the same map instance in place -> snapshot comparison must detect the change.
        composeRule.runOnIdle { handlers[key] = handlerB }
        composeRule.waitForIdle()
        assertEquals(1, host.adapterUpdates.size)
        assertSame(handlerB, host.adapterUpdates.single().sendHandlers[key])

        composeRule.runOnIdle { handlers.remove(key) }
        composeRule.waitForIdle()
        assertEquals(2, host.adapterUpdates.size)
        assertTrue(host.adapterUpdates.last().sendHandlers.isEmpty())
    }

    @Test
    fun replacingNuxViewStateSynchronizesCurrentHostOutcome() {
        val recorder = RecordingSurfaceHostFactory()
        val stateA = NuxViewState()
        val stateB = NuxViewState()
        val staleHost = RecordingSurfaceHost(RuntimeEnvironment.getApplication())
        val stateWithStaleOutcome = NuxViewState().apply {
            attach(staleHost, 1L) {}
            updateOutcome(staleHost, NuxOutcome.Dismissed("old"))
            detach(staleHost)
        }
        var currentState by mutableStateOf(stateWithStaleOutcome)

        composeRule.setContent {
            NuxViewInternal(
                spec = NuxComposeSourceSpec.Source(NuxSource.asset("state-swap.nux")),
                modifier = Modifier,
                resources = emptyMap(),
                startEvent = null,
                startArguments = emptyMap(),
                presentationMode = NuxPresentationMode.AUTOMATIC,
                colorScheme = NuxColorSchemeMode.SYSTEM,
                persistenceFile = null,
                loader = null,
                app = null,
                store = null,
                sendHandlers = emptyMap(),
                sourceHandlers = emptyMap(),
                state = currentState,
                onOutcome = null,
                hostFactory = recorder,
            )
        }

        val host = recorder.singleHost()
        // Initial bind clears stale outcome from reused state while host is active.
        assertNull(stateWithStaleOutcome.outcome)

        // Emit terminal outcome on host, then swap to fresh stateA -> must immediately inherit Exited.
        composeRule.runOnIdle { host.emitOutcome(NuxOutcome.Exited) }
        composeRule.waitForIdle()
        assertEquals(NuxOutcome.Exited, stateWithStaleOutcome.outcome)

        composeRule.runOnIdle { currentState = stateA }
        composeRule.waitForIdle()
        assertEquals(NuxOutcome.Exited, stateA.outcome)

        // Swapping to stateB while still Exited also syncs Exited.
        composeRule.runOnIdle { currentState = stateB }
        composeRule.waitForIdle()
        assertEquals(NuxOutcome.Exited, stateB.outcome)
    }

    @Test
    fun removedResourceKeyInvalidatesCacheSoReintroducedValueForwards() {
        val recorder = RecordingSurfaceHostFactory()
        val viewState = NuxViewState()
        var resources by mutableStateOf<Map<String, NuxValue>>(mapOf("tag" to NuxValue.StringValue("a")))

        composeRule.setContent {
            NuxViewInternal(
                spec = NuxComposeSourceSpec.Source(NuxSource.asset("res-cache.nux")),
                modifier = Modifier,
                resources = resources,
                startEvent = null,
                startArguments = emptyMap(),
                presentationMode = NuxPresentationMode.AUTOMATIC,
                colorScheme = NuxColorSchemeMode.SYSTEM,
                persistenceFile = null,
                loader = null,
                app = null,
                store = null,
                sendHandlers = emptyMap(),
                sourceHandlers = emptyMap(),
                state = viewState,
                onOutcome = null,
                hostFactory = recorder,
            )
        }

        val host = recorder.singleHost()
        assertEquals(0, host.resourceUpdates.size)

        // Remove key from Compose resources, mutate imperatively to "b", then reintroduce "a".
        composeRule.runOnIdle { resources = emptyMap() }
        composeRule.waitForIdle()
        composeRule.runOnIdle { viewState.setResource("tag", NuxValue.StringValue("b")) }
        composeRule.waitForIdle()
        composeRule.runOnIdle { resources = mapOf("tag" to NuxValue.StringValue("a")) }
        composeRule.waitForIdle()

        assertEquals(
            listOf(
                mapOf("tag" to NuxValue.StringValue("b")),
                mapOf("tag" to NuxValue.StringValue("a")),
            ),
            host.resourceUpdates,
        )
    }

    @Test
    fun imperativeTeardownRetiresBindingAndPreservesCheckpointAgainstLaterDismiss() = runBlocking {
        val checkpointFile = File.createTempFile("nux-compose-teardown-", ".bin")
        checkpointFile.writeBytes("keep-checkpoint".toByteArray())
        try {
            val viewState = NuxViewState()
            var source by mutableStateOf<NuxSource>(NuxSource.asset("persist-v1.nux"))
            val recorder = RecordingSurfaceHostFactory()

            composeRule.setContent {
                NuxViewInternal(
                    spec = NuxComposeSourceSpec.Source(source),
                    modifier = Modifier,
                    resources = emptyMap(),
                    startEvent = null,
                    startArguments = emptyMap(),
                    presentationMode = NuxPresentationMode.AUTOMATIC,
                    colorScheme = NuxColorSchemeMode.SYSTEM,
                    persistenceFile = checkpointFile,
                    loader = null,
                    app = null,
                    store = null,
                    sendHandlers = emptyMap(),
                    sourceHandlers = emptyMap(),
                    state = viewState,
                    onOutcome = null,
                    hostFactory = recorder,
                )
            }

            val host = recorder.singleHost()
            assertEquals(1, host.loadCalls.size)

            // Imperative teardown detaches host & retires this mount so a later dismiss() is a no-op.
            composeRule.runOnIdle { viewState.teardown() }
            composeRule.waitForIdle()
            assertEquals(1, host.teardownCount)
            assertNull(host.view.parent)

            viewState.dismiss("too_late")
            assertEquals(0, host.dismissCalls.size)
            assertTrue("Persisted checkpoint must remain intact after imperative teardown", checkpointFile.exists())

            // Changing source mounts a fresh Experience cleanly.
            composeRule.runOnIdle { source = NuxSource.asset("persist-v2.nux") }
            composeRule.waitForIdle()
            assertEquals(2, recorder.hosts.size)
            assertEquals(NuxSource.asset("persist-v2.nux"), recorder.hosts[1].loadCalls.single().first)
        } finally {
            checkpointFile.delete()
        }
    }

    @Test
    fun initialSideEffectAndNestedMutableResourceCollectionsAreForwarded() {
        val recorder = RecordingSurfaceHostFactory()
        val viewState = NuxViewState()
        val nestedFields = mutableStateMapOf<String, NuxValue>("tier" to NuxValue.StringValue("free"))
        val nestedList = mutableStateListOf<NuxValue>(NuxValue.StringValue("a"))
        var sideEffectApplied = false

        composeRule.setContent {
            // Exercise Lifecycle 2.8.7 currentStateAsState() to prove Bazel & Gradle classpaths align.
            val currentState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
            assertTrue(currentState.isAtLeast(Lifecycle.State.INITIALIZED))

            val _tier = nestedFields["tier"]
            val _count = nestedList.size
            SideEffect {
                if (!sideEffectApplied) {
                    sideEffectApplied = true
                    viewState.setResource("early_flag", NuxValue.Bool(true))
                }
            }
            NuxViewInternal(
                spec = NuxComposeSourceSpec.Source(NuxSource.asset("nested.nux")),
                modifier = Modifier,
                resources = mapOf(
                    "profile" to NuxValue.Record(nestedFields),
                    "tags" to NuxValue.ListValue(nestedList),
                    "size" to NuxValue.Number(_count.toDouble()),
                ),
                startEvent = null,
                startArguments = emptyMap(),
                presentationMode = NuxPresentationMode.AUTOMATIC,
                colorScheme = NuxColorSchemeMode.SYSTEM,
                persistenceFile = null,
                loader = null,
                app = null,
                store = null,
                sendHandlers = emptyMap(),
                sourceHandlers = emptyMap(),
                state = viewState,
                onOutcome = null,
                hostFactory = recorder,
            )
        }

        val host = recorder.singleHost()
        assertTrue(
            "Initial SideEffect state.setResource must not be silently dropped",
            host.resourceUpdates.any { it["early_flag"] == NuxValue.Bool(true) },
        )

        // Mutate nested mutableStateMapOf / mutableStateListOf in place -> deep snapshot detects change.
        composeRule.runOnIdle {
            nestedFields["tier"] = NuxValue.StringValue("pro")
            nestedList.add(NuxValue.StringValue("b"))
        }
        composeRule.waitForIdle()

        val mergedUpdates = LinkedHashMap<String, NuxValue>().apply {
            for (update in host.resourceUpdates) {
                putAll(update)
            }
        }
        assertEquals(
            "All updates: ${host.resourceUpdates}",
            NuxValue.Record(mapOf("tier" to NuxValue.StringValue("pro"))),
            mergedUpdates["profile"],
        )
        assertEquals(
            "All updates: ${host.resourceUpdates}",
            NuxValue.ListValue(listOf(NuxValue.StringValue("a"), NuxValue.StringValue("b"))),
            mergedUpdates["tags"],
        )
    }

    @Test
    fun reusableContentDeactivationDetachesStateAndPreservesCheckpoint() {
        val state = NuxViewState()
        val outcomes = mutableListOf<NuxOutcome>()
        val checkpoint = File(RuntimeEnvironment.getApplication().cacheDir, "reusable-deactivate-cp.bin").apply {
            writeText("saved-checkpoint")
        }
        var active by mutableStateOf(true)
        try {
            composeRule.setContent {
                ReusableContentHost(active = active) {
                    NuxView(
                        source = NuxSource.asset("missing-reusable.nux"),
                        persistenceFile = checkpoint,
                        state = state,
                        onOutcome = { outcomes.add(it) },
                    )
                }
            }
            // Deactivate reusable content without calling AndroidView.onRelease.
            composeRule.runOnIdle { active = false }
            composeRule.waitForIdle()
            val outcomesAfterDeactivation = outcomes.size

            // Calling dismiss() on the hoisted state while deactivated must be a no-op:
            // preserved checkpoint remains on disk and no dismissal callback is emitted.
            runBlocking { state.dismiss("after_deactivate") }
            assertTrue("Preserved checkpoint must survive dismiss() after deactivation", checkpoint.exists())
            assertEquals("saved-checkpoint", checkpoint.readText())
            assertEquals(outcomesAfterDeactivation, outcomes.size)
            assertTrue("No Dismissed outcome may be emitted after deactivation: $outcomes", outcomes.none { it is NuxOutcome.Dismissed })
        } finally {
            checkpoint.delete()
        }
    }

    @Test
    fun reusableContentDeactivationTearsDownAndRemountsOnReactivation() {
        val recorder = RecordingSurfaceHostFactory()
        val state = NuxViewState()
        var active by mutableStateOf(true)
        composeRule.setContent {
            ReusableContentHost(active = active) {
                NuxViewInternal(
                    spec = NuxComposeSourceSpec.Source(NuxSource.asset("reuse.nux")),
                    modifier = Modifier,
                    resources = emptyMap(),
                    startEvent = null,
                    startArguments = emptyMap(),
                    presentationMode = NuxPresentationMode.AUTOMATIC,
                    colorScheme = NuxColorSchemeMode.SYSTEM,
                    persistenceFile = null,
                    loader = null,
                    app = null,
                    store = null,
                    sendHandlers = emptyMap(),
                    sourceHandlers = emptyMap(),
                    state = state,
                    onOutcome = null,
                    hostFactory = recorder,
                )
            }
        }
        composeRule.waitForIdle()
        assertEquals(1, recorder.hosts.size)
        val firstHost = recorder.hosts[0]
        assertEquals(0, firstHost.teardownCount)

        composeRule.runOnIdle { active = false }
        composeRule.waitForIdle()
        assertEquals(1, firstHost.teardownCount)
        runBlocking { state.dismiss("inactive") }
        assertTrue(firstHost.dismissCalls.isEmpty())

        composeRule.runOnIdle { active = true }
        composeRule.waitForIdle()
        assertEquals(2, recorder.hosts.size)
    }

    @Test
    fun overlappingSharedHoistedStatePreventsSupersededHostFromOverwritingOutcome() {
        val recorderA = RecordingSurfaceHostFactory()
        val recorderB = RecordingSurfaceHostFactory()
        val sharedState = NuxViewState()
        var showSecond by mutableStateOf(false)
        var firstColorScheme by mutableStateOf(NuxColorSchemeMode.SYSTEM)

        composeRule.setContent {
            NuxViewInternal(
                spec = NuxComposeSourceSpec.Source(NuxSource.asset("outgoing.nux")),
                modifier = Modifier,
                resources = emptyMap(),
                startEvent = null,
                startArguments = emptyMap(),
                presentationMode = NuxPresentationMode.AUTOMATIC,
                colorScheme = firstColorScheme,
                persistenceFile = null,
                loader = null,
                app = null,
                store = null,
                sendHandlers = emptyMap(),
                sourceHandlers = emptyMap(),
                state = sharedState,
                onOutcome = null,
                hostFactory = recorderA,
            )
            if (showSecond) {
                NuxViewInternal(
                    spec = NuxComposeSourceSpec.Source(NuxSource.asset("incoming.nux")),
                    modifier = Modifier,
                    resources = emptyMap(),
                    startEvent = null,
                    startArguments = emptyMap(),
                    presentationMode = NuxPresentationMode.AUTOMATIC,
                    colorScheme = NuxColorSchemeMode.SYSTEM,
                    persistenceFile = null,
                    loader = null,
                    app = null,
                    store = null,
                    sendHandlers = emptyMap(),
                    sourceHandlers = emptyMap(),
                    state = sharedState,
                    onOutcome = null,
                    hostFactory = recorderB,
                )
            }
        }
        composeRule.waitForIdle()
        val outgoingHost = recorderA.singleHost()

        // Mount second overlapping view with the same hoisted state (e.g. AnimatedContent crossfade).
        composeRule.runOnIdle { showSecond = true }
        composeRule.waitForIdle()
        val incomingHost = recorderB.singleHost()

        // Recomposing outgoing view during exit animation must NOT steal state ownership back.
        composeRule.runOnIdle { firstColorScheme = NuxColorSchemeMode.DARK }
        composeRule.waitForIdle()

        // Outcome emitted by outgoing host must NOT overwrite incoming host's hoisted state.outcome.
        composeRule.runOnIdle { outgoingHost.emitOutcome(NuxOutcome.Exited) }
        composeRule.waitForIdle()
        assertNull("Outgoing host must not overwrite superseded hoisted state outcome", sharedState.outcome)

        // Outcome emitted by incoming host DOES update hoisted state.outcome.
        composeRule.runOnIdle { incomingHost.emitOutcome(NuxOutcome.Dismissed("incoming")) }
        composeRule.waitForIdle()
        assertEquals(NuxOutcome.Dismissed("incoming"), sharedState.outcome)
    }

    @Test
    fun deeplyNestedValuesInResourcesAndStartArgumentsDoNotOverflowStack() {
        val recorder = RecordingSurfaceHostFactory()
        val state = NuxViewState()
        var deeplyNested: NuxValue = NuxValue.StringValue("leaf")
        repeat(500) {
            deeplyNested = NuxValue.ListValue(listOf(deeplyNested))
        }

        composeRule.setContent {
            NuxViewInternal(
                spec = NuxComposeSourceSpec.Source(NuxSource.asset("deep.nux")),
                modifier = Modifier,
                resources = mapOf("init_deep" to deeplyNested),
                startEvent = null,
                startArguments = mapOf("arg_deep" to deeplyNested),
                presentationMode = NuxPresentationMode.AUTOMATIC,
                colorScheme = NuxColorSchemeMode.SYSTEM,
                persistenceFile = null,
                loader = null,
                app = null,
                store = null,
                sendHandlers = emptyMap(),
                sourceHandlers = emptyMap(),
                state = state,
                onOutcome = null,
                hostFactory = recorder,
            )
        }
        composeRule.waitForIdle()

        val host = recorder.singleHost()
        val capturedInit = host.loadCalls.single().second.resources.getValue("init_deep")
        val capturedArg = host.loadCalls.single().second.startArguments.getValue("arg_deep")

        state.setResource("imperative_deep", deeplyNested)
        val capturedImperative = host.resourceUpdates.last().getValue("imperative_deep")

        // Every captured over-deep snapshot remains bounded in stack depth yet still triggers
        // the core SDK's controlled NuxError.InvalidValue depth check when serialized.
        assertThrows(NuxError.InvalidValue::class.java) { capturedInit.toResourceJson() }
        assertThrows(NuxError.InvalidValue::class.java) { capturedArg.toResourceJson() }
        assertThrows(NuxError.InvalidValue::class.java) { capturedImperative.toResourceJson() }
    }
}

private class TestLifecycleOwner(initialState: Lifecycle.State) : LifecycleOwner {
    private val registry = LifecycleRegistry(this).apply {
        currentState = initialState
    }

    override val lifecycle: Lifecycle
        get() = registry

    fun handleLifecycleEvent(event: Lifecycle.Event) {
        registry.handleLifecycleEvent(event)
    }
}

private class StubStoreDelegate : NuxStoreDelegate {
    override suspend fun product(id: String): NuxStoreProduct? = null
    override suspend fun has(id: String): Boolean = false
    override suspend fun purchase(productId: String): NuxStorePurchaseStatus = NuxStorePurchaseStatus.CANCELED
    override suspend fun restore(): NuxStorePurchaseStatus = NuxStorePurchaseStatus.COMPLETED
}

private data class AdapterUpdateCall(
    val sendHandlers: Map<NuxExternKey, NuxExternHandler>,
    val sourceHandlers: Map<NuxExternKey, NuxExternHandler>,
    val app: NuxAppAdapter?,
    val store: NuxStoreDelegate?,
)

private class RecordingSurfaceHost(context: Context) : NuxSurfaceHost {
    override val view: View = FrameLayout(context)
    override var outcome: NuxOutcome? = null
        private set

    val loadCalls = mutableListOf<Pair<NuxSource, NuxConfiguration>>()
    val attachCalls = mutableListOf<Pair<NuxLoadedBundle, NuxConfiguration>>()
    val resourceUpdates = mutableListOf<Map<String, NuxValue>>()
    val adapterUpdates = mutableListOf<AdapterUpdateCall>()
    val colorSchemeUpdates = mutableListOf<NuxColorSchemeMode>()
    val dismissCalls = mutableListOf<String?>()
    var teardownCount = 0
        private set
    private var outcomeHandler: ((NuxOutcome) -> Unit)? = null

    override fun load(source: NuxSource, configuration: NuxConfiguration) {
        outcome = null
        outcomeHandler = configuration.onOutcome
        loadCalls.add(source to configuration)
    }

    override fun attach(loadedBundle: NuxLoadedBundle, configuration: NuxConfiguration) {
        outcome = null
        outcomeHandler = configuration.onOutcome
        attachCalls.add(loadedBundle to configuration)
    }

    override fun updateResources(resources: Map<String, NuxValue>) {
        resourceUpdates.add(LinkedHashMap(resources))
    }

    override fun updateAdapters(
        sendHandlers: Map<NuxExternKey, NuxExternHandler>,
        sourceHandlers: Map<NuxExternKey, NuxExternHandler>,
        app: NuxAppAdapter?,
        store: NuxStoreDelegate?,
    ) {
        adapterUpdates.add(AdapterUpdateCall(sendHandlers, sourceHandlers, app, store))
    }

    override fun setColorScheme(mode: NuxColorSchemeMode) {
        colorSchemeUpdates.add(mode)
    }

    override fun onOutcome(handler: ((NuxOutcome) -> Unit)?) {
        outcomeHandler = handler
    }

    override fun handleBackPress(): Boolean = true

    override suspend fun dismiss(reason: String?) {
        dismissCalls.add(reason)
        emitOutcome(NuxOutcome.Dismissed(reason))
    }

    override fun teardown() {
        teardownCount += 1
    }

    fun emitOutcome(value: NuxOutcome) {
        outcome = value
        outcomeHandler?.invoke(value)
    }
}

private class RecordingSurfaceHostFactory : (Context) -> NuxSurfaceHost {
    val hosts = mutableListOf<RecordingSurfaceHost>()

    override fun invoke(context: Context): NuxSurfaceHost {
        val created = RecordingSurfaceHost(context)
        hosts.add(created)
        return created
    }

    fun singleHost(): RecordingSurfaceHost {
        assertEquals(1, hosts.size)
        return hosts.single()
    }
}
