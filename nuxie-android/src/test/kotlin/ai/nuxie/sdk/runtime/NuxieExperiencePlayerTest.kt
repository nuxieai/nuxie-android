package ai.nuxie.sdk.runtime

import ai.nuxie.sdk.fixtures.FixtureRunner
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class NuxieExperiencePlayerTest {
    @Test fun `binding Theme reaches every state machine and wakes the auxiliary for the next frame`() {
        for (primaryKind in listOf(0, 1, 2)) {
            val native = RecordingNative().apply { playerKinds[10L] = primaryKind }
            val player = NuxieRuntimePlayer(10, native)
            player.installInteractionPlayer(NuxieRuntimePlayer(11, native))
            val catalog = NuxieViewModelCatalog(emptyList(), emptyList(), emptyList())
            val theme = NuxieRuntimeViewModelState(20, emptyList(), native, catalog, 0)
            try {
                player.bindGlobalViewModel("Theme", theme)
                val expected = (if (primaryKind == 1) listOf(10L) else emptyList()) + 11L
                assertEquals(expected, native.globalBindings.map { it.first })
                assertTrue(native.globalBindings.all { it.second == "Theme" && it.third == 20L })
                player.stepTyped(elapsedSeconds = 0.0)
                native.steps.clear()
                player.bindGlobalViewModel("Theme", theme)
                player.stepTyped(elapsedSeconds = 0.016)
                assertEquals("Rebinding also advances the auxiliary's new bindings", listOf(10L, 11L),
                    native.steps.map { it.handle })
            } finally { player.close(); theme.close() }
        }
    }

    @Test fun `generated state mutation advances both players once without fabricated input`() {
        val native = RecordingNative()
        val player = NuxieRuntimePlayer(10, native)
        player.installInteractionPlayer(NuxieRuntimePlayer(11, native))
        player.stepTyped(elapsedSeconds = 0.0)
        native.steps.clear()
        val outcome = player.stepAfterStateMutation(17u)
        assertEquals(listOf(10L, 11L), native.steps.map { it.handle })
        assertTrue(native.steps.all { it.elapsed == 0f && it.pointers == 0 && it.inputs.isEmpty() && it.correlation == 17L })
        assertEquals(listOf("event-10", "event-11"), outcome.events.map { it.name })
        player.stepTyped(elapsedSeconds = 0.25)
        assertEquals(listOf(10L, 11L, 10L), native.steps.map { it.handle })
        player.close()
    }

    @Test fun `shared selections retain scene and avoid duplicate interaction players`() {
        FixtureRunner.run("sdk/interaction-player.json", "runtime-interaction-player") { vector ->
            val body = vector.body
            val native = RecordingNative().apply {
                machines = body.getValue("machines").jsonArray.map { it.jsonPrimitive.content }
                primaryName = body.getValue("primary").jsonPrimitive.content
            }
            val file = NuxieRuntimeFile(1, native)
            val artboard = checkNotNull(file.newArtboard("Paywall"))
            val player = file.newExperiencePlayer(artboard, "Paywall")
            assertEquals(body.getValue("auxiliary").jsonPrimitive.contentOrNull?.let(::listOf) ?: emptyList<String>(), native.namedCreations)
            assertEquals(10L, player.requireHandle())
            player.close(); player.close(); artboard.close(); file.close()
            assertEquals(if (native.namedCreations.isEmpty()) listOf(10L, 2L, 1L) else listOf(11L, 10L, 2L, 1L), native.freed)
        }
    }

    @Test fun `composite frame advances once and routes inputs and ordered results`() {
        val native = RecordingNative()
        val file = NuxieRuntimeFile(1, native)
        val player = file.newExperiencePlayer(checkNotNull(file.newArtboard("Paywall")), "Paywall")
        val initial = player.stepTyped(elapsedSeconds = 0.25, correlationId = 7u)
        assertEquals(listOf(10L to 0.25f, 11L to 0f), native.steps.map { it.handle to it.elapsed })
        assertEquals(listOf("event-10", "event-11"), initial.events.map { it.name })
        assertEquals(listOf("command-10", "command-11"), initial.hostCommands.map { it.name })
        player.stepTyped(elapsedSeconds = 0.25)
        assertEquals(listOf(10L, 11L, 10L), native.steps.map { it.handle })
        val pointer = NuxiePlayerPointerEvent(NuxiePlayerPointerKind.DOWN, 1f, 2f, 3, 0f)
        val hit = player.stepTyped(listOf(NuxiePlayerInput.Trigger("submit")), listOf(pointer), 0.25, 9u)
        val pair = native.steps.takeLast(2)
        assertEquals(emptyList<String>(), pair[0].inputs)
        assertEquals(listOf("submit"), pair[1].inputs)
        assertEquals(listOf(1, 1), pair.map { it.pointers })
        assertEquals(listOf(9L, 9L), pair.map { it.correlation })
        assertEquals(listOf(NuxiePlayerPointerHit.HIT_OPAQUE), hit.pointerHits)
        assertTrue(hit.keepGoing)
        assertEquals(10L, player.requireHandle())
        player.close()
    }

    @Test fun `partial frame failure publishes no result and cannot render or retry`() {
        val native = RecordingNative().apply { failAuxiliaryStep = true }
        val file = NuxieRuntimeFile(1, native)
        val player = file.newExperiencePlayer(checkNotNull(file.newArtboard("Paywall")), "Paywall")
        assertThrows(NuxieRuntimeCallException::class.java) { player.stepTyped(elapsedSeconds = 0.25) }
        assertThrows(IllegalStateException::class.java) { player.requireHandle() }
        assertThrows(IllegalStateException::class.java) { player.stepTyped(elapsedSeconds = 0.25) }
        assertEquals(2, native.steps.size)
        player.close()
        assertEquals(listOf(11L, 10L), native.freed)
    }

    @Test fun `selection errors free primary without falling back to an incomplete scene`() {
        val native = RecordingNative().apply { failAuxiliaryCreation = true }
        val file = NuxieRuntimeFile(1, native)
        assertThrows(IllegalStateException::class.java) {
            file.newExperiencePlayer(checkNotNull(file.newArtboard("Paywall")), "Paywall")
        }
        assertEquals(listOf(10L), native.freed)
    }

    @Test fun `single generated default receives elapsed time and named inputs once`() {
        val native = RecordingNative().apply { primaryName = machines.single() }
        val file = NuxieRuntimeFile(1, native)
        val player = file.newExperiencePlayer(checkNotNull(file.newArtboard("Paywall")), "Paywall")
        player.stepTyped(listOf(NuxiePlayerInput.Trigger("submit")), elapsedSeconds = 0.25)
        assertEquals(listOf(10L to 0.25f), native.steps.map { it.handle to it.elapsed })
        assertEquals(listOf("submit"), native.steps.single().inputs)
        player.close()
    }

    @Test fun `accepted semantic action wakes generated player without synthesizing pointer input`() {
        val native = RecordingNative()
        val player = NuxieRuntimePlayer(10, native)
        player.installInteractionPlayer(NuxieRuntimePlayer(11, native))
        player.stepTyped(elapsedSeconds = 0.0)
        val snapshot = player.captureSemantics()
        try {
            assertEquals(0, player.queueSemanticAction(snapshot, 42, 0))
            val result = player.stepTyped(elapsedSeconds = 0.25)
            assertEquals(listOf(10L, 11L), native.steps.takeLast(2).map { it.handle })
            assertTrue(native.steps.takeLast(2).all { it.pointers == 0 && it.inputs.isEmpty() })
            assertEquals(listOf("command-10", "command-11"), result.hostCommands.map { it.name })
            player.stepTyped(elapsedSeconds = 0.25)
            assertEquals(10L, native.steps.last().handle)
            native.semanticActionStatus = 9
            assertEquals(9, player.queueSemanticAction(snapshot, 42, 0))
            val before = native.steps.size
            player.stepTyped(elapsedSeconds = 0.25)
            assertEquals(before + 1, native.steps.size)
        } finally { snapshot.close(); player.close() }
    }

    @Test fun `focus inputs reach only the first state machine and state follows both steps`() {
        val native = RecordingNative()
        val player = NuxieRuntimePlayer(10, native)
        player.installInteractionPlayer(NuxieRuntimePlayer(11, native))
        player.stepTyped(elapsedSeconds = 0.0)
        native.steps.clear()
        native.focusBatches.clear()
        val outcome = player.stepTyped(elapsedSeconds = 0.016,
            focusInputs = listOf(NuxieFocusInput.Next, NuxieFocusInput.Text("é")))
        assertEquals(listOf(10L, 11L), native.steps.map { it.handle })
        assertEquals(listOf(0, 4), native.focusBatches[0].second.map { it.kind })
        assertTrue(native.focusBatches[1].second.isEmpty())
        assertArrayEquals(byteArrayOf(-61, -87), native.focusBatches[0].second[1].text)
        assertEquals(listOf(true, true), outcome.focusResults)
        assertEquals(NuxieFocusState(true, false), outcome.focusState)
        assertEquals(listOf(10L to 2, 10L to 2), native.focusReads)
        val idle = player.stepTyped(elapsedSeconds = 0.016)
        assertEquals(NuxieFocusState(true, false), idle.focusState)
        assertEquals(3, native.focusReads.size)
        player.close()
    }

    @Test fun `focus skips static primary and reaches auxiliary once`() {
        val native = RecordingNative().apply { playerKinds[10L] = 0 }
        val player = NuxieRuntimePlayer(10, native)
        player.installInteractionPlayer(NuxieRuntimePlayer(11, native))
        val outcome = player.stepTyped(elapsedSeconds = 0.0, focusInputs = listOf(NuxieFocusInput.Previous))
        assertTrue(native.focusBatches[0].second.isEmpty())
        assertEquals(listOf(1), native.focusBatches[1].second.map { it.kind })
        assertEquals(listOf(true), outcome.focusResults)
        assertEquals(listOf(11L to 2), native.focusReads)
        player.close()
    }

    @Test fun `static and linear players receive no focus input or state query`() {
        for (kind in listOf(0, 2)) {
            val native = RecordingNative().apply { playerKinds[10L] = kind }
            val player = NuxieRuntimePlayer(10, native)
            val outcome = player.stepTyped(elapsedSeconds = 0.0,
                focusInputs = listOf(NuxieFocusInput.Next, NuxieFocusInput.Text("b")))
            assertTrue(native.focusBatches.single().second.isEmpty())
            assertTrue(outcome.focusResults.isEmpty())
            assertNull(outcome.focusState)
            assertTrue(native.focusReads.isEmpty())
            player.close()
        }
    }

    @Test fun `unnamed state machine still receives focus`() {
        val native = RecordingNative().apply { primaryName = "" }
        val player = NuxieRuntimePlayer(10, native)
        player.stepTyped(elapsedSeconds = 0.0, focusInputs = listOf(NuxieFocusInput.Clear))
        assertEquals(listOf(2), native.focusBatches.single().second.map { it.kind })
        assertEquals(listOf(10L to 1), native.focusReads)
        player.close()
    }

    @Test fun `focus state not found degrades cleanly to null`() {
        val native = RecordingNative().apply { focusStateStatus = 3 }
        val player = NuxieRuntimePlayer(10, native)
        val outcome = player.stepTyped(elapsedSeconds = 0.016)
        assertNull(outcome.focusState)
        assertEquals(listOf(10L to 1), native.focusReads)
        player.close()
    }

    private data class Step(val handle: Long, val elapsed: Float, val inputs: List<String>, val pointers: Int, val correlation: Long)
    private class RecordingNative : NuxieTypedRuntimeNative {
        val globalBindings = mutableListOf<Triple<Long, String, Long>>()
        override fun setPlayerGlobalViewModel(playerHandle: Long, name: ByteArray, viewModelHandle: Long): Int {
            globalBindings += Triple(playerHandle, name.decodeToString(), viewModelHandle)
            return 0
        }
        override fun freeViewModel(handle: Long) = 0
        val playerKinds = mutableMapOf(10L to 1, 11L to 1)
        val focusBatches = mutableListOf<Pair<Long, List<NativeFocusInput>>>()
        val focusReads = mutableListOf<Pair<Long, Int>>()
        var focusStateStatus = 0
        override fun playerKind(playerHandle: Long) = NativeCallResult(0, playerKinds.getValue(playerHandle))
        override fun playerFocusState(playerHandle: Long): NativeCallResult<NuxieFocusState> {
            focusReads += playerHandle to steps.size
            return if (focusStateStatus == 0) {
                NativeCallResult(0, NuxieFocusState(true, false))
            } else {
                NativeCallResult(focusStateStatus, null)
            }
        }
        var semanticActionStatus = 0
        override fun captureSemantics(player: Long) = NativeCallResult(0, 99L)
        override fun semanticInfo(snapshot: Long) = NativeCallResult(0, longArrayOf(1, 1, 0))
        override fun freeSemantics(snapshot: Long) = 0
        override fun queueSemanticAction(player: Long, snapshot: Long, nodeId: Long, action: Int) = semanticActionStatus
        var machines = listOf("Generated Nuxie Pressable Interaction")
        var primaryName = "Authored"
        var failAuxiliaryCreation = false
        var failAuxiliaryStep = false
        val namedCreations = mutableListOf<String>()
        val freed = mutableListOf<Long>()
        val steps = mutableListOf<Step>()
        override fun newNamedArtboard(fileHandle: Long, name: String) = 2L
        override fun newDefaultPlayer(artboardHandle: Long) = 10L
        override fun newNamedStateMachinePlayer(artboardHandle: Long, name: String): Long {
            namedCreations += name
            return if (failAuxiliaryCreation) 0L else 11L
        }
        override fun stateMachineNames(fileHandle: Long, artboardName: String?) = NativeCallResult(0, machines)
        override fun playerStateMachineName(playerHandle: Long) = NativeCallResult(0, primaryName)
        override fun freePlayer(handle: Long) { freed += handle }
        override fun freeArtboard(handle: Long) { freed += handle }
        override fun freeFile(handle: Long) { freed += handle }
        override fun stepPlayer(playerHandle: Long, inputs: List<NativePlayerInput>, pointers: List<NativePlayerPointer>, elapsedSeconds: Float, correlationId: Long, textRunNames: List<String>, focusInputs: List<NativeFocusInput>): NativeCallResult<NativePlayerStepOutcome> {
            steps += Step(playerHandle, elapsedSeconds, inputs.map { it.name }, pointers.size, correlationId)
            focusBatches += playerHandle to focusInputs
            if (playerHandle == 11L && failAuxiliaryStep) return NativeCallResult(4, null)
            return NativeCallResult(0, NativePlayerStepOutcome(
                playerHandle == 11L,
                IntArray(pointers.size) { if (playerHandle == 11L) 2 else 1 },
                arrayOf(NativeRuntimeEvent(0, 0, "event-$playerHandle", "", "", 0f, emptyArray())),
                arrayOf(NativeHostCommand("command-$playerHandle", NativeHostValue(0, false, 0.0, "", emptyArray(), emptyArray()))),
                emptyArray(),
                focusResults = BooleanArray(focusInputs.size) { true },
            ))
        }
    }
}
