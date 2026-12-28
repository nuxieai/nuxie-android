package ai.nuxie.sdk.runtime

import ai.nuxie.sdk.nux.NuxMachineError
import ai.nuxie.sdk.nux.NuxMachineValue
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Real native JNI suite selected by `:nuxie-android:machineHostTest`
 * with `-Xcheck:jni` against a real `nux-machine-capi` host library.
 */
class NuxMachineNativeHostTest {

    companion object {
        /**
         * Compiled PRMP v40 standalone plan (matching iOS `PrimerPresentationSettledTests`):
         * - `pack "/"` (`presentation="cover" presentationend=on_pack_settled`)
         * - `step "/step"` (`presentation="push" presentationend=on_step_settled`)
         * - `sheet "/sheet"` (`presentation="sheet" swipe=none presentationend=on_sheet_settled`)
         * Tracks reactive `top_presented = top(nav)?.presented` and increments
         * `pack_settled_count` / `step_settled_count` / `sheet_settled_count` once per settlement.
         */
        private val PRMP_V40_PRESENTATION_SETTLED_PLAN_BASE64 = """
            UFJNUCgAAQAAAAAAAAABAAAAAAAAAAABDQAAAAEDCAEAAAAHAAAAAAQAAAAACAMAAAAHBAAAAAIAAAAAAgcGAAAAAAAAAAAH
            BgAAAAMAAAAABwkAAAABAAAAAAcKAAAAAAAAAAAHCgAAAAAAAAAABwoAAAAAAAAAAAoAAAADAAAAAwAAAAAAAAAAAwAAAAQA
            AAAAAAAAAAMAAAAFAAAAAgAAAAADAAAABgAAAAEAAAAABQAAAAcAAAAEAAAAAAUAAAAIAAAAAAAAAAAIAAAABAAAAAAAAAAA
            CAAAAAUAAAACAAAAAAgAAAAGAAAAAQAAAAAJAAAAGgAAAAgAAAAAAAAAAAAAAAAAAAAABAAAAAIAAAAFAAAAAAAAAAIAAAAA
            AAEAAAkAAAAAAAAAAgAAAAIAAAAAAAEAAAoAAAAAAAAABAAAAAIAAAAAAAEAAAsAAAAAAAAABgAAAAIAAAAAAAEAAAEAAAAM
            AAAABgAAAAgAAAAaAAAAAwAABQAAABgAAAAHAAAAAAAAAAEAAAA0AAAABgAAAAAAARkAAAAJAAAAAQAAAAEAAAA6AAAABgAA
            AAAAARsAAAAKAAAAAgAAAAEAAABAAAAABgAAAAAAAxwAAAALAAAAAwAAAAEAAABGAAAABgAAAAAAAx0AAAAMAAAABAAAAAEA
            AABMAAAABgAAAAAAAwUAAAAAAAAAAAAAAAEAAAAAAAAAAgAAAAEAAAADAAAAAgAAAAQAAAADAAAAAwAAAA0AAAAAAAAAAQAA
            AAAAAAAAAAAAAAAAAAAAAAAAAAAAAQAAAAAAAAABAAAAAAAAAAAAAAAAAAAAAAAAAAQAAAAAAAAA/////wEBAScYEf8nGBH/
            EAAAAAEAAAABAAAAAAAAAAAAAAAAAAAAAAAAAAEAAAABAAAAAQAAAAEAAAAAAAAAAAAAAAAAAAAAAAAABAAAAAAAAAD/////
            AQEBNykf/zcpH/8RAAAAAgAAAAEAAAAAAAAAAAAAAAAAAAAAAAAAAgAAAAEAAAACAAAAAQAAAAAAAAAAAAAAAAAAAAAAAAAE
            AAAAAAAAAP////8BAQEnGBH/JxgR/wMAAAAAAAAADgAAAAEGAAAAAQAAAA4AAAABBgAAAAIAAAAOAAAAAQYAAAAAAAAAAAAA
            AAMAAAAAAAAAAAAAAA8AAAAiAAAABAAAAAAAAQEAAAAAAAAADwAAACgAAAAEAAAAAAABAgAAAAAAAAAPAAAALgAAAAQAAAAA
            AAEDAAAAAAAAAAEBJgAAAAIAAAAAAAAAAQAAAAEAAAAAAgAAAAEAAAAAAAEAAAABASwAAAACAAAAAAAAAAEAAAABAgAAAAIA
            AAABAAAAAAACAAAAAQEyAAAAAgAAAAAAAAABAAAAAQQAAAACAAAAAQAAAAAABgAAAAAAAAACAQIAAAAAAAAAAAAAAAAAAAAA
            AgEDAAAAAAAAAAAAAAAAAQAAAAIBAgAAAAAAAAAAAAAAAAEAAAACAQMAAAAAAAAAAAAAAAACAAAAAgECAAAAAAAAAAAAAAAA
            AgAAAAIBAwAAAAAAAAAAAAAAAAAAAAAJAAAAAAAAAAIAAAAAAAAAAAAAAAAABQAAAAAAAAABAAAAAAUAAAALAAAAAAAAAAEB
            AAAAEAAAAAsAAAABAAAAAgAAAAAAAAAAABsAAAAFAAAAAQAAAAECAAAAIAAAAAsAAAABAAAAAQMAAAArAAAACwAAAAIAAAAC
            AAAAAAAAAAAANgAAAAUAAAACAAAAAQQAAAA7AAAACwAAAAIAAAABBQAAAEYAAAALAAAAUQAAAJkBAAAAAAACAAAAAQEAAABI
            7gEAAAAAAgAAAAkAAAAAFAABAAAAAAsAAAAAAAAAABIAAQIAAAALAAAAAQAAAACkAQEAAAAADAAAAAAAAAAAmQEADAAAAAIA
            AAABAgAAAEjuAQAAAAAOAAAAAgAAAACGAAEAAAAAEAAAAAEAAAAAhwABAgAAABEAAAACAAAAAIkAAQIAAAATAAAABAAAAAAU
            AAEEAAAAFwAAAAAAAAAAEgABBQAAABcAAAABAAAAAJAAAQQAAAAYAAAAAgAAAACQAAEEAAAAGgAAAAIAAAAAnAIBAgAAABwA
            AAAAAAAAAKQBAQAAAAAcAAAAAAAAAACZAQAcAAAAAgAAAAEDAAAASO4BAAAAAB4AAAACAAAAAIYAAQAAAAAgAAAAAQAAAACH
            AAECAAAAIQAAAAIAAAAAiQABAgAAACMAAAAEAAAAABQAAQQAAAAnAAAAAAAAAAASAAEFAAAAJwAAAAEAAAAAkAABBAAAACgA
            AAACAAAAAJAAAQQAAAAqAAAAAgAAAACcAgECAAAALAAAAAAAAAAApAEBAAAAACwAAAAAAAAAAJkBACwAAAACAAAAAQEAAABI
            7gEAAAAALgAAAAkAAAAAFAABAAAAADcAAAAAAAAAABIAAQIAAAA3AAAAAQAAAACkAQEAAAAAOAAAAAAAAAAAmQEAOAAAAAIA
            AAABAgAAAEjuAQAAAAA6AAAAAgAAAACGAAEAAAAAPAAAAAEAAAAAhwABAgAAAD0AAAACAAAAAIkAAQIAAAA/AAAABAAAAAAU
            AAEEAAAAQwAAAAAAAAAAEgABBQAAAEMAAAABAAAAAJAAAQQAAABEAAAAAgAAAACQAAEEAAAARgAAAAIAAAAAnAIBAgAAAEgA
            AAAAAAAAAKQBAQAAAABIAAAAAAAAAACZAQBIAAAAAgAAAAEDAAAASO4BAAAAAEoAAAACAAAAAIYAAQAAAABMAAAAAQAAAACH
            AAECAAAATQAAAAIAAAAAiQABAgAAAE8AAAAEAAAAABQAAQQAAABTAAAAAAAAAAASAAEFAAAAUwAAAAEAAAAAkAABBAAAAFQA
            AAACAAAAAJAAAQQAAABWAAAAAgAAAACcAgECAAAAWAAAAAAAAAAApAEBAAAAAFgAAAAAAAAAAJkBAFgAAAACAAAAAQEAAABI
            7gEAAAAAWgAAAAkAAAAAFAABAAAAAGMAAAAAAAAAABIAAQIAAABjAAAAAQAAAACkAQEAAAAAZAAAAAAAAAAAmQEAZAAAAAIA
            AAABAgAAAEjuAQAAAABmAAAAAgAAAACGAAEAAAAAaAAAAAEAAAAAhwABAgAAAGkAAAACAAAAAIkAAQIAAABrAAAABAAAAAAU
            AAEEAAAAbwAAAAAAAAAAEgABBQAAAG8AAAABAAAAAJAAAQQAAABwAAAAAgAAAACQAAEEAAAAcgAAAAIAAAAAnAIBAgAAAHQA
            AAAAAAAAAKQBAQAAAAB0AAAAAAAAAACZAQB0AAAAAgAAAAEDAAAASO4BAAAAAHYAAAACAAAAAIYAAQAAAAB4AAAAAQAAAACH
            AAECAAAAeQAAAAIAAAAAiQABAgAAAHsAAAAEAAAAABQAAQQAAAB/AAAAAAAAAAASAAEFAAAAfwAAAAEAAAAAkAABBAAAAIAA
            AAACAAAAAJAAAQQAAACCAAAAAgAAAACcAgECAAAAhAAAAAAAAAAApAEBAAAAAIQAAAAAAAAAAIQAAAAEAAUgAAAA7gEHBAAA
            AEjuAgEAAABJ7gIBAAAATu4CAgAAAF3uAgcAAABe7gEAAAAAX+4BAADIQmDuAgcAAABh7gEAAAAAYu4BAADIQiUABCcYEf8E
            AAUhAAAA7gEHCgAAAEjuAgAAAABJ7gIBAAAAGQECAAAAABABBwQAAAAMAQUiAAAAFwEIIwAAABIBAQAAgEFyAQEAAIC/hgEB
            AAAAACUABP////8hAQJ0aGd3IAEBAADIQyEBAnpzcG8gAQEAAIBBBAAFJAAAAO4BBwoAAABI7gIAAAAASe4CAQAAABkBAgAA
            AAAQAQcEAAAADAEFJQAAABcBCCMAAAASAQEAAIBBcgEBAACAv4YBAQAAAAAlAAT/////IQECdGhndyABAQAAyEMhAQJ6c3Bv
            IAEBAACAQQQABSAAAADuAQcEAAAASO4CAQAAAEnuAgEAAABO7gICAAAAXe4CBwAAAF7uAQAAAABf7gEAAMhCYO4CBwAAAGHu
            AQAAAABi7gEAAMhCJQAENykf/wQABSYAAADuAQcKAAAASO4CAAAAAEnuAgEAAAAZAQIAAAAAEAEHBAAAAAwBBScAAAAXAQgj
            AAAAEgEBAACAQXIBAQAAgL+GAQEAAAAAJQAE/////yEBAnRoZ3cgAQEAAMhDIQECenNwbyABAQAAgEEEAAUoAAAA7gEHCgAA
            AEjuAgAAAABJ7gIBAAAAGQECAAAAABABBwQAAAAMAQUpAAAAFwEIIwAAABIBAQAAgEFyAQEAAIC/hgEBAAAAACUABP////8h
            AQJ0aGd3IAEBAADIQyEBAnpzcG8gAQEAAIBBBAAFIAAAAO4BBwQAAABI7gIBAAAASe4CAQAAAE7uAgIAAABd7gIHAAAAXu4B
            AAAAAF/uAQAAyEJg7gIHAAAAYe4BAAAAAGLuAQAAyEIlAAQnGBH/BAAFKgAAAO4BBwoAAABI7gIAAAAASe4CAQAAABkBAgAA
            AAAQAQcEAAAADAEFKwAAABcBCCMAAAASAQEAAIBBcgEBAACAv4YBAQAAAAAlAAT/////IQECdGhndyABAQAAyEMhAQJ6c3Bv
            IAEBAACAQQQABSwAAADuAQcKAAAASO4CAAAAAEnuAgEAAAAZAQIAAAAAEAEHBAAAAAwBBS0AAAAXAQgjAAAAEgEBAACAQXIB
            AQAAgL+GAQEAAAAAJQAE/////yEBAnRoZ3cgAQEAAMhDIQECenNwbyABAQAAgEEMAAAAAAAAAAEAAAAEAAAAEgECAAAAAAEA
            AAAIAAAAIAECAAAAAAIAAAAEAAAAEgECAAAAAAIAAAAIAAAAIAECAQAAAAQAAAAEAAAAEgECAQAAAAQAAAAIAAAAIAECAQAA
            AAUAAAAEAAAAEgECAQAAAAUAAAAIAAAAIAECAgAAAAcAAAAEAAAAEgECAgAAAAcAAAAIAAAAIAECAgAAAAgAAAAEAAAAEgEC
            AgAAAAgAAAAIAAAAIAECAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA
            AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAEAAAAAAQgAAAAAAQEAAAADAAAAEgAAABMAAAAA
            AAAAAAAAAAAAAAADAAAAAAAAAAABAAAAAAEAAAAAAAAAAAECAAAAAAEUAAAAFQAAAAAAAAAAAAAAAQAAAAEAAAAAAAAAAAEB
            AAAAAQAAAAAAAAAAAQMAAAAAARYAAAAXAAAAAAAAAAAAAAACAAAAAgAAAAAAAAAAAgIAAAABAAAAAAAAAAABBAAAAAABAAAA
            AAAAAAADAAAAAAAAAAFSAAAAAwAAAAAAAQAAAAFVAAAAAwAAAAAAAgAAAAFYAAAAAwAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA
            AAACAAAAAQEeAAAAAAEAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAEBAR8AAAAAAQEAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAQAA
            AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAgAAAAcAAABzdGFydGVkAAAAAAkAAAAkbmF2aWdhdGUB
            AAAAAgAAAHRvAQAAAAEAAAAAAAAAAAAuAAAAAAAAABIAAABmaXh0dXJlLXByZXNlbnRlbmQDAAAAbmF2AgAAAGlkBQAAAHJv
            dXRlBgAAAHBhcmFtcwUAAABxdWVyeQcAAABlbnRyaWVzBAAAAG5leHQSAAAAcGFja19zZXR0bGVkX2NvdW50EgAAAHN0ZXBf
            c2V0dGxlZF9jb3VudBMAAABzaGVldF9zZXR0bGVkX2NvdW50DQAAAHRvcF9wcmVzZW50ZWQEAAAAUGFjawkAAABwcmVzZW50
            ZWQJAAAAZm9udC1zaXplBAAAAFN0ZXAFAAAAU2hlZXQEAAAAcGFjawEAAAAvBAAAAHN0ZXAFAAAAL3N0ZXAFAAAAc2hlZXQG
            AAAAL3NoZWV0CQAAAG9wZW5fcGFjaw8AAABoYW5kbGVfbmF2aWdhdGUCAAAAdG8PAAAAb25fcGFja19zZXR0bGVkDwAAAG9u
            X3N0ZXBfc2V0dGxlZBAAAABvbl9zaGVldF9zZXR0bGVkBwAAAHN0YXJ0ZWQJAAAAJG5hdmlnYXRlBgAAAGNvbHVtbgkAAABw
            YWNrX2xpdmUJAAAAUEFDS19MSVZFBgAAAFN5c3RlbQsAAABwYWNrX3Jpc2luZwsAAABQQUNLX1JJU0lORwkAAABzdGVwX2xp
            dmUJAAAAU1RFUF9MSVZFCwAAAHN0ZXBfcmlzaW5nCwAAAFNURVBfUklTSU5HCgAAAHNoZWV0X2xpdmUKAAAAU0hFRVRfTElW
            RQwAAABzaGVldF9yaXNpbmcMAAAAU0hFRVRfUklTSU5HWwAAADUBMAEAAAAAAAAAADABAAAAAAAAAAAwAQAAAAAAAAAAMAwA
            AAAANQgbAQAaAQAuCAAAABsCAAIALAkAAAACAS0MAAAABCwQAAAAGgEALzUPCRsAABoAAAQkLRcAAAACACwZAAAAGgAALzBL
            AgEAAAAAAADwPyAwGQAAMEsCAQAAAAAAAPA/IDAZAAAwSwIBAAAAAAAA8D8gMBkAADAMAAAAADUCAAAAAAAANQM2AAAAAAQw
            DAAAAAAXAAA1BzYAAAAABDAMAQAAAAEAAAAAAADwPx42AQAAAAQwDAIAAAABAAAAAAAA8D8eNgIAAAAEMAwDAAAAAQAAAAAA
            APA/HjYDAAAABDAXAAA1DzAXAAA1DzAXAAA1DzAAAAAA
        """.trimIndent().replace(Regex("\\s+"), "")

        private fun decodePrmpV40Plan(): ByteArray =
            Base64.getDecoder().decode(PRMP_V40_PRESENTATION_SETTLED_PLAN_BASE64)
    }

