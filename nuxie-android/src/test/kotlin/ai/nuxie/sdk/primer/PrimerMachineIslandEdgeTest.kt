package ai.nuxie.sdk.primer

import ai.nuxie.sdk.runtime.NUX_PLAYER_PRESS_SLIDE
import ai.nuxie.sdk.runtime.NUX_SCENE_COMMAND_OBJECT_ID
import ai.nuxie.sdk.runtime.NativeCallResult
import ai.nuxie.sdk.runtime.NativeFocusInput
import ai.nuxie.sdk.runtime.NativeMachineDrawnField
import ai.nuxie.sdk.runtime.NativeMachineIsland
import ai.nuxie.sdk.runtime.NativeMachineIslandOption
import ai.nuxie.sdk.runtime.NativeMachineIslandState
import ai.nuxie.sdk.runtime.NativeMachinePresented
import ai.nuxie.sdk.runtime.NativeMachineSceneAsset
import ai.nuxie.sdk.runtime.NativeMachineSceneObject
import ai.nuxie.sdk.runtime.NativePlayerInput
import ai.nuxie.sdk.runtime.NativePlayerPointer
import ai.nuxie.sdk.runtime.NativePlayerPress
import ai.nuxie.sdk.runtime.NativePlayerStepOutcome
import ai.nuxie.sdk.runtime.NativePlayerTextEdit
import ai.nuxie.sdk.runtime.NativeSemanticNode
import ai.nuxie.sdk.runtime.NativeSemanticRole
import ai.nuxie.sdk.runtime.NuxieFocusState
import ai.nuxie.sdk.runtime.NuxieIslandFrame
import ai.nuxie.sdk.runtime.NuxiePlayerPointerEvent
import ai.nuxie.sdk.runtime.NuxiePlayerPointerKind
import ai.nuxie.sdk.runtime.NuxiePlayerTextEdit
import ai.nuxie.sdk.runtime.NuxieRuntime
import ai.nuxie.sdk.runtime.NuxieSceneObject
import ai.nuxie.sdk.runtime.NuxieTextFieldLook
import ai.nuxie.sdk.runtime.NuxieTextFieldObjects
import ai.nuxie.sdk.runtime.NuxieTextInputRect
import ai.nuxie.sdk.runtime.NuxieTextInputState
import ai.nuxie.sdk.runtime.NuxieTypedRuntimeNative
import ai.nuxie.sdk.runtime.PRIMER_MACHINE_ASSET_PLATFORM_FONT
import ai.nuxie.sdk.runtime.PRIMER_MACHINE_ISLAND_CONTROL_BUTTON
import ai.nuxie.sdk.runtime.PRIMER_MACHINE_ISLAND_CONTROL_SELECT
import ai.nuxie.sdk.runtime.PRIMER_MACHINE_NOT_AN_ISLAND
import ai.nuxie.sdk.runtime.PRIMER_MACHINE_UNKNOWN_INSTANCE
import ai.nuxie.sdk.runtime.PrimerMachineIsland
import ai.nuxie.sdk.runtime.PrimerMachineIslandControlKind
import ai.nuxie.sdk.runtime.PrimerMachineNativeSession
import ai.nuxie.sdk.runtime.RecordingMachineNativeApi
import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.RectF
import android.os.Looper
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class PrimerMachineIslandEdgeTest {

    private class FakeIslandRuntimeNative : NuxieTypedRuntimeNative {
        override val isAvailable: Boolean = true
        var trustPointerTimesCalls = 0
        var islandFramesResult: List<NuxieIslandFrame> = emptyList()
        var islandFramesByBox: MutableMap<NuxieSceneObject, NuxieIslandFrame> = LinkedHashMap()
        var textFieldsResult: List<NuxieTextFieldLook> = emptyList()
        var textFieldsByField: MutableMap<NuxieSceneObject, NuxieTextFieldLook> = LinkedHashMap()
        var sceneTextByObject: MutableMap<NuxieSceneObject, String> = LinkedHashMap()
        var nextTakenPointers: IntArray = intArrayOf()
        var nextPresses: Array<NativePlayerPress> = emptyArray()
        var textInputStateByObject: MutableMap<NuxieSceneObject, NuxieTextInputState> = LinkedHashMap()
        var caretRectByObject: MutableMap<NuxieSceneObject, NuxieTextInputRect> = LinkedHashMap()
        var selectionRectsByObject: MutableMap<NuxieSceneObject, List<NuxieTextInputRect>> = LinkedHashMap()
        val recordedTextEdits = mutableListOf<List<NativePlayerTextEdit>>()
        val recordedFocusInputs = mutableListOf<List<NativeFocusInput>>()
        val recordedNaturalSizes = mutableListOf<Triple<NuxieSceneObject, Float?, Float?>>()
        var semanticNodes: List<NativeSemanticNode> = emptyList()
        var semanticNodeIdByObject: MutableMap<NuxieSceneObject, Long> = LinkedHashMap()

        override fun newEmptyFile(rendererHandle: Long, width: Float, height: Float): Long = 100L
        override fun registerFileFont(fileHandle: Long, name: String, bytes: ByteArray): Int = 0
        override fun freeFile(handle: Long) = Unit
        override fun newDefaultArtboard(fileHandle: Long): Long = 200L
        override fun newArtboardAt(fileHandle: Long, index: Int): Long = 200L
        override fun freeArtboard(handle: Long) = Unit
        override fun newDefaultPlayer(artboardHandle: Long): Long = 300L
        override fun freePlayer(handle: Long) = Unit
        override fun playerKind(playerHandle: Long): NativeCallResult<Int> = NativeCallResult(0, 1)
        override fun playerFocusState(playerHandle: Long): NativeCallResult<NuxieFocusState> =
            NativeCallResult(0, NuxieFocusState(hasFocus = false, expectsKeyboardInput = false))
        override fun setPlayerLayoutSize(playerHandle: Long, width: Float, height: Float): Int = 0
        override fun enableSemantics(player: Long): Int = 0
        override fun playerTrustPointerTimes(playerHandle: Long): Int {
            trustPointerTimesCalls++
            return 0
        }

        override fun stepPlayer(
            playerHandle: Long,
            inputs: List<NativePlayerInput>,
            pointers: List<NativePlayerPointer>,
            elapsedSeconds: Float,
            correlationId: Long,
            textRunNames: List<String>,
            focusInputs: List<NativeFocusInput>,
        ): NativeCallResult<NativePlayerStepOutcome> = stepPlayer(
            playerHandle, inputs, pointers, elapsedSeconds, correlationId, textRunNames, focusInputs, emptyList(),
        )

        override fun stepPlayer(
            playerHandle: Long,
            inputs: List<NativePlayerInput>,
            pointers: List<NativePlayerPointer>,
            elapsedSeconds: Float,
            correlationId: Long,
            textRunNames: List<String>,
            focusInputs: List<NativeFocusInput>,
            textEdits: List<NativePlayerTextEdit>,
        ): NativeCallResult<NativePlayerStepOutcome> {
            if (focusInputs.isNotEmpty()) recordedFocusInputs.add(focusInputs)
            if (textEdits.isNotEmpty()) recordedTextEdits.add(textEdits)
            val taken = nextTakenPointers
            nextTakenPointers = intArrayOf()
            val presses = nextPresses
            nextPresses = emptyArray()
            return NativeCallResult(
                0,
                NativePlayerStepOutcome(
                    keepGoing = false,
                    pointerHits = IntArray(pointers.size),
                    events = emptyArray(),
                    hostCommands = emptyArray(),
                    viewModelChanges = emptyArray(),
                    presses = presses,
                    takenPointers = taken,
                ),
            )
        }

        override fun playerIslandFrames(
            playerHandle: Long,
            boxes: List<NuxieSceneObject>,
        ): NativeCallResult<List<NuxieIslandFrame>> {
            if (islandFramesByBox.isNotEmpty()) {
                return NativeCallResult(0, boxes.mapNotNull { islandFramesByBox[it] })
            }
            return NativeCallResult(0, islandFramesResult)
        }

        override fun playerTextFields(
            playerHandle: Long,
            fields: List<NuxieTextFieldObjects>,
        ): NativeCallResult<List<NuxieTextFieldLook>> {
            if (textFieldsByField.isNotEmpty()) {
                return NativeCallResult(0, fields.mapNotNull { textFieldsByField[it.field] })
            }
            return NativeCallResult(0, textFieldsResult)
        }

        override fun playerIslandNaturalSizeSet(
            playerHandle: Long,
            sceneObject: NuxieSceneObject,
            hasSize: Boolean,
            width: Float,
            height: Float,
        ): Int {
            recordedNaturalSizes.add(Triple(sceneObject, if (hasSize) width else null, if (hasSize) height else null))
            return 0
        }

        override fun playerTextInputState(
            playerHandle: Long,
            sceneObject: NuxieSceneObject,
        ): NativeCallResult<NuxieTextInputState> {
            val state = textInputStateByObject[sceneObject] ?: return NativeCallResult(3, null)
            return NativeCallResult(0, state)
        }

        override fun playerTextInputCaretRect(
            playerHandle: Long,
            sceneObject: NuxieSceneObject,
            utf16Offset: Int,
        ): NativeCallResult<NuxieTextInputRect> {
            val rect = caretRectByObject[sceneObject] ?: return NativeCallResult(3, null)
            return NativeCallResult(0, rect)
        }

        override fun playerTextInputSelectionRects(
            playerHandle: Long,
            sceneObject: NuxieSceneObject,
            startUtf16: Int,
            endUtf16: Int,
        ): NativeCallResult<List<NuxieTextInputRect>> {
            val rects = selectionRectsByObject[sceneObject] ?: return NativeCallResult(3, emptyList())
            return NativeCallResult(0, rects)
        }

        override fun playerSceneTextCopy(
            playerHandle: Long,
            sceneObject: NuxieSceneObject,
        ): NativeCallResult<String> = NativeCallResult(0, sceneTextByObject[sceneObject] ?: "")

        override fun captureSemantics(player: Long): NativeCallResult<Long> =
            if (semanticNodes.isNotEmpty()) NativeCallResult(0, 900L) else NativeCallResult(3, null)

        override fun semanticInfo(snapshot: Long): NativeCallResult<LongArray> =
            NativeCallResult(0, longArrayOf(1L, 1L, semanticNodes.size.toLong()))

        override fun semanticNode(snapshot: Long, index: Int): NativeCallResult<NativeSemanticNode> =
            NativeCallResult(0, semanticNodes[index])

        override fun semanticNodeForObject(
            player: Long,
            snapshot: Long,
            sceneObject: NuxieSceneObject,
        ): NativeCallResult<Long> {
            val id = semanticNodeIdByObject[sceneObject] ?: return NativeCallResult(3, null)
            return NativeCallResult(0, id)
        }

        override fun freeSemantics(snapshot: Long): Int = 0
    }

    private fun makeIslandRead(
        shown: PrimerMachineShown = PrimerMachineShown(1L, 1L),
        boxCreatedId: Long = 100L,
        fieldCreatedId: Long = 101L,
        focus: PrimerMachineFieldFocus = PrimerMachineFieldFocus.OPEN,
        boxRectDp: RectF = RectF(20f, 100f, 220f, 150f),
        text: String = "hello world",
        placeholder: String? = "Enter text",
        kind: PrimerMachineFieldKind = PrimerMachineFieldKind.TEXT,
        obscured: Boolean = false,
        placeable: Boolean = true,
        visible: Boolean = true,
        semanticNodeId: Long? = null,
        semanticLabel: String? = null,
    ): PrimerMachineIslandRead {
        val boxObj = NuxieSceneObject(
            objectKind = NUX_SCENE_COMMAND_OBJECT_ID,
            localId = 0L,
            createdId = boxCreatedId,
        )
        val fieldObj = NuxieSceneObject(
            objectKind = NUX_SCENE_COMMAND_OBJECT_ID,
            localId = 0L,
            createdId = fieldCreatedId,
        )
        return PrimerMachineIslandRead(
            shown = shown,
            focus = focus,
            island = PrimerMachineIsland(
                box = boxObj,
                field = fieldObj,
                placeholder = null,
                kind = kind,
            ),
            frame = NuxieIslandFrame(
                renderRevision = 1L,
                worldTransform = floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f),
                frameMinX = boxRectDp.left,
                frameMinY = boxRectDp.top,
                frameMaxX = boxRectDp.right,
                frameMaxY = boxRectDp.bottom,
                contentMinX = boxRectDp.left + 8f,
                contentMinY = boxRectDp.top + 4f,
                contentMaxX = boxRectDp.right - 8f,
                contentMaxY = boxRectDp.bottom - 4f,
                visible = visible,
                opacity = 1f,
                placeable = placeable,
            ),
            look = NuxieTextFieldLook(
                renderRevision = 1L,
                fontAsset = null,
                fontFromHost = true,
                fontSize = 16f,
                weight = 400f,
                letterSpacing = 0f,
                color = Color.BLACK,
                placeholderColor = Color.GRAY,
                align = 0,
                obscured = obscured,
                maxCharacters = 0,
                disabled = false,
                valueLength = text.length.toLong(),
                placeholderLength = (placeholder?.length ?: 0).toLong(),
            ),
            text = text,
            placeholder = placeholder,
            semanticNodeId = semanticNodeId,
            semanticLabel = semanticLabel,
        )
    }

    @Test
    fun edgeReadsIslandsTrustsPointerTimesAndDeliversControlTurns() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val nativeApi = RecordingMachineNativeApi()
        val runtimeNative = FakeIslandRuntimeNative()
        val pageShown = PrimerMachineShown(1L, 10L)
        val rowShown = PrimerMachineShown(1L, 11L)

        nativeApi.presentedResult = arrayOf(
            NativeMachinePresented(
                journey = 1L,
                instance = 10L,
                route = "form",
                presentation = 2,
                detents = emptyArray(),
                swipePolicyKind = 0,
                swipeControl = null,
                swipeDownWould = 0,
                swipeBackWould = 0,
                pageJourney = 1L,
                pageInstance = 10L,
            ),
        )
        nativeApi.sceneAssetsResult = arrayOf(
            NativeMachineSceneAsset(PRIMER_MACHINE_ASSET_PLATFORM_FONT, null),
        )

        val boxNative = NativeMachineSceneObject(
            objectKind = NUX_SCENE_COMMAND_OBJECT_ID,
            localId = 0L,
            createdId = 500L,
            pathArtboards = intArrayOf(),
            pathLocals = longArrayOf(),
            rowKeyArtboards = intArrayOf(),
            rowKeyHosts = longArrayOf(),
            rowKeyBytes = emptyArray(),
        )
        nativeApi.sceneIslandsByInstance[pageShown] = arrayOf(
            NativeMachineIsland(
                box = boxNative,
                field = 0,
                hasPlaceholder = true,
                placeholder = 0,
                kind = 1, // EMAIL
                fieldCreatedId = 501L,
                placeholderCreatedId = 502L,
            ),
        )

        val boxObj = NuxieSceneObject(NUX_SCENE_COMMAND_OBJECT_ID, 0L, 500L)
        val fieldObj = NuxieSceneObject(NUX_SCENE_COMMAND_OBJECT_ID, 0L, 501L)
        val phObj = NuxieSceneObject(NUX_SCENE_COMMAND_OBJECT_ID, 0L, 502L)
        runtimeNative.islandFramesResult = listOf(
            NuxieIslandFrame(
                renderRevision = 1L,
                worldTransform = floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f),
                frameMinX = 10f,
                frameMinY = 20f,
                frameMaxX = 210f,
                frameMaxY = 64f,
                contentMinX = 18f,
                contentMinY = 24f,
                contentMaxX = 202f,
                contentMaxY = 60f,
                visible = true,
                opacity = 1f,
                placeable = true,
            ),
        )
        runtimeNative.textFieldsResult = listOf(
            NuxieTextFieldLook(
                renderRevision = 1L,
                fontAsset = 0,
                fontFromHost = false,
                fontSize = 16f,
                weight = 500f,
                letterSpacing = 0f,
                color = Color.BLACK,
                placeholderColor = Color.GRAY,
                align = 0,
                obscured = false,
                maxCharacters = 64,
                disabled = false,
                valueLength = 12L,
                placeholderLength = 5L,
            ),
        )
        runtimeNative.sceneTextByObject[fieldObj] = "a@example.co"
        runtimeNative.sceneTextByObject[phObj] = "Email"
        runtimeNative.semanticNodes = listOf(
            NativeSemanticNode(
                id = 77L,
                parentId = -1,
                siblingIndex = 0,
                role = NativeSemanticRole.TEXT_FIELD,
                stateFlags = 0,
                traitFlags = 0,
                headingLevel = 0,
                actions = 1,
                minX = 10f,
                minY = 20f,
                maxX = 210f,
                maxY = 64f,
                label = "Work email",
                value = "",
                hint = "",
            ),
        )
        runtimeNative.semanticNodeIdByObject[boxObj] = 77L
        runtimeNative.nextTakenPointers = intArrayOf(3)

        val frames = mutableListOf<Pair<PrimerMachineShown, PrimerMachinePageFrame>>()
        val session = PrimerMachineNativeSession.open(byteArrayOf(1), byteArrayOf(2), nativeApi)
        val edge = PrimerMachineEdge(
            session = session,
            store = object : PrimerMachineStore {
                override fun perform(call: PrimerMachineCall): Deferred<PrimerMachineReply> =
                    CompletableDeferred(PrimerMachineReply.Answer(emptyList()))
            },
            byteSource = object : PrimerMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
            },
            keepDisk = { true },
            tracked = {},
            serverCall = {},
            onReport = {},
            runtime = NuxieRuntime(runtimeNative),
            platformFontBytes = { byteArrayOf(1, 2, 3, 4) },
            onPageFrame = { shown, frame -> frames.add(shown to frame) },
            dispatcher = dispatcher,
            presenterDispatcher = dispatcher,
            workDispatcher = dispatcher,
        )

        edge.start("open", emptyMap(), nowMillis = 1_000L)
        assertEquals(1, runtimeNative.trustPointerTimesCalls)

        edge.queuePointers(
            pageShown,
            listOf(
                NuxiePlayerPointerEvent(NuxiePlayerPointerKind.DOWN, 50f, 40f, 3, 0f),
                NuxiePlayerPointerEvent(NuxiePlayerPointerKind.UP, 50f, 40f, 3, 0.05f),
            ),
        )
        edge.renderFrame(nowMillis = 1_050L, elapsedSeconds = 0.016, monotonicSeconds = 1.05)

        assertEquals(1, frames.size)
        val (emittedShown, frame) = frames.single()
        assertEquals(pageShown, emittedShown)
        assertTrue(frame.placed)
        assertTrue(frame.touchesForwarded)
        assertEquals(listOf(3), frame.takenPointers)
        assertTrue(frame.covered.isEmpty())
        assertEquals(1, frame.islands.size)
        val read = frame.islands.single()
        assertEquals(PrimerMachineFieldFocus.OPEN, read.focus)
        assertEquals(PrimerMachineFieldKind.EMAIL, read.island.kind)
        assertEquals("a@example.co", read.text)
        assertEquals("Email", read.placeholder)
        assertEquals(77L, read.semanticNodeId)
        assertEquals("Work email", read.semanticLabel)
        assertNotNull(read.typeface)

        // Control edit routes through session.sceneControl cleanly while pageShown is editable.
        val did = edge.control(pageShown, fieldObj, PrimerMachineControlEvent.CHANGE, "new@example.co", 1_075L)
        assertEquals(PrimerMachineControlDid.DELIVERED, did)
        assertEquals("new@example.co", nativeApi.lastControlText)

        // When an in-page row is mounted over pageShown, pageShown is marked covered, yet
        // blur-committed IME edits targeting the still-shown page continue to deliver cleanly.
        nativeApi.presentedResult = arrayOf(
            NativeMachinePresented(1L, 10L, "form", 2, emptyArray(), 0, null, 0, 0, 1L, 10L),
            NativeMachinePresented(1L, 11L, "modal", 3, emptyArray(), 0, null, 0, 0, 1L, 10L),
        )
        nativeApi.sceneIslandsByInstance[pageShown] = emptyArray()
        nativeApi.sceneIslandsByInstance[rowShown] = emptyArray()
        edge.stepPage(pageShown, nowMillis = 1_100L)
        assertTrue(pageShown in frames.last().second.covered)

        val deliveredCovered = edge.control(pageShown, fieldObj, PrimerMachineControlEvent.CHANGE, "blur-committed@example.co", 1_150L)
        assertEquals(PrimerMachineControlDid.DELIVERED, deliveredCovered)
        assertEquals("blur-committed@example.co", nativeApi.lastControlText)
        val deliveredTopRow = edge.control(rowShown, fieldObj, PrimerMachineControlEvent.CHANGE, "modal@example.co", 1_200L)
        assertEquals(PrimerMachineControlDid.DELIVERED, deliveredTopRow)
        assertEquals("modal@example.co", nativeApi.lastControlText)

        edge.close()
        session.close()
    }

    @Test
    fun surfaceTapRecognitionHoldsPointerIdUntilReleasedWithoutSwallowingTouches() {
        val context = RuntimeEnvironment.getApplication()
        val shown = PrimerMachineShown(1L, 1L)
        val forwardedBatches = mutableListOf<List<NuxiePlayerPointerEvent>>()
        val taps = mutableListOf<Triple<Int, Float, Float>>()
        val surface = AndroidPrimerPageSurfaceView(
            context = context,
            shown = shown,
            onSurfaceAvailable = { _, _, _, _, _ -> },
            onSurfaceSizeChanged = { _, _, _, _ -> },
            onSurfaceDestroyed = {},
            onPointers = { _, pointers -> forwardedBatches.add(pointers) },
        )
        surface.takesTap = { _, _ -> true }
        surface.onTap = { pid, x, y -> taps.add(Triple(pid, x, y)) }

        // First tap: pointer ID 1 allocated and held until released.
        val down1 = MotionEvent.obtain(100L, 100L, MotionEvent.ACTION_DOWN, 50f, 60f, 0)
        val up1 = MotionEvent.obtain(100L, 140L, MotionEvent.ACTION_UP, 51f, 61f, 0)
        assertTrue(surface.onTouchEvent(down1))
        assertTrue(surface.onTouchEvent(up1))
        down1.recycle(); up1.recycle()

        assertEquals(2, forwardedBatches.size)
        val firstId = forwardedBatches[0].single().pointerId
        assertEquals(firstId, forwardedBatches[1].single().pointerId)
        assertEquals(listOf(Triple(firstId, 51f, 61f)), taps)
        assertEquals(1, surface.heldLiftedPointerCount())

        // Second tap BEFORE first is released gets a DIFFERENT engine pointer ID!
        val down2 = MotionEvent.obtain(200L, 200L, MotionEvent.ACTION_DOWN, 50f, 60f, 0)
        val up2 = MotionEvent.obtain(200L, 230L, MotionEvent.ACTION_UP, 50f, 60f, 0)
        assertTrue(surface.onTouchEvent(down2))
        assertTrue(surface.onTouchEvent(up2))
        down2.recycle(); up2.recycle()

        val secondId = forwardedBatches[2].single().pointerId
        assertNotEquals(firstId, secondId)
        assertEquals(2, surface.heldLiftedPointerCount())

        // Releasing first & second frees both pointer IDs.
        surface.released(
            listOf(
                PrimerMachinePointerEvent(firstId, PrimerMachinePointerKind.UP),
                PrimerMachinePointerEvent(secondId, PrimerMachinePointerKind.UP),
            ),
        )
        assertEquals(0, surface.heldLiftedPointerCount())
    }

    @Test
    fun keyboardRiseTranslatesPageUpBy12DpClearanceAndRestoresOnDismiss() {
        val context = RuntimeEnvironment.getApplication()
        assertEquals(0f, AndroidPrimerPageView.computeKeyboardRisePx(300f, 500f, density = 2f), 0.01f)
        // bottom=490 + 12*2(24) - keyboardTop=500 = 14px
        assertEquals(14f, AndroidPrimerPageView.computeKeyboardRisePx(490f, 500f, density = 2f), 0.01f)
        // bottom=600 + 24 - 500 = 124px
        assertEquals(124f, AndroidPrimerPageView.computeKeyboardRisePx(600f, 500f, density = 2f), 0.01f)

        val shown = PrimerMachineShown(1L, 1L)
        val pageView = AndroidPrimerPageView(
            context = context,
            presented = PrimerMachinePresented(shown, "form", PrimerMachinePresentation.COVER),
            initialAssets = PrimerMachineAssets.Ready,
        ).apply {
            reachable = true
            measure(
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
            )
            layout(0, 0, 400, 800)
        }
        val density = context.resources.displayMetrics.density
        val read = makeIslandRead(
            shown = shown,
            boxRectDp = RectF(20f, 500f / density, 220f, 560f / density),
        )
        pageView.placeFields(listOf(read))
        val id = PrimerMachineIslandId(shown, read.island.box.islandObjectKey())
        val field = pageView.fieldFor(id)!!
        assertTrue(field.focusAt())

        // Keyboard occupies bottom 300px -> keyboardTop = 500px; box bottom = 560px -> rise = 60 + 12*density
        pageView.onKeyboardInsetChanged(300)
        val expectedRise = 60f + 12f * density
        assertEquals(expectedRise, pageView.currentKeyboardRisePx, 0.5f)
        assertEquals(-expectedRise, pageView.contentContainer.translationY, 0.5f)

        // Dismiss keyboard -> page returns to resting position (0).
        pageView.onKeyboardInsetChanged(0)
        assertEquals(0f, pageView.currentKeyboardRisePx, 0.01f)
        assertEquals(0f, pageView.contentContainer.translationY, 0.01f)
    }

    @Test
    fun sheetDetentRaisesForTypingKeepsUpAcrossFieldSwitchAndRespectsUserDrag() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val maxHeight = activity.resources.displayMetrics.heightPixels
        val mediumHeight = AndroidPrimerSegmentDialog.resolveDetentHeightPx(
            listOf(PrimerMachineDetent.Medium, PrimerMachineDetent.Large),
            maxHeight,
            activity.resources.displayMetrics.density,
        )
        val largeHeight = AndroidPrimerSegmentDialog.resolveTallestDetentHeightPx(
            listOf(PrimerMachineDetent.Medium, PrimerMachineDetent.Large),
            maxHeight,
            activity.resources.displayMetrics.density,
        )
        assertTrue(largeHeight > mediumHeight)

        val shown = PrimerMachineShown(1L, 5L)
        val presented = PrimerMachinePresented(
            shown = shown,
            route = "sheet",
            presentation = PrimerMachinePresentation.SHEET,
            detents = listOf(PrimerMachineDetent.Medium, PrimerMachineDetent.Large),
            swipeDown = PrimerMachineSwipeWould.CLOSES,
        )
        val pageView = AndroidPrimerPageView(activity, presented, PrimerMachineAssets.Ready)
        val dialog = AndroidPrimerSegmentDialog(
            hostActivity = activity,
            segmentId = shown,
            initialPages = listOf(pageView),
            callbacks = object : AndroidPrimerSegmentCallbacks {
                override fun onSwipeBegan(segmentId: PrimerMachineShown) = Unit
                override fun onSwipeEnded(segmentId: PrimerMachineShown, completed: Boolean) = Unit
                override fun onSwipeRefused(segmentId: PrimerMachineShown) = Unit
                override fun onEdgeSwipeBegan(page: PrimerMachineShown) = Unit
                override fun onEdgeSwipeEnded(page: PrimerMachineShown, completed: Boolean) = Unit
                override fun onEdgeSwipeRefused(page: PrimerMachineShown) = Unit
                override fun onRefreshTapped() = Unit
                override fun onExitTapped() = Unit
                override fun onEnvironmentChanged() = Unit
            },
        )
        dialog.show()
        assertEquals(mediumHeight, dialog.currentWindowHeightPx)
        assertFalse(dialog.isRaisedForTyping)

        // Typing starts -> expands to tallest detent.
        dialog.raiseForTyping()
        assertTrue(dialog.isRaisedForTyping)
        assertEquals(largeHeight, dialog.currentWindowHeightPx)

        // Switching from field A to field B cancels restore before the looper runs.
        dialog.typingEnded()
        dialog.raiseForTyping()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(dialog.isRaisedForTyping)
        assertEquals(largeHeight, dialog.currentWindowHeightPx)

        // Typing ends -> restores to medium detent on next looper turn.
        dialog.typingEnded()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(dialog.isRaisedForTyping)
        assertEquals(mediumHeight, dialog.currentWindowHeightPx)

        // User drags sheet during typing -> typingEnded must NOT snap it back.
        dialog.raiseForTyping()
        assertEquals(largeHeight, dialog.currentWindowHeightPx)
        dialog.personMovedTheSheet()
        dialog.typingEnded()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(dialog.isRaisedForTyping)
        assertEquals(largeHeight, dialog.currentWindowHeightPx)

        dialog.dismissProgrammatically()
        controller.destroy()
    }

    @Test
    fun owedFocusRecoversAfterDialogCoverAndInPageRowCoverAndClearsWhenRemoved() {
        val context = RuntimeEnvironment.getApplication()
        val shown = PrimerMachineShown(1L, 1L)
        val pageView = AndroidPrimerPageView(
            context = context,
            presented = PrimerMachinePresented(shown, "form", PrimerMachinePresentation.COVER),
            initialAssets = PrimerMachineAssets.Ready,
        ).apply {
            reachable = true
            measure(
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
            )
            layout(0, 0, 400, 800)
        }
        val read = makeIslandRead(shown = shown, boxCreatedId = 42L, fieldCreatedId = 43L)
        val islandId = PrimerMachineIslandId(shown, read.island.box.islandObjectKey())
        pageView.placeFields(listOf(read))
        val field = pageView.fieldFor(islandId)!!
        assertTrue(field.focusAt())
        assertTrue(field.isFocused)

        // Case 1: Covered by another dialog segment -> reachable=false blurs & records owedFocus.
        pageView.reachable = false
        assertFalse(field.isFocused)
        assertEquals(islandId, pageView.owedFocusIslandId)

        // Dialog dismisses -> reachable=true restores focus automatically!
        pageView.reachable = true
        assertTrue(field.isFocused)
        assertNull(pageView.owedFocusIslandId)

        // Case 2: Covered by an in-page row -> island disappears while shown in covered.
        pageView.placeFields(emptyList(), covered = setOf(shown))
        assertFalse(field.isFocused)
        assertEquals(islandId, pageView.owedFocusIslandId)

        // In-page row leaves -> island returns uncovered and regains focus!
        pageView.placeFields(listOf(read), covered = emptySet())
        val restoredField = pageView.fieldFor(islandId)!!
        assertTrue(restoredField.isFocused)
        assertNull(pageView.owedFocusIslandId)

        // Case 3: Covered by row, then island is removed once uncovered -> owedFocus cleared!
        pageView.placeFields(emptyList(), covered = setOf(shown))
        assertEquals(islandId, pageView.owedFocusIslandId)
        pageView.placeFields(emptyList(), covered = emptySet())
        assertNull(pageView.owedFocusIslandId)
    }

    @Test
    fun talkBackSemanticsAssociateLabelProtectPasswordAndBridgeScrollActions() {
        val context = RuntimeEnvironment.getApplication()
        val shown = PrimerMachineShown(1L, 1L)
        val focusEvents = mutableListOf<Pair<Long, Boolean>>()
        val scrollActions = mutableListOf<Pair<Long, Int>>()
        val pageView = AndroidPrimerPageView(
            context = context,
            presented = PrimerMachinePresented(shown, "login", PrimerMachinePresentation.COVER),
            initialAssets = PrimerMachineAssets.Ready,
        ).apply {
            reachable = true
            onAccessibilityFocusChanged = { id, focused -> focusEvents.add(id to focused) }
            onAccessibilityScroll = { id, action ->
                scrollActions.add(id to action)
                true
            }
            measure(
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
            )
            layout(0, 0, 400, 800)
        }
        val read = makeIslandRead(
            shown = shown,
            text = "super-secret",
            kind = PrimerMachineFieldKind.PASSWORD,
            obscured = true,
            semanticNodeId = 88L,
            semanticLabel = "Account password",
        )
        pageView.placeFields(listOf(read))
        val field = pageView.fieldFor(PrimerMachineIslandId(shown, read.island.box.islandObjectKey()))!!
        assertEquals(88L, field.semanticNodeId)
        assertEquals("Account password", field.contentDescription.toString())

        @Suppress("DEPRECATION")
        val info = AccessibilityNodeInfo.obtain()
        try {
            field.onInitializeAccessibilityNodeInfo(info)
            assertTrue(info.isPassword)
            assertFalse(info.contentDescription?.toString()?.contains("super-secret") == true)
        } finally {
            @Suppress("DEPRECATION")
            info.recycle()
        }

        assertTrue(field.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
        field.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
        assertEquals(listOf(88L to AccessibilityNodeInfo.ACTION_SCROLL_FORWARD), scrollActions)
        assertEquals(listOf(88L to true), focusEvents)
    }

    @Test
    fun doubleTapOnUnfocusedFieldFocusesAndSelectsWordUniv7536() {
        val context = RuntimeEnvironment.getApplication()
        var nowMillis = 1_000L
        val overlay = PrimerMachineIslandsView(context).apply {
            uptimeMillisProvider = { nowMillis }
            doubleTapTimeoutMillis = 300L
            doubleTapSlopPx = 50f
            touchSlopPx = 16f
            measure(
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
            )
            layout(0, 0, 400, 800)
        }
        val id = PrimerMachineIslandId(PrimerMachineShown(1L, 1L), "bio")
        val field = PrimerMachineIslandField(context, id) { _, done -> done() }
        field.write("hello world")
        val frame = PrimerMachineIslandFrame(
            visible = true,
            placeable = true,
            frame = RectF(10f, 10f, 310f, 70f),
            content = RectF(10f, 10f, 310f, 70f),
        )
        overlay.place(listOf(PrimerMachinePlacedIsland(id, field, frame)))
        overlay.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
        )
        overlay.layout(0, 0, 400, 800)

        // Tap 1 on unfocused field inside "hello" focuses it (compute x from paint metrics).
        val helloTapX = 10f + field.paint.measureText("he")
        overlay.tapped(pointerId = 1, x = helloTapX, y = 40f)
        overlay.heard(
            pointers = listOf(
                PrimerMachinePointerEvent(1, PrimerMachinePointerKind.DOWN),
                PrimerMachinePointerEvent(1, PrimerMachinePointerKind.UP),
            ),
            takenByScroll = emptyList(),
            placed = true,
            forwarded = true,
        )
        assertTrue(field.isFocused)
        assertEquals(field.selectionStart, field.selectionEnd)

        // Tap 2 arrives directly at the now-focused field within double-tap timeout & slop -> selects "hello"!
        nowMillis = 1_120L
        val down2 = MotionEvent.obtain(nowMillis, nowMillis, MotionEvent.ACTION_DOWN, helloTapX, 40f, 0)
        val up2 = MotionEvent.obtain(nowMillis, nowMillis + 20L, MotionEvent.ACTION_UP, helloTapX + 1f, 40f, 0)
        assertTrue(overlay.dispatchTouchEvent(down2))
        assertTrue(overlay.dispatchTouchEvent(up2))
        down2.recycle(); up2.recycle()

        assertEquals(0, field.selectionStart)
        assertEquals(5, field.selectionEnd)
        assertEquals("hello", field.text.substring(field.selectionStart, field.selectionEnd))

        // Blur, then double-tap inside "world" -> selects "world"!
        field.blur()
        assertFalse(field.isFocused)
        val worldTapX = 10f + field.paint.measureText("hello wo")
        nowMillis = 2_000L
        overlay.tapped(pointerId = 2, x = worldTapX, y = 40f)
        overlay.heard(
            pointers = listOf(
                PrimerMachinePointerEvent(2, PrimerMachinePointerKind.DOWN),
                PrimerMachinePointerEvent(2, PrimerMachinePointerKind.UP),
            ),
            takenByScroll = emptyList(),
            placed = true,
            forwarded = true,
        )
        assertTrue(field.isFocused)
        nowMillis = 2_100L
        val down3 = MotionEvent.obtain(nowMillis, nowMillis, MotionEvent.ACTION_DOWN, worldTapX, 40f, 0)
        val up3 = MotionEvent.obtain(nowMillis, nowMillis + 20L, MotionEvent.ACTION_UP, worldTapX, 40f, 0)
        assertTrue(overlay.dispatchTouchEvent(down3))
        assertTrue(overlay.dispatchTouchEvent(up3))
        down3.recycle(); up3.recycle()
        assertEquals(6, field.selectionStart)
        assertEquals(11, field.selectionEnd)
        assertEquals("world", field.text.substring(field.selectionStart, field.selectionEnd))

        // Word range helper sanity checks (including second word, boundary whitespace, and Unicode).
        assertEquals(0 to 5, PrimerMachineIslandField.wordRangeAt("hello world", 2))
        assertEquals(0 to 5, PrimerMachineIslandField.wordRangeAt("hello world", 5))
        assertEquals(6 to 11, PrimerMachineIslandField.wordRangeAt("hello world", 7))
        assertEquals(6 to 11, PrimerMachineIslandField.wordRangeAt("hello world", 11))
    }

    @Test
    fun islandUnplacedEmitsNonFatalDeduplicatedTrackThroughHostWithoutEndingUniv7301() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val capturedTracks = CopyOnWriteArrayList<PrimerTrack>()
        val trackService = object : PrimerTrackService {
            override suspend fun capture(track: PrimerTrack): Boolean {
                capturedTracks.add(track)
                return true
            }
        }
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val tempDir = Files.createTempDirectory("nux-unplaced-test").toFile()
        val segmentHost = AndroidPrimerSegmentHost(activity)
        val session = FakePrimerMachineSession(starts = setOf("go")).apply {
            askPayload = null
        }
        val pageShown = PrimerMachineShown(7L, 12L)
        val presented = PrimerMachinePresented(pageShown, "form", PrimerMachinePresentation.COVER)
        lateinit var presenter: PrimerMachineSheetPresenter

        val host = PrimerHost(
            sessionFactory = PrimerMachineSessionFactory { _, _ -> session },
            presenterFactory = PrimerRecordPresenterFactory { request ->
                presenter = PrimerMachineSheetPresenter(
                    segmentHost = segmentHost,
                    edgeBuilder = { s, onReport ->
                        object : PrimerMachinePresenterEdge {
                            override suspend fun start(event: String, values: Map<String, PrimerEventValue>, nowMillis: Long) {
                                onReport(PrimerMachineEdgeReport.Delivered(listOf(presented), emptyList()))
                            }
                            override suspend fun copy(bytes: ByteArray, nowMillis: Long) = Unit
                            override suspend fun wake(nowMillis: Long) = Unit
                            override suspend fun presence(here: Boolean, nowMillis: Long) = Unit
                            override suspend fun world(word: PrimerMachineWorldWord, nowMillis: Long) = Unit
                            override suspend fun environment(environment: PrimerMachineEnvironment, nowMillis: Long) = Unit
                            override suspend fun place(place: PrimerMachineScreenPlace, shown: PrimerMachineShown, nowMillis: Long) = Unit
                            override suspend fun swipe(gesture: PrimerMachineSwipeGesture, shown: PrimerMachineShown, nowMillis: Long) =
                                PrimerMachineSwipeDid.Dropped
                            override suspend fun navigate(address: String, nowMillis: Long) = false
                            override suspend fun refreshAssets() = Unit
                            override suspend fun hostFault(fault: PrimerMachineHostFault, nowMillis: Long) = Unit
                            override suspend fun <T> server(
                                nowMillis: Long,
                                admitted: () -> Boolean,
                                block: (PrimerMachineSession) -> T,
                            ): PrimerEdgeDelivery<T> = PrimerEdgeDelivery.Delivered(block(s))
                            override suspend fun close() = Unit
                        }
                    },
                    onIslandUnplaced = request.onIslandUnplaced,
                    mainDispatcher = dispatcher,
                    clockMillis = { 5_000L },
                )
                segmentHost.attach(presenter)
                presenter
            },
            actorDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            clockMillis = { 5_000L },
        )

        val planBytes = "plan".encodeToByteArray()
        val viewsBytes = "views".encodeToByteArray()
        val publication = samplePublication(
            experienceId = "exp_islands",
            planBytes = planBytes,
            viewsBytes = viewsBytes,
        )
        val httpTransport = FakeHttpAssetTransport().apply {
            register(publication, planBytes, viewsBytes)
        }
        val files = PrimerFiles(
            directory = File(tempDir, "files"),
            transport = httpTransport,
            ioDispatcher = dispatcher,
        )
        host.begin(
            PrimerExperienceServices(
                directory = tempDir,
                files = files,
                install = UUID.fromString("11111111-2222-3333-4444-555555555555"),
                tracks = trackService,
            ),
        )
        host.personIs(1L)
        host.profile(
            publications = listOf(publication),
            assetBase = URI("https://cdn.example.com/nux/"),
            person = 1L,
            admission = 1L,
        )
        advanceUntilIdle()
        host.offer(PrimerEvent("go", 5_000L, emptyMap(), person = 1L))
        advanceUntilIdle()

        assertEquals(PrimerRecordStatus.OPEN, presenter.status)
        assertTrue(presenter.screenClaim.showing)

        // Deliver two consecutive frames with the SAME unplaceable island carrying secret text.
        val unplaceableRead = makeIslandRead(
            shown = pageShown,
            boxCreatedId = 900L,
            fieldCreatedId = 901L,
            text = "TOP_SECRET_VALUE",
            placeable = false,
        )
        segmentHost.updatePageFrame(pageShown, PrimerMachinePageFrame(islands = listOf(unplaceableRead)))
        segmentHost.updatePageFrame(pageShown, PrimerMachinePageFrame(islands = listOf(unplaceableRead)))
        advanceUntilIdle()

        // Only ONE non-fatal `island.unplaced` track emitted, with zero field text,
        // and the Experience stays OPEN and showing (ends & dismisses nothing!).
        assertEquals(1, capturedTracks.size)
        val track = capturedTracks.single()
        assertEquals("island.unplaced", track.name)
        assertEquals("exp_islands", track.experienceId)
        assertFalse(track.properties.contains("TOP_SECRET_VALUE"))
        val props = Json.parseToJsonElement(track.properties).jsonObject
        assertEquals("island.unplaced", props["code"]?.jsonPrimitive?.content)
        assertEquals(7L, props["journey"]?.jsonPrimitive?.long)
        assertEquals(12L, props["instance"]?.jsonPrimitive?.long)
        assertEquals("c900", props["object_key"]?.jsonPrimitive?.content)
        assertEquals(PrimerRecordStatus.OPEN, presenter.status)
        assertTrue(presenter.screenClaim.showing)
        assertNotNull(segmentHost.segmentDialog(pageShown))

        host.end()
        advanceUntilIdle()
        controller.destroy()
        tempDir.deleteRecursively()
    }

    @Test
    fun islandsViewSupportsGenericPrimerMachineIslandViewAbstractionForWave3() {
        val context = RuntimeEnvironment.getApplication()
        val overlay = PrimerMachineIslandsView(context).apply {
            measure(
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
            )
            layout(0, 0, 400, 800)
        }
        val customView = View(context)
        var focused = false
        var lastInsets = intArrayOf(0, 0, 0, 0)
        val island = object : PrimerMachineIslandView {
            override val view: View = customView
            override val isFocusedIsland: Boolean get() = focused
            override val isInteractiveIsland: Boolean = true
            override fun setContentInsets(leftPx: Int, topPx: Int, rightPx: Int, bottomPx: Int) {
                lastInsets = intArrayOf(leftPx, topPx, rightPx, bottomPx)
            }
            override fun focusAt(caretOffset: Int?): Boolean {
                focused = true
                return true
            }
            override fun focusAtPoint(localX: Float, localY: Float): Boolean {
                focused = true
                return true
            }
            override fun blur() {
                focused = false
            }
        }
        val id = PrimerMachineIslandId(PrimerMachineShown(1L, 1L), "toggle")
        val frame = PrimerMachineIslandFrame(
            visible = true,
            placeable = true,
            frame = RectF(10f, 20f, 110f, 60f),
            content = RectF(14f, 22f, 106f, 58f),
        )
        overlay.place(listOf(PrimerMachinePlacedIsland(id, island, frame)))
        assertEquals(View.VISIBLE, customView.visibility)
        assertTrue(lastInsets.contentEquals(intArrayOf(4, 2, 4, 2)))
        assertSame(island, overlay.focusTargetIsland(50f, 40f))
        assertTrue(overlay.takesTap(50f, 40f))

        overlay.tapped(pointerId = 1, x = 50f, y = 40f)
        overlay.heard(
            pointers = listOf(
                PrimerMachinePointerEvent(1, PrimerMachinePointerKind.DOWN),
                PrimerMachinePointerEvent(1, PrimerMachinePointerKind.UP),
            ),
            takenByScroll = emptyList(),
            placed = true,
            forwarded = true,
        )
        assertTrue(focused)
        assertSame(island, overlay.focusedIsland)
    }

    @Test
    fun presenterOnIslandControlGuaranteesDoneRunsEvenWhenLaneIsStopped() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val segmentHost = object : PrimerMachineSegmentHost {
            override fun present(pages: List<PrimerMachinePresented>, over: PrimerMachineShown?, onResult: (PrimerMachineSegmentPresentResult) -> Unit) = Unit
            override fun setPages(segmentId: PrimerMachineShown, pages: List<PrimerMachinePresented>, onComplete: () -> Unit) = onComplete()
            override fun dismiss(segmentId: PrimerMachineShown, animated: Boolean, onComplete: () -> Unit) = onComplete()
        }
        val presenter = PrimerMachineSheetPresenter(
            segmentHost = segmentHost,
            edgeBuilder = { _, _ -> error("unused") },
            mainDispatcher = dispatcher,
        )
        presenter.end()
        advanceUntilIdle()

        var doneCalls = 0
        presenter.onIslandControl(
            shown = PrimerMachineShown(1L, 1L),
            field = NuxieSceneObject(NUX_SCENE_COMMAND_OBJECT_ID, 0L, 1L),
            control = PrimerMachineControl.Change("abc"),
            onDone = { doneCalls++ },
        )
        assertEquals(1, doneCalls)
    }

    @Test
    fun controlDropsStalePresentationAndNotAnIslandWithoutFaulting() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val pageShown = PrimerMachineShown(1L, 10L)
        val staleShown = PrimerMachineShown(1L, 99L)
        val fieldObj = NuxieSceneObject(NUX_SCENE_COMMAND_OBJECT_ID, 0L, 501L)
        val nativeApi = RecordingMachineNativeApi().apply {
            presentedResult = arrayOf(
                NativeMachinePresented(1L, 10L, "form", 2, emptyArray(), 0, null, 0, 0, 1L, 10L),
            )
            sceneAssetsResult = emptyArray()
        }
        val runtimeNative = FakeIslandRuntimeNative()
        val session = PrimerMachineNativeSession.open(ByteArray(4), ByteArray(4), nativeApi)
        val faults = mutableListOf<PrimerMachineEdgeFault>()
        val edge = PrimerMachineEdge(
            session = session,
            store = object : PrimerMachineStore {
                override fun perform(call: PrimerMachineCall): Deferred<PrimerMachineReply> =
                    CompletableDeferred(PrimerMachineReply.Answer(emptyList()))
            },
            byteSource = object : PrimerMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
            },
            keepDisk = { true },
            tracked = {},
            serverCall = {},
            onReport = { report ->
                if (report is PrimerMachineEdgeReport.Fault) faults.add(report.fault)
            },
            runtime = NuxieRuntime(runtimeNative),
            dispatcher = dispatcher,
            presenterDispatcher = dispatcher,
            workDispatcher = dispatcher,
        )

        edge.start("open", emptyMap(), nowMillis = 1_000L)

        // 1. Stale/unknown presentation is dropped before touching native sceneControl, with no fault.
        assertEquals(
            PrimerMachineControlDid.DROPPED,
            edge.control(staleShown, fieldObj, PrimerMachineControlEvent.CHANGE, "stale", 1_010L),
        )
        assertTrue(nativeApi.controlCalls.isEmpty())
        assertTrue(faults.isEmpty())

        // 2. Native NOT_AN_ISLAND (31) maps to DROPPED without faulting.
        nativeApi.nextSceneControlStatus = PRIMER_MACHINE_NOT_AN_ISLAND
        assertEquals(
            PrimerMachineControlDid.DROPPED,
            edge.control(pageShown, fieldObj, PrimerMachineControlEvent.CHANGE, "gone-island", 1_020L),
        )
        assertTrue(faults.isEmpty())

        // 3. Native UNKNOWN_INSTANCE (12) maps to DROPPED without faulting.
        nativeApi.nextSceneControlStatus = PRIMER_MACHINE_UNKNOWN_INSTANCE
        assertEquals(
            PrimerMachineControlDid.DROPPED,
            edge.control(pageShown, fieldObj, PrimerMachineControlEvent.SUBMIT, null, 1_030L),
        )
        assertTrue(faults.isEmpty())

        // 4. Subsequent normal edit still delivers cleanly (edge never faulted or stopped).
        assertEquals(
            PrimerMachineControlDid.DELIVERED,
            edge.control(pageShown, fieldObj, PrimerMachineControlEvent.CHANGE, "alive", 1_040L),
        )
        assertTrue(faults.isEmpty())

        edge.close()
        session.close()
    }

    @Test
    fun presenterOnIslandControlRunsDoneWhenScopeCancelsQueuedEdit() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val shown = PrimerMachineShown(1L, 1L)
        val presented = PrimerMachinePresented(shown, "form", PrimerMachinePresentation.COVER)
        val firstEditStarted = CompletableDeferred<Unit>()
        val firstEditRelease = CompletableDeferred<Unit>()
        val segmentHost = object : PrimerMachineSegmentHost {
            override fun present(pages: List<PrimerMachinePresented>, over: PrimerMachineShown?, onResult: (PrimerMachineSegmentPresentResult) -> Unit) =
                onResult(PrimerMachineSegmentPresentResult.Presented)
            override fun setPages(segmentId: PrimerMachineShown, pages: List<PrimerMachinePresented>, onComplete: () -> Unit) = onComplete()
            override fun dismiss(segmentId: PrimerMachineShown, animated: Boolean, onComplete: () -> Unit) = onComplete()
        }
        val presenter = PrimerMachineSheetPresenter(
            segmentHost = segmentHost,
            edgeBuilder = { s, onReport ->
                object : PrimerMachinePresenterEdge {
                    override suspend fun start(event: String, values: Map<String, PrimerEventValue>, nowMillis: Long) {
                        onReport(PrimerMachineEdgeReport.Delivered(listOf(presented), emptyList()))
                    }
                    override suspend fun copy(bytes: ByteArray, nowMillis: Long) = Unit
                    override suspend fun wake(nowMillis: Long) = Unit
                    override suspend fun presence(here: Boolean, nowMillis: Long) = Unit
                    override suspend fun world(word: PrimerMachineWorldWord, nowMillis: Long) = Unit
                    override suspend fun environment(environment: PrimerMachineEnvironment, nowMillis: Long) = Unit
                    override suspend fun place(place: PrimerMachineScreenPlace, shown: PrimerMachineShown, nowMillis: Long) = Unit
                    override suspend fun swipe(gesture: PrimerMachineSwipeGesture, shown: PrimerMachineShown, nowMillis: Long) =
                        PrimerMachineSwipeDid.Dropped
                    override suspend fun navigate(address: String, nowMillis: Long) = false
                    override suspend fun refreshAssets() = Unit
                    override suspend fun hostFault(fault: PrimerMachineHostFault, nowMillis: Long) = Unit
                    override suspend fun control(
                        shown: PrimerMachineShown,
                        field: NuxieSceneObject,
                        event: PrimerMachineControlEvent,
                        text: String?,
                        nowMillis: Long,
                    ): PrimerMachineControlDid {
                        firstEditStarted.complete(Unit)
                        firstEditRelease.await()
                        return PrimerMachineControlDid.DELIVERED
                    }
                    override suspend fun <T> server(
                        nowMillis: Long,
                        admitted: () -> Boolean,
                        block: (PrimerMachineSession) -> T,
                    ): PrimerEdgeDelivery<T> = PrimerEdgeDelivery.Delivered(block(s))
                    override suspend fun close() = Unit
                }
            },
            mainDispatcher = dispatcher,
        )
        presenter.start(PrimerRecordStart.Event("go", emptyMap())) { makeEdge ->
            makeEdge(FakePrimerMachineSession(starts = setOf("go")))
        }
        advanceUntilIdle()

        var firstDoneCalls = 0
        var queuedDoneCalls = 0
        val fieldObj = NuxieSceneObject(NUX_SCENE_COMMAND_OBJECT_ID, 0L, 1L)
        presenter.onIslandControl(shown, fieldObj, PrimerMachineControl.Change("a")) { firstDoneCalls++ }
        testScheduler.runCurrent()
        assertTrue(firstEditStarted.isCompleted)

        // Queue a second edit behind the suspended first edit, then cancel the presenter scope.
        presenter.onIslandControl(shown, fieldObj, PrimerMachineControl.Change("ab")) { queuedDoneCalls++ }
        presenter.closeScope()
        advanceUntilIdle()

        assertEquals(1, firstDoneCalls)
        assertEquals(1, queuedDoneCalls)
    }

    @Test
    fun applyLookUsesDipNotSpWhenFontScaleDiffersFromOne() {
        val baseContext = RuntimeEnvironment.getApplication()
        val scaledConfig = Configuration(baseContext.resources.configuration).apply {
            fontScale = 1.75f
        }
        val scaledContext = baseContext.createConfigurationContext(scaledConfig)
        val dm = scaledContext.resources.displayMetrics
        val expectedDipPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 18f, dm)
        val spPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 18f, dm)
        assertNotEquals(expectedDipPx, spPx, 0.01f)

        val field = PrimerMachineIslandField(
            context = scaledContext,
            islandId = PrimerMachineIslandId(PrimerMachineShown(1L, 1L), "scaled"),
            onControl = { _, done -> done() },
        )
        field.applyLook(
            look = PrimerMachineTextFieldLook(fontSizeDp = 18f),
            placeholder = null,
            kind = PrimerMachineFieldKind.TEXT,
        )
        assertEquals(expectedDipPx, field.textSize, 0.01f)
    }

    @Test
    fun doubleTapWordSelectionClearsHistoryOnBlurOffTargetAndMultiTouchAndChecksTimeoutOnDown() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        var nowMillis = 1_000L
        val pageShown = PrimerMachineShown(1L, 1L)
        val pageView = AndroidPrimerPageView(
            context = activity,
            presented = PrimerMachinePresented(pageShown, "form", PrimerMachinePresentation.COVER),
            initialAssets = PrimerMachineAssets.Ready,
            onIslandControl = { _, _, _, done -> done() },
            onIslandUnplaced = {},
        )
        activity.setContentView(pageView)
        pageView.reachable = true
        pageView.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
        )
        pageView.layout(0, 0, 400, 800)

        val read = makeIslandRead(
            shown = pageShown,
            boxCreatedId = 200L,
            fieldCreatedId = 201L,
            text = "hello world",
            boxRectDp = RectF(0f, 0f, 300f, 60f),
        )
        pageView.applyFrame(PrimerMachinePageFrame(islands = listOf(read)))
        pageView.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
        )
        pageView.layout(0, 0, 400, 800)
        val overlay = pageView.islandsView
        overlay.uptimeMillisProvider = { nowMillis }
        overlay.doubleTapTimeoutMillis = 300L
        overlay.doubleTapSlopPx = 40f
        overlay.touchSlopPx = 12f
        val field = overlay.findFieldByText("hello world")!!
        val helloTapX = field.paddingLeft.toFloat() + field.paint.measureText("he")

        fun tap1Focus(pointerId: Int, x: Float, atMillis: Long) {
            nowMillis = atMillis
            overlay.tapped(pointerId = pointerId, x = x, y = 30f)
            overlay.heard(
                pointers = listOf(
                    PrimerMachinePointerEvent(pointerId, PrimerMachinePointerKind.DOWN),
                    PrimerMachinePointerEvent(pointerId, PrimerMachinePointerKind.UP),
                ),
                takenByScroll = emptyList(),
                placed = true,
                forwarded = true,
            )
            assertTrue(field.isFocused)
        }

        // A. Focus -> blur -> refocus -> single tap within timeout does NOT select the word.
        tap1Focus(pointerId = 1, x = helloTapX, atMillis = 1_000L)
        field.blur()
        assertFalse(field.isFocused)
        assertTrue(field.focusAt(caretOffset = 2))
        assertTrue(field.isFocused)
        nowMillis = 1_100L
        val downA = MotionEvent.obtain(nowMillis, nowMillis, MotionEvent.ACTION_DOWN, helloTapX, 30f, 0)
        val upA = MotionEvent.obtain(nowMillis, nowMillis + 20L, MotionEvent.ACTION_UP, helloTapX, 30f, 0)
        assertTrue(overlay.dispatchTouchEvent(downA))
        assertTrue(overlay.dispatchTouchEvent(upA))
        downA.recycle(); upA.recycle()
        assertEquals(field.selectionStart, field.selectionEnd)

        // B. Tap 2 DOWN before timeout (250ms), UP after timeout (350ms, within slop) -> selects word!
        field.blur()
        tap1Focus(pointerId = 2, x = helloTapX, atMillis = 2_000L)
        nowMillis = 2_250L
        val downB = MotionEvent.obtain(nowMillis, nowMillis, MotionEvent.ACTION_DOWN, helloTapX, 30f, 0)
        assertTrue(overlay.dispatchTouchEvent(downB))
        nowMillis = 2_380L // past 300ms doubleTapTimeoutMillis on UP, but DOWN was within timeout!
        val upB = MotionEvent.obtain(2_250L, nowMillis, MotionEvent.ACTION_UP, helloTapX + 1f, 30f, 0)
        assertTrue(overlay.dispatchTouchEvent(upB))
        downB.recycle(); upB.recycle()
        assertEquals("hello", field.text.substring(field.selectionStart, field.selectionEnd))

        // C. Tap 2 DOWN before timeout, UP jumps past touchSlopPx (even without MOVE) -> does NOT select!
        field.blur()
        tap1Focus(pointerId = 3, x = helloTapX, atMillis = 3_000L)
        nowMillis = 3_100L
        val downC = MotionEvent.obtain(nowMillis, nowMillis, MotionEvent.ACTION_DOWN, helloTapX, 30f, 0)
        val upC = MotionEvent.obtain(nowMillis, nowMillis + 20L, MotionEvent.ACTION_UP, helloTapX + 30f, 30f, 0)
        assertTrue(overlay.dispatchTouchEvent(downC))
        assertTrue(overlay.dispatchTouchEvent(upC))
        downC.recycle(); upC.recycle()
        assertEquals(field.selectionStart, field.selectionEnd)

        // D. Tap 1 focus -> ACTION_DOWN off the focused island clears recentFocusTap.
        field.blur()
        tap1Focus(pointerId = 4, x = helloTapX, atMillis = 4_000L)
        nowMillis = 4_050L
        val offDown = MotionEvent.obtain(nowMillis, nowMillis, MotionEvent.ACTION_DOWN, 350f, 500f, 0)
        assertFalse(overlay.dispatchTouchEvent(offDown))
        offDown.recycle()
        nowMillis = 4_100L
        val downD = MotionEvent.obtain(nowMillis, nowMillis, MotionEvent.ACTION_DOWN, helloTapX, 30f, 0)
        val upD = MotionEvent.obtain(nowMillis, nowMillis + 20L, MotionEvent.ACTION_UP, helloTapX, 30f, 0)
        assertTrue(overlay.dispatchTouchEvent(downD))
        assertTrue(overlay.dispatchTouchEvent(upD))
        downD.recycle(); upD.recycle()
        assertEquals(field.selectionStart, field.selectionEnd)

        // E. Second finger ACTION_POINTER_DOWN invalidates pendingDirectTap.
        field.blur()
        tap1Focus(pointerId = 5, x = helloTapX, atMillis = 5_000L)
        nowMillis = 5_100L
        val downE = MotionEvent.obtain(nowMillis, nowMillis, MotionEvent.ACTION_DOWN, helloTapX, 30f, 0)
        val pointerDownProps = arrayOf(
            MotionEvent.PointerProperties().apply { id = 0 },
            MotionEvent.PointerProperties().apply { id = 1 },
        )
        val pointerDownCoords = arrayOf(
            MotionEvent.PointerCoords().apply { x = helloTapX; y = 30f },
            MotionEvent.PointerCoords().apply { x = helloTapX + 20f; y = 30f },
        )
        val ptrDownE = MotionEvent.obtain(
            nowMillis,
            nowMillis + 10L,
            MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            2,
            pointerDownProps,
            pointerDownCoords,
            0,
            0,
            1f,
            1f,
            0,
            0,
            0,
            0,
        )
        val upE = MotionEvent.obtain(nowMillis, nowMillis + 20L, MotionEvent.ACTION_UP, helloTapX, 30f, 0)
        assertTrue(overlay.dispatchTouchEvent(downE))
        overlay.dispatchTouchEvent(ptrDownE)
        assertTrue(overlay.dispatchTouchEvent(upE))
        downE.recycle(); ptrDownE.recycle(); upE.recycle()
        assertEquals(field.selectionStart, field.selectionEnd)

        controller.destroy()
    }

    @Test
    fun overlappingDisabledTransparentAndRoundedClippedIslandsDoNotStealTouchesFromFocusedIsland() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val overlay = PrimerMachineIslandsView(activity).apply {
            measure(
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            )
            layout(0, 0, 400, 400)
        }
        activity.setContentView(overlay)
        val shown = PrimerMachineShown(1L, 1L)

        var focusedReceivedDown = 0
        var focusedReceivedUp = 0
        var overlayStolenTouches = 0

        val focusedField = PrimerMachineIslandField(
            context = activity,
            islandId = PrimerMachineIslandId(shown, "focused"),
            onControl = { _, done -> done() },
        ).apply {
            write("hello")
            setOnTouchListener { _, ev ->
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) focusedReceivedDown++
                if (ev.actionMasked == MotionEvent.ACTION_UP) focusedReceivedUp++
                false
            }
        }
        val disabledOverlay = PrimerMachineIslandField(
            context = activity,
            islandId = PrimerMachineIslandId(shown, "disabled"),
            onControl = { _, done -> done() },
        ).apply {
            applyLook(PrimerMachineTextFieldLook(disabled = true), null, PrimerMachineFieldKind.TEXT)
            setOnTouchListener { _, _ ->
                overlayStolenTouches++
                true
            }
        }
        val transparentOverlay = PrimerMachineIslandField(
            context = activity,
            islandId = PrimerMachineIslandId(shown, "transparent"),
            onControl = { _, done -> done() },
        ).apply {
            setOnTouchListener { _, _ ->
                overlayStolenTouches++
                true
            }
        }
        val roundedClippedOverlay = PrimerMachineIslandField(
            context = activity,
            islandId = PrimerMachineIslandId(shown, "rounded"),
            onControl = { _, done -> done() },
        ).apply {
            setOnTouchListener { _, _ ->
                overlayStolenTouches++
                true
            }
        }

        val box = RectF(0f, 0f, 200f, 80f)
        val roundedClip = PrimerMachineIslandClip(
            rect = box,
            cornerRadii = floatArrayOf(40f, 40f, 0f, 0f, 0f, 0f, 0f, 0f),
        )
        overlay.place(
            listOf(
                PrimerMachinePlacedIsland(
                    islandId = focusedField.islandId,
                    field = focusedField,
                    frame = PrimerMachineIslandFrame(visible = true, placeable = true, frame = box, content = box, opacity = 1f),
                ),
                PrimerMachinePlacedIsland(
                    islandId = disabledOverlay.islandId,
                    field = disabledOverlay,
                    frame = PrimerMachineIslandFrame(visible = true, placeable = true, frame = box, content = box, opacity = 1f),
                ),
                PrimerMachinePlacedIsland(
                    islandId = transparentOverlay.islandId,
                    field = transparentOverlay,
                    frame = PrimerMachineIslandFrame(visible = true, placeable = true, frame = box, content = box, opacity = 0f),
                ),
                PrimerMachinePlacedIsland(
                    islandId = roundedClippedOverlay.islandId,
                    field = roundedClippedOverlay,
                    frame = PrimerMachineIslandFrame(
                        visible = true,
                        placeable = true,
                        frame = box,
                        content = box,
                        opacity = 1f,
                        clips = listOf(roundedClip),
                    ),
                ),
            ),
        )
        overlay.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
        )
        overlay.layout(0, 0, 400, 400)
        assertTrue(focusedField.focusAt())

        // Point (4, 4) lies inside focusedField, disabledOverlay, and transparentOverlay,
        // and OUTSIDE the top-left rounded corner (radius 40) of roundedClippedOverlay.
        assertSame(focusedField, overlay.focusTarget(4f, 4f))

        // Direct test on PrimerMachineIslandHolder: rejects ACTION_DOWN in clipped-out corner.
        val holder = overlay.holdersFor(roundedClippedOverlay.islandId).single()
        val holderCornerDown = MotionEvent.obtain(10L, 10L, MotionEvent.ACTION_DOWN, 4f, 4f, 0)
        assertFalse(holder.dispatchTouchEvent(holderCornerDown))
        holderCornerDown.recycle()

        // Touch on (4, 4) dispatches directly to focusedField; none of the 3 overlays steal it!
        val down = MotionEvent.obtain(100L, 100L, MotionEvent.ACTION_DOWN, 4f, 4f, 0)
        val up = MotionEvent.obtain(100L, 120L, MotionEvent.ACTION_UP, 4f, 4f, 0)
        assertTrue(overlay.dispatchTouchEvent(down))
        assertTrue(overlay.dispatchTouchEvent(up))
        down.recycle(); up.recycle()

        assertEquals(1, focusedReceivedDown)
        assertEquals(1, focusedReceivedUp)
        assertEquals(0, overlayStolenTouches)

        controller.destroy()
    }

    @Test
    fun surfaceNonFiniteUpDoesNotLeakEnginePointerId() {
        val context = RuntimeEnvironment.getApplication()
        val forwarded = mutableListOf<List<NuxiePlayerPointerEvent>>()
        val surface = AndroidPrimerPageSurfaceView(
            context = context,
            shown = PrimerMachineShown(1L, 1L),
            onSurfaceAvailable = { _, _, _, _, _ -> },
            onSurfaceSizeChanged = { _, _, _, _ -> },
            onSurfaceDestroyed = {},
            onPointers = { _, batch -> forwarded.add(batch) },
        )

        // Repeat 70 times (> MAX_ACTIVE_POINTERS = 64) without ever calling released():
        // non-finite UP must free the active pointer ID without adding it to liftedPointerIds.
        repeat(70) { i ->
            val t = (i * 100L) + 10L
            val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 20f, 30f, 0)
            surface.onTouchEvent(down)
            down.recycle()

            val nanUp = MotionEvent.obtain(t, t + 10L, MotionEvent.ACTION_UP, Float.NaN, Float.NaN, 0)
            surface.onTouchEvent(nanUp)
            nanUp.recycle()
        }

        // Every DOWN emitted pointerId == 1 (never exhausted or leaked into liftedPointerIds).
        assertEquals(70, forwarded.size)
        assertTrue(forwarded.all { batch -> batch.size == 1 && batch[0].pointerId == 1 })
    }

    @Test
    fun edgeForwardsSlidePressReadsControlsAndDrawnFieldsQueuesTextEditsAndSetsNaturalSize() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = RecordingMachineNativeApi()
        val shown = PrimerMachineShown(1L, 1L)
        api.presentedResult = arrayOf(
            NativeMachinePresented(
                journey = 1L,
                instance = 1L,
                route = "controls",
                presentation = 1,
                detents = emptyArray(),
                swipePolicyKind = 0,
                swipeControl = null,
                swipeDownWould = 2,
                swipeBackWould = 0,
                pageJourney = 1L,
                pageInstance = 1L,
            ),
        )
        api.sceneAssetsResult = arrayOf(NativeMachineSceneAsset(PRIMER_MACHINE_ASSET_PLATFORM_FONT, null))

        val buttonBox = NativeMachineSceneObject(
            objectKind = NUX_SCENE_COMMAND_OBJECT_ID,
            localId = 0L,
            createdId = 801L,
            pathArtboards = intArrayOf(),
            pathLocals = longArrayOf(),
            rowKeyArtboards = intArrayOf(),
            rowKeyHosts = longArrayOf(),
            rowKeyBytes = emptyArray(),
        )
        val selectBox = NativeMachineSceneObject(
            objectKind = NUX_SCENE_COMMAND_OBJECT_ID,
            localId = 0L,
            createdId = 802L,
            pathArtboards = intArrayOf(),
            pathLocals = longArrayOf(),
            rowKeyArtboards = intArrayOf(),
            rowKeyHosts = longArrayOf(),
            rowKeyBytes = emptyArray(),
        )
        val drawnBox = NativeMachineSceneObject(
            objectKind = NUX_SCENE_COMMAND_OBJECT_ID,
            localId = 0L,
            createdId = 803L,
            pathArtboards = intArrayOf(),
            pathLocals = longArrayOf(),
            rowKeyArtboards = intArrayOf(),
            rowKeyHosts = longArrayOf(),
            rowKeyBytes = emptyArray(),
        )
        api.sceneIslandsResult = arrayOf(
            NativeMachineIsland(
                box = buttonBox,
                field = 0,
                hasPlaceholder = false,
                placeholder = 0,
                kind = 0,
                fieldCreatedId = 801L,
                placeholderCreatedId = 0L,
                controlKind = PRIMER_MACHINE_ISLAND_CONTROL_BUTTON,
            ),
            NativeMachineIsland(
                box = selectBox,
                field = 0,
                hasPlaceholder = false,
                placeholder = 0,
                kind = 0,
                fieldCreatedId = 802L,
                placeholderCreatedId = 0L,
                controlKind = PRIMER_MACHINE_ISLAND_CONTROL_SELECT,
            ),
        )
        api.sceneIslandStatesByIndex[0] = NativeMachineIslandState(
            controlKind = PRIMER_MACHINE_ISLAND_CONTROL_BUTTON,
            disabled = false,
            checked = false,
            hasSliderStep = false,
            sliderValue = 0.0,
            sliderMin = 0.0,
            sliderMax = 1.0,
            sliderStep = 0.0,
            label = "Continue",
            placeholder = null,
            selectValue = null,
            options = emptyArray(),
        )
        api.sceneIslandStatesByIndex[1] = NativeMachineIslandState(
            controlKind = PRIMER_MACHINE_ISLAND_CONTROL_SELECT,
            disabled = false,
            checked = false,
            hasSliderStep = false,
            sliderValue = 0.0,
            sliderMin = 0.0,
            sliderMax = 1.0,
            sliderStep = 0.0,
            label = "Tier",
            placeholder = "Pick tier",
            selectValue = "pro",
            options = arrayOf(NativeMachineIslandOption("pro", "Pro", false)),
        )
        api.sceneDrawnFieldsResult = arrayOf(
            NativeMachineDrawnField(
                box = drawnBox,
                field = 0,
                hasPlaceholder = false,
                placeholder = 0,
                kind = 0,
                fieldCreatedId = 813L,
                placeholderCreatedId = 0L,
            ),
        )

        val btnSceneObj = NuxieSceneObject(NUX_SCENE_COMMAND_OBJECT_ID, 0L, 801L)
        val selSceneObj = NuxieSceneObject(NUX_SCENE_COMMAND_OBJECT_ID, 0L, 802L)
        val drawnBoxObj = NuxieSceneObject(NUX_SCENE_COMMAND_OBJECT_ID, 0L, 803L)
        val drawnFieldObj = NuxieSceneObject(NUX_SCENE_COMMAND_OBJECT_ID, 0L, 813L)
        val fakeNative = FakeIslandRuntimeNative().apply {
            val frame = NuxieIslandFrame(
                renderRevision = 1L,
                worldTransform = floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f),
                frameMinX = 10f,
                frameMinY = 20f,
                frameMaxX = 210f,
                frameMaxY = 64f,
                contentMinX = 10f,
                contentMinY = 20f,
                contentMaxX = 210f,
                contentMaxY = 64f,
                visible = true,
                opacity = 1f,
                placeable = true,
            )
            islandFramesByBox[btnSceneObj] = frame
            islandFramesByBox[selSceneObj] = frame
            islandFramesByBox[drawnBoxObj] = frame
            textFieldsByField[drawnFieldObj] = NuxieTextFieldLook(
                renderRevision = 1L,
                fontAsset = null,
                fontFromHost = false,
                fontSize = 16f,
                weight = 400f,
                letterSpacing = 0f,
                color = Color.BLACK,
                placeholderColor = Color.GRAY,
                align = 0,
                obscured = false,
                maxCharacters = 32,
                disabled = false,
                valueLength = 2L,
                placeholderLength = 0L,
            )
            sceneTextByObject[drawnFieldObj] = "hi"
            textInputStateByObject[drawnFieldObj] = NuxieTextInputState(
                renderRevision = 1L,
                focused = true,
                obscured = false,
                utf16Length = 2,
                selectionStart = 0,
                selectionEnd = 2,
                hasMarked = false,
                markedStart = 0,
                markedEnd = 0,
            )
            caretRectByObject[drawnFieldObj] = NuxieTextInputRect(24f, 22f, 26f, 42f, 0, true, true)
            selectionRectsByObject[drawnFieldObj] = listOf(NuxieTextInputRect(10f, 22f, 26f, 42f, 0, true, true))
            nextPresses = arrayOf(
                NativePlayerPress(
                    kind = NUX_PLAYER_PRESS_SLIDE,
                    sceneObject = buttonBox,
                    hasText = false,
                    text = null,
                    value = 0.65f,
                ),
            )
        }

        val deliveredFrames = mutableListOf<PrimerMachinePageFrame>()
        val session = PrimerMachineNativeSession.open(byteArrayOf(1), byteArrayOf(2), api)
        val edge = PrimerMachineEdge(
            session = session,
            store = object : PrimerMachineStore {
                override fun perform(call: PrimerMachineCall): Deferred<PrimerMachineReply> =
                    CompletableDeferred(PrimerMachineReply.Answer(emptyList()))
            },
            byteSource = object : PrimerMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
            },
            keepDisk = { true },
            tracked = {},
            serverCall = {},
            onReport = {},
            runtime = NuxieRuntime(fakeNative),
            platformFontBytes = { byteArrayOf(1, 2, 3) },
            onPageFrame = { _, frame -> deliveredFrames.add(frame) },
            dispatcher = dispatcher,
            presenterDispatcher = dispatcher,
            workDispatcher = dispatcher,
        )

        edge.start("go", emptyMap(), 1000L)
        advanceUntilIdle()

        // 1. renderFrame forwards NUX_PLAYER_PRESS_SLIDE -> session.sceneSlide and delivers both controls & drawn fields.
        edge.renderFrame(nowMillis = 1016L, elapsedSeconds = 0.016, monotonicSeconds = 1.0)
        advanceUntilIdle()
        assertEquals(1, api.slideCalls.size)
        assertEquals(801L, api.slideCalls[0].second)
        assertEquals(0.65, api.slideCalls[0].third, 0.001)

        val frame = deliveredFrames.last()
        assertEquals(2, frame.islands.size)
        assertEquals(PrimerMachineIslandControlKind.BUTTON, frame.islands[0].island.controlKind)
        assertEquals("Continue", frame.islands[0].state?.label)
        assertEquals(PrimerMachineIslandControlKind.SELECT, frame.islands[1].island.controlKind)
        assertEquals("Pro", frame.islands[1].state?.options?.single()?.label)
        assertEquals(1, frame.drawnFields.size)
        assertEquals("hi", frame.drawnFields[0].text)
        assertNotNull(frame.drawnFields[0].caretRect)
        assertEquals(1, frame.drawnFields[0].selectionRects.size)

        // 2. queueTextEdits + submitEnter delivers edits first, then Enter focus key.
        edge.queueTextEdits(
            pageShown = shown,
            edits = listOf(NuxiePlayerTextEdit.Replace(drawnFieldObj, 0, 2, "ok")),
            submitEnter = true,
        )
        edge.renderFrame(nowMillis = 1032L, elapsedSeconds = 0.016, monotonicSeconds = 1.016)
        advanceUntilIdle()
        assertEquals(1, fakeNative.recordedTextEdits.size)
        assertEquals(1, fakeNative.recordedFocusInputs.size)
        assertEquals(257, fakeNative.recordedFocusInputs[0][0].code)

        // 3. setIslandNaturalSize forwards dp measurement and deduplicates unchanged size.
        edge.setIslandNaturalSize(shown, btnSceneObj, 120f, 48f, 1048L)
        edge.setIslandNaturalSize(shown, btnSceneObj, 120f, 48f, 1064L)
        advanceUntilIdle()
        assertEquals(1, fakeNative.recordedNaturalSizes.size)
        assertEquals(120f, fakeNative.recordedNaturalSizes[0].second)
        assertEquals(48f, fakeNative.recordedNaturalSizes[0].third)

        // 4. Covered non-input platform control act is quietly dropped without faulting.
        val coveredShown = PrimerMachineShown(1L, 2L)
        api.presentedResult = arrayOf(
            api.presentedResult[0],
            NativeMachinePresented(
                journey = 1L,
                instance = 2L,
                route = "top_row",
                presentation = 3,
                detents = emptyArray(),
                swipePolicyKind = 0,
                swipeControl = null,
                swipeDownWould = 0,
                swipeBackWould = 0,
                pageJourney = 1L,
                pageInstance = 1L,
            ),
        )
        val did = edge.control(shown, btnSceneObj, PrimerMachineControlEvent.PRESS, null, 1100L)
        assertEquals(PrimerMachineControlDid.DROPPED, did)
        assertEquals(0, api.controlCalls.size)

        edge.close()
        session.close()
    }

    @Test
    fun queueTextEditsDefersOnDoneUntilSteppedProtectsUnsteppedTypingAndFlushesOnClose() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val shown = PrimerMachineShown(1L, 1L)
        val drawnBox = NativeMachineSceneObject(NUX_SCENE_COMMAND_OBJECT_ID, 0L, 600L, IntArray(0), LongArray(0), IntArray(0), LongArray(0), emptyArray())
        val drawnBoxObj = NuxieSceneObject(NUX_SCENE_COMMAND_OBJECT_ID, 0L, 600L)
        val drawnFieldObj = NuxieSceneObject(NUX_SCENE_COMMAND_OBJECT_ID, 0L, 601L)

        val api = RecordingMachineNativeApi().apply {
            presentedResult = arrayOf(
                NativeMachinePresented(
                    journey = 1L,
                    instance = 1L,
                    route = "form",
                    presentation = 0,
                    detents = emptyArray(),
                    swipePolicyKind = 0,
                    swipeControl = null,
                    swipeDownWould = 0,
                    swipeBackWould = 0,
                    pageJourney = 1L,
                    pageInstance = 1L,
                ),
            )
            sceneDrawnFieldsResult = arrayOf(
                NativeMachineDrawnField(
                    box = drawnBox,
                    field = 0,
                    hasPlaceholder = false,
                    placeholder = 0,
                    kind = 0,
                    fieldCreatedId = 601L,
                    placeholderCreatedId = 0L,
                ),
            )
        }
        val look = NuxieTextFieldLook(
            renderRevision = 1L,
            fontAsset = null,
            fontFromHost = false,
            fontSize = 16f,
            weight = 400f,
            letterSpacing = 0f,
            color = Color.BLACK,
            placeholderColor = null,
            align = 0,
            obscured = false,
            maxCharacters = 0,
            disabled = false,
            valueLength = 3L,
            placeholderLength = 0L,
        )
        val fakeNative = FakeIslandRuntimeNative().apply {
            islandFramesByBox[drawnBoxObj] = NuxieIslandFrame(
                renderRevision = 1L,
                worldTransform = floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f),
                frameMinX = 10f,
                frameMinY = 20f,
                frameMaxX = 210f,
                frameMaxY = 64f,
                contentMinX = 10f,
                contentMinY = 20f,
                contentMaxX = 210f,
                contentMaxY = 64f,
                visible = true,
                opacity = 1f,
                placeable = true,
            )
            textFieldsByField[drawnFieldObj] = look
            sceneTextByObject[drawnFieldObj] = "old"
            textInputStateByObject[drawnFieldObj] = NuxieTextInputState(
                renderRevision = 1L,
                focused = true,
                obscured = false,
                utf16Length = 3,
                selectionStart = 3,
                selectionEnd = 3,
                hasMarked = false,
                markedStart = 0,
                markedEnd = 0,
            )
        }

        val context = RuntimeEnvironment.getApplication()
        var firstDoneCount = 0
        var wiredEditsDone: (() -> Unit)? = null
        lateinit var edge: PrimerMachineEdge
        val wiredDrawn = PrimerMachineDrawnField(
            context = context,
            islandId = PrimerMachineIslandId(shown, drawnBoxObj.islandObjectKey()),
            onTextEdits = { edits, submitEnter, done ->
                wiredEditsDone = done
                this@runTest.launch {
                    edge.queueTextEdits(shown, edits, submitEnter) {
                        firstDoneCount += 1
                        done()
                    }
                }
            },
            onOffsetAt = { _, _ -> null },
        )
        wiredDrawn.fieldSceneObject = drawnFieldObj

        val session = PrimerMachineNativeSession.open(byteArrayOf(1), byteArrayOf(2), api)
        edge = PrimerMachineEdge(
            session = session,
            store = object : PrimerMachineStore {
                override fun perform(call: PrimerMachineCall): Deferred<PrimerMachineReply> =
                    CompletableDeferred(PrimerMachineReply.Answer(emptyList()))
            },
            byteSource = object : PrimerMachineByteSource {
                override suspend fun bytes(path: String): ByteArray = ByteArray(0)
            },
            keepDisk = { true },
            tracked = {},
            serverCall = {},
            onReport = {},
            runtime = NuxieRuntime(fakeNative),
            platformFontBytes = { byteArrayOf(1, 2, 3) },
            onPageFrame = { _, frame ->
                val read = frame.drawnFields.firstOrNull() ?: return@PrimerMachineEdge
                wiredDrawn.reconcile(
                    inputState = read.inputState,
                    sceneText = read.text,
                    caretRect = read.caretRect,
                    selectionRects = read.selectionRects,
                )
            },
            dispatcher = dispatcher,
            presenterDispatcher = dispatcher,
            workDispatcher = dispatcher,
        )
        edge.start("go", emptyMap(), 1000L)
        advanceUntilIdle()

        wiredDrawn.reconcile(
            inputState = NuxieTextInputState(1L, true, false, 3, 3, 3, false, 0, 0),
            sceneText = "old",
            caretRect = null,
            selectionRects = emptyList(),
        )

        // Type "!" -> enqueues edits on edge, but renderFrame has NOT stepped yet.
        val ic = wiredDrawn.onCreateInputConnection(android.view.inputmethod.EditorInfo())!!
        assertTrue(ic.commitText("!", 1))
        advanceUntilIdle()
        assertNotNull(wiredEditsDone)
        assertEquals("onDone must NOT fire before edits are stepped", 0, firstDoneCount)
        assertEquals(1, wiredDrawn.editsWaiting)
        assertEquals("old!", wiredDrawn.mirrorText)

        // Intervening stale frame before renderFrame must NOT overwrite unstepped "old!".
        wiredDrawn.reconcile(
            inputState = NuxieTextInputState(2L, true, false, 3, 3, 3, false, 0, 0),
            sceneText = "old",
            caretRect = null,
            selectionRects = emptyList(),
        )
        assertEquals("old!", wiredDrawn.mirrorText)

        // Now step via renderFrame with an Experience-transformed value ("OLD!"):
        // onDone MUST fire BEFORE deliverPageFrames so wiredDrawn reconciles "OLD!" immediately!
        fakeNative.sceneTextByObject[drawnFieldObj] = "OLD!"
        fakeNative.textInputStateByObject[drawnFieldObj] = NuxieTextInputState(3L, true, false, 4, 4, 4, false, 0, 0)
        edge.renderFrame(nowMillis = 1016L, elapsedSeconds = 0.016, monotonicSeconds = 1.016)
        advanceUntilIdle()
        assertEquals(1, firstDoneCount)
        assertEquals(0, wiredDrawn.editsWaiting)
        assertEquals("Stepped renderFrame must reconcile transformed engine text immediately", "OLD!", wiredDrawn.mirrorText)

        // Also verify stepPage finishes drawn actions BEFORE deliverPageFrames!
        assertTrue(ic.commitText("?", 1))
        advanceUntilIdle()
        assertEquals(1, firstDoneCount)
        assertEquals(1, wiredDrawn.editsWaiting)
        assertEquals("OLD!?", wiredDrawn.mirrorText)
        fakeNative.sceneTextByObject[drawnFieldObj] = "DONE"
        fakeNative.textInputStateByObject[drawnFieldObj] = NuxieTextInputState(4L, true, false, 4, 4, 4, false, 0, 0)
        edge.stepPage(shown = shown, elapsedSeconds = 0.016, nowMillis = 1032L, monotonicSeconds = 1.032)
        advanceUntilIdle()
        assertEquals(2, firstDoneCount)
        assertEquals(0, wiredDrawn.editsWaiting)
        assertEquals("Stepped stepPage must reconcile transformed engine text immediately", "DONE", wiredDrawn.mirrorText)

        // Queuing another edit and closing edge before renderFrame flushes onDone (no leak).
        var secondDoneCount = 0
        edge.queueTextEdits(
            pageShown = shown,
            edits = listOf(NuxiePlayerTextEdit.Replace(drawnFieldObj, 0, 4, "closed")),
            submitEnter = false,
            onDone = { secondDoneCount += 1 },
        )
        advanceUntilIdle()
        assertEquals(0, secondDoneCount)

        edge.close()
        assertEquals("close() must flush pending drawn action onDone callbacks", 1, secondDoneCount)
        session.close()
    }
}

private fun PrimerMachineIslandsView.findFieldByText(target: String): PrimerMachineIslandField? {
    fun search(view: View): PrimerMachineIslandField? {
        if (view is PrimerMachineIslandField && view.text?.toString() == target) return view
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                search(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }
    return search(this)
}
