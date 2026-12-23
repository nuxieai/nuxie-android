package ai.nuxie.sdk.runtime

import org.junit.Assert.*
import org.junit.Test

/** Exercises empty-surface NXCB TextInput editing, state queries, and semantics across JNI. */
class NativeTextInputDeviceTest {
    private val bridge = NuxieRuntimeBridge

    private fun withTextInputScene(
        commands: (Long) -> ByteArray,
        test: (NuxieRuntimePlayer, NuxieAndroidVulkanRenderer) -> Unit,
    ) {
        val runtime = NuxieRuntime.shared
        assertTrue(runtime.isAvailable)
        val renderer = checkNotNull(runtime.newAndroidVulkanRenderer(200, 120))
        try {
            val file = checkNotNull(runtime.newEmptyFile(renderer, 200f, 120f))
            try {
                val artboard = checkNotNull(file.newArtboard())
                try {
                    val player = checkNotNull(artboard.newPlayer())
                    try {
                        assertEquals(0, bridge.nativePlayerEnableSemantics(player.requireHandle()))
                        player.installOneShotSceneCommands(commands(runtime.sceneCommandSchemaDigest()))
                        player.setLayoutSize(200f, 120f)
                        test(player, renderer)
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

    private fun capture(player: NuxieRuntimePlayer, renderer: NuxieAndroidVulkanRenderer): Long {
        player.stepTyped(elapsedSeconds = 0.0)
        renderer.renderToCpuFrame(player, 0xff000000.toInt(), 1f)
        val status = intArrayOf(-1)
        val capture = bridge.nativePlayerSemanticSnapshot(player.requireHandle(), status)
        assertEquals(0, status.single())
        assertNotEquals(0L, capture)
        return capture
    }

    @Test
    fun textInputEditingAndStateQueriesCrossJni() = withTextInputScene(
        commands = { digest ->
            NxcbTestBuilder(digest)
                .addSizedLayoutBox(1L, 2L, 180f, 48f)
                .createChild(3L, NxcbTestBuilder.TYPE_TEXT_INPUT, 1L)
                .setText(3L, NxcbTestBuilder.PROP_TEXT_INPUT_TEXT, "Hi")
                .setBool(3L, NxcbTestBuilder.PROP_TEXT_INPUT_MULTILINE, true)
                .setBool(3L, NxcbTestBuilder.PROP_TEXT_INPUT_OBSCURED, false)
                .createChild(4L, NxcbTestBuilder.TYPE_SEMANTIC_DATA, 1L)
                .setUnsigned(4L, NxcbTestBuilder.PROP_SEMANTIC_ROLE, NativeSemanticRole.TEXT_FIELD)
                .setText(4L, NxcbTestBuilder.PROP_SEMANTIC_LABEL, "Bio")
                .setBool(4L, NxcbTestBuilder.PROP_SEMANTIC_IS_MULTILINE, true)
                .finish()
        },
    ) { player, renderer ->
        val target = NuxieSceneObject(NUX_SCENE_COMMAND_OBJECT_ID, 0L, 3L)
        val snapshot = capture(player, renderer)
        try {
            val status = intArrayOf(-1)
            val count = checkNotNull(bridge.nativeSemanticSnapshotInfo(snapshot, status))[2].toInt()
            val fields = (0 until count).map {
                checkNotNull(bridge.nativeSemanticSnapshotNode(snapshot, it, status))
            }.filter { it.role == NativeSemanticRole.TEXT_FIELD }
            assertEquals(1, fields.size)
            assertEquals("Bio", fields.single().label)

            player.stepTyped(
                elapsedSeconds = 0.0,
                textEdits = listOf(
                    NuxiePlayerTextEdit.Focus(target),
                    NuxiePlayerTextEdit.Replace(target, 2, 2, " 👋"),
                    NuxiePlayerTextEdit.Select(target, 0, 5),
                ),
            )
            renderer.renderToCpuFrame(player, 0xff000000.toInt(), 1f)
            assertEquals("Hi 👋", player.sceneText(target))
            val state = checkNotNull(player.textInputState(target))
            assertTrue(state.focused)
            assertFalse(state.obscured)
            assertEquals(5, state.utf16Length)
            assertEquals(0, state.selectionStart)
            assertEquals(5, state.selectionEnd)
        } finally {
            assertEquals(0, bridge.nativeSemanticSnapshotFree(snapshot))
        }
    }

    @Test
    fun repeatedSecureFieldsKeepIndependentValuesAndObscuredState() = withTextInputScene(
        commands = { digest ->
            NxcbTestBuilder(digest)
                .addSizedLayoutBox(1L, 2L, 200f, 120f)
                .setUnsigned(2L, NxcbTestBuilder.PROP_CSS_FLEX_DIRECTION, NxcbTestBuilder.CSS_FLEX_DIRECTION_COLUMN)
                .addSizedLayoutBox(10L, 11L, 180f, 44f, parentId = 1L)
                .createChild(12L, NxcbTestBuilder.TYPE_TEXT_INPUT, 10L)
                .setText(12L, NxcbTestBuilder.PROP_TEXT_INPUT_TEXT, "alpha")
                .setBool(12L, NxcbTestBuilder.PROP_TEXT_INPUT_OBSCURED, true)
                .createChild(13L, NxcbTestBuilder.TYPE_SEMANTIC_DATA, 10L)
                .setUnsigned(13L, NxcbTestBuilder.PROP_SEMANTIC_ROLE, NativeSemanticRole.TEXT_FIELD)
                .setText(13L, NxcbTestBuilder.PROP_SEMANTIC_LABEL, "Password")
                .setBool(13L, NxcbTestBuilder.PROP_SEMANTIC_IS_OBSCURED, true)
                .addSizedLayoutBox(20L, 21L, 180f, 44f, parentId = 1L, afterId = 10L)
                .createChild(22L, NxcbTestBuilder.TYPE_TEXT_INPUT, 20L)
                .setText(22L, NxcbTestBuilder.PROP_TEXT_INPUT_TEXT, "beta")
                .setBool(22L, NxcbTestBuilder.PROP_TEXT_INPUT_OBSCURED, true)
                .createChild(23L, NxcbTestBuilder.TYPE_SEMANTIC_DATA, 20L)
                .setUnsigned(23L, NxcbTestBuilder.PROP_SEMANTIC_ROLE, NativeSemanticRole.TEXT_FIELD)
                .setText(23L, NxcbTestBuilder.PROP_SEMANTIC_LABEL, "Confirm")
                .setBool(23L, NxcbTestBuilder.PROP_SEMANTIC_IS_OBSCURED, true)
                .finish()
        },
    ) { player, renderer ->
        val first = NuxieSceneObject(NUX_SCENE_COMMAND_OBJECT_ID, 0L, 12L)
        val second = NuxieSceneObject(NUX_SCENE_COMMAND_OBJECT_ID, 0L, 22L)
        val snapshot = capture(player, renderer)
        try {
            val status = intArrayOf(-1)
            val count = checkNotNull(bridge.nativeSemanticSnapshotInfo(snapshot, status))[2].toInt()
            val fields = (0 until count).map {
                checkNotNull(bridge.nativeSemanticSnapshotNode(snapshot, it, status))
            }.filter { it.role == NativeSemanticRole.TEXT_FIELD }
            assertEquals(2, fields.size)
            assertNotEquals(fields[0].id, fields[1].id)
            assertTrue(fields.all { (it.stateFlags and NativeSemanticState.OBSCURED) != 0 })
            assertTrue(checkNotNull(player.textInputState(first)).obscured)
            assertTrue(checkNotNull(player.textInputState(second)).obscured)

            player.stepTyped(
                elapsedSeconds = 0.0,
                textEdits = listOf(
                    NuxiePlayerTextEdit.Focus(first),
                    NuxiePlayerTextEdit.Replace(first, 0, 5, "gamma"),
                ),
            )
            assertEquals("gamma", player.sceneText(first))
            assertEquals("beta", player.sceneText(second))
        } finally {
            assertEquals(0, bridge.nativeSemanticSnapshotFree(snapshot))
        }
    }
}
