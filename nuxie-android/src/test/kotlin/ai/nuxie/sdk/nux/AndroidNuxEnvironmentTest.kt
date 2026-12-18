package ai.nuxie.sdk.nux

import android.content.res.Configuration
import android.provider.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class AndroidNuxEnvironmentTest {

    @Test
    fun readsColorSchemeOverridesFontScaleAndReduceMotionFromAndroidContext() {
        val base = RuntimeEnvironment.getApplication()
        Settings.Global.putFloat(base.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)

        val darkConfig = Configuration(base.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
            fontScale = 1.5f
        }
        val darkContext = base.createConfigurationContext(darkConfig)

        val systemDark = NuxMachineEnvironment.fromContext(
            context = darkContext,
            colorSchemeMode = NuxMachineColorSchemeMode.SYSTEM,
        )
        assertTrue(systemDark.dark)
        assertEquals(24.0, systemDark.textSize, 0.001)
        assertEquals(NuxMachineTextStyle.entries.size, systemDark.styleSizes.size)
        assertEquals(NuxMachineTextStyle.entries.size, systemDark.styleWeights.size)
        assertEquals(48.0, systemDark.styleSizes[NuxMachineTextStyle.LARGE_TITLE.ordinal], 0.001)
        assertEquals(600.0, systemDark.styleWeights[NuxMachineTextStyle.HEADLINE.ordinal], 0.001)
        assertFalse(systemDark.reduceMotion)
        assertTrue(systemDark.platformControls)

        val forcedLight = NuxMachineEnvironment.fromContext(
            context = darkContext,
            colorSchemeMode = NuxMachineColorSchemeMode.LIGHT,
            reducesMotion = true,
        )
        assertFalse(forcedLight.dark)
        assertTrue(forcedLight.reduceMotion)

        // System animator scale == 0f reports reduceMotion = true when no override is set.
        Settings.Global.putFloat(base.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        Settings.Global.putInt(base.contentResolver, "disable_window_blurs", 1)
        val systemReduced = NuxMachineEnvironment.fromContext(
            context = base,
            colorSchemeMode = NuxMachineColorSchemeMode.DARK,
        )
        assertTrue(systemReduced.dark)
        assertTrue(systemReduced.reduceMotion)
        assertTrue(systemReduced.reduceTransparency)
        Settings.Global.putFloat(base.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        Settings.Global.putInt(base.contentResolver, "disable_window_blurs", 0)

        val explicitTransparency = NuxMachineEnvironment.fromContext(
            context = base,
            reducesTransparency = true,
        )
        assertFalse(systemDark.reduceTransparency)
        assertTrue(explicitTransparency.reduceTransparency)
    }

    @Test
    fun clampsFontWeightAdjustmentAndSanitizesInvalidFontScale() {
        val clamped = NuxMachineEnvironment.default(
            fontScale = Float.NaN.toDouble(),
            fontWeightAdjustment = 500,
        )
        assertEquals(16.0, clamped.textSize, 0.001)
        assertEquals(900.0, clamped.styleWeights[NuxMachineTextStyle.HEADLINE.ordinal], 0.001)
        assertEquals(900.0, clamped.styleWeights[NuxMachineTextStyle.BODY.ordinal], 0.001)

        val lightClamped = NuxMachineEnvironment.default(
            fontScale = -2.0,
            fontWeightAdjustment = -400,
        )
        assertEquals(16.0, lightClamped.textSize, 0.001)
        assertEquals(100.0, lightClamped.styleWeights[NuxMachineTextStyle.BODY.ordinal], 0.001)
    }
}
