package ai.nuxie.sdk.runtime

import ai.nuxie.sdk.nux.NuxClock
import ai.nuxie.sdk.nux.NuxEventValue
import ai.nuxie.sdk.nux.NuxMachineAskedResult
import ai.nuxie.sdk.nux.NuxMachineCallArrivalJson
import ai.nuxie.sdk.nux.NuxMachineCallID
import ai.nuxie.sdk.nux.NuxMachineControlEvent
import ai.nuxie.sdk.nux.NuxMachineDetent
import ai.nuxie.sdk.nux.NuxMachineEnding
import ai.nuxie.sdk.nux.NuxMachineError
import ai.nuxie.sdk.nux.NuxMachineFailure
import ai.nuxie.sdk.nux.NuxMachineFieldKind
import ai.nuxie.sdk.nux.NuxMachineHeldCopy
import ai.nuxie.sdk.nux.NuxMachinePresentation
import ai.nuxie.sdk.nux.NuxMachineReply
import ai.nuxie.sdk.nux.NuxMachineSaidKind
import ai.nuxie.sdk.nux.NuxMachineShown
import ai.nuxie.sdk.nux.NuxMachineSwipeWould
import ai.nuxie.sdk.nux.NuxMachineValue
import ai.nuxie.sdk.webfunnel.WebReturnMode
import java.util.TimeZone
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NuxMachineNativeSessionTest {

    @Test
    fun sceneIslandsDecodesLoadedAndCommandCreatedObjectsAndRejectsMalformedEntries() {
        val api = RecordingMachineNativeApi()
        val session = NuxMachineNativeSession.open(byteArrayOf(1), api)
        val shown = NuxMachineShown(3L, 9L)

        // 1. Loaded objectKind (1) with path, rowKey, placeholder, and EMAIL kind (1).
        val loadedBox = NativeMachineSceneObject(
            objectKind = NUX_SCENE_COMMAND_OBJECT_LOADED,
            localId = 10L,
            createdId = 0L,
            pathArtboards = intArrayOf(7),
            pathLocals = longArrayOf(2L),
            rowKeyArtboards = intArrayOf(7),
            rowKeyHosts = longArrayOf(4L),
            rowKeyBytes = arrayOf(byteArrayOf(0x0a, 0x1b)),
        )
        // 2. Command-created objectKind (2) with fieldCreatedId & placeholderCreatedId and PASSWORD kind (2).
        val createdBox = NativeMachineSceneObject(
            objectKind = NUX_SCENE_COMMAND_OBJECT_ID,
            localId = 0L,
            createdId = 500L,
            pathArtboards = intArrayOf(8),
            pathLocals = longArrayOf(3L),
            rowKeyArtboards = intArrayOf(),
            rowKeyHosts = longArrayOf(),
            rowKeyBytes = emptyArray(),
        )
        api.sceneIslandsResult = arrayOf(
            NativeMachineIsland(
                box = loadedBox,
                field = 11,
                hasPlaceholder = true,
                placeholder = 12,
                kind = 1,
                fieldCreatedId = 0L,
                placeholderCreatedId = 0L,
            ),
            NativeMachineIsland(
                box = createdBox,
                field = 0,
                hasPlaceholder = true,
                placeholder = 0,
                kind = 2,
                fieldCreatedId = 501L,
                placeholderCreatedId = 502L,
            ),
        )

        val decoded = session.sceneIslands(shown)
        assertEquals(2, decoded.size)

        val first = decoded[0]
        assertEquals(NuxMachineFieldKind.EMAIL, first.kind)
        assertEquals(10L, first.box.localId)
        assertEquals(11L, first.field.localId)
        assertEquals(0L, first.field.createdId)
        assertEquals(NUX_SCENE_COMMAND_OBJECT_LOADED, first.field.objectKind)
        assertEquals(first.box.path, first.field.path)
        assertEquals(first.box.rowKeys, first.field.rowKeys)
        assertEquals(12L, first.placeholder?.localId)
        assertEquals("7:2/7@4[0a1b]/10", first.box.islandObjectKey())

        val second = decoded[1]
        assertEquals(NuxMachineFieldKind.PASSWORD, second.kind)
        assertEquals(500L, second.box.createdId)
        assertEquals(0L, second.field.localId)
        assertEquals(501L, second.field.createdId)
        assertEquals(NUX_SCENE_COMMAND_OBJECT_ID, second.field.objectKind)
        assertEquals(second.box.path, second.field.path)
        assertEquals(502L, second.placeholder?.createdId)
        assertEquals(NUX_SCENE_COMMAND_OBJECT_ID, second.placeholder?.objectKind)
        assertEquals("8:3/c500", second.box.islandObjectKey())

        // Missing fieldCreatedId for objectKind == 2 faults.
        api.sceneIslandsResult = arrayOf(
            NativeMachineIsland(
                box = createdBox,
                field = 0,
                hasPlaceholder = false,
                placeholder = 0,
                kind = 0,
                fieldCreatedId = 0L,
                placeholderCreatedId = 0L,
            ),
        )
        var failed = false
        try {
            session.sceneIslands(shown)
        } catch (_: NuxMachineError.Fault) {
            failed = true
        }
        assertTrue("Expected Fault when command-created island lacks fieldCreatedId", failed)

        // Unknown instance returns empty list cleanly.
        api.sceneIslandsStatus = NUX_MACHINE_UNKNOWN_INSTANCE
        assertEquals(emptyList<NuxMachineIsland>(), session.sceneIslands(shown))
        session.close()
    }

    @Test
    fun sceneIslandsControlKindsIslandStateDrawnFieldsControlActsAndSceneSlide() {
        val api = RecordingMachineNativeApi()
        val session = NuxMachineNativeSession.open(byteArrayOf(1), api)
        val shown = NuxMachineShown(4L, 12L)

        val btnBox = NativeMachineSceneObject(
            objectKind = NUX_SCENE_COMMAND_OBJECT_ID,
            localId = 0L,
            createdId = 700L,
            pathArtboards = intArrayOf(),
            pathLocals = longArrayOf(),
            rowKeyArtboards = intArrayOf(),
            rowKeyHosts = longArrayOf(),
            rowKeyBytes = emptyArray(),
        )
        val selectBox = NativeMachineSceneObject(
            objectKind = NUX_SCENE_COMMAND_OBJECT_ID,
            localId = 0L,
            createdId = 701L,
            pathArtboards = intArrayOf(),
            pathLocals = longArrayOf(),
            rowKeyArtboards = intArrayOf(),
            rowKeyHosts = longArrayOf(),
            rowKeyBytes = emptyArray(),
        )
        api.sceneIslandsResult = arrayOf(
            NativeMachineIsland(
                box = btnBox,
                field = 0,
                hasPlaceholder = false,
                placeholder = 0,
                kind = 0,
                fieldCreatedId = 700L,
                placeholderCreatedId = 0L,
                controlKind = NUX_MACHINE_ISLAND_CONTROL_BUTTON,
            ),
            NativeMachineIsland(
                box = selectBox,
                field = 0,
                hasPlaceholder = false,
                placeholder = 0,
                kind = 0,
                fieldCreatedId = 0L,
                placeholderCreatedId = 0L,
                controlKind = NUX_MACHINE_ISLAND_CONTROL_SELECT,
            ),
        )
        val islands = session.sceneIslands(shown)
        assertEquals(2, islands.size)
        assertEquals(NuxMachineIslandControlKind.BUTTON, islands[0].controlKind)
        assertEquals(700L, islands[0].field.createdId)
        assertEquals(NuxMachineIslandControlKind.SELECT, islands[1].controlKind)
        assertEquals(701L, islands[1].field.createdId)

        api.sceneIslandStatesByIndex[1] = NativeMachineIslandState(
            controlKind = NUX_MACHINE_ISLAND_CONTROL_SELECT,
            disabled = false,
            checked = false,
            hasSliderStep = true,
            sliderValue = 50.0,
            sliderMin = 0.0,
            sliderMax = 100.0,
            sliderStep = 5.0,
            label = "Plan",
            placeholder = "Choose one",
            selectValue = "pro",
            options = arrayOf(
                NativeMachineIslandOption("free", "Free", disabled = false),
                NativeMachineIslandOption("pro", "Pro", disabled = false),
                NativeMachineIslandOption("enterprise", "Enterprise", disabled = true),
            ),
        )
        val state = session.sceneIslandState(shown, 1)
        assertNotNull(state)
        assertEquals(NuxMachineIslandControlKind.SELECT, state!!.controlKind)
        assertEquals("Plan", state.label)
        assertEquals("Choose one", state.placeholder)
        assertEquals("pro", state.selectValue)
        assertEquals(5.0, state.sliderStep!!, 0.0001)
        assertEquals(3, state.options.size)
        assertEquals("Enterprise", state.options[2].label)
        assertTrue(state.options[2].disabled)

        api.sceneDrawnFieldsResult = arrayOf(
            NativeMachineDrawnField(
                box = btnBox,
                field = 0,
                hasPlaceholder = true,
                placeholder = 0,
                kind = 2,
                fieldCreatedId = 710L,
                placeholderCreatedId = 711L,
            ),
        )
        val drawn = session.sceneDrawnFields(shown)
        assertEquals(1, drawn.size)
        assertEquals(NuxMachineFieldKind.PASSWORD, drawn[0].kind)
        assertEquals(710L, drawn[0].field.createdId)
        assertEquals(711L, drawn[0].placeholder?.createdId)

        val target = islands[0].field
        session.sceneControl(shown, target, NuxMachineControlEvent.PRESS, null, 100L)
        session.sceneControl(shown, target, NuxMachineControlEvent.TOGGLE, "true", 101L)
        session.sceneControl(shown, target, NuxMachineControlEvent.SLIDE, "0.75", 102L)
        session.sceneControl(shown, target, NuxMachineControlEvent.SELECT, "pro", 103L)
        assertEquals(4, api.controlCalls.size)
        assertEquals(NUX_MACHINE_CONTROL_PRESS, api.controlCalls[0].second)
        assertEquals("", api.controlCalls[0].third)
        assertEquals(NUX_MACHINE_CONTROL_TOGGLE, api.controlCalls[1].second)
        assertEquals("true", api.controlCalls[1].third)
        assertEquals(NUX_MACHINE_CONTROL_SLIDE, api.controlCalls[2].second)
        assertEquals("0.75", api.controlCalls[2].third)
        assertEquals(NUX_MACHINE_CONTROL_SELECT, api.controlCalls[3].second)
        assertEquals("pro", api.controlCalls[3].third)

        session.sceneSlide(shown, target, 0.42, 200L)
        assertEquals(1, api.slideCalls.size)
        assertEquals(shown, api.slideCalls[0].first)
        assertEquals(700L, api.slideCalls[0].second)
        assertEquals(0.42, api.slideCalls[0].third, 0.0001)
        session.close()
    }

    @Test
    fun bridgeIsUnavailableCleanlyInPlainJvmUnitTests() {
        assertFalse(NuxMachineNativeBridge.isAvailable)
        assertFalse(NuxMachineNativeAvailability.isAvailable)
        assertFalse(NuxMachineNativeAvailability.isSceneWriterTableComplete)
        assertFalse(NuxMachineNativeAvailability.supportsScenePress)
    }

    @Test
    fun sessionMapsStartEventsCallsEffectsPresentedAssetsAndPressMarshaling() {
        val api = RecordingMachineNativeApi()
        api.startEventsResult = arrayOf(
            NativeMachineStartEvent("client_ev", NUX_MACHINE_PLACE_CLIENT),
            NativeMachineStartEvent("server_ev", NUX_MACHINE_PLACE_SERVER),
        )
        api.effectsResult = arrayOf(
            NativeMachineEffect(
                kind = NUX_MACHINE_ROW_PRESENT,
                route = "welcome",
                instance = 7L,
                presentation = 1,
                hasReason = false,
                reason = null,
                callRecord = 0L,
                callGeneration = 0,
                callCounter = 0L,
                externName = null,
                awaited = false,
                place = 0,
                hasMoment = false,
                momentMillis = 0L,
                endOrNoteCode = 0,
                arguments = emptyArray(),
            ),
            NativeMachineEffect(
                kind = NUX_MACHINE_ROW_CALL,
                route = null,
                instance = 0L,
                presentation = 0,
                hasReason = false,
                reason = null,
                callRecord = 99L,
                callGeneration = 3,
                callCounter = 12L,
                externName = "product",
                awaited = true,
                place = NUX_MACHINE_PLACE_CLIENT,
                hasMoment = false,
                momentMillis = 0L,
                endOrNoteCode = 0,
                arguments = arrayOf(
                    NativeMachineArgument("opts", NUX_MACHINE_VALUE_SHAPE, false, 0.0, 0L, "", 2),
                    NativeMachineArgument("android", NUX_MACHINE_VALUE_TEXT, false, 0.0, 0L, "pro_monthly", 0),
                    NativeMachineArgument("trial", NUX_MACHINE_VALUE_BOOLEAN, true, 0.0, 0L, "", 0),
                ),
            ),
            NativeMachineEffect(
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
                place = 0,
                hasMoment = true,
                momentMillis = 55_000L,
                endOrNoteCode = 0,
                arguments = emptyArray(),
            ),
            NativeMachineEffect(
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
                place = 0,
                hasMoment = false,
                momentMillis = 0L,
                endOrNoteCode = 0,
                arguments = emptyArray(),
            ),
        )
        api.presentedResult = arrayOf(
            NativeMachinePresented(
                journey = 1L,
                instance = 7L,
                route = "welcome",
                presentation = 1,
                detents = arrayOf(
                    NativeMachineDetent(0, 0.0),
                    NativeMachineDetent(2, 320.0),
                    NativeMachineDetent(3, 50.0),
                ),
                swipePolicyKind = 0,
                swipeControl = null,
                swipeDownWould = 2,
                swipeBackWould = 0,
                pageJourney = 1L,
                pageInstance = 7L,
            ),
        )
        api.sceneAssetsResult = arrayOf(
            NativeMachineSceneAsset(NUX_MACHINE_ASSET_PLATFORM_FONT, null),
            NativeMachineSceneAsset(NUX_MACHINE_ASSET_PLATFORM_FONT_ITALIC, null),
            NativeMachineSceneAsset(NUX_MACHINE_ASSET_FONT, "fonts/inter.ttf"),
            NativeMachineSceneAsset(NUX_MACHINE_ASSET_PICTURE, "assets/hero.png"),
            NativeMachineSceneAsset(NUX_MACHINE_ASSET_VIDEO, "assets/intro.mp4"),
            NativeMachineSceneAsset(NUX_MACHINE_ASSET_SCRIPT, "scripts/a.lua"),
            NativeMachineSceneAsset(NUX_MACHINE_ASSET_SHADER, "shaders/b.wgsl"),
            NativeMachineSceneAsset(NUX_MACHINE_ASSET_MODEL3D, "models/cube.glb"),
        )

        val session = NuxMachineNativeSession.open(byteArrayOf(1, 2), api)
        assertEquals(42L, session.planName)
        assertEquals(setOf("client_ev"), session.startEvents())

        // World updates track NuxMachineTold accurately.
        session.setPresence(true, 1000L)
        session.setOnline(true, 1000L)
        session.setClear(false, 1000L)
        assertEquals(true, session.told.here)
        assertEquals(true, session.told.online)
        assertEquals(false, session.told.clear)

        // Clock callback returns next epoch millis or Long.MIN_VALUE for out-of-range.
        session.setClock(NuxClock(TimeZone.getTimeZone("UTC")), 1000L)
        val clockCb = api.lastClockCallback!!
        assertTrue(clockCb.nextTimeOfDay(0L, 9, 30) > 0L)
        assertEquals(Long.MIN_VALUE, clockCb.nextTimeOfDay(0L, 99, 0))

        // Start marshals typed values and decodes pre-order call arguments.
        val started = session.startWith(
            "client_ev",
            mapOf(
                "ok" to NuxEventValue.BoolValue(true),
                "count" to NuxEventValue.NumberValue(3.5),
                "plan" to NuxEventValue.TextValue("pro"),
            ),
            nowMillis = 2000L,
        ) as NuxMachineStartOutcome.Started
        assertEquals(4, started.rows.size)
        val callRow = started.rows[1] as NuxieMachineEffectRow.Call
        assertEquals(NuxMachineCallID(99L, 3, 12L), callRow.id)
        assertEquals("product", callRow.externName)
        val shape = callRow.arguments.single().value as NuxMachineValue.ShapeValue
        assertEquals(
            listOf(
                NuxMachineValue.NamedField("android", NuxMachineValue.TextValue("pro_monthly")),
                NuxMachineValue.NamedField("trial", NuxMachineValue.BoolValue(true)),
            ),
            shape.fields,
        )
        assertEquals(NuxieMachineEffectRow.WakeAt(55_000L), started.rows[2])
        assertEquals(NuxieMachineEffectRow.End(NuxMachineEnding.FINISHED, null), started.rows[3])

        // Presented stack maps detents and swipe policies.
        val presented = session.readPresented().single()
        assertEquals(NuxMachineShown(1L, 7L), presented.shown)
        assertEquals(NuxMachinePresentation.SHEET, presented.presentation)
        assertEquals(
            listOf(
                NuxMachineDetent.Medium,
                NuxMachineDetent.Points(320.0),
                NuxMachineDetent.Fraction(0.5),
            ),
            presented.detents,
        )
        assertEquals(NuxMachineSwipeWould.CLOSES, presented.swipeDown)
        assertEquals(NuxMachineSwipeWould.STAYS, presented.swipeBack)

        // Scene assets map VIDEO = 6 and MODEL3D = 9 alongside fonts, pictures, scripts, shaders.
        assertEquals(9, NUX_MACHINE_ASSET_MODEL3D)
        val assets = session.sceneAssets()
        assertEquals(
            listOf(
                NuxieMachineSceneAsset.PlatformFont(0, italic = false),
                NuxieMachineSceneAsset.PlatformFont(1, italic = true),
                NuxieMachineSceneAsset.Font(2, "fonts/inter.ttf"),
                NuxieMachineSceneAsset.Picture(3, "assets/hero.png"),
                NuxieMachineSceneAsset.Video(4, "assets/intro.mp4"),
                NuxieMachineSceneAsset.Script(5, "scripts/a.lua"),
                NuxieMachineSceneAsset.Shader(6, "shaders/b.wgsl"),
                NuxieMachineSceneAsset.Model3d(7, "models/cube.glb"),
            ),
            assets,
        )

        // Press marshaling preserves command-created object ID, path segments, and row keys (UNIV-8200).
        val sceneObj = NuxieSceneObject(
            objectKind = 2,
            localId = 0L,
            createdId = 777L,
            path = listOf(NuxieScenePathSegment(artboardGlobalId = 5, localId = 19L)),
            rowKeys = listOf(NuxieSceneRowKey(artboardGlobalId = 5, hostLocalId = 20L, key = byteArrayOf(9, 8))),
        )
        session.scenePress(NuxMachineShown(1L, 7L), sceneObj, 3000L)
        assertEquals(2, api.lastPressObjectKind)
        assertEquals(777L, api.lastPressCreatedId)
        assertArrayEquals(intArrayOf(5), api.lastPressPathArtboards)
        assertArrayEquals(longArrayOf(19L), api.lastPressPathLocals)
        assertArrayEquals(byteArrayOf(9, 8), api.lastPressRowKeyBytes!![0])

        // Unknown instance on scenePress is passed over cleanly with no fault.
        api.nextScenePressStatus = NUX_MACHINE_UNKNOWN_INSTANCE
        assertTrue(session.scenePress(NuxMachineShown(1L, 999L), sceneObj, 3001L).isEmpty())

        // Control and swipe marshaling + call 3-tuple asked/arrival/reply.
        session.sceneSwipe(NuxMachineShown(1L, 7L), sceneObj, NuxiePlayerSwipeDirection.LEFT, 3100L)
        assertEquals(1, api.lastSwipeDirection)
        session.sceneControl(NuxMachineShown(1L, 7L), sceneObj, NuxMachineControlEvent.CHANGE, "hi", 3200L)
        assertEquals("hi", api.lastControlText)
        api.nextSceneControlStatus = NUX_MACHINE_UNKNOWN_INSTANCE
        assertEquals(null, session.sceneControl(NuxMachineShown(1L, 7L), sceneObj, NuxMachineControlEvent.CHANGE, "gone", 3201L))
        api.nextSceneControlStatus = NUX_MACHINE_NOT_AN_ISLAND
        assertEquals(null, session.sceneControl(NuxMachineShown(1L, 7L), sceneObj, NuxMachineControlEvent.SUBMIT, null, 3202L))
        val cid = NuxMachineCallID(99L, 3, 12L)
        assertEquals(
            NuxMachineCallArrivalJson(send = "server_fn", argumentsJson = """{"k":"v"}"""),
            session.callArrivalJson(cid),
        )
        assertEquals(NuxMachineAskedResult.REPLIED, session.asked(cid, byteArrayOf(1), 3300L))
        session.reply(cid, NuxMachineReply.Failure(NuxMachineFailure(NuxMachineFailure.Code.OFFLINE, "net", "offline")), 3400L)

        // Sync CAPI helpers: reportSaids, heldCopy, taken(through)
        api.reportSaidsResult = listOf(
            Triple(10L, NuxMachineSaidKind.START.cKind, byteArrayOf(0x01, 0x02)),
            Triple(11L, NuxMachineSaidKind.ENDING.cKind, byteArrayOf(0x03)),
        )
        api.heldCopyResult = NuxMachineHeldCopy(id = 42uL, generation = 3u, entry = 7u)
        val saids = session.reportSaids()
        assertEquals(2, saids.size)
        assertEquals(10uL, saids[0].number)
        assertEquals(NuxMachineSaidKind.START, saids[0].kind)
        assertArrayEquals(byteArrayOf(0x01, 0x02), saids[0].bytes)
        assertEquals(11uL, saids[1].number)
        assertEquals(NuxMachineSaidKind.ENDING, saids[1].kind)
        assertEquals(NuxMachineHeldCopy(id = 42uL, generation = 3u, entry = 7u), session.heldCopy())
        session.taken(through = 11uL)
        assertEquals(listOf(11L), api.takenNumbers)

        session.close()
        assertEquals(1, api.freeCount)
        assertNull(runCatching { session.disk() }.getOrNull())
    }

    @Test
    fun refusedOpenAndStatusCodesMapToStructuredNuxMachineErrors() {
        val api = RecordingMachineNativeApi()
        api.nextOpenStatus = NUX_MACHINE_REFUSED
        api.nextOpenRefusal = "plan refused: bad version\n"
        val openErr = runCatching { NuxMachineNativeSession.open(byteArrayOf(0), api) }
            .exceptionOrNull()
        assertTrue(openErr is NuxMachineError.BytesRefused)
        assertTrue(openErr!!.message!!.contains("bad version"))

        NuxMachineNativeSession.checkDeliveryStatus(NUX_MACHINE_OK, "presence")
        assertTrue(runCatching { NuxMachineNativeSession.checkStatus(NUX_MACHINE_ENDED, "wake") }.exceptionOrNull() is NuxMachineError.Ended)
        assertTrue(runCatching { NuxMachineNativeSession.checkStatus(NUX_MACHINE_UNKNOWN_CALL, "reply") }.exceptionOrNull() is NuxMachineError.UnknownCall)
        assertTrue(runCatching { NuxMachineNativeSession.checkStatus(NUX_MACHINE_NO_RECORD, "wake") }.exceptionOrNull() is NuxMachineError.NoRecord)
        assertTrue(runCatching { NuxMachineNativeSession.checkStatus(NUX_MACHINE_SERVER_UNAVAILABLE, "copy") }.exceptionOrNull() is NuxMachineError.ServerUnavailable)
        assertTrue(runCatching { NuxMachineNativeSession.checkStatus(NUX_MACHINE_UNKNOWN_RESOURCE, "setResource") }.exceptionOrNull() is NuxMachineError.UnknownResource)
        assertTrue(runCatching { NuxMachineNativeSession.checkStatus(NUX_MACHINE_RESOURCE_DOES_NOT_FIT, "setResource") }.exceptionOrNull() is NuxMachineError.ResourceDoesNotFit)
        assertTrue(runCatching { NuxMachineNativeSession.checkStatus(NUX_MACHINE_FAULTED, "step") }.exceptionOrNull() is NuxMachineError.Fault)
    }

    @Test
    fun fitContentDetentKind4DecodesToFitContent() {
        val api = RecordingMachineNativeApi()
        api.presentedResult = arrayOf(
            NativeMachinePresented(
                journey = 2L,
                instance = 11L,
                route = "fit_sheet",
                presentation = 1,
                detents = arrayOf(
                    NativeMachineDetent(4, 0.0),
                    NativeMachineDetent(0, 0.0),
                    NativeMachineDetent(2, 320.0),
                ),
                swipePolicyKind = 0,
                swipeControl = null,
                swipeDownWould = 2,
                swipeBackWould = -1,
                pageJourney = 2L,
                pageInstance = 11L,
            ),
        )
        val session = NuxMachineNativeSession.open(byteArrayOf(1), api)
        val presented = session.readPresented().single()
        assertEquals(
            listOf(
                NuxMachineDetent.FitContent,
                NuxMachineDetent.Medium,
                NuxMachineDetent.Points(320.0),
            ),
            presented.detents,
        )
        session.close()
    }

    @Test
    fun faultedDeliveryDrainsPrecedingAndTerminalEffectRows() {
        val api = RecordingMachineNativeApi()
        api.wakeStatusResult = NUX_MACHINE_FAULTED
        api.effectsResult = arrayOf(
            NativeMachineEffect(
                kind = NUX_MACHINE_ROW_DISMISS,
                route = null,
                instance = 0L,
                presentation = 0,
                hasReason = true,
                reason = "before_fault",
                callRecord = 0L,
                callGeneration = 0,
                callCounter = 0L,
                externName = null,
                awaited = false,
                place = 0,
                hasMoment = false,
                momentMillis = 0L,
                endOrNoteCode = 0,
                arguments = emptyArray(),
            ),
            NativeMachineEffect(
                kind = NUX_MACHINE_ROW_END,
                route = null,
                instance = 0L,
                presentation = 0,
                hasReason = true,
                reason = "step.boom",
                callRecord = 0L,
                callGeneration = 0,
                callCounter = 0L,
                externName = null,
                awaited = false,
                place = 0,
                hasMoment = false,
                momentMillis = 0L,
                endOrNoteCode = 2,
                arguments = emptyArray(),
            ),
        )
        val session = NuxMachineNativeSession.open(byteArrayOf(1), api)
        val fault = runCatching { session.wake(5000L) }.exceptionOrNull() as? NuxMachineError.Fault
        assertNotNull("Expected NuxMachineError.Fault with drained rows", fault)
        assertEquals(2, fault!!.rows.size)
        assertEquals(NuxieMachineEffectRow.Dismiss("before_fault"), fault.rows[0])
        assertEquals(NuxieMachineEffectRow.End(ending = null, faultCode = "step.boom"), fault.rows[1])
        session.close()
    }

    @Test
    fun standaloneSessionResourcesResumeCallLibraryAndTypedErrors() {
        val api = RecordingMachineNativeApi()
        api.resourceInfosResult = arrayOf(
            NativeMachineResourceInfo(
                name = "user_profile",
                valueKind = NUX_MACHINE_VALUE_SHAPE,
                optional = false,
                place = NUX_MACHINE_PLACE_CLIENT,
                hostSettable = true,
            ),
            NativeMachineResourceInfo(
                name = "device",
                valueKind = NUX_MACHINE_VALUE_SHAPE,
                optional = false,
                place = NUX_MACHINE_PLACE_CLIENT,
                hostSettable = false,
            ),
        )
        api.resumeResult = true
        api.roundRefusalStatus = NUX_MACHINE_SERVER_UNAVAILABLE
        api.effectsResult = arrayOf(
            NativeMachineEffect(
                kind = NUX_MACHINE_ROW_CALL,
                route = null,
                instance = 0L,
                presentation = 0,
                hasReason = false,
                reason = null,
                callRecord = 7L,
                callGeneration = 1,
                callCounter = 42L,
                externName = "open_link",
                awaited = false,
                place = NUX_MACHINE_PLACE_CLIENT,
                hasMoment = false,
                momentMillis = 0L,
                endOrNoteCode = 0,
                arguments = arrayOf(
                    NativeMachineArgument("delay", NUX_MACHINE_VALUE_DURATION, false, 0.0, 2500L, "", 0),
                    NativeMachineArgument("tags", NUX_MACHINE_VALUE_LIST, false, 0.0, 0L, "", 2),
                    NativeMachineArgument("", NUX_MACHINE_VALUE_TEXT, false, 0.0, 0L, "alpha", 0),
                    NativeMachineArgument("", NUX_MACHINE_VALUE_TEXT, false, 0.0, 0L, "beta", 0),
                ),
                library = "nux/app",
            ),
        )

        val session = NuxMachineNativeSession.openStandalone(byteArrayOf(30), api)
        assertTrue(api.openedStandalone)

        val resources = session.resources()
        assertEquals(2, resources.size)
        assertEquals("user_profile", resources[0].name)
        assertTrue(resources[0].hostSettable)
        assertFalse(resources[1].hostSettable)

        val (resumed, resumeRows) = session.resume(1_000L)
        assertTrue(resumed)
        val callRow = resumeRows.single() as NuxieMachineEffectRow.Call
        assertEquals("nux/app", callRow.library)
        assertEquals("open_link", callRow.externName)
        assertEquals(NuxMachineValue.DurationValue(2500L), callRow.arguments[0].value)
        assertEquals(
            NuxMachineValue.ListValue(
                listOf(NuxMachineValue.TextValue("alpha"), NuxMachineValue.TextValue("beta")),
            ),
            callRow.arguments[1].value,
        )

        session.setResource("tier", NuxMachineValue.TextValue("pro"), 1_500L)
        assertEquals("tier", api.lastSetResourceName)
        session.setResourceJson("user_profile", """{"name":"Alex"}""", 2_000L)
        assertEquals("user_profile", api.lastSetResourceJson?.first)
        assertEquals("""{"name":"Alex"}""", api.lastSetResourceJson?.second)

        assertEquals(NUX_MACHINE_SERVER_UNAVAILABLE, session.takeRoundRefusal())
        assertNull(session.takeRoundRefusal())

        api.nextSetResourceStatus = NUX_MACHINE_UNKNOWN_RESOURCE
        assertTrue(
            runCatching { session.setResourceJson("missing", "{}", 2_100L) }.exceptionOrNull()
                is NuxMachineError.UnknownResource,
        )
        api.nextSetResourceStatus = NUX_MACHINE_RESOURCE_DOES_NOT_FIT
        assertTrue(
            runCatching { session.setResourceJson("device", "{}", 2_200L) }.exceptionOrNull()
                is NuxMachineError.ResourceDoesNotFit,
        )
        api.nextSetResourceStatus = NUX_MACHINE_SERVER_UNAVAILABLE
        assertTrue(
            runCatching { session.setResourceJson("user_profile", "{}", 2_300L) }.exceptionOrNull()
                is NuxMachineError.ServerUnavailable,
        )
        session.close()
    }

    @Test
    fun webSurfaceEntryFilteringOpenEffectAndResumeCancelMarshaling() {
        val api = RecordingMachineNativeApi()
        api.startEventsResult = arrayOf(
            NativeMachineStartEvent("native_ev", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            NativeMachineStartEvent("web_ev", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_WEB),
            NativeMachineStartEvent("server_ev", NUX_MACHINE_PLACE_SERVER, NUX_MACHINE_ENTRY_SURFACE_SERVER),
        )
        api.startEntrySurfaceByIndex[0] = NUX_MACHINE_ENTRY_SURFACE_CLIENT
        api.startEntrySurfaceByIndex[1] = NUX_MACHINE_ENTRY_SURFACE_WEB
        api.startEntrySurfaceByIndex[2] = NUX_MACHINE_ENTRY_SURFACE_SERVER
        api.startEntryClientReadsByIndex[0] = intArrayOf(1)
        api.startEntryClientReadsByIndex[1] = intArrayOf(2)

        api.effectsResult = arrayOf(
            NativeMachineEffect(
                kind = NUX_MACHINE_ROW_OPEN_WEB_SURFACE,
                route = "checkout",
                instance = 0L,
                presentation = 0,
                hasReason = false,
                reason = null,
                callRecord = 0L,
                callGeneration = 0,
                callCounter = 0L,
                externName = null,
                awaited = false,
                place = 0,
                hasMoment = false,
                momentMillis = 0L,
                endOrNoteCode = 0,
                arguments = arrayOf(
                    NativeMachineArgument("step", NUX_MACHINE_VALUE_NUMBER, false, 3.0, 0L, "", 0),
                    NativeMachineArgument("tags", NUX_MACHINE_VALUE_LIST, false, 0.0, 0L, "", 2),
                    NativeMachineArgument("", NUX_MACHINE_VALUE_TEXT, false, 0.0, 0L, "sleep", 0),
                    NativeMachineArgument("", NUX_MACHINE_VALUE_TEXT, false, 0.0, 0L, "focus", 0),
                ),
                webQuery = "coupon=SAVE20",
                webParamNames = arrayOf("plan", "cycle"),
                webParamValues = arrayOf("pro", "annual"),
            ),
        )

        val session = NuxMachineNativeSession.open(byteArrayOf(1), api)
        assertEquals(setOf("native_ev"), session.startEvents())
        assertArrayEquals(intArrayOf(1), session.startClientReadIdsForEvent("native_ev"))
        assertArrayEquals(IntArray(0), session.startClientReadIdsForEvent("web_ev"))
        assertEquals(NUX_MACHINE_ENTRY_SURFACE_CLIENT, session.startEntrySurface(0))
        assertEquals(NUX_MACHINE_ENTRY_SURFACE_WEB, session.startEntrySurface(1))

        val started = session.startWith("native_ev", emptyMap(), 1_000L) as NuxMachineStartOutcome.Started
        val openRow = started.rows.single() as NuxieMachineEffectRow.OpenWebSurface
        assertEquals("checkout", openRow.route)
        assertEquals("coupon=SAVE20", openRow.query)
        assertEquals(mapOf("plan" to "pro", "cycle" to "annual"), openRow.params)
        assertEquals(
            listOf(
                NuxMachineValue.NamedField("step", NuxMachineValue.NumberValue(3.0)),
                NuxMachineValue.NamedField(
                    "tags",
                    NuxMachineValue.ListValue(
                        listOf(NuxMachineValue.TextValue("sleep"), NuxMachineValue.TextValue("focus")),
                    ),
                ),
            ),
            openRow.persistedState,
        )

        api.isWaitingWebSurfaceResult = true
        assertTrue(session.isWaitingWebSurface())

        api.effectsResult = arrayOf(
            NativeMachineEffect(
                kind = NUX_MACHINE_ROW_PRESENT,
                route = "done",
                instance = 12L,
                presentation = 1,
                hasReason = false,
                reason = null,
                callRecord = 0L,
                callGeneration = 0,
                callCounter = 0L,
                externName = null,
                awaited = false,
                place = 0,
                hasMoment = false,
                momentMillis = 0L,
                endOrNoteCode = 0,
                arguments = emptyArray(),
            ),
        )
        val resumeRows = session.webSurfaceResume(
            route = "done",
            params = listOf("ord_1", "pro"),
            stateJson = """{"paid":true}""",
            returnMode = WebReturnMode.GO,
            nowMillis = 2_000L,
        )
        assertNotNull(resumeRows)
        assertEquals(1, resumeRows!!.size)
        assertEquals("done", api.lastWebSurfaceResumeRoute)
        assertEquals(listOf("ord_1", "pro"), api.lastWebSurfaceResumeParams)
        assertEquals("""{"paid":true}""", api.lastWebSurfaceResumeStateJson)
        assertEquals(NUX_MACHINE_WEB_RETURN_GO, api.lastWebSurfaceResumeMode)

        // PUSH and REPLACE return modes map to their corresponding v0.13.0 C enum values.
        assertNotNull(session.webSurfaceResume("summary", emptyList(), "{}", WebReturnMode.PUSH, 2_010L))
        assertEquals(NUX_MACHINE_WEB_RETURN_PUSH, api.lastWebSurfaceResumeMode)
        assertNotNull(session.webSurfaceResume("summary", listOf("tier"), "", WebReturnMode.REPLACE, 2_020L))
        assertEquals(NUX_MACHINE_WEB_RETURN_REPLACE, api.lastWebSurfaceResumeMode)

        // Non-faulting refusals return null cleanly without throwing Fault.
        api.nextWebSurfaceResumeStatus = NUX_MACHINE_VALUE_NOT_CARRIED
        assertNull(session.webSurfaceResume("bad", emptyList(), "", WebReturnMode.REPLACE, 2_100L))
        api.nextWebSurfaceResumeStatus = NUX_MACHINE_NO_RECORD
        assertNull(session.webSurfaceResume("bad", emptyList(), "", WebReturnMode.PUSH, 2_150L))

        // Unavailable JNI symbols fail fast with Fault rather than silently falling back.
        api.nextWebSurfaceResumeStatus = NUX_MACHINE_JNI_UNAVAILABLE
        assertTrue(
            runCatching {
                session.webSurfaceResume("bad", emptyList(), "", WebReturnMode.PUSH, 2_200L)
            }.exceptionOrNull() is NuxMachineError.Fault,
        )

        api.nextWebSurfaceCancelStatus = NUX_MACHINE_OK
        api.effectsResult = emptyArray()
        assertEquals(emptyList<NuxieMachineEffectRow>(), session.webSurfaceCancel(2_300L))
        assertEquals(1, api.webSurfaceCancelCount)

        api.nextWebSurfaceCancelStatus = NUX_MACHINE_NO_RECORD
        assertNull(session.webSurfaceCancel(2_400L))
        api.nextWebSurfaceCancelStatus = NUX_MACHINE_VALUE_NOT_CARRIED
        assertNull(session.webSurfaceCancel(2_450L))
        api.nextWebSurfaceCancelStatus = NUX_MACHINE_JNI_UNAVAILABLE
        assertTrue(
            runCatching { session.webSurfaceCancel(2_500L) }.exceptionOrNull() is NuxMachineError.Fault,
        )

        api.isWaitingWebSurfaceStatus = NUX_MACHINE_JNI_UNAVAILABLE
        assertTrue(
            runCatching { session.isWaitingWebSurface() }.exceptionOrNull() is NuxMachineError.Fault,
        )
        api.startEntrySurfaceStatus = NUX_MACHINE_JNI_UNAVAILABLE
        assertTrue(
            runCatching { session.startEntrySurface(0) }.exceptionOrNull() is NuxMachineError.Fault,
        )
        session.close()
    }

    @Test
    fun openWebSurfaceEffectHandlesEmptyOptionalMetadataAndResumeCancelFaultDrainsRows() {
        val api = RecordingMachineNativeApi()
        api.effectsResult = arrayOf(
            NativeMachineEffect(
                kind = NUX_MACHINE_ROW_OPEN_WEB_SURFACE,
                route = "billing",
                instance = 0L,
                presentation = 0,
                hasReason = false,
                reason = null,
                callRecord = 0L,
                callGeneration = 0,
                callCounter = 0L,
                externName = null,
                awaited = false,
                place = 0,
                hasMoment = false,
                momentMillis = 0L,
                endOrNoteCode = 0,
                arguments = emptyArray(),
                webQuery = "",
                webParamNames = emptyArray(),
                webParamValues = emptyArray(),
            ),
        )
        val session = NuxMachineNativeSession.open(byteArrayOf(1), api)
        val started = session.startWith("go", emptyMap(), 1_000L) as NuxMachineStartOutcome.Started
        val openRow = started.rows.single() as NuxieMachineEffectRow.OpenWebSurface
        assertEquals("billing", openRow.route)
        assertEquals("", openRow.query)
        assertTrue(openRow.params.isEmpty())
        assertTrue(openRow.persistedState.isEmpty())

        // Fault during webSurfaceResume drains terminal effect rows onto NuxMachineError.Fault.
        api.nextWebSurfaceResumeStatus = NUX_MACHINE_FAULTED
        api.effectsResult = arrayOf(
            NativeMachineEffect(
                kind = NUX_MACHINE_ROW_END,
                route = null,
                instance = 0L,
                presentation = 0,
                hasReason = true,
                reason = "web.resume.fault",
                callRecord = 0L,
                callGeneration = 0,
                callCounter = 0L,
                externName = null,
                awaited = false,
                place = 0,
                hasMoment = false,
                momentMillis = 0L,
                endOrNoteCode = 2,
                arguments = emptyArray(),
            ),
        )
        val resumeFault = runCatching {
            session.webSurfaceResume("thanks", emptyList(), "{}", WebReturnMode.REPLACE, 2_000L)
        }.exceptionOrNull() as? NuxMachineError.Fault
        assertNotNull(resumeFault)
        assertEquals(
            listOf(NuxieMachineEffectRow.End(ending = null, faultCode = "web.resume.fault")),
            resumeFault!!.rows,
        )

        // Fault during webSurfaceCancel likewise drains terminal effect rows.
        api.nextWebSurfaceCancelStatus = NUX_MACHINE_FAULTED
        val cancelFault = runCatching { session.webSurfaceCancel(2_100L) }.exceptionOrNull() as? NuxMachineError.Fault
        assertNotNull(cancelFault)
        assertEquals(1, cancelFault!!.rows.size)
        session.close()
    }

    @Test
    fun nativePlanHandleLifecycleStartMetadataAndSessionReuse() {
        val api = RecordingMachineNativeApi().apply {
            planOpenStatus = NUX_MACHINE_OK
            planStartEventsResult = arrayOf(
                NativeMachinePlanStartEvent("quick_open", NUX_MACHINE_PLACE_CLIENT, requiresServerAnswers = false),
                NativeMachinePlanStartEvent("promo_open", NUX_MACHINE_PLACE_CLIENT, requiresServerAnswers = true),
                NativeMachinePlanStartEvent("server_push", NUX_MACHINE_PLACE_SERVER, requiresServerAnswers = true),
            )
            planStartRequiresServerByIndex[0] = false
            planStartRequiresServerByIndex[1] = true
            planStartRequiresServerByIndex[2] = true
            startEventsResult = arrayOf(
                NativeMachineStartEvent("quick_open", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
                NativeMachineStartEvent("promo_open", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            )
            startEntryRequiresServerStatus = NUX_MACHINE_OK
            startEntryRequiresServerByIndex[0] = false
            startEntryRequiresServerByIndex[1] = true
        }

        val factory = NuxMachineNativeSessionFactory(api)
        val plan = factory.openPlan(byteArrayOf(1, 2, 3))
        assertNotNull("Expected shared NuxMachinePlan handle when ABI exports plan_open", plan)
        assertEquals(1, api.planOpenCount)
        assertEquals(0, api.sessionOpenCount)
        assertEquals(77L, plan!!.planName)

        val planStarts = plan.startEvents()
        assertEquals(3, planStarts.size)
        assertEquals("quick_open", planStarts[0].event)
        assertFalse(planStarts[0].isServer)
        assertFalse(planStarts[0].requiresServerAnswers)
        assertEquals("promo_open", planStarts[1].event)
        assertFalse(planStarts[1].isServer)
        assertTrue(planStarts[1].requiresServerAnswers)
        assertEquals("server_push", planStarts[2].event)
        assertTrue(planStarts[2].isServer)
        assertTrue(planStarts[2].requiresServerAnswers)

        assertFalse(plan.startEntryRequiresServerAnswers(0))
        assertTrue(plan.startEntryRequiresServerAnswers(1))

        val session1 = plan.openSession() as NuxMachineNativeSession
        val session2 = plan.openStandaloneSession() as NuxMachineNativeSession
        assertEquals(1, api.sessionOpenPlanCount)
        assertEquals(1, api.sessionOpenPlanStandaloneCount)
        assertEquals(0, api.sessionOpenCount)
        assertFalse(session1.requiresServerGateOnStart("quick_open"))
        assertTrue(session1.requiresServerGateOnStart("promo_open"))
        assertTrue("Unknown event must fail closed", session1.requiresServerGateOnStart("missing_event"))
        assertTrue("Plan-wide requiresServerGateOnStart must return true if any client entry needs server", session1.requiresServerGateOnStart())

        // Adding any server-placed start entry forces ALL client events on the plan to fail closed
        // so a local launch cannot race a live server-started copy.
        api.startEventsResult = arrayOf(
            NativeMachineStartEvent("quick_open", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
            NativeMachineStartEvent("server_push", NUX_MACHINE_PLACE_SERVER, NUX_MACHINE_ENTRY_SURFACE_SERVER),
        )
        assertTrue(session1.requiresServerGateOnStart("quick_open"))
        assertTrue(session1.requiresServerGateOnStart())

        // Busy free keeps handle alive until retry succeeds; double close is idempotent.
        api.nextPlanFreeStatus = NUX_MACHINE_BUSY
        plan.close()
        assertEquals(1, api.planFreeCount)
        assertFalse(plan.startEntryRequiresServerAnswers(0))

        api.nextPlanFreeStatus = NUX_MACHINE_OK
        plan.close()
        plan.close()
        assertEquals(2, api.planFreeCount)

        val closedErr = runCatching { plan.openSession() }.exceptionOrNull()
        assertTrue("Opening session from closed plan must throw Ended, got: $closedErr", closedErr is NuxMachineError.Ended)

        // Sessions opened before plan.close() remain usable.
        assertFalse(session1.startEntryRequiresServerAnswers(0))
        session1.close()
        session2.close()
    }

    @Test
    fun nativePlanOpenRefusalAndUnavailableFallback() {
        val refusedApi = RecordingMachineNativeApi().apply {
            planOpenStatus = NUX_MACHINE_REFUSED
            nextOpenRefusal = "corrupt plan bytes"
        }
        val factoryRefused = NuxMachineNativeSessionFactory(refusedApi)
        val refusal = runCatching { factoryRefused.openPlan(byteArrayOf(0xFF.toByte())) }.exceptionOrNull()
        assertTrue("Plan refusal must throw BytesRefused, got: $refusal", refusal is NuxMachineError.BytesRefused)
        assertEquals("corrupt plan bytes", refusal?.message)

        val legacyApi = RecordingMachineNativeApi().apply {
            planOpenStatus = NUX_MACHINE_JNI_UNAVAILABLE
        }
        assertNull(
            "openPlan must return null on older runtime lacking nux_machine_plan_open",
            NuxMachineNativeSessionFactory(legacyApi).openPlan(byteArrayOf(1)),
        )
    }

    @Test
    fun nativeStartEntryRequiresServerAnswersAndSceneScreenAssetsContracts() {
        val api = RecordingMachineNativeApi().apply {
            startEventsResult = arrayOf(
                NativeMachineStartEvent("open", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
                NativeMachineStartEvent("web_only", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_WEB),
            )
            startEntryRequiresServerStatus = NUX_MACHINE_JNI_UNAVAILABLE
            sceneScreenAssetsStatus = NUX_MACHINE_OK
            sceneScreenAssetsByRoute["first"] = intArrayOf(0, 2)
            sceneScreenAssetsByRoute["empty"] = IntArray(0)
        }
        NuxMachineNativeSession.open(byteArrayOf(1), api).use { session ->
            // Legacy runtime without symbol fails closed.
            assertTrue(session.startEntryRequiresServerAnswers(0))
            assertTrue(session.requiresServerGateOnStart("open"))
            assertTrue(session.requiresServerGateOnStart())

            // When ABI exposes symbol and returns false for client entry, client-ready fast-launch unlocks.
            api.startEntryRequiresServerStatus = NUX_MACHINE_OK
            api.startEntryRequiresServerByIndex[0] = false
            assertFalse(session.startEntryRequiresServerAnswers(0))
            assertFalse(session.requiresServerGateOnStart("open"))
            assertFalse(session.requiresServerGateOnStart())
            // Web-surface entry does not count as a native client-surface entry -> fails closed.
            assertTrue(session.requiresServerGateOnStart("web_only"))

            // Negative index throws Fault.
            assertTrue(runCatching { session.startEntryRequiresServerAnswers(-1) }.exceptionOrNull() is NuxMachineError.Fault)

            // Per-screen assets.
            assertArrayEquals(intArrayOf(0, 2), session.sceneScreenAssets("first"))
            assertArrayEquals(IntArray(0), session.sceneScreenAssets("empty"))
            assertTrue(
                "Unknown route must throw Fault (OUT_OF_RANGE)",
                runCatching { session.sceneScreenAssets("unknown_route") }.exceptionOrNull() is NuxMachineError.Fault,
            )
            api.sceneScreenAssetsStatus = NUX_MACHINE_JNI_UNAVAILABLE
            assertTrue(
                "Unavailable sceneScreenAssets must throw Fault",
                runCatching { session.sceneScreenAssets("first") }.exceptionOrNull() is NuxMachineError.Fault,
            )
        }
    }

    @Test
    fun nativeStartEntryServerReadsReadyContractsAndScreenAssetScopingCapability() {
        val api = RecordingMachineNativeApi().apply {
            startEventsResult = arrayOf(
                NativeMachineStartEvent("quick_open", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
                NativeMachineStartEvent("promo_open", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
                NativeMachineStartEvent("promo_open", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_CLIENT),
                NativeMachineStartEvent("web_only", NUX_MACHINE_PLACE_CLIENT, NUX_MACHINE_ENTRY_SURFACE_WEB),
                NativeMachineStartEvent("server_only", NUX_MACHINE_PLACE_SERVER, NUX_MACHINE_ENTRY_SURFACE_SERVER),
            )
            startEntryServerReadsReadyStatus = NUX_MACHINE_JNI_UNAVAILABLE
            sceneScreenAssetsStatus = NUX_MACHINE_JNI_UNAVAILABLE
            sceneRecordsResult = ByteArray(0)
        }

        NuxMachineNativeSession.open(byteArrayOf(1), api).use { session ->
            // 1. Pinned nux-android-v0.14.0 (symbol absent -> NUX_MACHINE_JNI_UNAVAILABLE) degrades to null
            //    without enumerating startEvents over JNI.
            assertNull(session.startEntryServerReadsReady(0))
            assertNull(session.startEventServerReadsReady("quick_open"))
            assertNull(session.startEventServerReadsReady("promo_open"))
            assertNull(session.startEventServerReadsReadyMap())
            assertEquals(
                "Unavailable start_entry_server_reads_ready must skip JNI startEvents enumeration",
                0,
                api.startEventsCalls,
            )
            assertFalse(
                "supportsScreenAssetScoping must be false when scene_screen_assets symbol is unavailable",
                session.supportsScreenAssetScoping(),
            )

            // 2. When scene_screen_assets is available: true for empty-surface CSS plans, false for legacy .riv plans.
            api.sceneScreenAssetsStatus = NUX_MACHINE_OK
            assertTrue(session.supportsScreenAssetScoping())
            api.sceneRecordsResult = byteArrayOf(0x52, 0x49, 0x56, 0x45)
            assertFalse(
                "Legacy .riv plans with non-empty sceneRecords must fall back to unscoped promotion",
                session.supportsScreenAssetScoping(),
            )
            api.sceneRecordsResult = ByteArray(0)

            // 3. When nux_machine_start_entry_server_reads_ready is exported:
            //    - Single entry ready -> true
            //    - Duplicate event entries combine conservatively with AND (true && false -> false)
            //    - Web/server-surface entries are ignored by client event map
            api.startEntryServerReadsReadyStatus = NUX_MACHINE_OK
            api.startEntryServerReadsReadyByIndex[0] = true
            api.startEntryServerReadsReadyByIndex[1] = true
            api.startEntryServerReadsReadyByIndex[2] = false
            api.startEntryServerReadsReadyByIndex[3] = false
            api.startEntryServerReadsReadyByIndex[4] = false

            assertEquals(true, session.startEntryServerReadsReady(0))
            assertEquals(true, session.startEntryServerReadsReady(1))
            assertEquals(false, session.startEntryServerReadsReady(2))
            assertEquals(true, session.startEventServerReadsReady("quick_open"))
            assertEquals(false, session.startEventServerReadsReady("promo_open"))
            assertNull(session.startEventServerReadsReady("web_only"))
            assertNull(session.startEventServerReadsReady("unknown_event"))
            assertEquals(
                mapOf("quick_open" to true, "promo_open" to false),
                session.startEventServerReadsReadyMap(),
            )

            // Flipping second duplicate entry to true makes promo_open ready.
            api.startEntryServerReadsReadyByIndex[2] = true
            assertEquals(true, session.startEventServerReadsReady("promo_open"))
            assertEquals(
                mapOf("quick_open" to true, "promo_open" to true),
                session.startEventServerReadsReadyMap(),
            )

            // 4. Error handling matches sibling startEntryRequiresServerAnswers.
            assertTrue(
                "Negative startIndex must throw Fault",
                runCatching { session.startEntryServerReadsReady(-1) }.exceptionOrNull() is NuxMachineError.Fault,
            )
            api.startEntryServerReadsReadyStatus = NUX_MACHINE_OUT_OF_RANGE
            assertTrue(
                "OUT_OF_RANGE must throw Fault",
                runCatching { session.startEntryServerReadsReady(99) }.exceptionOrNull() is NuxMachineError.Fault,
            )
        }
    }

    @Test
    fun supportsScreenAssetScopingUsesZeroCopySceneRecordsEmptyQuery() {
        val api = RecordingMachineNativeApi().apply {
            supportsSceneScreenAssetsOverride = true
            sceneRecordsResult = ByteArray(0)
        }
        NuxMachineNativeSession.open(byteArrayOf(1), api).use { session ->
            assertTrue(session.supportsScreenAssetScoping())
            assertEquals(0, api.sceneRecordsCalls)
            assertEquals(1, api.sceneRecordsEmptyCalls)

            api.sceneRecordsResult = byteArrayOf(0x52, 0x49, 0x56, 0x45)
            assertFalse(session.supportsScreenAssetScoping())
            assertEquals(0, api.sceneRecordsCalls)
            assertEquals(2, api.sceneRecordsEmptyCalls)

            api.supportsSceneScreenAssetsOverride = false
            api.sceneRecordsResult = ByteArray(0)
            assertFalse(session.supportsScreenAssetScoping())
            assertEquals(0, api.sceneRecordsCalls)
            assertEquals(2, api.sceneRecordsEmptyCalls)
        }
    }

    @Test
    fun jniStartEntryServerReadsReadyAbiAlignmentAndResolveOptContract() {
        val abiHeader = locateCppSource("nux_machine_abi.h").readText()
        val jniSource = locateCppSource("nux_machine_jni.c").readText()

        // Exact 1-to-1 C ABI signature matching nuxieai/nux#1831 (5a586f2547) nux_machine.h:
        // uint32_t nux_machine_start_entry_server_reads_ready(const NuxMachineSession *session,
        //                                                     size_t start_index,
        //                                                     bool *out_ready);
        val normalizedAbi = abiHeader.replace(Regex("\\s+"), " ")
        assertTrue(
            "nux_machine_abi.h must declare exact nux_machine_start_entry_server_reads_ready signature",
            normalizedAbi.contains(
                "uint32_t nux_machine_start_entry_server_reads_ready(const NuxMachineSession *session, size_t start_index, bool *out_ready);",
            ),
        )

        // Must be resolved via RESOLVE_OPT (never RESOLVE_REQ) so pinned nux-android-v0.14.0 degrades cleanly.
        val normalizedJni = jniSource.replace(Regex("\\s+"), " ")
        assertTrue(
            "nux_machine_jni.c must declare start_entry_server_reads_ready function pointer matching ABI",
            normalizedJni.contains(
                "uint32_t (*start_entry_server_reads_ready)(const NuxMachineSession *session, size_t start_index, bool *out_ready);",
            ),
        )
        assertTrue(
            "nux_machine_jni.c must resolve nux_machine_start_entry_server_reads_ready via RESOLVE_OPT",
            normalizedJni.contains(
                "RESOLVE_OPT(handle, api.start_entry_server_reads_ready, \"nux_machine_start_entry_server_reads_ready\");",
            ),
        )
        assertFalse(
            "nux_machine_jni.c must NOT require nux_machine_start_entry_server_reads_ready via RESOLVE_REQ",
            normalizedJni.contains(
                "RESOLVE_REQ(handle, api.start_entry_server_reads_ready, \"nux_machine_start_entry_server_reads_ready\");",
            ),
        )
        assertTrue(
            "JNI bridge must return NUX_MACHINE_JNI_UNAVAILABLE when optional symbol is absent",
            normalizedJni.contains(
                "Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeStartEntryServerReadsReady",
            ) && normalizedJni.contains(
                "if (api == NULL || api->start_entry_server_reads_ready == NULL) { set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE); return JNI_FALSE; }",
            ),
        )
        assertTrue(
            "JNI bridge must expose capability check nativeSupportsStartEntryServerReadsReady",
            normalizedJni.contains(
                "Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSupportsStartEntryServerReadsReady",
            ),
        )
        val sceneRecordsEmptyIdx = normalizedJni.indexOf(
            "Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSceneRecordsEmpty",
        )
        assertTrue("JNI bridge must expose zero-copy nativeSceneRecordsEmpty", sceneRecordsEmptyIdx >= 0)
        val nextExportIdx = normalizedJni.indexOf("JNIEXPORT ", startIndex = sceneRecordsEmptyIdx)
        val sceneRecordsEmptySnippet = normalizedJni.substring(
            sceneRecordsEmptyIdx,
            if (nextExportIdx > sceneRecordsEmptyIdx) nextExportIdx else normalizedJni.length,
        )
        assertTrue(
            "nativeSceneRecordsEmpty must check len == 0 without copying bytes",
            sceneRecordsEmptySnippet.contains("return (len == 0) ? JNI_TRUE : JNI_FALSE;") &&
                !sceneRecordsEmptySnippet.contains("copy_bytes("),
        )
    }

    @Test
    fun presentationSettledContractAndCapabilities() {
        val api = RecordingMachineNativeApi().apply {
            presentationSettledStatus = NUX_MACHINE_JNI_UNAVAILABLE
        }
        NuxMachineNativeSession.open(byteArrayOf(1), api).use { session ->
            // 1. Pinned nux-android-v0.18.0 (symbol absent): returns null cleanly without invoking JNI.
            assertFalse(session.supportsPresentationSettled)
            assertNull(session.presentationSettled(NuxMachineShown(1L, 10L), 1_000L))
            assertTrue(api.presentationSettledCalls.isEmpty())

            // 2. Symbol exported + OK with empty effects (e.presented-only): returns emptyList() (not null).
            api.presentationSettledStatus = NUX_MACHINE_OK
            api.effectsResult = emptyArray()
            assertTrue(session.supportsPresentationSettled)
            val emptyRows = session.presentationSettled(NuxMachineShown(1L, 10L), 1_500L)
            assertEquals(emptyList<NuxieMachineEffectRow>(), emptyRows)
            assertEquals(listOf(Triple(1L, 10L, 1_500L)), api.presentationSettledCalls)

            // 3. Symbol exported + OK with effect rows from presentationend= action.
            api.effectsResult = arrayOf(
                NativeMachineEffect(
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
                    place = 0,
                    hasMoment = true,
                    momentMillis = 9_000L,
                    endOrNoteCode = 0,
                    arguments = emptyArray(),
                ),
            )
            val wakeRows = session.presentationSettled(NuxMachineShown(1L, 11L), 2_000L)
            assertEquals(listOf(NuxieMachineEffectRow.WakeAt(9_000L)), wakeRows)

            // 4. Stale / no-record / unavailable return null cleanly.
            api.presentationSettledStatus = NUX_MACHINE_UNKNOWN_INSTANCE
            assertNull(session.presentationSettled(NuxMachineShown(1L, 99L), 2_100L))
            api.presentationSettledStatus = NUX_MACHINE_NO_RECORD
            assertNull(session.presentationSettled(NuxMachineShown(1L, 99L), 2_200L))
            api.supportsPresentationSettledOverride = true
            api.presentationSettledStatus = NUX_MACHINE_JNI_UNAVAILABLE
            assertNull(session.presentationSettled(NuxMachineShown(1L, 99L), 2_300L))

            // 5. ENDED throws NuxMachineError.Ended.
            api.presentationSettledStatus = NUX_MACHINE_ENDED
            assertTrue(
                runCatching { session.presentationSettled(NuxMachineShown(1L, 10L), 2_400L) }
                    .exceptionOrNull() is NuxMachineError.Ended,
            )

            // 6. FAULTED throws NuxMachineError.Fault preserving leftover rows.
            api.presentationSettledStatus = NUX_MACHINE_FAULTED
            api.effectsResult = arrayOf(
                NativeMachineEffect(
                    kind = NUX_MACHINE_ROW_END,
                    route = null,
                    instance = 0L,
                    presentation = 0,
                    hasReason = true,
                    reason = "boom",
                    callRecord = 0L,
                    callGeneration = 0,
                    callCounter = 0L,
                    externName = null,
                    awaited = false,
                    place = 0,
                    hasMoment = false,
                    momentMillis = 0L,
                    endOrNoteCode = 2, // NUX_MACHINE_END_FAULT
                    arguments = emptyArray(),
                ),
            )
            val fault = runCatching {
                session.presentationSettled(NuxMachineShown(1L, 10L), 2_500L)
            }.exceptionOrNull() as? NuxMachineError.Fault
            assertNotNull("Expected Fault on NUX_MACHINE_FAULTED", fault)
            assertEquals(1, fault!!.rows.size)
        }

        // 7. Closed session throws NuxMachineError.Ended when capability is enabled.
        val closedApi = RecordingMachineNativeApi().apply {
            presentationSettledStatus = NUX_MACHINE_OK
        }
        val closedSession = NuxMachineNativeSession.open(byteArrayOf(1), closedApi)
        closedSession.close()
        assertTrue(
            runCatching { closedSession.presentationSettled(NuxMachineShown(1L, 10L), 3_000L) }
                .exceptionOrNull() is NuxMachineError.Ended,
        )
    }

    @Test
    fun jniPresentationSettledAbiAlignmentAndResolveOptContract() {
        val abiHeader = locateCppSource("nux_machine_abi.h").readText()
        val jniSource = locateCppSource("nux_machine_jni.c").readText()

        // Exact 1-to-1 C ABI signature matching nux@92824652dc52 (PRMP v40) nux_machine.h:
        // uint32_t nux_machine_presentation_settled(NuxMachineSession *session, uint64_t journey,
        //                                           uint64_t instance, int64_t now);
        val normalizedAbi = abiHeader.replace(Regex("\\s+"), " ")
        assertTrue(
            "nux_machine_abi.h must declare exact nux_machine_presentation_settled signature",
            normalizedAbi.contains(
                "uint32_t nux_machine_presentation_settled(NuxMachineSession *session, uint64_t journey, uint64_t instance, int64_t now);",
            ),
        )

        // Must be resolved via RESOLVE_OPT (never RESOLVE_REQ) while pinned nux-android-v0.18.0 predates it.
        val normalizedJni = jniSource.replace(Regex("\\s+"), " ")
        assertTrue(
            "nux_machine_jni.c must declare presentation_settled function pointer matching ABI",
            normalizedJni.contains(
                "uint32_t (*presentation_settled)(NuxMachineSession *session, uint64_t journey, uint64_t instance, int64_t now);",
            ),
        )
        assertTrue(
            "nux_machine_jni.c must resolve nux_machine_presentation_settled via RESOLVE_OPT",
            normalizedJni.contains(
                "RESOLVE_OPT(handle, api.presentation_settled, \"nux_machine_presentation_settled\");",
            ),
        )
        assertFalse(
            "nux_machine_jni.c must NOT require nux_machine_presentation_settled via RESOLVE_REQ",
            normalizedJni.contains(
                "RESOLVE_REQ(handle, api.presentation_settled, \"nux_machine_presentation_settled\");",
            ),
        )
        assertTrue(
            "JNI bridge must expose capability probe nativeSupportsPresentationSettled",
            normalizedJni.contains(
                "Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSupportsPresentationSettled",
            ),
        )
        assertTrue(
            "JNI bridge must expose nativePresentationSettled with unavailable and null-handle guards",
            normalizedJni.contains(
                "Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativePresentationSettled",
            ) && normalizedJni.contains(
                "if (api == NULL || api->presentation_settled == NULL) { return NUX_MACHINE_JNI_UNAVAILABLE; }",
            ),
        )
        assertTrue(
            "nux_machine_jni.c must resolve nux_machine_slot via RESOLVE_OPT and expose nativeSlot",
            normalizedJni.contains("RESOLVE_OPT(handle, api.slot, \"nux_machine_slot\");") &&
                normalizedJni.contains("Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSlot"),
        )
    }

    @Test
    fun slotDecodesScalarValuesAndPropagatesErrors() {
        val api = RecordingMachineNativeApi().apply {
            slotsByName["top_presented"] = NativeMachineSlotValue(NUX_MACHINE_VALUE_BOOLEAN, true, 0.0, null)
            slotsByName["pack_settled_count"] = NativeMachineSlotValue(NUX_MACHINE_VALUE_NUMBER, false, 2.0, null)
            slotsByName["label"] = NativeMachineSlotValue(NUX_MACHINE_VALUE_TEXT, false, 0.0, "live")
            slotsByName["mode"] = NativeMachineSlotValue(NUX_MACHINE_VALUE_ENUM, false, 0.0, "ready")
            slotsByName["empty"] = NativeMachineSlotValue(NUX_MACHINE_VALUE_NONE, false, 0.0, null)
        }
        NuxMachineNativeSession.open(byteArrayOf(1), api).use { session ->
            assertEquals(NuxMachineValue.BoolValue(true), session.slot("top_presented"))
            assertEquals(NuxMachineValue.NumberValue(2.0), session.slot("pack_settled_count"))
            assertEquals(NuxMachineValue.TextValue("live"), session.slot("label"))
            assertEquals(NuxMachineValue.EnumValue("ready"), session.slot("mode"))
            assertEquals(NuxMachineValue.NothingValue, session.slot("empty"))
            assertTrue(
                runCatching { session.slot("missing") }.exceptionOrNull() is NuxMachineError.Fault,
            )
        }
    }

    private fun locateCppSource(fileName: String): java.io.File {
        var directory: java.nio.file.Path? = java.nio.file.Path.of("").toAbsolutePath()
        while (directory != null) {
            val direct = directory.resolve("nuxie-android/src/main/cpp/$fileName")
            if (java.nio.file.Files.isRegularFile(direct)) return direct.toFile()
            val moduleRelative = directory.resolve("src/main/cpp/$fileName")
            if (java.nio.file.Files.isRegularFile(moduleRelative)) return moduleRelative.toFile()
            directory = directory.parent
        }
        error("Could not locate $fileName from ${java.nio.file.Path.of("").toAbsolutePath()}")
    }
}

internal class RecordingMachineNativeApi : NuxMachineNativeApi {
    override var isAvailable: Boolean = true
    override var isSceneWriterTableComplete: Boolean = true
    override var supportsScenePress: Boolean = true
    var supportsSceneScreenAssetsOverride: Boolean? = null
    override val supportsSceneScreenAssets: Boolean
        get() = supportsSceneScreenAssetsOverride ?: (sceneScreenAssetsStatus != NUX_MACHINE_JNI_UNAVAILABLE)
    var supportsStartEntryServerReadsReadyOverride: Boolean? = null
    override val supportsStartEntryServerReadsReady: Boolean
        get() = supportsStartEntryServerReadsReadyOverride
            ?: (startEntryServerReadsReadyStatus != NUX_MACHINE_JNI_UNAVAILABLE)
    var supportsPresentationSettledOverride: Boolean? = null
    override val supportsPresentationSettled: Boolean
        get() = supportsPresentationSettledOverride
            ?: (presentationSettledStatus != NUX_MACHINE_JNI_UNAVAILABLE)

    var nextOpenStatus: Int = NUX_MACHINE_OK
    var nextOpenRefusal: String? = null
    var planOpenStatus: Int = NUX_MACHINE_JNI_UNAVAILABLE
    var nextPlanFreeStatus: Int = NUX_MACHINE_OK
    var planOpenCount: Int = 0
    var planFreeCount: Int = 0
    var sessionOpenCount: Int = 0
    var sessionOpenPlanCount: Int = 0
    var sessionOpenPlanStandaloneCount: Int = 0
    var planStartEventsResult: Array<NativeMachinePlanStartEvent> = emptyArray()
    var planStartRequiresServerByIndex: MutableMap<Int, Boolean> = LinkedHashMap()
    var planStartRequiresServerStatus: Int = NUX_MACHINE_OK
    var openedStandalone: Boolean = false
    var resourceInfosResult: Array<NativeMachineResourceInfo> = emptyArray()
    var resumeResult: Boolean = false
    var roundRefusalStatus: Int = NUX_MACHINE_OK
    var nextSetResourceStatus: Int = NUX_MACHINE_OK
    var lastSetResourceName: String? = null
    var lastSetResourceJson: Pair<String, String>? = null
    var startEventsResult: Array<NativeMachineStartEvent> = emptyArray()
    var startEntryClientReadsByIndex: MutableMap<Int, IntArray> = LinkedHashMap()
    var startEntryClientReadsStatus: Int = NUX_MACHINE_OK
    var startEntrySurfaceByIndex: MutableMap<Int, Int> = LinkedHashMap()
    var startEntrySurfaceStatus: Int = NUX_MACHINE_OK
    var startEntryRequiresServerByIndex: MutableMap<Int, Boolean> = LinkedHashMap()
    var startEntryRequiresServerStatus: Int = NUX_MACHINE_JNI_UNAVAILABLE
    var startEntryServerReadsReadyByIndex: MutableMap<Int, Boolean> = LinkedHashMap()
    var startEntryServerReadsReadyStatus: Int = NUX_MACHINE_JNI_UNAVAILABLE
    var onStartEntryServerReadsReady: ((Int) -> Pair<Boolean, Int>)? = null
    var onAnswer: ((ByteArray) -> Int)? = null
    var sceneScreenAssetsByRoute: MutableMap<String, IntArray> = LinkedHashMap()
    var sceneScreenAssetsStatus: Int = NUX_MACHINE_JNI_UNAVAILABLE
    val sceneScreenAssetsRequestedRoutes = mutableListOf<String>()
    var isWaitingWebSurfaceResult: Boolean = false
    var isWaitingWebSurfaceStatus: Int = NUX_MACHINE_OK
    var nextWebSurfaceResumeStatus: Int = NUX_MACHINE_OK
    var nextWebSurfaceCancelStatus: Int = NUX_MACHINE_OK
    var lastWebSurfaceResumeRoute: String? = null
    var lastWebSurfaceResumeParams: List<String>? = null
    var lastWebSurfaceResumeStateJson: String? = null
    var lastWebSurfaceResumeMode: Int = -1
    var webSurfaceCancelCount: Int = 0
    var onWebSurfaceCancel: (() -> Unit)? = null
    var effectsResult: Array<NativeMachineEffect> = emptyArray()
    var presentedResult: Array<NativeMachinePresented> = emptyArray()
    var sceneAssetsResult: Array<NativeMachineSceneAsset> = emptyArray()
    var sceneRecordsResult: ByteArray = ByteArray(0)
    var sceneArtboardResult: Int = 0
    var sceneCanvasResult: Int = 0
    var holdsWritesQueue: ArrayDeque<Boolean> = ArrayDeque()
    var diskBytes: ByteArray = byteArrayOf(0x0A, 0x0B)
    var tracksResult: Array<NativeMachineTrack> = emptyArray()
    var nextScenePressStatus: Int = NUX_MACHINE_OK
    var nextSceneControlStatus: Int? = null
    var wakeStatusResult: Int = NUX_MACHINE_OK
    var callArrivalStatus: Int = NUX_MACHINE_OK
    var callArrivalSend: String = "server_fn"
    var callArrivalArgumentsJson: String = """{"k":"v"}"""
    var onCallArrivalJson: ((NuxMachineCallID) -> Int?)? = null
    var onHostFault: ((Int) -> Int)? = null
    var lastStartNowMillis: Long = -1L
    var setNowCalls = mutableListOf<Long>()
    var callLog = mutableListOf<String>()
    var reportSaidsResult: List<Triple<Long, Int, ByteArray>> = emptyList()
    var heldCopyResult: NuxMachineHeldCopy? = null
    var takenNumbers = mutableListOf<Long>()
    var closedInstances = mutableListOf<Long>()
    var replyStatusResult: Int = NUX_MACHINE_OK
    var onStartWith: (() -> Int)? = null
    var onNavigateWould: ((String) -> Pair<Boolean, Int>)? = null
    var onReply: ((NuxMachineCallID, Boolean, Int) -> Int)? = null
    var onScenePress: ((Long, Long, Int, Long, Long) -> Array<NativeMachineEffect>?)? = null
    var onSceneSwipe: ((Long, Long, Int) -> Array<NativeMachineEffect>?)? = null

    var lastClockCallback: NativeMachineClockCallback? = null
    var lastPressObjectKind: Int = -1
    var lastPressLocalId: Long = -1L
    var lastPressCreatedId: Long = -1L
    var lastPressPathArtboards: IntArray? = null
    var lastPressPathLocals: LongArray? = null
    var lastPressRowKeyBytes: Array<ByteArray>? = null
    var pressCallCount: Int = 0
    var swipeCallCount: Int = 0
    var lastSwipeDirection: Int = -1
    var lastControlText: String? = null
    val controlCalls = mutableListOf<Triple<NuxMachineShown, Int, String>>()
    var sceneIslandsResult: Array<NativeMachineIsland> = emptyArray()
    var sceneIslandsByInstance: MutableMap<NuxMachineShown, Array<NativeMachineIsland>> = LinkedHashMap()
    var sceneIslandsStatus: Int = NUX_MACHINE_OK
    var sceneIslandStatesByIndex: MutableMap<Int, NativeMachineIslandState> = LinkedHashMap()
    var sceneDrawnFieldsResult: Array<NativeMachineDrawnField> = emptyArray()
    var sceneDrawnFieldsByInstance: MutableMap<NuxMachineShown, Array<NativeMachineDrawnField>> = LinkedHashMap()
    val slideCalls = mutableListOf<Triple<NuxMachineShown, Long, Double>>()
    var attachDriverCount: Int = 0
    var replyCallIds = mutableListOf<NuxMachineCallID>()
    var replyFailureCodes = mutableListOf<Int?>()
    var replyFailureReasons = mutableListOf<String?>()
    var hostFaultCodes = mutableListOf<Int>()
    var recordOpenValue: Boolean = true
    var lastEnvironmentDark: Boolean? = null
    var lastEnvironmentReduceMotion: Boolean? = null
    var lastEnvironmentLocale: String? = null
    var lastEnvironmentPlatform: String? = null
    var setEnvironmentCount: Int = 0
    var onSetEnvironment: ((dark: Boolean, reduceMotion: Boolean, locale: String, platform: String, nowMillis: Long) -> Int)? = null
    var presentationBeginCalls = mutableListOf<Triple<Long, Long, Int>>()
    var presentationScrubCalls = mutableListOf<Triple<Long, Long, Float>>()
    var presentationReleaseCalls = mutableListOf<Pair<NuxMachineShown, Pair<Boolean, Float>>>()
    var presentationForceSettleCalls = 0
    var presentationBeginStatus: Int = NUX_MACHINE_OK
    var presentationBeginStarted: Boolean = true
    var presentationScrubStatus: Int = NUX_MACHINE_OK
    var presentationReleaseStatus: Int = NUX_MACHINE_OK
    var presentationSettledStatus: Int = NUX_MACHINE_JNI_UNAVAILABLE
    val presentationSettledCalls = mutableListOf<Triple<Long, Long, Long>>()
    var onPresentationSettled: ((journey: Long, instance: Long, nowMillis: Long) -> Int)? = null
    val slotsByName = LinkedHashMap<String, NativeMachineSlotValue>()
    var freeCount: Int = 0

    override fun planOpen(
        plan: ByteArray,
        planNameOut: LongArray,
        refusalsOut: Array<String?>,
        statusOut: IntArray,
    ): Long {
        planOpenCount++
        statusOut[0] = planOpenStatus
        if (planOpenStatus != NUX_MACHINE_OK) {
            refusalsOut[0] = nextOpenRefusal
            return 0L
        }
        planNameOut[0] = 77L
        return 2001L
    }

    override fun planFree(planHandle: Long): Int {
        planFreeCount++
        return nextPlanFreeStatus
    }

    override fun planStartEvents(
        planHandle: Long,
        statusOut: IntArray,
    ): Array<NativeMachinePlanStartEvent>? {
        statusOut[0] = NUX_MACHINE_OK
        return planStartEventsResult
    }

    override fun planStartEntryRequiresServerAnswers(
        planHandle: Long,
        startIndex: Int,
        statusOut: IntArray,
    ): Boolean {
        statusOut[0] = planStartRequiresServerStatus
        if (planStartRequiresServerStatus != NUX_MACHINE_OK) return true
        return planStartRequiresServerByIndex[startIndex] ?: true
    }

    override fun sessionOpen(
        plan: ByteArray,
        planNameOut: LongArray,
        refusalsOut: Array<String?>,
        statusOut: IntArray,
    ): Long {
        sessionOpenCount++
        statusOut[0] = nextOpenStatus
        if (nextOpenStatus != NUX_MACHINE_OK) {
            refusalsOut[0] = nextOpenRefusal
            return 0L
        }
        planNameOut[0] = 42L
        return 1001L
    }

    override fun sessionOpenPlan(
        planHandle: Long,
        planNameOut: LongArray,
        refusalsOut: Array<String?>,
        statusOut: IntArray,
    ): Long {
        sessionOpenPlanCount++
        statusOut[0] = nextOpenStatus
        if (nextOpenStatus != NUX_MACHINE_OK) {
            refusalsOut[0] = nextOpenRefusal
            return 0L
        }
        planNameOut[0] = 77L
        return 1002L
    }

    override fun sessionOpenPlanStandalone(
        planHandle: Long,
        planNameOut: LongArray,
        refusalsOut: Array<String?>,
        statusOut: IntArray,
    ): Long {
        openedStandalone = true
        sessionOpenPlanStandaloneCount++
        statusOut[0] = nextOpenStatus
        if (nextOpenStatus != NUX_MACHINE_OK) {
            refusalsOut[0] = nextOpenRefusal
            return 0L
        }
        planNameOut[0] = 77L
        return 1003L
    }

    override fun sessionFree(handle: Long): Int {
        freeCount++
        return NUX_MACHINE_OK
    }

    var startEventsCalls: Int = 0

    override fun startEvents(handle: Long, statusOut: IntArray): Array<NativeMachineStartEvent> {
        startEventsCalls += 1
        statusOut[0] = NUX_MACHINE_OK
        return startEventsResult
    }

    override fun startEntryClientReads(handle: Long, startIndex: Int, statusOut: IntArray): IntArray {
        statusOut[0] = startEntryClientReadsStatus
        return startEntryClientReadsByIndex[startIndex] ?: IntArray(0)
    }

    override fun startEntrySurface(handle: Long, startIndex: Int, statusOut: IntArray): Int {
        statusOut[0] = startEntrySurfaceStatus
        return startEntrySurfaceByIndex[startIndex] ?: NUX_MACHINE_ENTRY_SURFACE_CLIENT
    }

    override fun startEntryRequiresServerAnswers(
        handle: Long,
        startIndex: Int,
        statusOut: IntArray,
    ): Boolean {
        statusOut[0] = startEntryRequiresServerStatus
        if (startEntryRequiresServerStatus != NUX_MACHINE_OK) return true
        return startEntryRequiresServerByIndex[startIndex] ?: true
    }

    override fun startEntryServerReadsReady(
        handle: Long,
        startIndex: Int,
        statusOut: IntArray,
    ): Boolean {
        onStartEntryServerReadsReady?.let { handler ->
            val (ready, status) = handler(startIndex)
            statusOut[0] = status
            return if (status == NUX_MACHINE_OK) ready else false
        }
        statusOut[0] = startEntryServerReadsReadyStatus
        if (startEntryServerReadsReadyStatus != NUX_MACHINE_OK) return false
        return startEntryServerReadsReadyByIndex[startIndex] ?: false
    }

    override fun isWaitingWebSurface(handle: Long, statusOut: IntArray): Boolean {
        statusOut[0] = isWaitingWebSurfaceStatus
        return if (isWaitingWebSurfaceStatus == NUX_MACHINE_OK) isWaitingWebSurfaceResult else false
    }

    override fun webSurfaceResume(
        handle: Long,
        routeUtf8: ByteArray,
        paramsUtf8: Array<ByteArray>,
        stateJsonUtf8: ByteArray,
        mode: Int,
        nowMillis: Long,
    ): Int {
        lastWebSurfaceResumeRoute = routeUtf8.decodeToString()
        lastWebSurfaceResumeParams = paramsUtf8.map { it.decodeToString() }
        lastWebSurfaceResumeStateJson = stateJsonUtf8.decodeToString()
        lastWebSurfaceResumeMode = mode
        return nextWebSurfaceResumeStatus
    }

    override fun webSurfaceCancel(handle: Long, nowMillis: Long): Int {
        webSurfaceCancelCount++
        onWebSurfaceCancel?.invoke()
        return nextWebSurfaceCancelStatus
    }

    override fun recordOpen(handle: Long, statusOut: IntArray): Boolean {
        statusOut[0] = NUX_MACHINE_OK
        return recordOpenValue
    }

    override fun setClock(handle: Long, callback: NativeMachineClockCallback, nowMillis: Long): Int {
        lastClockCallback = callback
        return NUX_MACHINE_OK
    }

    override fun setOnline(handle: Long, online: Boolean, nowMillis: Long): Int = NUX_MACHINE_OK
    override fun setClear(handle: Long, clear: Boolean, nowMillis: Long): Int = NUX_MACHINE_OK
    override fun setPresence(handle: Long, here: Boolean, nowMillis: Long): Int = NUX_MACHINE_OK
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
        setEnvironmentCount++
        lastEnvironmentDark = dark
        lastEnvironmentReduceMotion = reduceMotion
        val locale = localeUtf8.decodeToString()
        val platform = platformUtf8.decodeToString()
        lastEnvironmentLocale = locale
        lastEnvironmentPlatform = platform
        return onSetEnvironment?.invoke(dark, reduceMotion, locale, platform, nowMillis) ?: NUX_MACHINE_OK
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

    override fun setNow(handle: Long, nowMillis: Long): Int {
        setNowCalls.add(nowMillis)
        callLog.add("setNow:$nowMillis")
        return NUX_MACHINE_OK
    }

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
        lastStartNowMillis = nowMillis
        return onStartWith?.invoke() ?: NUX_MACHINE_OK
    }

    override fun declinedReason(handle: Long, statusOut: IntArray): Int {
        statusOut[0] = NUX_MACHINE_OK
        return 0
    }

    override fun closed(handle: Long, instance: Long, nowMillis: Long): Int {
        closedInstances.add(instance)
        return NUX_MACHINE_OK
    }
    override fun hostFault(handle: Long, code: Int): Int {
        hostFaultCodes.add(code)
        return onHostFault?.invoke(code) ?: NUX_MACHINE_OK
    }

    override fun presentationBeginInteractive(
        handle: Long,
        journey: Long,
        instance: Long,
        gesture: Int,
        startedOut: BooleanArray,
    ): Int {
        presentationBeginCalls.add(Triple(journey, instance, gesture))
        callLog.add("presentationBeginInteractive:$gesture")
        if (startedOut.isNotEmpty()) startedOut[0] = presentationBeginStarted
        return presentationBeginStatus
    }

    override fun presentationScrub(handle: Long, journey: Long, instance: Long, progress: Float): Int {
        presentationScrubCalls.add(Triple(journey, instance, progress))
        callLog.add("presentationScrub:$progress")
        return presentationScrubStatus
    }

    override fun presentationRelease(
        handle: Long,
        journey: Long,
        instance: Long,
        commit: Boolean,
        velocity: Float,
    ): Int {
        presentationReleaseCalls.add(NuxMachineShown(journey, instance) to (commit to velocity))
        callLog.add("presentationRelease:$commit:$velocity")
        return presentationReleaseStatus
    }

    override fun presentationForceSettleInteractive(handle: Long): Int {
        presentationForceSettleCalls += 1
        callLog.add("presentationForceSettleInteractive")
        return NUX_MACHINE_OK
    }

    override fun presentationBeginNativeInteractive(handle: Long, journey: Long, instance: Long): Int {
        callLog.add("presentationBeginNativeInteractive:$instance")
        return NUX_MACHINE_OK
    }

    override fun presentationEndNativeInteractive(handle: Long, journey: Long, instance: Long): Int {
        callLog.add("presentationEndNativeInteractive:$instance")
        return NUX_MACHINE_OK
    }

    override fun presentationSettled(
        handle: Long,
        journey: Long,
        instance: Long,
        nowMillis: Long,
    ): Int {
        presentationSettledCalls.add(Triple(journey, instance, nowMillis))
        callLog.add("presentationSettled:$journey.$instance@$nowMillis")
        return onPresentationSettled?.invoke(journey, instance, nowMillis) ?: presentationSettledStatus
    }

    override fun slot(
        handle: Long,
        nameUtf8: ByteArray,
        statusOut: IntArray,
    ): NativeMachineSlotValue? {
        val name = nameUtf8.decodeToString()
        val found = slotsByName[name]
        if (found == null) {
            statusOut[0] = NUX_MACHINE_UNKNOWN_SLOT
            return null
        }
        statusOut[0] = NUX_MACHINE_OK
        return found
    }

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
        val cid = NuxMachineCallID(record, generation, counter)
        replyCallIds.add(cid)
        replyFailureCodes.add(if (hasFailure) failureCode else null)
        replyFailureReasons.add(if (hasFailure) failureReasonUtf8?.decodeToString() else null)
        return onReply?.invoke(cid, hasFailure, failureCode) ?: replyStatusResult
    }

    override fun wake(handle: Long, nowMillis: Long): Int = wakeStatusResult
    override fun copy(handle: Long, bytes: ByteArray, nowMillis: Long): Int = NUX_MACHINE_OK
    override fun navigateWould(handle: Long, addressUtf8: ByteArray, statusOut: IntArray): Boolean {
        val hook = onNavigateWould
        if (hook != null) {
            val (takes, status) = hook(addressUtf8.decodeToString())
            statusOut[0] = status
            return takes
        }
        statusOut[0] = NUX_MACHINE_OK
        return true
    }

    override fun navigate(handle: Long, addressUtf8: ByteArray, nowMillis: Long, statusOut: IntArray): Boolean {
        statusOut[0] = NUX_MACHINE_OK
        return true
    }

    override fun swipeWould(handle: Long, index: Int, gesture: Int, statusOut: IntArray): Int {
        statusOut[0] = NUX_MACHINE_OK
        return 2
    }

    override fun swipe(handle: Long, index: Int, gesture: Int, nowMillis: Long, statusOut: IntArray): Int {
        statusOut[0] = NUX_MACHINE_OK
        return 2
    }

    override fun restore(handle: Long, bytes: ByteArray): Int = NUX_MACHINE_OK
    override fun disk(handle: Long, statusOut: IntArray): ByteArray {
        statusOut[0] = NUX_MACHINE_OK
        return diskBytes
    }

    override fun reached(handle: Long): Int = NUX_MACHINE_OK
    override fun say(handle: Long): Int = NUX_MACHINE_OK
    override fun reportCount(handle: Long, statusOut: IntArray): Int {
        statusOut[0] = NUX_MACHINE_OK
        return reportSaidsResult.size
    }

    override fun reportSaid(
        handle: Long,
        index: Int,
        numberOut: LongArray,
        kindOut: IntArray,
        statusOut: IntArray,
    ): ByteArray? {
        val item = reportSaidsResult.getOrNull(index)
        if (item == null) {
            statusOut[0] = NUX_MACHINE_OUT_OF_RANGE
            return null
        }
        numberOut[0] = item.first
        kindOut[0] = item.second
        statusOut[0] = NUX_MACHINE_OK
        return item.third.copyOf()
    }

    override fun heldCopy(
        handle: Long,
        hasCopyOut: BooleanArray,
        recordOut: LongArray,
        generationOut: IntArray,
        hasEntryOut: BooleanArray,
        entryOut: IntArray,
    ): Int {
        val held = heldCopyResult
        if (held == null) {
            hasCopyOut[0] = false
            return NUX_MACHINE_OK
        }
        hasCopyOut[0] = true
        recordOut[0] = held.id.toLong()
        generationOut[0] = held.generation.toInt()
        val entry = held.entry
        hasEntryOut[0] = entry != null
        entryOut[0] = entry?.toInt() ?: 0
        return NUX_MACHINE_OK
    }

    override fun takenNumber(handle: Long, takenNumber: Long): Int {
        takenNumbers.add(takenNumber)
        return NUX_MACHINE_OK
    }

    var askIfCurrentResult: ByteArray? = null

    override fun askIfCurrent(handle: Long, asksOut: BooleanArray, statusOut: IntArray): ByteArray? {
        val payload = askIfCurrentResult
        asksOut[0] = payload != null
        statusOut[0] = NUX_MACHINE_OK
        return payload?.copyOf()
    }

    override fun answer(handle: Long, bytes: ByteArray): Int =
        onAnswer?.invoke(bytes) ?: NUX_MACHINE_OK
    override fun callAskCount(handle: Long, statusOut: IntArray): Int {
        statusOut[0] = NUX_MACHINE_OK
        return 0
    }

    override fun callAsk(handle: Long, index: Int, idOut: LongArray, statusOut: IntArray): ByteArray? {
        statusOut[0] = NUX_MACHINE_OUT_OF_RANGE
        return null
    }

    override fun callArrivalJson(
        handle: Long,
        record: Long,
        generation: Int,
        counter: Long,
        outPair: Array<String?>,
    ): Int {
        val status = onCallArrivalJson?.invoke(NuxMachineCallID(record, generation, counter))
            ?: callArrivalStatus
        if (status == NUX_MACHINE_OK) {
            outPair[0] = callArrivalSend
            outPair[1] = callArrivalArgumentsJson
        }
        return status
    }

    override fun asked(
        handle: Long,
        record: Long,
        generation: Int,
        counter: Long,
        bytes: ByteArray,
        nowMillis: Long,
        answeredOut: IntArray,
    ): Int {
        answeredOut[0] = NUX_MACHINE_ASKED_REPLIED
        return NUX_MACHINE_OK
    }

    override fun tracks(handle: Long, statusOut: IntArray): Array<NativeMachineTrack> {
        statusOut[0] = NUX_MACHINE_OK
        return tracksResult
    }

    override fun readEffects(handle: Long, statusOut: IntArray): Array<NativeMachineEffect> {
        statusOut[0] = NUX_MACHINE_OK
        return effectsResult
    }

    override fun readPresented(handle: Long, statusOut: IntArray): Array<NativeMachinePresented> {
        statusOut[0] = NUX_MACHINE_OK
        return presentedResult
    }

    var sceneRecordsCalls: Int = 0
    var sceneRecordsEmptyCalls: Int = 0

    override fun sceneRecords(handle: Long, statusOut: IntArray): ByteArray {
        sceneRecordsCalls += 1
        statusOut[0] = NUX_MACHINE_OK
        return sceneRecordsResult
    }

    override fun sceneRecordsEmpty(handle: Long, statusOut: IntArray): Boolean {
        sceneRecordsEmptyCalls += 1
        statusOut[0] = NUX_MACHINE_OK
        return sceneRecordsResult.isEmpty()
    }

    override fun sceneArtboard(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int {
        statusOut[0] = NUX_MACHINE_OK
        return sceneArtboardResult
    }

    override fun sceneCanvas(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int {
        statusOut[0] = NUX_MACHINE_OK
        return sceneCanvasResult
    }

    override fun sceneAssets(handle: Long, statusOut: IntArray): Array<NativeMachineSceneAsset> {
        statusOut[0] = NUX_MACHINE_OK
        return sceneAssetsResult
    }

    override fun sceneScreenAssets(
        handle: Long,
        routeUtf8: ByteArray,
        statusOut: IntArray,
    ): IntArray? {
        val route = routeUtf8.decodeToString()
        sceneScreenAssetsRequestedRoutes.add(route)
        if (sceneScreenAssetsStatus != NUX_MACHINE_OK) {
            statusOut[0] = sceneScreenAssetsStatus
            return null
        }
        val ordinals = sceneScreenAssetsByRoute[route]
        if (ordinals == null) {
            statusOut[0] = NUX_MACHINE_OUT_OF_RANGE
            return null
        }
        statusOut[0] = NUX_MACHINE_OK
        return ordinals.copyOf()
    }

    override fun sceneHoldsWrites(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Boolean {
        statusOut[0] = NUX_MACHINE_OK
        return if (holdsWritesQueue.isNotEmpty()) holdsWritesQueue.removeFirst() else false
    }

    override fun sceneAttachDriver(
        sessionHandle: Long,
        journey: Long,
        instance: Long,
        playerHandle: Long,
    ): Int {
        attachDriverCount++
        return NUX_MACHINE_OK
    }

    override fun scenePress(
        handle: Long,
        journey: Long,
        instance: Long,
        objectKind: Int,
        localId: Long,
        createdId: Long,
        pathArtboards: IntArray,
        pathLocals: LongArray,
        rowKeyArtboards: IntArray,
        rowKeyHosts: LongArray,
        rowKeyBytes: Array<ByteArray>,
        nowMillis: Long,
    ): Int {
        pressCallCount++
        lastPressObjectKind = objectKind
        lastPressLocalId = localId
        lastPressCreatedId = createdId
        lastPressPathArtboards = pathArtboards
        lastPressPathLocals = pathLocals
        lastPressRowKeyBytes = rowKeyBytes
        onScenePress?.invoke(journey, instance, objectKind, localId, createdId)?.let {
            effectsResult = it
        }
        return nextScenePressStatus
    }

    override fun sceneSwipe(
        handle: Long,
        journey: Long,
        instance: Long,
        objectKind: Int,
        localId: Long,
        createdId: Long,
        pathArtboards: IntArray,
        pathLocals: LongArray,
        rowKeyArtboards: IntArray,
        rowKeyHosts: LongArray,
        rowKeyBytes: Array<ByteArray>,
        direction: Int,
        nowMillis: Long,
    ): Int {
        swipeCallCount++
        lastSwipeDirection = direction
        onSceneSwipe?.invoke(journey, instance, direction)?.let {
            effectsResult = it
        }
        return NUX_MACHINE_OK
    }

    override fun sceneControl(
        handle: Long,
        journey: Long,
        instance: Long,
        objectKind: Int,
        localId: Long,
        createdId: Long,
        pathArtboards: IntArray,
        pathLocals: LongArray,
        rowKeyArtboards: IntArray,
        rowKeyHosts: LongArray,
        rowKeyBytes: Array<ByteArray>,
        event: Int,
        textUtf8: ByteArray,
        nowMillis: Long,
    ): Int {
        val decoded = textUtf8.decodeToString()
        lastControlText = decoded
        controlCalls.add(Triple(NuxMachineShown(journey, instance), event, decoded))
        val status = nextSceneControlStatus ?: NUX_MACHINE_OK
        nextSceneControlStatus = null
        return status
    }

    override fun scenePageList(handle: Long, statusOut: IntArray): String {
        statusOut[0] = NUX_MACHINE_OK
        return "page"
    }

    override fun sceneRowKey(handle: Long, journey: Long, instance: Long, statusOut: IntArray): ByteArray {
        statusOut[0] = NUX_MACHINE_OK
        return byteArrayOf(1)
    }

    override fun sceneRowPhase(
        handle: Long,
        journey: Long,
        instance: Long,
        phase: Int,
        heldOut: BooleanArray,
    ): Int {
        heldOut[0] = false
        return NUX_MACHINE_OK
    }

    override fun sceneRowHalf(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int {
        statusOut[0] = NUX_MACHINE_OK
        return 0
    }

    override fun sceneRowStep(
        handle: Long,
        journey: Long,
        instance: Long,
        statusOut: IntArray,
    ): NativeMachineRowStep {
        statusOut[0] = NUX_MACHINE_OK
        return NativeMachineRowStep(0, 0L, null, 0, 0, 0)
    }

    override fun sceneRowBegun(handle: Long, journey: Long, instance: Long, nowMillis: Long): Int = NUX_MACHINE_OK
    override fun sceneRowLeft(handle: Long, journey: Long, instance: Long): Int = NUX_MACHINE_OK
    override fun sceneIslands(
        handle: Long,
        journey: Long,
        instance: Long,
        statusOut: IntArray,
    ): Array<NativeMachineIsland> {
        statusOut[0] = sceneIslandsStatus
        if (sceneIslandsStatus != NUX_MACHINE_OK) return emptyArray()
        return sceneIslandsByInstance[NuxMachineShown(journey, instance)] ?: sceneIslandsResult
    }

    override fun sceneIslandState(
        handle: Long,
        journey: Long,
        instance: Long,
        index: Int,
        statusOut: IntArray,
    ): NativeMachineIslandState? {
        val state = sceneIslandStatesByIndex[index]
        statusOut[0] = if (state != null) NUX_MACHINE_OK else NUX_MACHINE_OUT_OF_RANGE
        return state
    }

    override fun sceneDrawnFields(
        handle: Long,
        journey: Long,
        instance: Long,
        statusOut: IntArray,
    ): Array<NativeMachineDrawnField> {
        statusOut[0] = NUX_MACHINE_OK
        return sceneDrawnFieldsByInstance[NuxMachineShown(journey, instance)] ?: sceneDrawnFieldsResult
    }

    override fun sceneSlide(
        handle: Long,
        journey: Long,
        instance: Long,
        objectKind: Int,
        localId: Long,
        createdId: Long,
        pathArtboards: IntArray,
        pathLocals: LongArray,
        rowKeyArtboards: IntArray,
        rowKeyHosts: LongArray,
        rowKeyBytes: Array<ByteArray>,
        normalized: Double,
        nowMillis: Long,
    ): Int {
        val id = if (objectKind == NUX_SCENE_COMMAND_OBJECT_ID) createdId else localId
        slideCalls.add(Triple(NuxMachineShown(journey, instance), id, normalized))
        return NUX_MACHINE_OK
    }

    override fun sessionOpenStandalone(
        plan: ByteArray,
        planNameOut: LongArray,
        refusalsOut: Array<String?>,
        statusOut: IntArray,
    ): Long {
        openedStandalone = true
        return sessionOpen(plan, planNameOut, refusalsOut, statusOut)
    }

    override fun takeRoundRefusal(handle: Long, refusalStatusOut: IntArray): Int {
        refusalStatusOut[0] = roundRefusalStatus
        roundRefusalStatus = NUX_MACHINE_OK
        return NUX_MACHINE_OK
    }

    override fun resume(handle: Long, nowMillis: Long, resumedOut: BooleanArray): Int {
        resumedOut[0] = resumeResult
        return NUX_MACHINE_OK
    }

    override fun resourceInfos(handle: Long, statusOut: IntArray): Array<NativeMachineResourceInfo> {
        statusOut[0] = NUX_MACHINE_OK
        return resourceInfosResult
    }

    override fun setResource(
        handle: Long,
        nameUtf8: ByteArray,
        valueKind: Int,
        booleanValue: Boolean,
        numberValue: Double,
        textUtf8: ByteArray?,
        nowMillis: Long,
    ): Int {
        lastSetResourceName = nameUtf8.decodeToString()
        return nextSetResourceStatus
    }

    override fun setResourceJson(
        handle: Long,
        nameUtf8: ByteArray,
        jsonUtf8: ByteArray,
        nowMillis: Long,
    ): Int {
        lastSetResourceJson = nameUtf8.decodeToString() to jsonUtf8.decodeToString()
        return nextSetResourceStatus
    }
}

internal fun inertMachineVideoDecoder(): NuxieMachineVideoDecoder =
    activeMachineVideoDecoder(generation = 1L, isPlaying = { false })

internal fun activeMachineVideoDecoder(
    generation: Long = 1L,
    isPlaying: () -> Boolean,
): NuxieMachineVideoDecoder = object : NuxieMachineVideoDecoder {
    override fun generation(): Long = generation
    override fun isSeeking(): Boolean = false
    override fun action(kind: Int, value: Double, generation: Long) = Unit
    override fun ready(): Boolean = true
    override fun playing(): Boolean = isPlaying()
    override fun ended(): Boolean = false
    override fun failure(): String? = null
    override fun duration(): Double = 10.0
    override fun interrupted(): Boolean = false
    override fun takeInterruptionEnded(): Boolean = false
    override fun takePermanentLoss(): Boolean = false
    override fun takePlayBlockedGeneration(): Long = -1L
    override fun clock(): AndroidVideoDecoder.Clock? = null
    override fun takeFrame(): AndroidVideoDecoder.Frame? = null
    override fun whenReleased(callback: Runnable) = callback.run()
    override fun close() = Unit
}
