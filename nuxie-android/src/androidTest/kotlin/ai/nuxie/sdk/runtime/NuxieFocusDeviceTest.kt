package ai.nuxie.sdk.runtime

import org.junit.Assert.*
import org.junit.Test

class NuxieFocusDeviceTest {
    private val native = JniNuxieTypedRuntimeNative

    private fun withFocusablePlayer(block: (NuxieRuntimePlayer) -> Unit) {
        val runtime = NuxieRuntime.shared
        assertTrue(runtime.isAvailable)
        val commands = NxcbTestBuilder(runtime.sceneCommandSchemaDigest())
            .addSizedLayoutBox(1L, 2L, 120f, 40f)
            .createChild(3L, NxcbTestBuilder.TYPE_SEMANTIC_DATA, 1L)
            .setUnsigned(3L, NxcbTestBuilder.PROP_SEMANTIC_ROLE, NativeSemanticRole.BUTTON)
            .setText(3L, NxcbTestBuilder.PROP_SEMANTIC_LABEL, "Submit")
            .setBool(3L, NxcbTestBuilder.PROP_SEMANTIC_IS_FOCUSABLE, true)
            .finish()
        val renderer = checkNotNull(runtime.newAndroidVulkanRenderer(160, 80))
        try {
            val file = checkNotNull(runtime.newEmptyFile(renderer, 160f, 80f))
            try {
                val artboard = checkNotNull(file.newArtboard())
                try {
                    val player = checkNotNull(artboard.newPlayer())
                    try {
                        player.installOneShotSceneCommands(commands)
                        player.setLayoutSize(160f, 80f)
                        player.stepTyped(elapsedSeconds = 0.0)
                        block(player)
                    } finally {
                        player.close()
                    }
                } finally {
                    artboard.close()
                }
            } finally {
                file.close()
            }
        } finally {
            renderer.close()
        }
    }

    @Test
    fun focusNavigationAndClearUpdateFocusState() = withFocusablePlayer { player ->
        val focused = player.stepTyped(elapsedSeconds = 0.016, focusInputs = listOf(NuxieFocusInput.Next))
        assertEquals(listOf(true), focused.focusResults)
        assertTrue(checkNotNull(focused.focusState).hasFocus)

        val cleared = player.stepTyped(elapsedSeconds = 0.0, focusInputs = listOf(NuxieFocusInput.Clear))
        assertEquals(1, cleared.focusResults.size)
        assertFalse(checkNotNull(cleared.focusState).hasFocus)

        val idle = player.stepTyped(elapsedSeconds = 0.0)
        assertTrue(idle.focusResults.isEmpty())
        assertEquals(NuxieFocusState(false, false), idle.focusState)
    }

    @Test
    fun exactNativeLimitsAreAcceptedAndOversizedBatchesRefused() = withFocusablePlayer { player ->
        assertEquals(
            List(4_096) { false },
            player.stepTyped(elapsedSeconds = 0.0, focusInputs = List(4_096) { NuxieFocusInput.Clear }).focusResults,
        )
        assertEquals(
            listOf(false, false, false, false),
            player.stepTyped(
                elapsedSeconds = 0.0,
                focusInputs = List(4) { NuxieFocusInput.Text("a".repeat(1_048_576)) },
            ).focusResults,
        )
        assertThrows(IllegalArgumentException::class.java) {
            player.stepTyped(elapsedSeconds = 0.0, focusInputs = List(4_097) { NuxieFocusInput.Next })
        }
        assertThrows(IllegalArgumentException::class.java) {
            player.stepTyped(
                elapsedSeconds = 0.0,
                focusInputs = listOf(NuxieFocusInput.Text("a".repeat(1_048_577))),
            )
        }
    }

    @Test
    fun jniRejectsInvalidFocusInputsBeforeStepping() = withFocusablePlayer { player ->
        fun assertUnchanged() {
            assertEquals(NuxieFocusState(false, false), native.playerFocusState(player.requireHandle()).value)
        }
        assertUnchanged()
        val invalid = listOf(
            List(4_097) { NativeFocusInput(0) },
            listOf(NativeFocusInput(4, text = ByteArray(1_048_577))),
            List(5) { NativeFocusInput(4, text = ByteArray(1_048_576)) },
            listOf(NativeFocusInput(3, code = 65, modifiers = 16)),
            listOf(NativeFocusInput(3, code = 65_536)),
            listOf(NativeFocusInput(5)),
        )
        invalid.forEach { inputs ->
            val result = native.stepPlayer(
                player.requireHandle(),
                emptyList(),
                emptyList(),
                0f,
                0L,
                focusInputs = inputs,
            )
            assertEquals(5, result.status)
            assertNull(result.value)
            assertUnchanged()
        }
        assertEquals(
            listOf(true),
            player.stepTyped(elapsedSeconds = 0.0, focusInputs = listOf(NuxieFocusInput.Next)).focusResults,
        )
    }
}
