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
            UFJNUCwAAQAAAAAAAAABAAAAAAAAAAABDQAAAAEDCAEAAAAHAAAAAAQAAAAACAMAAAAHBAAAAAIAAAAAAgcGAAAAAAAAAAAH
            BgAAAAMAAAAABwkAAAABAAAAAAcKAAAAAAAAAAAHCgAAAAAAAAAABwoAAAAAAAAAAAoAAAADAAAAAwAAAAAAAAAAAwAAAAQA
            AAAAAAAAAAMAAAAFAAAAAgAAAAADAAAABgAAAAEAAAAABQAAAAcAAAAEAAAAAAUAAAAIAAAAAAAAAAAIAAAABAAAAAAAAAAA
            CAAAAAUAAAACAAAAAAgAAAAGAAAAAQAAAAAJAAAAGgAAAAgAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAEAAAAAgAAAAUAAAAA
            AAAAAgAAAAAAAQAACQAAAAAAAAACAAAAAgAAAAAAAQAACgAAAAAAAAAEAAAAAgAAAAAAAQAACwAAAAAAAAAGAAAAAgAAAAAA
            AQAAAQAAAAwAAAAGAAAACAAAABoAAAADAAAFAAAAGAAAAAcAAAAAAAAAAQAAADQAAAAGAAAAAAABGQAAAAkAAAABAAAAAQAA
            ADoAAAAGAAAAAAABGwAAAAoAAAACAAAAAQAAAEAAAAAGAAAAAAADHAAAAAsAAAADAAAAAQAAAEYAAAAGAAAAAAADHQAAAAwA
            AAAEAAAAAQAAAEwAAAAGAAAAAAADBQAAAAAAAAAAAAAAAQAAAAAAAAACAAAAAQAAAAMAAAACAAAABAAAAAMAAAADAAAADQAA
            AAAAAAABAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABAAAAAAAAAAEAAAAAAAAAAAAAAAAAAAAAAAAABAAAAAAAAAD/////AQEB
            JxgR/ycYEf8QAAAAAQAAAAEAAAAAAAAAAAAAAAAAAAAAAAAAAQAAAAEAAAABAAAAAQAAAAAAAAAAAAAAAAAAAAAAAAAEAAAA
            AAAAAP////8BAQE3KR//Nykf/xEAAAACAAAAAQAAAAAAAAAAAAAAAAAAAAAAAAACAAAAAQAAAAIAAAABAAAAAAAAAAAAAAAA
            AAAAAAAAAAQAAAAAAAAA/////wEBAScYEf8nGBH/AwAAAAAAAAAOAAAAAQYAAAABAAAADgAAAAEGAAAAAgAAAA4AAAABBgAA
            AAAAAAAAAAAAAwAAAAAAAAAAAAAADwAAACIAAAAEAAAAAAABAQAAAAAAAAAPAAAAKAAAAAQAAAAAAAECAAAAAAAAAA8AAAAu
            AAAABAAAAAAAAQMAAAAAAAAAAQEmAAAAAgAAAAAAAAABAAAAAQAAAAACAAAAAQAAAAAAAQAAAAEBLAAAAAIAAAAAAAAAAQAA
            AAECAAAAAgAAAAEAAAAAAAIAAAABATIAAAACAAAAAAAAAAEAAAABBAAAAAIAAAABAAAAAAAGAAAAAAAAAAIBAgAAAAAAAAAA
            AAAAAAAAAAACAQMAAAAAAAAAAAAAAAABAAAAAgECAAAAAAAAAAAAAAAAAQAAAAIBAwAAAAAAAAAAAAAAAAIAAAACAQIAAAAA
            AAAAAAAAAAACAAAAAgEDAAAAAAAAAAAAAAAAAAAAAAkAAAAAAAAAAgAAAAAAAAAAAAAAAAAFAAAAAAAAAAEAAAAABQAAAAsA
            AAAAAAAAAQEAAAAQAAAACwAAAAEAAAACAAAAAAAAAAAAGwAAAAUAAAABAAAAAQIAAAAgAAAACwAAAAEAAAABAwAAACsAAAAL
            AAAAAgAAAAIAAAAAAAAAAAA2AAAABQAAAAIAAAABBAAAADsAAAALAAAAAgAAAAEFAAAARgAAAAsAAABRAAAAmQEAAAAAAAIA
            AAABAQAAAEjuAQAAAAACAAAACQAAAAAUAAEAAAAACwAAAAAAAAAAEgABAgAAAAsAAAABAAAAAKQBAQAAAAAMAAAAAAAAAACZ
            AQAMAAAAAgAAAAECAAAASO4BAAAAAA4AAAACAAAAAIYAAQAAAAAQAAAAAQAAAACHAAECAAAAEQAAAAIAAAAAiQABAgAAABMA
            AAAEAAAAABQAAQQAAAAXAAAAAAAAAAASAAEFAAAAFwAAAAEAAAAAkAABBAAAABgAAAACAAAAAJAAAQQAAAAaAAAAAgAAAACc
            AgECAAAAHAAAAAAAAAAApAEBAAAAABwAAAAAAAAAAJkBABwAAAACAAAAAQMAAABI7gEAAAAAHgAAAAIAAAAAhgABAAAAACAA
            AAABAAAAAIcAAQIAAAAhAAAAAgAAAACJAAECAAAAIwAAAAQAAAAAFAABBAAAACcAAAAAAAAAABIAAQUAAAAnAAAAAQAAAACQ
            AAEEAAAAKAAAAAIAAAAAkAABBAAAACoAAAACAAAAAJwCAQIAAAAsAAAAAAAAAACkAQEAAAAALAAAAAAAAAAAmQEALAAAAAIA
            AAABAQAAAEjuAQAAAAAuAAAACQAAAAAUAAEAAAAANwAAAAAAAAAAEgABAgAAADcAAAABAAAAAKQBAQAAAAA4AAAAAAAAAACZ
            AQA4AAAAAgAAAAECAAAASO4BAAAAADoAAAACAAAAAIYAAQAAAAA8AAAAAQAAAACHAAECAAAAPQAAAAIAAAAAiQABAgAAAD8A
            AAAEAAAAABQAAQQAAABDAAAAAAAAAAASAAEFAAAAQwAAAAEAAAAAkAABBAAAAEQAAAACAAAAAJAAAQQAAABGAAAAAgAAAACc
            AgECAAAASAAAAAAAAAAApAEBAAAAAEgAAAAAAAAAAJkBAEgAAAACAAAAAQMAAABI7gEAAAAASgAAAAIAAAAAhgABAAAAAEwA
            AAABAAAAAIcAAQIAAABNAAAAAgAAAACJAAECAAAATwAAAAQAAAAAFAABBAAAAFMAAAAAAAAAABIAAQUAAABTAAAAAQAAAACQ
            AAEEAAAAVAAAAAIAAAAAkAABBAAAAFYAAAACAAAAAJwCAQIAAABYAAAAAAAAAACkAQEAAAAAWAAAAAAAAAAAmQEAWAAAAAIA
            AAABAQAAAEjuAQAAAABaAAAACQAAAAAUAAEAAAAAYwAAAAAAAAAAEgABAgAAAGMAAAABAAAAAKQBAQAAAABkAAAAAAAAAACZ
            AQBkAAAAAgAAAAECAAAASO4BAAAAAGYAAAACAAAAAIYAAQAAAABoAAAAAQAAAACHAAECAAAAaQAAAAIAAAAAiQABAgAAAGsA
            AAAEAAAAABQAAQQAAABvAAAAAAAAAAASAAEFAAAAbwAAAAEAAAAAkAABBAAAAHAAAAACAAAAAJAAAQQAAAByAAAAAgAAAACc
            AgECAAAAdAAAAAAAAAAApAEBAAAAAHQAAAAAAAAAAJkBAHQAAAACAAAAAQMAAABI7gEAAAAAdgAAAAIAAAAAhgABAAAAAHgA
            AAABAAAAAIcAAQIAAAB5AAAAAgAAAACJAAECAAAAewAAAAQAAAAAFAABBAAAAH8AAAAAAAAAABIAAQUAAAB/AAAAAQAAAACQ
            AAEEAAAAgAAAAAIAAAAAkAABBAAAAIIAAAACAAAAAJwCAQIAAACEAAAAAAAAAACkAQEAAAAAhAAAAAAAAAAAhAAAAAQABSAA
            AADuAQcEAAAASO4CAQAAAEnuAgEAAABO7gICAAAAXe4CBwAAAF7uAQAAAABf7gEAAMhCYO4CBwAAAGHuAQAAAABi7gEAAMhC
            JQAEJxgR/wQABSEAAADuAQcKAAAASO4CAAAAAEnuAgEAAAAZAQIAAAAAEAEHBAAAAAwBBSIAAAAXAQgjAAAAEgEBAACAQXIB
            AQAAgL+GAQEAAAAAJQAE/////yEBAnRoZ3cgAQEAAMhDIQECenNwbyABAQAAgEEEAAUkAAAA7gEHCgAAAEjuAgAAAABJ7gIB
            AAAAGQECAAAAABABBwQAAAAMAQUlAAAAFwEIIwAAABIBAQAAgEFyAQEAAIC/hgEBAAAAACUABP////8hAQJ0aGd3IAEBAADI
            QyEBAnpzcG8gAQEAAIBBBAAFIAAAAO4BBwQAAABI7gIBAAAASe4CAQAAAE7uAgIAAABd7gIHAAAAXu4BAAAAAF/uAQAAyEJg
            7gIHAAAAYe4BAAAAAGLuAQAAyEIlAAQ3KR//BAAFJgAAAO4BBwoAAABI7gIAAAAASe4CAQAAABkBAgAAAAAQAQcEAAAADAEF
            JwAAABcBCCMAAAASAQEAAIBBcgEBAACAv4YBAQAAAAAlAAT/////IQECdGhndyABAQAAyEMhAQJ6c3BvIAEBAACAQQQABSgA
            AADuAQcKAAAASO4CAAAAAEnuAgEAAAAZAQIAAAAAEAEHBAAAAAwBBSkAAAAXAQgjAAAAEgEBAACAQXIBAQAAgL+GAQEAAAAA
            JQAE/////yEBAnRoZ3cgAQEAAMhDIQECenNwbyABAQAAgEEEAAUgAAAA7gEHBAAAAEjuAgEAAABJ7gIBAAAATu4CAgAAAF3u
            AgcAAABe7gEAAAAAX+4BAADIQmDuAgcAAABh7gEAAAAAYu4BAADIQiUABCcYEf8EAAUqAAAA7gEHCgAAAEjuAgAAAABJ7gIB
            AAAAGQECAAAAABABBwQAAAAMAQUrAAAAFwEIIwAAABIBAQAAgEFyAQEAAIC/hgEBAAAAACUABP////8hAQJ0aGd3IAEBAADI
            QyEBAnpzcG8gAQEAAIBBBAAFLAAAAO4BBwoAAABI7gIAAAAASe4CAQAAABkBAgAAAAAQAQcEAAAADAEFLQAAABcBCCMAAAAS
            AQEAAIBBcgEBAACAv4YBAQAAAAAlAAT/////IQECdGhndyABAQAAyEMhAQJ6c3BvIAEBAACAQQwAAAAAAAAAAQAAAAQAAAAS
            AQIAAAAAAQAAAAgAAAAgAQIAAAAAAgAAAAQAAAASAQIAAAAAAgAAAAgAAAAgAQIBAAAABAAAAAQAAAASAQIBAAAABAAAAAgA
            AAAgAQIBAAAABQAAAAQAAAASAQIBAAAABQAAAAgAAAAgAQICAAAABwAAAAQAAAASAQICAAAABwAAAAgAAAAgAQICAAAACAAA
            AAQAAAASAQICAAAACAAAAAgAAAAgAQIAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA
            AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAQAAAAABCAAAAAABAQAAAAMAAAAS
            AAAAEwAAAAAAAAAAAAAAAAAAAAMAAAAAAAAAAAEAAAAAAQAAAAAAAAAAAQIAAAAAARQAAAAVAAAAAAAAAAAAAAABAAAAAQAA
            AAAAAAAAAQEAAAABAAAAAAAAAAABAwAAAAABFgAAABcAAAAAAAAAAAAAAAIAAAACAAAAAAAAAAACAgAAAAEAAAAAAAAAAAEE
            AAAAAAEAAAAAAAAAAAMAAAAAAAAAAVIAAAADAAAAAAABAAAAAVUAAAADAAAAAAACAAAAAVgAAAADAAAAAAAAAAAAAAAAAAAA
            AAAAAAAAAAAAAAAAAAAAAAAAAgAAAAEBHgAAAAABAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABAQEfAAAAAAEBAAAAAAAAAAAA
            AAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAIAAAAHAAAAc3RhcnRlZAAA
            AAAJAAAAJG5hdmlnYXRlAQAAAAIAAAB0bwEAAAABAAAAAAAAAAAALgAAAAAAAAASAAAAZml4dHVyZS1wcmVzZW50ZW5kAwAA
            AG5hdgIAAABpZAUAAAByb3V0ZQYAAABwYXJhbXMFAAAAcXVlcnkHAAAAZW50cmllcwQAAABuZXh0EgAAAHBhY2tfc2V0dGxl
            ZF9jb3VudBIAAABzdGVwX3NldHRsZWRfY291bnQTAAAAc2hlZXRfc2V0dGxlZF9jb3VudA0AAAB0b3BfcHJlc2VudGVkBAAA
            AFBhY2sJAAAAcHJlc2VudGVkCQAAAGZvbnQtc2l6ZQQAAABTdGVwBQAAAFNoZWV0BAAAAHBhY2sBAAAALwQAAABzdGVwBQAA
            AC9zdGVwBQAAAHNoZWV0BgAAAC9zaGVldAkAAABvcGVuX3BhY2sPAAAAaGFuZGxlX25hdmlnYXRlAgAAAHRvDwAAAG9uX3Bh
            Y2tfc2V0dGxlZA8AAABvbl9zdGVwX3NldHRsZWQQAAAAb25fc2hlZXRfc2V0dGxlZAcAAABzdGFydGVkCQAAACRuYXZpZ2F0
            ZQYAAABjb2x1bW4JAAAAcGFja19saXZlCQAAAFBBQ0tfTElWRQYAAABTeXN0ZW0LAAAAcGFja19yaXNpbmcLAAAAUEFDS19S
            SVNJTkcJAAAAc3RlcF9saXZlCQAAAFNURVBfTElWRQsAAABzdGVwX3Jpc2luZwsAAABTVEVQX1JJU0lORwoAAABzaGVldF9s
            aXZlCgAAAFNIRUVUX0xJVkUMAAAAc2hlZXRfcmlzaW5nDAAAAFNIRUVUX1JJU0lOR1sAAAA1ATABAAAAAAAAAAAwAQAAAAAA
            AAAAMAEAAAAAAAAAADAMAAAAADUIGwEAGgEALggAAAAbAgACACwJAAAAAgEtDAAAAAQsEAAAABoBAC81DwkbAAAaAAAEJC0X
            AAAAAgAsGQAAABoAAC8wSwIBAAAAAAAA8D8gMBkAADBLAgEAAAAAAADwPyAwGQAAMEsCAQAAAAAAAPA/IDAZAAAwDAAAAAA1
            AgAAAAAAADUDNgAAAAAEMAwAAAAAFwAANQc2AAAAAAQwDAEAAAABAAAAAAAA8D8eNgEAAAAEMAwCAAAAAQAAAAAAAPA/HjYC
            AAAABDAMAwAAAAEAAAAAAADwPx42AwAAAAQwFwAANQ8wFwAANQ8wFwAANQ8wAAAAAA==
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