    @Test
    fun loadsRealMachineLibraryAndRefusesInvalidPlanCleanlyUnderCheckJni() {
        assertTrue(
            "Expected NuxMachineNativeBridge to load real libnux_machine_capi",
            NuxMachineNativeBridge.isAvailable,
        )
        assertTrue(
            "Expected real libnux_machine_capi to export nux_machine_scene_press (UNIV-8200)",
            NuxMachineNativeBridge.supportsScenePress,
        )
        val refusal = runCatching {
            NuxMachineNativeSession.open(byteArrayOf(0x01, 0x02))
        }.exceptionOrNull()
        assertTrue(
            "Expected BytesRefused for invalid plan, got: $refusal",
            refusal is NuxMachineError.BytesRefused,
        )
        assertTrue(
            "Refusal message should be populated from nux_machine_session_open",
            !refusal?.message.isNullOrBlank(),
        )
    }

    @Test
    fun sceneWriterTableGuardVerifiesAllTwelveWriterFunctionsWhenRuntimePresent() {
        val runtimeLib = System.getProperty("nuxie.runtime.capi.lib")?.takeIf(String::isNotBlank)
        if (runtimeLib != null) {
            assertTrue(
                "All 12 nux_scene_writer_* functions and nux_player_driver_set must resolve",
                NuxMachineNativeBridge.isSceneWriterTableComplete,
            )
        }
    }

