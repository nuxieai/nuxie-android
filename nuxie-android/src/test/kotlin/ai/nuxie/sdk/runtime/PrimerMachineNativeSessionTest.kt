package ai.nuxie.sdk.runtime

import ai.nuxie.sdk.primer.PrimerClock
import ai.nuxie.sdk.primer.PrimerEventValue
import ai.nuxie.sdk.primer.PrimerMachineAskedResult
import ai.nuxie.sdk.primer.PrimerMachineCallArrivalJson
import ai.nuxie.sdk.primer.PrimerMachineCallID
import ai.nuxie.sdk.primer.PrimerMachineControlEvent
import ai.nuxie.sdk.primer.PrimerMachineDetent
import ai.nuxie.sdk.primer.PrimerMachineEnding
import ai.nuxie.sdk.primer.PrimerMachineError
import ai.nuxie.sdk.primer.PrimerMachineFailure
import ai.nuxie.sdk.primer.PrimerMachineFieldKind
import ai.nuxie.sdk.primer.PrimerMachineHeldCopy
import ai.nuxie.sdk.primer.PrimerMachinePresentation
import ai.nuxie.sdk.primer.PrimerMachineReply
import ai.nuxie.sdk.primer.PrimerMachineSaidKind
import ai.nuxie.sdk.primer.PrimerMachineShown
import ai.nuxie.sdk.primer.PrimerMachineSwipeWould
import ai.nuxie.sdk.primer.PrimerMachineValue
import java.util.TimeZone
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrimerMachineNativeSessionTest {

    @Test
    fun sceneIslandsDecodesLoadedAndCommandCreatedObjectsAndRejectsMalformedEntries() {
        val api = RecordingMachineNativeApi()
        val session = PrimerMachineNativeSession.open(byteArrayOf(1), byteArrayOf(2), api)
        val shown = PrimerMachineShown(3L, 9L)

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
        assertEquals(PrimerMachineFieldKind.EMAIL, first.kind)
        assertEquals(10L, first.box.localId)
        assertEquals(11L, first.field.localId)
        assertEquals(0L, first.field.createdId)
        assertEquals(NUX_SCENE_COMMAND_OBJECT_LOADED, first.field.objectKind)
        assertEquals(first.box.path, first.field.path)
        assertEquals(first.box.rowKeys, first.field.rowKeys)
        assertEquals(12L, first.placeholder?.localId)
        assertEquals("7:2/7@4[0a1b]/10", first.box.islandObjectKey())

        val second = decoded[1]
        assertEquals(PrimerMachineFieldKind.PASSWORD, second.kind)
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
        } catch (_: PrimerMachineError.Fault) {
            failed = true
        }
        assertTrue("Expected Fault when command-created island lacks fieldCreatedId", failed)

        // Unknown instance returns empty list cleanly.
        api.sceneIslandsStatus = PRIMER_MACHINE_UNKNOWN_INSTANCE
        assertEquals(emptyList<PrimerMachineIsland>(), session.sceneIslands(shown))
        session.close()
    }

    @Test
    fun sceneIslandsControlKindsIslandStateDrawnFieldsControlActsAndSceneSlide() {
        val api = RecordingMachineNativeApi()
        val session = PrimerMachineNativeSession.open(byteArrayOf(1), byteArrayOf(2), api)
        val shown = PrimerMachineShown(4L, 12L)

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
                controlKind = PRIMER_MACHINE_ISLAND_CONTROL_BUTTON,
            ),
            NativeMachineIsland(
                box = selectBox,
                field = 0,
                hasPlaceholder = false,
                placeholder = 0,
                kind = 0,
                fieldCreatedId = 0L,
                placeholderCreatedId = 0L,
                controlKind = PRIMER_MACHINE_ISLAND_CONTROL_SELECT,
            ),
        )
        val islands = session.sceneIslands(shown)
        assertEquals(2, islands.size)
        assertEquals(PrimerMachineIslandControlKind.BUTTON, islands[0].controlKind)
        assertEquals(700L, islands[0].field.createdId)
        assertEquals(PrimerMachineIslandControlKind.SELECT, islands[1].controlKind)
        assertEquals(701L, islands[1].field.createdId)

        api.sceneIslandStatesByIndex[1] = NativeMachineIslandState(
            controlKind = PRIMER_MACHINE_ISLAND_CONTROL_SELECT,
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
        assertEquals(PrimerMachineIslandControlKind.SELECT, state!!.controlKind)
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
        assertEquals(PrimerMachineFieldKind.PASSWORD, drawn[0].kind)
        assertEquals(710L, drawn[0].field.createdId)
        assertEquals(711L, drawn[0].placeholder?.createdId)

        val target = islands[0].field
        session.sceneControl(shown, target, PrimerMachineControlEvent.PRESS, null, 100L)
        session.sceneControl(shown, target, PrimerMachineControlEvent.TOGGLE, "true", 101L)
        session.sceneControl(shown, target, PrimerMachineControlEvent.SLIDE, "0.75", 102L)
        session.sceneControl(shown, target, PrimerMachineControlEvent.SELECT, "pro", 103L)
        assertEquals(4, api.controlCalls.size)
        assertEquals(PRIMER_MACHINE_CONTROL_PRESS, api.controlCalls[0].second)
        assertEquals("", api.controlCalls[0].third)
        assertEquals(PRIMER_MACHINE_CONTROL_TOGGLE, api.controlCalls[1].second)
        assertEquals("true", api.controlCalls[1].third)
        assertEquals(PRIMER_MACHINE_CONTROL_SLIDE, api.controlCalls[2].second)
        assertEquals("0.75", api.controlCalls[2].third)
        assertEquals(PRIMER_MACHINE_CONTROL_SELECT, api.controlCalls[3].second)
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
        assertFalse(PrimerMachineNativeBridge.isAvailable)
        assertFalse(PrimerMachineNativeAvailability.isAvailable)
        assertFalse(PrimerMachineNativeAvailability.isSceneWriterTableComplete)
        assertFalse(PrimerMachineNativeAvailability.supportsScenePress)
    }

    @Test
    fun sessionMapsStartEventsCallsEffectsPresentedAssetsAndPressMarshaling() {
        val api = RecordingMachineNativeApi()
        api.startEventsResult = arrayOf(
            NativeMachineStartEvent("client_ev", PRIMER_MACHINE_PLACE_CLIENT),
            NativeMachineStartEvent("server_ev", PRIMER_MACHINE_PLACE_SERVER),
        )
        api.effectsResult = arrayOf(
            NativeMachineEffect(
                kind = PRIMER_MACHINE_ROW_PRESENT,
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
                kind = PRIMER_MACHINE_ROW_CALL,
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
                place = PRIMER_MACHINE_PLACE_CLIENT,
                hasMoment = false,
                momentMillis = 0L,
                endOrNoteCode = 0,
                arguments = arrayOf(
                    NativeMachineArgument("opts", PRIMER_MACHINE_VALUE_SHAPE, false, 0.0, 0L, "", 2),
                    NativeMachineArgument("android", PRIMER_MACHINE_VALUE_TEXT, false, 0.0, 0L, "pro_monthly", 0),
                    NativeMachineArgument("trial", PRIMER_MACHINE_VALUE_BOOLEAN, true, 0.0, 0L, "", 0),
                ),
            ),
            NativeMachineEffect(
                kind = PRIMER_MACHINE_ROW_WAKE_AT,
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
                kind = PRIMER_MACHINE_ROW_END,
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
            NativeMachineSceneAsset(PRIMER_MACHINE_ASSET_PLATFORM_FONT, null),
            NativeMachineSceneAsset(PRIMER_MACHINE_ASSET_PLATFORM_FONT_ITALIC, null),
            NativeMachineSceneAsset(PRIMER_MACHINE_ASSET_FONT, "fonts/inter.ttf"),
            NativeMachineSceneAsset(PRIMER_MACHINE_ASSET_PICTURE, "assets/hero.png"),
            NativeMachineSceneAsset(PRIMER_MACHINE_ASSET_VIDEO, "assets/intro.mp4"),
            NativeMachineSceneAsset(PRIMER_MACHINE_ASSET_SCRIPT, "scripts/a.lua"),
            NativeMachineSceneAsset(PRIMER_MACHINE_ASSET_SHADER, "shaders/b.wgsl"),
            NativeMachineSceneAsset(PRIMER_MACHINE_ASSET_MODEL3D, "models/cube.glb"),
        )

        val session = PrimerMachineNativeSession.open(byteArrayOf(1, 2), byteArrayOf(3, 4), api)
        assertEquals(42L, session.planName)
        assertEquals(setOf("client_ev"), session.startEvents())

        // World updates track PrimerMachineTold accurately.
        session.setPresence(true, 1000L)
        session.setOnline(true, 1000L)
        session.setClear(false, 1000L)
        assertEquals(true, session.told.here)
        assertEquals(true, session.told.online)
        assertEquals(false, session.told.clear)

        // Clock callback returns next epoch millis or Long.MIN_VALUE for out-of-range.
        session.setClock(PrimerClock(TimeZone.getTimeZone("UTC")), 1000L)
        val clockCb = api.lastClockCallback!!
        assertTrue(clockCb.nextTimeOfDay(0L, 9, 30) > 0L)
        assertEquals(Long.MIN_VALUE, clockCb.nextTimeOfDay(0L, 99, 0))

        // Start marshals typed values and decodes pre-order call arguments.
        val started = session.startWith(
            "client_ev",
            mapOf(
                "ok" to PrimerEventValue.BoolValue(true),
                "count" to PrimerEventValue.NumberValue(3.5),
                "plan" to PrimerEventValue.TextValue("pro"),
            ),
            nowMillis = 2000L,
        ) as PrimerMachineStartOutcome.Started
        assertEquals(4, started.rows.size)
        val callRow = started.rows[1] as NuxieMachineEffectRow.Call
        assertEquals(PrimerMachineCallID(99L, 3, 12L), callRow.id)
        assertEquals("product", callRow.externName)
        val shape = callRow.arguments.single().value as PrimerMachineValue.ShapeValue
        assertEquals(
            listOf(
                PrimerMachineValue.NamedField("android", PrimerMachineValue.TextValue("pro_monthly")),
                PrimerMachineValue.NamedField("trial", PrimerMachineValue.BoolValue(true)),
            ),
            shape.fields,
        )
        assertEquals(NuxieMachineEffectRow.WakeAt(55_000L), started.rows[2])
        assertEquals(NuxieMachineEffectRow.End(PrimerMachineEnding.FINISHED, null), started.rows[3])

        // Presented stack maps detents and swipe policies.
        val presented = session.readPresented().single()
        assertEquals(PrimerMachineShown(1L, 7L), presented.shown)
        assertEquals(PrimerMachinePresentation.SHEET, presented.presentation)
        assertEquals(
            listOf(
                PrimerMachineDetent.Medium,
                PrimerMachineDetent.Points(320.0),
                PrimerMachineDetent.Fraction(0.5),
            ),
            presented.detents,
        )
        assertEquals(PrimerMachineSwipeWould.CLOSES, presented.swipeDown)
        assertEquals(PrimerMachineSwipeWould.STAYS, presented.swipeBack)

        // Scene assets map VIDEO = 6 and MODEL3D = 9 alongside fonts, pictures, scripts, shaders.
        assertEquals(9, PRIMER_MACHINE_ASSET_MODEL3D)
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
        session.scenePress(PrimerMachineShown(1L, 7L), sceneObj, 3000L)
        assertEquals(2, api.lastPressObjectKind)
        assertEquals(777L, api.lastPressCreatedId)
        assertArrayEquals(intArrayOf(5), api.lastPressPathArtboards)
        assertArrayEquals(longArrayOf(19L), api.lastPressPathLocals)
        assertArrayEquals(byteArrayOf(9, 8), api.lastPressRowKeyBytes!![0])

        // Unknown instance on scenePress is passed over cleanly with no fault.
        api.nextScenePressStatus = PRIMER_MACHINE_UNKNOWN_INSTANCE
        assertTrue(session.scenePress(PrimerMachineShown(1L, 999L), sceneObj, 3001L).isEmpty())

        // Control and swipe marshaling + call 3-tuple asked/arrival/reply.
        session.sceneSwipe(PrimerMachineShown(1L, 7L), sceneObj, NuxiePlayerSwipeDirection.LEFT, 3100L)
        assertEquals(1, api.lastSwipeDirection)
        session.sceneControl(PrimerMachineShown(1L, 7L), sceneObj, PrimerMachineControlEvent.CHANGE, "hi", 3200L)
        assertEquals("hi", api.lastControlText)
        api.nextSceneControlStatus = PRIMER_MACHINE_UNKNOWN_INSTANCE
        assertEquals(null, session.sceneControl(PrimerMachineShown(1L, 7L), sceneObj, PrimerMachineControlEvent.CHANGE, "gone", 3201L))
        api.nextSceneControlStatus = PRIMER_MACHINE_NOT_AN_ISLAND
        assertEquals(null, session.sceneControl(PrimerMachineShown(1L, 7L), sceneObj, PrimerMachineControlEvent.SUBMIT, null, 3202L))
        val cid = PrimerMachineCallID(99L, 3, 12L)
        assertEquals(
            PrimerMachineCallArrivalJson(send = "server_fn", argumentsJson = """{"k":"v"}"""),
            session.callArrivalJson(cid),
        )
        assertEquals(PrimerMachineAskedResult.REPLIED, session.asked(cid, byteArrayOf(1), 3300L))
        session.reply(cid, PrimerMachineReply.Failure(PrimerMachineFailure(PrimerMachineFailure.Code.OFFLINE, "net", "offline")), 3400L)

        // Sync CAPI helpers: reportSaids, heldCopy, taken(through)
        api.reportSaidsResult = listOf(
            Triple(10L, PrimerMachineSaidKind.START.cKind, byteArrayOf(0x01, 0x02)),
            Triple(11L, PrimerMachineSaidKind.ENDING.cKind, byteArrayOf(0x03)),
        )
        api.heldCopyResult = PrimerMachineHeldCopy(id = 42uL, generation = 3u, entry = 7u)
        val saids = session.reportSaids()
        assertEquals(2, saids.size)
        assertEquals(10uL, saids[0].number)
        assertEquals(PrimerMachineSaidKind.START, saids[0].kind)
        assertArrayEquals(byteArrayOf(0x01, 0x02), saids[0].bytes)
        assertEquals(11uL, saids[1].number)
        assertEquals(PrimerMachineSaidKind.ENDING, saids[1].kind)
        assertEquals(PrimerMachineHeldCopy(id = 42uL, generation = 3u, entry = 7u), session.heldCopy())
        session.taken(through = 11uL)
        assertEquals(listOf(11L), api.takenNumbers)

        session.close()
        assertEquals(1, api.freeCount)
        assertNull(runCatching { session.disk() }.getOrNull())
    }

    @Test
    fun refusedOpenAndStatusCodesMapToStructuredNuxMachineErrors() {
        val api = RecordingMachineNativeApi()
        api.nextOpenStatus = PRIMER_MACHINE_REFUSED
        api.nextOpenRefusal = "plan refused: bad version\n"
        val openErr = runCatching { PrimerMachineNativeSession.open(byteArrayOf(0), byteArrayOf(0), api) }
            .exceptionOrNull()
        assertTrue(openErr is PrimerMachineError.BytesRefused)
        assertTrue(openErr!!.message!!.contains("bad version"))

        // TOO_MUCH_UNSAID does not throw on delivery.
        PrimerMachineNativeSession.checkDeliveryStatus(PRIMER_MACHINE_TOO_MUCH_UNSAID, "presence")
        assertTrue(runCatching { PrimerMachineNativeSession.checkStatus(PRIMER_MACHINE_ENDED, "wake") }.exceptionOrNull() is PrimerMachineError.Ended)
        assertTrue(runCatching { PrimerMachineNativeSession.checkStatus(PRIMER_MACHINE_UNKNOWN_CALL, "reply") }.exceptionOrNull() is PrimerMachineError.UnknownCall)
        assertTrue(runCatching { PrimerMachineNativeSession.checkStatus(PRIMER_MACHINE_NO_RECORD, "wake") }.exceptionOrNull() is PrimerMachineError.NoRecord)
        assertTrue(runCatching { PrimerMachineNativeSession.checkStatus(PRIMER_MACHINE_FAULTED, "step") }.exceptionOrNull() is PrimerMachineError.Fault)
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
        val session = PrimerMachineNativeSession.open(byteArrayOf(1), byteArrayOf(2), api)
        val presented = session.readPresented().single()
        assertEquals(
            listOf(
                PrimerMachineDetent.FitContent,
                PrimerMachineDetent.Medium,
                PrimerMachineDetent.Points(320.0),
            ),
            presented.detents,
        )
        session.close()
    }

    @Test
    fun faultedDeliveryDrainsPrecedingAndTerminalEffectRows() {
        val api = RecordingMachineNativeApi()
        api.wakeStatusResult = PRIMER_MACHINE_FAULTED
        api.effectsResult = arrayOf(
            NativeMachineEffect(
                kind = PRIMER_MACHINE_ROW_DISMISS,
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
                kind = PRIMER_MACHINE_ROW_END,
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
        val session = PrimerMachineNativeSession.open(byteArrayOf(1), byteArrayOf(2), api)
        val fault = runCatching { session.wake(5000L) }.exceptionOrNull() as? PrimerMachineError.Fault
        assertNotNull("Expected PrimerMachineError.Fault with drained rows", fault)
        assertEquals(2, fault!!.rows.size)
        assertEquals(NuxieMachineEffectRow.Dismiss("before_fault"), fault.rows[0])
        assertEquals(NuxieMachineEffectRow.End(ending = null, faultCode = "step.boom"), fault.rows[1])
        session.close()
    }
}

internal class RecordingMachineNativeApi : PrimerMachineNativeApi {
    override var isAvailable: Boolean = true
    override var isSceneWriterTableComplete: Boolean = true
    override var supportsScenePress: Boolean = true

    var nextOpenStatus: Int = PRIMER_MACHINE_OK
    var nextOpenRefusal: String? = null
    var startEventsResult: Array<NativeMachineStartEvent> = emptyArray()
    var startEntryClientReadsByIndex: MutableMap<Int, IntArray> = LinkedHashMap()
    var startEntryClientReadsStatus: Int = PRIMER_MACHINE_OK
    var effectsResult: Array<NativeMachineEffect> = emptyArray()
    var presentedResult: Array<NativeMachinePresented> = emptyArray()
    var sceneAssetsResult: Array<NativeMachineSceneAsset> = emptyArray()
    var sceneRecordsResult: ByteArray = ByteArray(0)
    var sceneArtboardResult: Int = 0
    var sceneCanvasResult: Int = 0
    var holdsWritesQueue: ArrayDeque<Boolean> = ArrayDeque()
    var diskBytes: ByteArray = byteArrayOf(0x0A, 0x0B)
    var tracksResult: Array<NativeMachineTrack> = emptyArray()
    var nextScenePressStatus: Int = PRIMER_MACHINE_OK
    var nextSceneControlStatus: Int? = null
    var wakeStatusResult: Int = PRIMER_MACHINE_OK
    var callArrivalStatus: Int = PRIMER_MACHINE_OK
    var callArrivalSend: String = "server_fn"
    var callArrivalArgumentsJson: String = """{"k":"v"}"""
    var onCallArrivalJson: ((PrimerMachineCallID) -> Int?)? = null
    var onHostFault: ((Int) -> Int)? = null
    var lastStartNowMillis: Long = -1L
    var setNowCalls = mutableListOf<Long>()
    var callLog = mutableListOf<String>()
    var reportSaidsResult: List<Triple<Long, Int, ByteArray>> = emptyList()
    var heldCopyResult: PrimerMachineHeldCopy? = null
    var takenNumbers = mutableListOf<Long>()
    var closedInstances = mutableListOf<Long>()
    var replyStatusResult: Int = PRIMER_MACHINE_OK
    var onStartWith: (() -> Int)? = null
    var onNavigateWould: ((String) -> Pair<Boolean, Int>)? = null
    var onReply: ((PrimerMachineCallID, Boolean, Int) -> Int)? = null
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
    val controlCalls = mutableListOf<Triple<PrimerMachineShown, Int, String>>()
    var sceneIslandsResult: Array<NativeMachineIsland> = emptyArray()
    var sceneIslandsByInstance: MutableMap<PrimerMachineShown, Array<NativeMachineIsland>> = LinkedHashMap()
    var sceneIslandsStatus: Int = PRIMER_MACHINE_OK
    var sceneIslandStatesByIndex: MutableMap<Int, NativeMachineIslandState> = LinkedHashMap()
    var sceneDrawnFieldsResult: Array<NativeMachineDrawnField> = emptyArray()
    var sceneDrawnFieldsByInstance: MutableMap<PrimerMachineShown, Array<NativeMachineDrawnField>> = LinkedHashMap()
    val slideCalls = mutableListOf<Triple<PrimerMachineShown, Long, Double>>()
    var attachDriverCount: Int = 0
    var replyCallIds = mutableListOf<PrimerMachineCallID>()
    var replyFailureCodes = mutableListOf<Int?>()
    var replyFailureReasons = mutableListOf<String?>()
    var hostFaultCodes = mutableListOf<Int>()
    var lastEnvironmentLocale: String? = null
    var lastEnvironmentPlatform: String? = null
    var moveScrubCalls = mutableListOf<Triple<Long, Long, Float>>()
    var moveReleaseCalls = mutableListOf<Pair<PrimerMachineShown, Pair<Boolean, Float>>>()
    var moveScrubStatus: Int = PRIMER_MACHINE_OK
    var moveReleaseStatus: Int = PRIMER_MACHINE_OK
    var freeCount: Int = 0

    override fun sessionOpen(
        plan: ByteArray,
        views: ByteArray,
        planNameOut: LongArray,
        refusalsOut: Array<String?>,
        statusOut: IntArray,
    ): Long {
        statusOut[0] = nextOpenStatus
        if (nextOpenStatus != PRIMER_MACHINE_OK) {
            refusalsOut[0] = nextOpenRefusal
            return 0L
        }
        planNameOut[0] = 42L
        return 1001L
    }

    override fun sessionFree(handle: Long): Int {
        freeCount++
        return PRIMER_MACHINE_OK
    }

    override fun startEvents(handle: Long, statusOut: IntArray): Array<NativeMachineStartEvent> {
        statusOut[0] = PRIMER_MACHINE_OK
        return startEventsResult
    }

    override fun startEntryClientReads(handle: Long, startIndex: Int, statusOut: IntArray): IntArray {
        statusOut[0] = startEntryClientReadsStatus
        return startEntryClientReadsByIndex[startIndex] ?: IntArray(0)
    }

    override fun recordOpen(handle: Long, statusOut: IntArray): Boolean {
        statusOut[0] = PRIMER_MACHINE_OK
        return true
    }

    override fun setClock(handle: Long, callback: NativeMachineClockCallback, nowMillis: Long): Int {
        lastClockCallback = callback
        return PRIMER_MACHINE_OK
    }

    override fun setOnline(handle: Long, online: Boolean, nowMillis: Long): Int = PRIMER_MACHINE_OK
    override fun setClear(handle: Long, clear: Boolean, nowMillis: Long): Int = PRIMER_MACHINE_OK
    override fun setPresence(handle: Long, here: Boolean, nowMillis: Long): Int = PRIMER_MACHINE_OK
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
        nowMillis: Long,
    ): Int {
        lastEnvironmentLocale = localeUtf8.decodeToString()
        lastEnvironmentPlatform = platformUtf8.decodeToString()
        return PRIMER_MACHINE_OK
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
    ): Int = PRIMER_MACHINE_OK

    override fun setNow(handle: Long, nowMillis: Long): Int {
        setNowCalls.add(nowMillis)
        callLog.add("setNow:$nowMillis")
        return PRIMER_MACHINE_OK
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
        return onStartWith?.invoke() ?: PRIMER_MACHINE_OK
    }

    override fun declinedReason(handle: Long, statusOut: IntArray): Int {
        statusOut[0] = PRIMER_MACHINE_OK
        return 0
    }

    override fun closed(handle: Long, instance: Long, nowMillis: Long): Int {
        closedInstances.add(instance)
        return PRIMER_MACHINE_OK
    }
    override fun hostFault(handle: Long, code: Int): Int {
        hostFaultCodes.add(code)
        return onHostFault?.invoke(code) ?: PRIMER_MACHINE_OK
    }

    override fun moveScrub(handle: Long, journey: Long, instance: Long, progress: Float): Int {
        moveScrubCalls.add(Triple(journey, instance, progress))
        callLog.add("moveScrub:$progress")
        return moveScrubStatus
    }

    override fun moveRelease(
        handle: Long,
        journey: Long,
        instance: Long,
        commit: Boolean,
        velocity: Float,
    ): Int {
        moveReleaseCalls.add(PrimerMachineShown(journey, instance) to (commit to velocity))
        callLog.add("moveRelease:$commit:$velocity")
        return moveReleaseStatus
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
        val cid = PrimerMachineCallID(record, generation, counter)
        replyCallIds.add(cid)
        replyFailureCodes.add(if (hasFailure) failureCode else null)
        replyFailureReasons.add(if (hasFailure) failureReasonUtf8?.decodeToString() else null)
        return onReply?.invoke(cid, hasFailure, failureCode) ?: replyStatusResult
    }

    override fun wake(handle: Long, nowMillis: Long): Int = wakeStatusResult
    override fun copy(handle: Long, bytes: ByteArray, nowMillis: Long): Int = PRIMER_MACHINE_OK
    override fun navigateWould(handle: Long, addressUtf8: ByteArray, statusOut: IntArray): Boolean {
        val hook = onNavigateWould
        if (hook != null) {
            val (takes, status) = hook(addressUtf8.decodeToString())
            statusOut[0] = status
            return takes
        }
        statusOut[0] = PRIMER_MACHINE_OK
        return true
    }

    override fun navigate(handle: Long, addressUtf8: ByteArray, nowMillis: Long, statusOut: IntArray): Boolean {
        statusOut[0] = PRIMER_MACHINE_OK
        return true
    }

    override fun swipeWould(handle: Long, index: Int, gesture: Int, statusOut: IntArray): Int {
        statusOut[0] = PRIMER_MACHINE_OK
        return 2
    }

    override fun swipe(handle: Long, index: Int, gesture: Int, nowMillis: Long, statusOut: IntArray): Int {
        statusOut[0] = PRIMER_MACHINE_OK
        return 2
    }

    override fun restore(handle: Long, bytes: ByteArray): Int = PRIMER_MACHINE_OK
    override fun disk(handle: Long, statusOut: IntArray): ByteArray {
        statusOut[0] = PRIMER_MACHINE_OK
        return diskBytes
    }

    override fun reached(handle: Long): Int = PRIMER_MACHINE_OK
    override fun say(handle: Long): Int = PRIMER_MACHINE_OK
    override fun reportCount(handle: Long, statusOut: IntArray): Int {
        statusOut[0] = PRIMER_MACHINE_OK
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
            statusOut[0] = PRIMER_MACHINE_OUT_OF_RANGE
            return null
        }
        numberOut[0] = item.first
        kindOut[0] = item.second
        statusOut[0] = PRIMER_MACHINE_OK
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
            return PRIMER_MACHINE_OK
        }
        hasCopyOut[0] = true
        recordOut[0] = held.id.toLong()
        generationOut[0] = held.generation.toInt()
        val entry = held.entry
        hasEntryOut[0] = entry != null
        entryOut[0] = entry?.toInt() ?: 0
        return PRIMER_MACHINE_OK
    }

    override fun takenNumber(handle: Long, takenNumber: Long): Int {
        takenNumbers.add(takenNumber)
        return PRIMER_MACHINE_OK
    }

    override fun askIfCurrent(handle: Long, asksOut: BooleanArray, statusOut: IntArray): ByteArray? {
        asksOut[0] = false
        statusOut[0] = PRIMER_MACHINE_OK
        return null
    }

    override fun answer(handle: Long, bytes: ByteArray): Int = PRIMER_MACHINE_OK
    override fun callAskCount(handle: Long, statusOut: IntArray): Int {
        statusOut[0] = PRIMER_MACHINE_OK
        return 0
    }

    override fun callAsk(handle: Long, index: Int, idOut: LongArray, statusOut: IntArray): ByteArray? {
        statusOut[0] = PRIMER_MACHINE_OUT_OF_RANGE
        return null
    }

    override fun callArrivalJson(
        handle: Long,
        record: Long,
        generation: Int,
        counter: Long,
        outPair: Array<String?>,
    ): Int {
        val status = onCallArrivalJson?.invoke(PrimerMachineCallID(record, generation, counter))
            ?: callArrivalStatus
        if (status == PRIMER_MACHINE_OK) {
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
        answeredOut[0] = PRIMER_MACHINE_ASKED_REPLIED
        return PRIMER_MACHINE_OK
    }

    override fun tracks(handle: Long, statusOut: IntArray): Array<NativeMachineTrack> {
        statusOut[0] = PRIMER_MACHINE_OK
        return tracksResult
    }

    override fun readEffects(handle: Long, statusOut: IntArray): Array<NativeMachineEffect> {
        statusOut[0] = PRIMER_MACHINE_OK
        return effectsResult
    }

    override fun readPresented(handle: Long, statusOut: IntArray): Array<NativeMachinePresented> {
        statusOut[0] = PRIMER_MACHINE_OK
        return presentedResult
    }

    override fun sceneRecords(handle: Long, statusOut: IntArray): ByteArray {
        statusOut[0] = PRIMER_MACHINE_OK
        return sceneRecordsResult
    }

    override fun sceneArtboard(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int {
        statusOut[0] = PRIMER_MACHINE_OK
        return sceneArtboardResult
    }

    override fun sceneCanvas(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int {
        statusOut[0] = PRIMER_MACHINE_OK
        return sceneCanvasResult
    }

    override fun sceneAssets(handle: Long, statusOut: IntArray): Array<NativeMachineSceneAsset> {
        statusOut[0] = PRIMER_MACHINE_OK
        return sceneAssetsResult
    }

    override fun sceneHoldsWrites(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Boolean {
        statusOut[0] = PRIMER_MACHINE_OK
        return if (holdsWritesQueue.isNotEmpty()) holdsWritesQueue.removeFirst() else false
    }

    override fun sceneAttachDriver(
        sessionHandle: Long,
        journey: Long,
        instance: Long,
        playerHandle: Long,
    ): Int {
        attachDriverCount++
        return PRIMER_MACHINE_OK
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
        return PRIMER_MACHINE_OK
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
        controlCalls.add(Triple(PrimerMachineShown(journey, instance), event, decoded))
        val status = nextSceneControlStatus ?: PRIMER_MACHINE_OK
        nextSceneControlStatus = null
        return status
    }

    override fun scenePageList(handle: Long, statusOut: IntArray): String {
        statusOut[0] = PRIMER_MACHINE_OK
        return "page"
    }

    override fun sceneRowKey(handle: Long, journey: Long, instance: Long, statusOut: IntArray): ByteArray {
        statusOut[0] = PRIMER_MACHINE_OK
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
        return PRIMER_MACHINE_OK
    }

    override fun sceneRowHalf(handle: Long, journey: Long, instance: Long, statusOut: IntArray): Int {
        statusOut[0] = PRIMER_MACHINE_OK
        return 0
    }

    override fun sceneRowStep(
        handle: Long,
        journey: Long,
        instance: Long,
        statusOut: IntArray,
    ): NativeMachineRowStep {
        statusOut[0] = PRIMER_MACHINE_OK
        return NativeMachineRowStep(0, 0L, null, 0, 0, 0)
    }

    override fun sceneRowBegun(handle: Long, journey: Long, instance: Long, nowMillis: Long): Int = PRIMER_MACHINE_OK
    override fun sceneRowLeft(handle: Long, journey: Long, instance: Long): Int = PRIMER_MACHINE_OK
    override fun sceneIslands(
        handle: Long,
        journey: Long,
        instance: Long,
        statusOut: IntArray,
    ): Array<NativeMachineIsland> {
        statusOut[0] = sceneIslandsStatus
        if (sceneIslandsStatus != PRIMER_MACHINE_OK) return emptyArray()
        return sceneIslandsByInstance[PrimerMachineShown(journey, instance)] ?: sceneIslandsResult
    }

    override fun sceneIslandState(
        handle: Long,
        journey: Long,
        instance: Long,
        index: Int,
        statusOut: IntArray,
    ): NativeMachineIslandState? {
        val state = sceneIslandStatesByIndex[index]
        statusOut[0] = if (state != null) PRIMER_MACHINE_OK else PRIMER_MACHINE_OUT_OF_RANGE
        return state
    }

    override fun sceneDrawnFields(
        handle: Long,
        journey: Long,
        instance: Long,
        statusOut: IntArray,
    ): Array<NativeMachineDrawnField> {
        statusOut[0] = PRIMER_MACHINE_OK
        return sceneDrawnFieldsByInstance[PrimerMachineShown(journey, instance)] ?: sceneDrawnFieldsResult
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
        slideCalls.add(Triple(PrimerMachineShown(journey, instance), id, normalized))
        return PRIMER_MACHINE_OK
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
