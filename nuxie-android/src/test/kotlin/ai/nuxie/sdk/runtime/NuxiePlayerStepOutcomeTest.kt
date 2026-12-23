package ai.nuxie.sdk.runtime

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NuxiePlayerStepOutcomeTest {
    @Test
    fun `copies typed runtime events and host commands`() {
        val native = NativePlayerStepOutcome(
            keepGoing = true,
            pointerHits = intArrayOf(0, 2),
            events = arrayOf(
                NativeRuntimeEvent(
                    sourceViewModelInstanceId = 912L,
                    localIndex = 7,
                    coreType = 99,
                    name = "checkout",
                    url = "nuxie://checkout",
                    target = "self",
                    delay = 0.25f,
                    properties = arrayOf(
                        NativeRuntimeEventProperty("amount", 0, 12.5f, false, byteArrayOf(), 0, 0),
                        NativeRuntimeEventProperty("valid", 1, 0f, true, byteArrayOf(), 0, 0),
                        NativeRuntimeEventProperty("raw", 2, 0f, false, byteArrayOf(0xff.toByte()), 0, 0),
                        NativeRuntimeEventProperty("tint", 3, 0f, false, byteArrayOf(), 0x80402010.toInt(), 0),
                        NativeRuntimeEventProperty("state", 4, 0f, false, byteArrayOf(), 0, 3),
                        NativeRuntimeEventProperty("action", 5, 0f, false, byteArrayOf(), 0, 0),
                    ),
                ),
            ),
            hostCommands = arrayOf(
                NativeHostCommand(
                    name = "\$response_set",
                    value = NativeHostValue(
                        kind = 5,
                        boolValue = false,
                        numberValue = 0.0,
                        stringValue = "",
                        listValue = emptyArray(),
                        objectValue = arrayOf(
                            NativeHostField("field", nativeString("answer")),
                            NativeHostField(
                                "value",
                                NativeHostValue(
                                    kind = 4,
                                    boolValue = false,
                                    numberValue = 0.0,
                                    stringValue = "",
                                    listValue = arrayOf(nativeString("yes")),
                                    objectValue = emptyArray(),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )

        val outcome = native.toPlayerStepOutcome()

        assertTrue(outcome.keepGoing)
        assertEquals(listOf(NuxiePlayerPointerHit.NONE, NuxiePlayerPointerHit.HIT_OPAQUE), outcome.pointerHits)
        val event = outcome.events.single()
        assertEquals(912L, event.sourceViewModelInstanceId)
        assertEquals(7, event.localIndex)
        assertEquals(NuxieRuntimeEventPropertyValue.Number(12.5f), event.properties[0].value)
        assertEquals(NuxieRuntimeEventPropertyValue.Bool(true), event.properties[1].value)
        assertArrayEquals(
            byteArrayOf(0xff.toByte()),
            (event.properties[2].value as NuxieRuntimeEventPropertyValue.Bytes).value,
        )
        assertEquals(NuxieRuntimeEventPropertyValue.Color(0x80402010.toInt()), event.properties[3].value)
        assertEquals(NuxieRuntimeEventPropertyValue.Enum(3uL), event.properties[4].value)
        assertEquals(NuxieRuntimeEventPropertyValue.Trigger, event.properties[5].value)
        assertEquals("\$response_set", outcome.hostCommands.single().name)
        val hostPayload = outcome.hostCommands.single().value as NuxieHostValue.Object
        assertEquals("field", hostPayload.fields[0].key)
        assertEquals(NuxieHostValue.String("answer"), hostPayload.fields[0].value)
        assertEquals(
            NuxieHostValue.List(listOf(NuxieHostValue.String("yes"))),
            hostPayload.fields[1].value,
        )
    }

    private fun nativeString(value: String) = NativeHostValue(
        kind = 3,
        boolValue = false,
        numberValue = 0.0,
        stringValue = value,
        listValue = emptyArray(),
        objectValue = emptyArray(),
    )
}
