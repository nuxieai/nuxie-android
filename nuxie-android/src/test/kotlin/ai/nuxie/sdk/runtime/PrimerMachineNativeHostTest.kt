package ai.nuxie.sdk.runtime

import ai.nuxie.sdk.primer.PrimerMachineError
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Real native JNI contract suite selected only by `:nuxie-android:machineContractTest`
 * with `-Xcheck:jni` against a real `nux-machine-capi` host library.
 */
class PrimerMachineNativeHostTest {

    @Test
    fun loadsRealMachineLibraryAndRefusesInvalidPlanCleanlyUnderCheckJni() {
        assertTrue(
            "Expected PrimerMachineNativeBridge to load real libnux_machine_capi",
            PrimerMachineNativeBridge.isAvailable,
        )
        assertTrue(
            "Expected real libnux_machine_capi to export nux_machine_scene_press (UNIV-8200)",
            PrimerMachineNativeBridge.supportsScenePress,
        )
        val refusal = runCatching {
            PrimerMachineNativeSession.open(byteArrayOf(0x01, 0x02), byteArrayOf(0x03, 0x04))
        }.exceptionOrNull()
        assertTrue(
            "Expected BytesRefused for invalid plan/views, got: $refusal",
            refusal is PrimerMachineError.BytesRefused,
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
                PrimerMachineNativeBridge.isSceneWriterTableComplete,
            )
        }
    }
}
