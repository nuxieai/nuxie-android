package ai.nuxie.sdk.nux

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.provider.Settings
import java.util.Locale

/**
 * The eleven platform semantic text styles reported to a Nux machine session
 * in fixed order (matching iOS `NuxieMachineTextStyle.allCases`).
 */
internal enum class NuxMachineTextStyle(
    val baseSizeSp: Double,
    val baseWeight: Double,
) {
    LARGE_TITLE(32.0, 400.0),
    TITLE_1(28.0, 400.0),
    TITLE_2(22.0, 400.0),
    TITLE_3(20.0, 400.0),
    HEADLINE(16.0, 600.0),
    BODY(16.0, 400.0),
    CALLOUT(15.0, 400.0),
    SUBHEADLINE(14.0, 400.0),
    FOOTNOTE(13.0, 400.0),
    CAPTION_1(12.0, 400.0),
    CAPTION_2(11.0, 400.0),
}

/** App-level color scheme override for Nux presentations. */
internal enum class NuxMachineColorSchemeMode {
    SYSTEM,
    LIGHT,
    DARK,
}

/**
 * Client display and accessibility environment reported to a Nux machine
 * session before its first frame and whenever any field changes.
 * Mirrors iOS `NuxieMachineEnvironment`.
 */
internal data class NuxMachineEnvironment(
    val dark: Boolean,
    val textSize: Double,
    val styleSizes: List<Double>,
    val styleWeights: List<Double>,
    val platformControls: Boolean = true,
    val reduceMotion: Boolean = false,
    val reduceTransparency: Boolean = false,
    val locale: String = defaultLocaleTag(),
    val platform: String = PLATFORM_ANDROID,
    val supportsHaptics: Boolean = false,
) {
    companion object {
        const val PLATFORM_ANDROID: String = "android"

        fun defaultLocaleTag(): String = Locale.getDefault().toLanguageTag()

        fun default(
            dark: Boolean = false,
            fontScale: Double = 1.0,
            fontWeightAdjustment: Int = 0,
            reduceMotion: Boolean = false,
            reduceTransparency: Boolean = false,
            platformControls: Boolean = true,
            locale: String = defaultLocaleTag(),
            platform: String = PLATFORM_ANDROID,
            supportsHaptics: Boolean = false,
        ): NuxMachineEnvironment {
            val scale = if (fontScale.isFinite() && fontScale > 0.0) fontScale else 1.0
            val styles = NuxMachineTextStyle.entries
            return NuxMachineEnvironment(
                dark = dark,
                textSize = NuxMachineTextStyle.BODY.baseSizeSp * scale,
                styleSizes = styles.map { it.baseSizeSp * scale },
                styleWeights = styles.map { style ->
                    (style.baseWeight + fontWeightAdjustment.toDouble()).coerceIn(100.0, 900.0)
                },
                platformControls = platformControls,
                reduceMotion = reduceMotion,
                reduceTransparency = reduceTransparency,
                locale = locale,
                platform = platform,
                supportsHaptics = supportsHaptics,
            )
        }

        fun fromContext(
            context: Context,
            colorSchemeMode: NuxMachineColorSchemeMode = NuxMachineColorSchemeMode.SYSTEM,
            reducesMotion: Boolean? = null,
            reducesTransparency: Boolean? = null,
            platformControls: Boolean = true,
            locale: String? = null,
            supportsHaptics: Boolean? = null,
        ): NuxMachineEnvironment {
            val config = context.resources.configuration
            val dark = when (colorSchemeMode) {
                NuxMachineColorSchemeMode.SYSTEM ->
                    ExperienceColorScheme.fromUiMode(config.uiMode) == ExperienceColorScheme.DARK
                NuxMachineColorSchemeMode.LIGHT -> false
                NuxMachineColorSchemeMode.DARK -> true
            }
            val fontScale = if (config.fontScale.isFinite() && config.fontScale > 0f) {
                config.fontScale.toDouble()
            } else {
                1.0
            }
            val weightAdjustment = readFontWeightAdjustment(config)
            val reducedMotion = reducesMotion ?: readSystemReduceMotion(context)
            val reducedTransparency = reducesTransparency ?: readSystemReduceTransparency(context)
            val resolvedLocale = locale ?: readLocaleTag(config)
            val resolvedHaptics = supportsHaptics ?: NuxAndroidHaptics.hasVibrator(context)
            return default(
                dark = dark,
                fontScale = fontScale,
                fontWeightAdjustment = weightAdjustment,
                reduceMotion = reducedMotion,
                reduceTransparency = reducedTransparency,
                platformControls = platformControls,
                locale = resolvedLocale,
                platform = PLATFORM_ANDROID,
                supportsHaptics = resolvedHaptics,
            )
        }

        private fun readLocaleTag(config: Configuration): String {
            val locale = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val locales = config.locales
                if (!locales.isEmpty) locales[0] else Locale.getDefault()
            } else {
                @Suppress("DEPRECATION")
                config.locale ?: Locale.getDefault()
            }
            return (locale ?: Locale.getDefault()).toLanguageTag()
        }

        private fun readFontWeightAdjustment(config: Configuration): Int {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return 0
            val raw = config.fontWeightAdjustment
            return if (raw == Configuration.FONT_WEIGHT_ADJUSTMENT_UNDEFINED) 0 else raw
        }

        private fun readSystemReduceMotion(context: Context): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val scale = runCatching { ValueAnimator.getDurationScale() }.getOrNull()
                if (scale != null) return scale == 0f
            }
            val setting = runCatching {
                Settings.Global.getFloat(
                    context.contentResolver,
                    Settings.Global.ANIMATOR_DURATION_SCALE,
                    1f,
                )
            }.getOrDefault(1f)
            return setting == 0f
        }

        private fun readSystemReduceTransparency(context: Context): Boolean {
            return runCatching {
                Settings.Global.getInt(context.contentResolver, "disable_window_blurs", 0) != 0
            }.getOrDefault(false)
        }
    }
}
