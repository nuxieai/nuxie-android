package ai.nuxie.sdk.runtime

import org.junit.Assert.*
import org.junit.Test

class NuxieSemanticSnapshotTest {
    @Test fun `copy failure releases capture without returning a partial tree`() {
        val native = RecordingNative().apply { failNode = true }
        val error = assertThrows(NuxieRuntimeCallException::class.java) {
            NuxieSemanticSnapshot.capture(10, native)
        }
        assertEquals(4, error.status)
        assertEquals(listOf(99L), native.freed)
    }

    @Test fun `successful copy owns capture until idempotent close and keeps immutable data`() {
        val native = RecordingNative()
        val snapshot = NuxieSemanticSnapshot.capture(10, native)
        assertEquals(7L, snapshot.tree.renderRevision)
        assertEquals(8L, snapshot.tree.treeVersion)
        assertEquals("Continue", snapshot.tree.nodes.single().label)
        assertEquals(0xffff_ffffL, snapshot.tree.nodes.single().id)
        assertEquals(0, snapshot.validate(10))
        assertEquals(0, snapshot.queueAction(10, 0xffff_ffffL, 0))
        snapshot.close()
        snapshot.close()
        assertEquals(listOf(99L), native.freed)
        assertEquals("Continue", snapshot.tree.nodes.single().label)
        assertThrows(IllegalStateException::class.java) { snapshot.validate(10) }
        assertThrows(IllegalStateException::class.java) { snapshot.queueAction(10, 1, 0) }
    }

    @Test fun `native field association retains the captured node and distinguishes absence from stale ownership`() {
        val native = RecordingNative().apply { role = 6 }
        val snapshot = NuxieSemanticSnapshot.capture(10, native)
        try {
            assertEquals(0xffff_ffffL, snapshot.nodeForTextRun(10, "authored-run")?.id)
            native.associationStatus = 3
            assertNull(snapshot.nodeForTextRun(10, "authored-run"))
            native.associationStatus = 9
            assertEquals(9, assertThrows(NuxieRuntimeCallException::class.java) {
                snapshot.nodeForTextRun(10, "authored-run")
            }.status)
        } finally { snapshot.close() }
    }

    @Test fun `a native association cannot name an absent or non-field node`() {
        val snapshot = NuxieSemanticSnapshot.capture(10, RecordingNative())
        try {
            assertThrows(IllegalStateException::class.java) { snapshot.nodeForTextRun(10, "authored-run") }
        } finally { snapshot.close() }
    }

    private class RecordingNative : NuxieSemanticNative {
        var failNode = false
        var role = 1
        var associationStatus = 0
        var fieldStatus = 0
        var fieldValue = "private 😀".encodeToByteArray()
        var fieldCalls = 0
        var geometryRevision = 7L
        override fun textInputGeometry(player: Long, snapshot: Long, nodeId: Long, name: String): NativeCallResult<NativeTextInputGeometry> {
            assertEquals(10L, player)
            assertEquals(99L, snapshot)
            assertEquals(0xffff_ffffL, nodeId)
            assertEquals("editable", name)
            fieldCalls++
            return NativeCallResult(fieldStatus, if (fieldStatus == 0) NativeTextInputGeometry(
                geometryRevision, floatArrayOf(1f, 0f, 0f, 1f, 10f, 20f), floatArrayOf(0f, 0f, 100f, 40f),
                false, floatArrayOf(), floatArrayOf(), false, 0f, true, false,
            ) else null)
        }
        override fun fieldStringCopy(player: Long, snapshot: Long, nodeId: Long, name: String): NativeCallResult<ByteArray> {
            assertEquals(10L, player)
            assertEquals(99L, snapshot)
            assertEquals(0xffff_ffffL, nodeId)
            assertEquals("editable", name)
            fieldCalls++
            return NativeCallResult(fieldStatus, fieldValue.copyOf().takeIf { fieldStatus == 0 })
        }
        override fun semanticNodeForTextRun(player: Long, snapshot: Long, name: String) =
            NativeCallResult(associationStatus, 0xffff_ffffL.takeIf { associationStatus == 0 })
        val freed = mutableListOf<Long>()
        override fun captureSemantics(player: Long) = NativeCallResult(0, 99L)
        override fun semanticInfo(snapshot: Long) = NativeCallResult(0, longArrayOf(7, 8, 1))
        override fun semanticNode(snapshot: Long, index: Int): NativeCallResult<NativeSemanticNode> =
            if (failNode) NativeCallResult(4, null) else NativeCallResult(0,
                NativeSemanticNode(0xffff_ffffL, -1, 0, role, 0, 0, 0, 1,
                    10f, 20f, 30f, 40f, "Continue", "", "Next step"))
        override fun freeSemantics(snapshot: Long): Int { freed += snapshot; return 0 }
        override fun validateSemantics(player: Long, snapshot: Long) = 0
        override fun queueSemanticAction(player: Long, snapshot: Long, nodeId: Long, action: Int) = 0
    }

    @Test fun `native input geometry is occurrence and revision scoped`() {
        val native = RecordingNative().apply { role = NativeSemanticRole.TEXT_FIELD }
        val snapshot = NuxieSemanticSnapshot.capture(10, native)
        assertEquals(10f, snapshot.textInputGeometry(10, 0xffff_ffffL, "editable")!!.worldTransform.tx)
        native.fieldStatus = 3
        assertNull(snapshot.textInputGeometry(10, 0xffff_ffffL, "editable"))
        native.fieldStatus = 9
        assertEquals(9, assertThrows(NuxieRuntimeCallException::class.java) {
            snapshot.textInputGeometry(10, 0xffff_ffffL, "editable")
        }.status)
        native.fieldStatus = 0
        native.geometryRevision = 8
        assertThrows(IllegalStateException::class.java) { snapshot.textInputGeometry(10, 0xffff_ffffL, "editable") }
        val calls = native.fieldCalls
        assertThrows(IllegalStateException::class.java) { snapshot.textInputGeometry(10, 123, "editable") }
        snapshot.close()
        assertThrows(IllegalStateException::class.java) { snapshot.textInputGeometry(10, 0xffff_ffffL, "editable") }
        assertEquals(calls, native.fieldCalls)
    }

