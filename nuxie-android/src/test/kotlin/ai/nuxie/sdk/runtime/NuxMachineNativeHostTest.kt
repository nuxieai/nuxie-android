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
}
