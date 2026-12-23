package ai.nuxie.sdk.runtime

import org.junit.Assert.*
import org.junit.Test

class NativeSemanticsDeviceTest {
    @Test
    fun populatedNodesAndUnicodeTextOwnershipCrossJni() {
        val runtime = NuxieRuntime.shared
        assertTrue(runtime.isAvailable)
        val commands = NxcbTestBuilder(runtime.sceneCommandSchemaDigest())
            .addSizedLayoutBox(1L, 2L, 200f, 100f)
            .createChild(3L, NxcbTestBuilder.TYPE_TEXT, 1L)
            .createChild(4L, NxcbTestBuilder.TYPE_SEMANTIC_DATA, 3L)
            .setUnsigned(4L, NxcbTestBuilder.PROP_SEMANTIC_ROLE, NativeSemanticRole.TEXT_FIELD)
            .setText(4L, NxcbTestBuilder.PROP_SEMANTIC_LABEL, "Prénom 👋")
            .createChild(5L, NxcbTestBuilder.TYPE_TEXT_STYLE, 3L)
            .setNumber(5L, NxcbTestBuilder.PROP_TEXT_STYLE_FONT_SIZE, 20f)
            .createChild(6L, NxcbTestBuilder.TYPE_TEXT_RUN, 3L)
            .setId(6L, NxcbTestBuilder.PROP_TEXT_RUN_STYLE_ID, 5L)
            .setText(6L, NxcbTestBuilder.PROP_TEXT_RUN_TEXT, "Bonjour")
            .setText(6L, NxcbTestBuilder.PROP_COMPONENT_NAME, "field/名前")
            .finish()
        val renderer = checkNotNull(runtime.newAndroidVulkanRenderer(200, 100))
        try {
            val file = checkNotNull(runtime.newEmptyFile(renderer, 200f, 100f))
            try {
                val artboard = checkNotNull(file.newArtboard())
                try {
                    val player = checkNotNull(artboard.newPlayer())
                    val bridge = NuxieRuntimeBridge
                    val status = intArrayOf(-1)
                    var snapshot = 0L
                    try {
                        val handle = player.requireHandle()
                        assertEquals(0, bridge.nativePlayerEnableSemantics(handle))
                        player.installOneShotSceneCommands(commands)
                        player.setLayoutSize(200f, 100f)
                        player.stepTyped(elapsedSeconds = 0.0)
                        renderer.renderToCpuFrame(player, 0xff000000.toInt(), 1f)
                        snapshot = bridge.nativePlayerSemanticSnapshot(handle, status)
                        assertEquals(0, status.single())
                        assertNotEquals(0L, snapshot)
                        val info = checkNotNull(bridge.nativeSemanticSnapshotInfo(snapshot, status))
                        assertEquals(1L, info[2])
                        val node = checkNotNull(bridge.nativeSemanticSnapshotNode(snapshot, 0, status))
                        assertEquals(0, status.single())
                        assertEquals(NativeSemanticRole.TEXT_FIELD, node.role)
                        assertEquals("Prénom 👋", node.label)
                        assertEquals(-1, node.parentId)
                        assertTrue(node.id in 0..0xffff_ffffL)
                        assertEquals(
                            node.id,
                            bridge.nativePlayerSemanticNodeForTextRun(
                                handle,
                                snapshot,
                                "field/名前".toByteArray(Charsets.UTF_8),
                                status,
                            ),
                        )
                        assertEquals(0, status.single())
                        assertEquals(
                            0L,
                            bridge.nativePlayerSemanticNodeForTextRun(
                                handle,
                                snapshot,
                                "missing".toByteArray(Charsets.UTF_8),
                                status,
                            ),
                        )
                        assertEquals(3, status.single())
                        val endpoint = "editable/名前".encodeToByteArray()
                        assertNull(bridge.nativePlayerFieldStringCopy(handle, snapshot, -1, endpoint, status))
                        assertEquals(5, status.single())
                        assertNull(bridge.nativePlayerFieldStringCopy(handle, snapshot, node.id, "missing".encodeToByteArray(), status))
                        assertEquals(3, status.single())
                    } finally {
                        if (snapshot != 0L) assertEquals(0, bridge.nativeSemanticSnapshotFree(snapshot))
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
    fun snapshotsRequireDeliveredFramesAndRetainOccurrenceOwnership() {
        val runtime = NuxieRuntime.shared
        assertTrue(runtime.isAvailable)
        val commands = NxcbTestBuilder(runtime.sceneCommandSchemaDigest())
            .addSizedLayoutBox(1L, 2L, 390f, 844f)
            .createChild(3L, NxcbTestBuilder.TYPE_SEMANTIC_DATA, 1L)
            .setUnsigned(3L, NxcbTestBuilder.PROP_SEMANTIC_ROLE, NativeSemanticRole.BUTTON)
            .setText(3L, NxcbTestBuilder.PROP_SEMANTIC_LABEL, "Continue")
            .finish()
        val renderer = checkNotNull(runtime.newAndroidVulkanRenderer(390, 844))
        try {
            val file = checkNotNull(runtime.newEmptyFile(renderer, 390f, 844f))
            try {
                val artboard = checkNotNull(file.newArtboard())
                try {
                    val player = checkNotNull(artboard.newPlayer())
                    var snapshot = 0L
                    val bridge = NuxieRuntimeBridge
                    val status = intArrayOf(-1)
                    try {
                        val handle = player.requireHandle()
                        assertEquals(0, bridge.nativePlayerEnableSemantics(handle))
                        player.installOneShotSceneCommands(commands)
                        player.setLayoutSize(390f, 844f)
                        player.stepTyped(elapsedSeconds = 0.0)
                        assertEquals(0L, bridge.nativePlayerSemanticSnapshot(handle, status))
                        assertEquals(9, status.single()) // HANDLE_MISMATCH: no delivered revision.
                        renderer.renderToCpuFrame(player, 0xff000000.toInt(), 1f)
                        snapshot = bridge.nativePlayerSemanticSnapshot(handle, status)
                        assertEquals(0, status.single())
                        assertNotEquals(0L, snapshot)
                        val info = checkNotNull(bridge.nativeSemanticSnapshotInfo(snapshot, status))
                        assertEquals(0, status.single())
                        assertEquals(3, info.size)
                        assertTrue(info[0] > 0)
                        assertEquals(0, bridge.nativePlayerValidateSemanticSnapshot(handle, snapshot))
                        assertNull(bridge.nativeSemanticSnapshotNode(snapshot, info[2].toInt(), status))
                        assertEquals(3, status.single()) // NOT_FOUND, never a partial node.
                        assertEquals(5, bridge.nativePlayerQueueSemanticAction(handle, snapshot, -1, 0))
                        player.close()
                        // Copied captures remain readable after their occurrence is retired.
                        assertArrayEquals(info, bridge.nativeSemanticSnapshotInfo(snapshot, status))
                        assertEquals(0, status.single())
                    } finally {
                        if (snapshot != 0L) assertEquals(0, bridge.nativeSemanticSnapshotFree(snapshot))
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
}