    @Test
    fun optionalStartEntryServerReadsReadyDegradesCleanlyUnderCheckJni() {
        assertTrue(NuxMachineNativeBridge.isAvailable)
        val repoRoot = java.io.File(
            System.getProperty("nuxie.repo.root")?.takeIf(String::isNotBlank) ?: ".",
        ).canonicalFile
        val root = if (java.io.File(repoRoot, "fixtures").isDirectory) repoRoot else (repoRoot.parentFile ?: repoRoot)
        val planFile = java.io.File(root, "fixtures/sdk/fast-launch/assigned-experiment/plan.bin")
        assertTrue("Expected shared assigned-experiment plan fixture at ${planFile.path}", planFile.isFile)
        val planBytes = planFile.readBytes()
        NuxMachineNativeSession.open(planBytes).use { session ->
            // On pinned nux-android-v0.14.0 the RESOLVE_OPT symbol is absent -> returns null cleanly;
            // once the runtime archive includes nuxieai/nux#1831 it returns false before any live answer.
            val ready = session.startEntryServerReadsReady(0)
            assertTrue(
                "Expected null (0.14.0 fallback) or false (before live answer), got: $ready",
                ready == null || ready == false,
            )
            assertTrue(
                "Expected nux-android-v0.14.0+ to export nux_machine_scene_screen_assets",
                NuxMachineNativeBridge.supportsSceneScreenAssets,
            )
            assertTrue(
                "Expected modern assigned-experiment plan to report empty legacy scene records via zero-copy JNI query",
                session.sceneRecordsEmpty(),
            )
            assertTrue(
                "Expected modern assigned-experiment plan to support screen asset scoping",
                session.supportsScreenAssetScoping(),
            )
            // On pinned nux-android-v0.18.0 the RESOLVE_OPT symbol is absent -> returns null cleanly;
            // on runtimes with nuxieai/nux#1964 it is a clean no-op for an unknown/unopened instance.
            val settledRows = session.presentationSettled(journey = 1L, instance = 1L, nowMillis = 1_000L)
            assertTrue(
                "Expected null or empty list for unopened presentationSettled, got: $settledRows",
                settledRows == null || settledRows.isEmpty(),
            )
        }
    }

