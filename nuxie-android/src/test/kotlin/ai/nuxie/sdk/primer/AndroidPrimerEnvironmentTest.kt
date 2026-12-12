package ai.nuxie.sdk.primer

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
class AndroidPrimerEnvironmentTest {

    @Test
    fun readsColorSchemeOverridesFontScaleAndReduceMotionFromAndroidContext() {
        val base = RuntimeEnvironment.getApplication()
        Settings.Global.putFloat(base.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)

        val darkConfig = Configuration(base.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
            fontScale = 1.5f
        }
        val darkContext = base.createConfigurationContext(darkConfig)

        val systemDark = PrimerMachineEnvironment.fromContext(
            context = darkContext,
            colorSchemeMode = PrimerMachineColorSchemeMode.SYSTEM,
        )
        assertTrue(systemDark.dark)
        assertEquals(24.0, systemDark.textSize, 0.001)
        assertEquals(PrimerMachineTextStyle.entries.size, systemDark.styleSizes.size)
        assertEquals(PrimerMachineTextStyle.entries.size, systemDark.styleWeights.size)
        assertEquals(48.0, systemDark.styleSizes[PrimerMachineTextStyle.LARGE_TITLE.ordinal], 0.001)
        assertEquals(600.0, systemDark.styleWeights[PrimerMachineTextStyle.HEADLINE.ordinal], 0.001)
        assertFalse(systemDark.reduceMotion)
        assertTrue(systemDark.platformControls)

        val forcedLight = PrimerMachineEnvironment.fromContext(
            context = darkContext,
            colorSchemeMode = PrimerMachineColorSchemeMode.LIGHT,
            reducesMotion = true,
        )
        assertFalse(forcedLight.dark)
        assertTrue(forcedLight.reduceMotion)

        // System animator scale == 0f reports reduceMotion = true when no override is set.
        Settings.Global.putFloat(base.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        val systemReduced = PrimerMachineEnvironment.fromContext(
            context = base,
            colorSchemeMode = PrimerMachineColorSchemeMode.DARK,
        )
        assertTrue(systemReduced.dark)
        assertTrue(systemReduced.reduceMotion)
        Settings.Global.putFloat(base.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    }

    @Test
    fun clampsFontWeightAdjustmentAndSanitizesInvalidFontScale() {
        val clamped = PrimerMachineEnvironment.default(
            fontScale = Float.NaN.toDouble(),
            fontWeightAdjustment = 500,
        )
        assertEquals(16.0, clamped.textSize, 0.001)
        assertEquals(900.0, clamped.styleWeights[PrimerMachineTextStyle.HEADLINE.ordinal], 0.001)
        assertEquals(900.0, clamped.styleWeights[PrimerMachineTextStyle.BODY.ordinal], 0.001)

        val lightClamped = PrimerMachineEnvironment.default(
            fontScale = -2.0,
            fontWeightAdjustment = -400,
        )
        assertEquals(16.0, lightClamped.textSize, 0.001)
        assertEquals(100.0, lightClamped.styleWeights[PrimerMachineTextStyle.BODY.ordinal], 0.001)
    }
}
