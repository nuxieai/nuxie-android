package ai.nuxie.sdk.runtime

import ai.nuxie.sdk.nux.NuxMachineError
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Real native JNI suite selected by `:nuxie-android:machineHostTest`
 * with `-Xcheck:jni` against a real `nux-machine-capi` host library.
 */
class NuxMachineNativeHostTest {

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
}