    @Test fun `field bytes use captured ownership without entering semantic text`() {
        val native = RecordingNative().apply { role = NativeSemanticRole.TEXT_FIELD }
        val snapshot = NuxieSemanticSnapshot.capture(10, native)
        assertTrue("Occurrence read must retain the value", snapshot.readFieldString(10, 0xffff_ffffL, "editable").decodeToString() == "private 😀")
        assertEquals("", snapshot.tree.nodes.single().value)
        snapshot.close()
        val callsBeforeClose = native.fieldCalls
        assertThrows(IllegalStateException::class.java) { snapshot.readFieldString(10, 0xffff_ffffL, "editable") }
        assertEquals(callsBeforeClose, native.fieldCalls)
    }

    @Test fun `field access preserves native stale rejection without exposing values in errors`() {
        val native = RecordingNative().apply { role = NativeSemanticRole.TEXT_FIELD; fieldStatus = 9 }
        val snapshot = NuxieSemanticSnapshot.capture(10, native)
        val error = assertThrows(NuxieRuntimeCallException::class.java) {
            snapshot.readFieldString(10, 0xffff_ffffL, "editable")
        }
        assertEquals(9, error.status)
        assertFalse(error.message.orEmpty().contains("private"))
        snapshot.close()
    }

    @Test fun `field access rejects absent and non-field nodes before native calls`() {
        val native = RecordingNative()
        val snapshot = NuxieSemanticSnapshot.capture(10, native)
        for (id in listOf(123L, 0xffff_ffffL)) {
            assertThrows(IllegalStateException::class.java) { snapshot.readFieldString(10, id, "editable") }
        }
        assertEquals(0, native.fieldCalls)
        snapshot.close()
    }

    @Test fun `root parentId zero normalizes to minus one and propagates disabled state`() {
        val tree = NuxieSemanticTree(
            renderRevision = 1L,
            treeVersion = 1L,
            nodes = listOf(
                NativeSemanticNode(
                    id = 1L, parentId = 0, siblingIndex = 0,
                    role = NativeSemanticRole.GROUP, stateFlags = NativeSemanticState.DISABLED, traitFlags = 0,
                    headingLevel = 0, actions = 0,
                    minX = 0f, minY = 0f, maxX = 100f, maxY = 100f,
                    label = "", value = "", hint = "",
                ),
                NativeSemanticNode(
                    id = 2L, parentId = 1, siblingIndex = 0,
                    role = NativeSemanticRole.BUTTON, stateFlags = 0, traitFlags = 0,
                    headingLevel = 0, actions = NativeSemanticAction.TAP_BIT,
                    minX = 10f, minY = 10f, maxX = 90f, maxY = 50f,
                    label = "Submit", value = "", hint = "",
                ),
            ),
        )
        assertEquals(-1, tree.nodes[0].parentId)
        assertEquals(1, tree.nodes[1].parentId)
        assertTrue((tree.nodes[1].stateFlags and NativeSemanticState.DISABLED) != 0)
    }

    @Test fun `capture copies scroll regions and delegates reveal and scroll actions`() {
        val region = NativeSemanticScrollRegion(
            id = 0,
            parent = -1,
            minX = 0f,
            minY = 0f,
            maxX = 300f,
            maxY = 500f,
            canScroll = 1 shl 1,
            hasPosition = true,
            scrollX = 0f,
            scrollY = 20f,
            rangeX = 0f,
            rangeY = 600f,
        )
        val native = object : NuxieSemanticNative {
            override fun captureSemantics(player: Long) = NativeCallResult(0, 77L)
            override fun semanticInfo(snapshot: Long) = NativeCallResult(0, longArrayOf(3, 4, 1))
            override fun semanticNode(snapshot: Long, index: Int) = NativeCallResult(
                0,
                NativeSemanticNode(
                    id = 1L, parentId = 0, siblingIndex = 0,
                    role = NativeSemanticRole.BUTTON, stateFlags = 0, traitFlags = 0,
                    headingLevel = 0, actions = NativeSemanticAction.TAP_BIT,
                    minX = 10f, minY = 600f, maxX = 100f, maxY = 640f,
                    label = "Below", value = "", hint = "",
                    scrollRegion = 0,
                ),
            )
            override fun semanticScrollRegionCount(snapshot: Long) = NativeCallResult(0, 1)
            override fun semanticScrollRegion(snapshot: Long, index: Int) = NativeCallResult(0, region)
            override fun freeSemantics(snapshot: Long) = 0
            override fun revealSemanticNode(player: Long, snapshot: Long, nodeId: Long) = NativeCallResult(0, true)
            override fun scrollRegionBy(player: Long, snapshot: Long, region: Int, dx: Float, dy: Float) =
                NativeCallResult(0, true)
        }
        val snapshot = NuxieSemanticSnapshot.capture(10L, native)
        try {
            assertEquals(-1, snapshot.tree.nodes.single().parentId)
            assertEquals(0, snapshot.tree.nodes.single().scrollRegion)
            assertEquals(listOf(region), snapshot.tree.scrollRegions)
            assertEquals(NativeCallResult(0, true), snapshot.revealNode(10L, 1L))
            assertEquals(NativeCallResult(0, true), snapshot.scrollRegionBy(10L, 0, 0f, -100f))
        } finally {
            snapshot.close()
        }
    }
}