    @Test
    fun prmpV40PresentationSettledEndToEndUnderCheckJni() {
        assertTrue(NuxMachineNativeBridge.isAvailable)
        val planBytes = decodePrmpV40Plan()
        if (!NuxMachineNativeBridge.supportsPresentationSettled) {
            val refused = runCatching {
                NuxMachineNativeSession.openStandalone(planBytes).close()
            }.exceptionOrNull()
            assertTrue(
                "Pre-v40 runtime must refuse PRMP v40 plan cleanly with BytesRefused, got: $refused",
                refused is NuxMachineError.BytesRefused,
            )
            return
        }

        NuxMachineNativeSession.openStandalone(planBytes).use { session ->
            val start = session.startWith("started", emptyMap(), 1_000L)
            assertTrue("Expected started outcome, got: $start", start is NuxMachineStartOutcome.Started)

            val initial = session.readPresented()
            assertEquals(1, initial.size)
            val pack = initial.single()
            assertEquals("pack", pack.route)
            assertEquals(NuxMachineValue.NumberValue(0.0), session.slot("pack_settled_count"))
            assertEquals(NuxMachineValue.BoolValue(false), session.slot("top_presented"))

            // Settling initial cover flips e.presented and executes presentationend= once.
            assertEquals(emptyList<NuxieMachineEffectRow>(), session.presentationSettled(pack.shown, 1_200L))
            assertEquals(NuxMachineValue.NumberValue(1.0), session.slot("pack_settled_count"))
            assertEquals(NuxMachineValue.BoolValue(true), session.slot("top_presented"))

            // Duplicate settlement is an idempotent no-op.
            assertEquals(emptyList<NuxieMachineEffectRow>(), session.presentationSettled(pack.shown, 1_250L))
            assertEquals(NuxMachineValue.NumberValue(1.0), session.slot("pack_settled_count"))

            // Push /step -> child starts unsettled while parent remains settled.
            val (pushedOk, _) = session.navigate("/step", 1_300L)
            assertTrue(pushedOk)
            val afterPush = session.readPresented()
            assertEquals(2, afterPush.size)
            val step = afterPush.last()
            assertEquals("step", step.route)
            assertEquals(NuxMachineValue.NumberValue(0.0), session.slot("step_settled_count"))
            assertEquals(NuxMachineValue.BoolValue(false), session.slot("top_presented"))
            assertEquals(NuxMachineValue.NumberValue(1.0), session.slot("pack_settled_count"))

            // Settling pushed child flips child e.presented and fires its presentationend= once.
            assertEquals(emptyList<NuxieMachineEffectRow>(), session.presentationSettled(step.shown, 1_400L))
            assertEquals(NuxMachineValue.NumberValue(1.0), session.slot("step_settled_count"))
            assertEquals(NuxMachineValue.BoolValue(true), session.slot("top_presented"))

            // Pop back to / -> parent remains settled and never re-fires presentationend=.
            val (poppedOk, _) = session.navigate("/", 1_500L)
            assertTrue(poppedOk)
            assertEquals(1, session.readPresented().size)
            assertEquals(NuxMachineValue.NumberValue(1.0), session.slot("pack_settled_count"))
            assertEquals(NuxMachineValue.NumberValue(1.0), session.slot("step_settled_count"))
            assertEquals(NuxMachineValue.BoolValue(true), session.slot("top_presented"))
        }
    }
}
