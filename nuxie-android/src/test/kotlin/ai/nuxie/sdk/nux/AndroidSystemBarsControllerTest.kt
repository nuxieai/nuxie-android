package ai.nuxie.sdk.nux

import android.app.Activity
import android.graphics.Color
import android.os.Build
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.core.view.WindowInsetsControllerCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class AndroidSystemBarsControllerTest {

    private fun presented(
        journey: Long = 1L,
        instance: Long,
        route: String,
        presentation: NuxMachinePresentation = NuxMachinePresentation.COVER,
        page: NuxMachineShown? = null,
        systemBars: NuxMachineSystemBars? = null,
    ): NuxMachinePresented {
        val shown = NuxMachineShown(journey = journey, instance = instance)
        return NuxMachinePresented(
            shown = shown,
            route = route,
            presentation = presentation,
            page = page ?: shown,
            systemBars = systemBars,
        )
    }

    @Test
    fun coverWindowAppliesInvertedPolarityAndTransientSwipeBehavior() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val window = activity.window

        // Split-hero: white status icons on dark top, dark nav icons on light bottom.
        AndroidSystemBarsController.apply(
            window = window,
            bars = NuxMachineSystemBars(
                statusLightInk = true,
                statusVisible = true,
                homeLightInk = false,
                homeAutoHide = false,
            ),
            isSheet = false,
        )
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        assertEquals(
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE,
            controller.systemBarsBehavior,
        )
        assertFalse(
            "statusLightInk=true (white icons) must set isAppearanceLightStatusBars=false",
            controller.isAppearanceLightStatusBars,
        )
        assertTrue(
            "homeLightInk=false (dark icons) must set isAppearanceLightNavigationBars=true",
            controller.isAppearanceLightNavigationBars,
        )

        // Flip to dark status icons + white nav icons.
        AndroidSystemBarsController.apply(
            window = window,
            bars = NuxMachineSystemBars(
                statusLightInk = false,
                statusVisible = true,
                homeLightInk = true,
                homeAutoHide = false,
            ),
            isSheet = false,
        )
        assertTrue(
            "statusLightInk=false (dark icons) must set isAppearanceLightStatusBars=true",
            controller.isAppearanceLightStatusBars,
        )
        assertFalse(
            "homeLightInk=true (white icons) must set isAppearanceLightNavigationBars=false",
            controller.isAppearanceLightNavigationBars,
        )
    }

    @Test
    fun sheetWindowPreservesLightStatusIconsOverDimmedScrim() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val window = activity.window

        AndroidSystemBarsController.apply(
            window = window,
            bars = NuxMachineSystemBars(
                statusLightInk = false,
                statusVisible = false,
                homeLightInk = false,
                homeAutoHide = false,
            ),
            isSheet = true,
        )
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        assertFalse(
            "Sheets must keep light status-bar icons over the dimmed scrim",
            controller.isAppearanceLightStatusBars,
        )
        assertTrue(
            "Sheet home-bar ink still follows homeLightInk",
            controller.isAppearanceLightNavigationBars,
        )
    }

    @Test
    fun inlineHostCapturesAppliesOverlayPrecedenceAndRestoresHostActivityWindow() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val window = activity.window
        val controller = WindowInsetsControllerCompat(window, window.decorView)

        // Host Activity starts with dark status icons (light status bar) and light nav icons.
        controller.isAppearanceLightStatusBars = true
        controller.isAppearanceLightNavigationBars = false

        val container = FrameLayout(activity)
        activity.setContentView(container)
        val host = AndroidNuxSegmentHost(
            activity = activity,
            inlineContainer = container,
            presentationMode = NuxMachinePresentationMode.INLINE_ONLY,
        )

        val rootPage = presented(
            instance = 1L,
            route = "root",
            presentation = NuxMachinePresentation.COVER,
            systemBars = NuxMachineSystemBars(
                statusLightInk = true,
                statusVisible = true,
                homeLightInk = false,
                homeAutoHide = false,
            ),
        )
        var presentResult: NuxMachineSegmentPresentResult? = null
        host.present(listOf(rootPage), over = null) { presentResult = it }
        assertEquals(NuxMachineSegmentPresentResult.Presented, presentResult)

        // Inline root page takes over host Activity window bars.
        assertFalse(controller.isAppearanceLightStatusBars)
        assertTrue(controller.isAppearanceLightNavigationBars)

        // In-page fade overlay row on the same native page overrides the page's bars.
        val fadeRow = presented(
            instance = 2L,
            route = "overlay",
            presentation = NuxMachinePresentation.FADE,
            page = rootPage.shown,
            systemBars = NuxMachineSystemBars(
                statusLightInk = false,
                statusVisible = true,
                homeLightInk = true,
                homeAutoHide = false,
            ),
        )
        host.updatePresented(listOf(rootPage, fadeRow))
        assertTrue(controller.isAppearanceLightStatusBars)
        assertFalse(controller.isAppearanceLightNavigationBars)

        // While loading shell covers the page, host window bars are restored cleanly.
        host.updateAssets(NuxMachineAssets.Waiting(listOf("hero.png")))
        assertTrue(controller.isAppearanceLightStatusBars)
        assertFalse(controller.isAppearanceLightNavigationBars)

        // Ready re-applies the overlay's bars.
        host.updateAssets(NuxMachineAssets.Ready)
        assertTrue(controller.isAppearanceLightStatusBars)
        assertFalse(controller.isAppearanceLightNavigationBars)

        // Dismissing the inline segment restores the host Activity's original snapshot.
        host.updatePresented(
            listOf(
                rootPage.copy(
                    systemBars = NuxMachineSystemBars(
                        statusLightInk = true,
                        statusVisible = true,
                        homeLightInk = false,
                        homeAutoHide = false,
                    ),
                ),
            ),
        )
        assertFalse(controller.isAppearanceLightStatusBars)
        assertTrue(controller.isAppearanceLightNavigationBars)

        host.dismiss(rootPage.shown, animated = false) {}
        assertTrue(
            "Host Activity status bar light appearance must be restored after dismiss",
            controller.isAppearanceLightStatusBars,
        )
        assertFalse(
            "Host Activity navigation bar light appearance must be restored after dismiss",
            controller.isAppearanceLightNavigationBars,
        )
    }

    @Test
    fun modalDialogAppliesSystemBarsOnPresentAndReactiveUpdate() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val host = AndroidNuxSegmentHost(
            activity = activity,
            presentationMode = NuxMachinePresentationMode.NATIVE_MODALS,
        )

        val cover = presented(
            instance = 10L,
            route = "paywall",
            presentation = NuxMachinePresentation.COVER,
            systemBars = NuxMachineSystemBars(
                statusLightInk = true,
                statusVisible = true,
                homeLightInk = true,
                homeAutoHide = false,
            ),
        )
        host.present(listOf(cover), over = null) {}
        val dialog = host.segmentDialog(cover.shown)
        assertNotNull(dialog)
        val dialogWindow = dialog!!.window!!
        val controller = WindowInsetsControllerCompat(dialogWindow, dialogWindow.decorView)
        assertFalse(controller.isAppearanceLightStatusBars)
        assertFalse(controller.isAppearanceLightNavigationBars)

        // Reactive update switches status bar to dark icons on light surface.
        host.updatePresented(
            listOf(
                cover.copy(
                    systemBars = NuxMachineSystemBars(
                        statusLightInk = false,
                        statusVisible = true,
                        homeLightInk = false,
                        homeAutoHide = false,
                    ),
                ),
            ),
        )
        assertTrue(controller.isAppearanceLightStatusBars)
        assertTrue(controller.isAppearanceLightNavigationBars)
        host.onReleased()
    }

    @Test
    @Suppress("DEPRECATION")
    fun modalDialogAppliesEdgeToEdgeFlagsForCoverAndSheet() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val host = AndroidNuxSegmentHost(
            activity = activity,
            presentationMode = NuxMachinePresentationMode.NATIVE_MODALS,
        )

        val cover = presented(
            instance = 20L,
            route = "cover",
            presentation = NuxMachinePresentation.COVER,
            systemBars = NuxMachineSystemBars(
                statusLightInk = true,
                statusVisible = true,
                homeLightInk = true,
                homeAutoHide = false,
            ),
        )
        host.present(listOf(cover), over = null) {}
        val coverWindow = host.segmentDialog(cover.shown)!!.window!!
        assertTrue(
            "Cover dialog must draw system bar backgrounds",
            (coverWindow.attributes.flags and WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS) != 0,
        )
        assertEquals(Color.TRANSPARENT, coverWindow.statusBarColor)
        assertEquals(Color.TRANSPARENT, coverWindow.navigationBarColor)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            assertEquals(0, coverWindow.attributes.fitInsetsTypes)
        }

        val sheet = presented(
            instance = 21L,
            route = "sheet",
            presentation = NuxMachinePresentation.SHEET,
            systemBars = NuxMachineSystemBars(
                statusLightInk = false,
                statusVisible = true,
                homeLightInk = false,
                homeAutoHide = false,
            ),
        )
        host.present(listOf(sheet), over = cover.shown) {}
        val sheetWindow = host.segmentDialog(sheet.shown)!!.window!!
        assertTrue(
            "Sheet dialog must draw system bar backgrounds",
            (sheetWindow.attributes.flags and WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS) != 0,
        )
        assertEquals(Color.TRANSPARENT, sheetWindow.navigationBarColor)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            assertEquals(WindowInsets.Type.statusBars(), sheetWindow.attributes.fitInsetsTypes)
        }
        host.onReleased()
    }

    @Test
    fun modalDialogRestoresBaselineWhenLoadingShellCoversPage() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val host = AndroidNuxSegmentHost(
            activity = activity,
            presentationMode = NuxMachinePresentationMode.NATIVE_MODALS,
        )

        val cover = presented(
            instance = 30L,
            route = "paywall",
            presentation = NuxMachinePresentation.COVER,
            systemBars = NuxMachineSystemBars(
                statusLightInk = false,
                statusVisible = true,
                homeLightInk = false,
                homeAutoHide = false,
            ),
        )
        host.present(listOf(cover), over = null) {}
        val dialogWindow = host.segmentDialog(cover.shown)!!.window!!
        val controller = WindowInsetsControllerCompat(dialogWindow, dialogWindow.decorView)
        assertTrue(controller.isAppearanceLightStatusBars)
        assertTrue(controller.isAppearanceLightNavigationBars)

        // Loading shell takes over the modal dialog -> baseline restored (default false on fresh dialog).
        host.updateAssets(NuxMachineAssets.Waiting(listOf("hero.png")))
        assertFalse(controller.isAppearanceLightStatusBars)
        assertFalse(controller.isAppearanceLightNavigationBars)

        // Ready re-applies the page's bars.
        host.updateAssets(NuxMachineAssets.Ready)
        assertTrue(controller.isAppearanceLightStatusBars)
        assertTrue(controller.isAppearanceLightNavigationBars)
        host.onReleased()
    }

    @Test
    fun multipleInlineHostsCoordinateActivityWindowOwnership() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val window = activity.window
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = true
        controller.isAppearanceLightNavigationBars = true

        val rootContainer = FrameLayout(activity)
        val containerA = FrameLayout(activity)
        val containerB = FrameLayout(activity)
        rootContainer.addView(containerA)
        rootContainer.addView(containerB)
        activity.setContentView(rootContainer)

        val hostA = AndroidNuxSegmentHost(
            activity = activity,
            inlineContainer = containerA,
            presentationMode = NuxMachinePresentationMode.INLINE_ONLY,
        )
        val hostB = AndroidNuxSegmentHost(
            activity = activity,
            inlineContainer = containerB,
            presentationMode = NuxMachinePresentationMode.INLINE_ONLY,
        )

        val pageA = presented(
            instance = 40L,
            route = "a",
            presentation = NuxMachinePresentation.COVER,
            systemBars = NuxMachineSystemBars(
                statusLightInk = true,
                statusVisible = true,
                homeLightInk = false,
                homeAutoHide = false,
            ),
        )
        val pageB = presented(
            instance = 41L,
            route = "b",
            presentation = NuxMachinePresentation.COVER,
            systemBars = NuxMachineSystemBars(
                statusLightInk = false,
                statusVisible = true,
                homeLightInk = true,
                homeAutoHide = false,
            ),
        )

        hostA.present(listOf(pageA), over = null) {}
        assertFalse(controller.isAppearanceLightStatusBars)
        assertTrue(controller.isAppearanceLightNavigationBars)

        // Second inline host on the same Activity window takes precedence.
        hostB.present(listOf(pageB), over = null) {}
        assertTrue(controller.isAppearanceLightStatusBars)
        assertFalse(controller.isAppearanceLightNavigationBars)

        // Dismissing hostB restores hostA's bars rather than clobbering back to Activity baseline.
        hostB.dismiss(pageB.shown, animated = false) {}
        assertFalse(controller.isAppearanceLightStatusBars)
        assertTrue(controller.isAppearanceLightNavigationBars)

        // Dismissing hostA restores the original Activity baseline.
        hostA.dismiss(pageA.shown, animated = false) {}
        assertTrue(controller.isAppearanceLightStatusBars)
        assertTrue(controller.isAppearanceLightNavigationBars)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.Q])
    @Suppress("DEPRECATION")
    fun inlineRestorePreservesLegacyWindowFlags() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val window = activity.window
        window.addFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS)
        val expectedVis = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
        window.decorView.systemUiVisibility = expectedVis

        val snapshot = AndroidSystemBarsController.capture(window)
        window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS)
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        window.decorView.systemUiVisibility = 0

        AndroidSystemBarsController.restore(window, snapshot)
        assertTrue(
            "FLAG_TRANSLUCENT_STATUS must be restored",
            (window.attributes.flags and WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS) != 0,
        )
        assertEquals(
            "FLAG_FULLSCREEN must be cleared back to baseline",
            0,
            window.attributes.flags and WindowManager.LayoutParams.FLAG_FULLSCREEN,
        )
        assertEquals(expectedVis, window.decorView.systemUiVisibility)
    }

    @Test
    @Suppress("DEPRECATION")
    fun modalDialogPreservesDefaultLayoutWhenSystemBarsAreAbsent() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val host = AndroidNuxSegmentHost(
            activity = activity,
            presentationMode = NuxMachinePresentationMode.NATIVE_MODALS,
        )

        val cover = presented(
            instance = 50L,
            route = "legacy-runtime",
            presentation = NuxMachinePresentation.COVER,
            systemBars = null,
        )
        host.present(listOf(cover), over = null) {}
        val coverWindow = host.segmentDialog(cover.shown)!!.window!!
        assertEquals(
            "Modal without authored systemBars must not force FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS",
            0,
            coverWindow.attributes.flags and WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS,
        )
        host.onReleased()
    }

    @Test
    fun backgroundInlineHostLoadingCycleDoesNotStealWindowOwnership() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val window = activity.window
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = true
        controller.isAppearanceLightNavigationBars = true

        val rootContainer = FrameLayout(activity)
        val containerA = FrameLayout(activity)
        val containerB = FrameLayout(activity)
        rootContainer.addView(containerA)
        rootContainer.addView(containerB)
        activity.setContentView(rootContainer)

        val hostA = AndroidNuxSegmentHost(
            activity = activity,
            inlineContainer = containerA,
            presentationMode = NuxMachinePresentationMode.INLINE_ONLY,
        )
        val hostB = AndroidNuxSegmentHost(
            activity = activity,
            inlineContainer = containerB,
            presentationMode = NuxMachinePresentationMode.INLINE_ONLY,
        )

        val pageA = presented(
            instance = 60L,
            route = "a",
            presentation = NuxMachinePresentation.COVER,
            systemBars = NuxMachineSystemBars(
                statusLightInk = true,
                statusVisible = true,
                homeLightInk = false,
                homeAutoHide = false,
            ),
        )
        val pageB = presented(
            instance = 61L,
            route = "b",
            presentation = NuxMachinePresentation.COVER,
            systemBars = NuxMachineSystemBars(
                statusLightInk = false,
                statusVisible = true,
                homeLightInk = true,
                homeAutoHide = false,
            ),
        )

        hostA.present(listOf(pageA), over = null) {}
        hostB.present(listOf(pageB), over = null) {}
        assertTrue(controller.isAppearanceLightStatusBars)
        assertFalse(controller.isAppearanceLightNavigationBars)

        // Background hostA cycles through Waiting -> Ready: hostB must remain active owner.
        hostA.updateAssets(NuxMachineAssets.Waiting(listOf("bg.png")))
        assertTrue(controller.isAppearanceLightStatusBars)
        assertFalse(controller.isAppearanceLightNavigationBars)
        hostA.updateAssets(NuxMachineAssets.Ready)
        assertTrue(controller.isAppearanceLightStatusBars)
        assertFalse(controller.isAppearanceLightNavigationBars)

        // Dismissing hostB now cleanly exposes hostA's bars.
        hostB.dismiss(pageB.shown, animated = false) {}
        assertFalse(controller.isAppearanceLightStatusBars)
        assertTrue(controller.isAppearanceLightNavigationBars)
        hostA.onReleased()
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.R])
    @Suppress("DEPRECATION")
    fun inlineRestorePreservesLegacyImmersiveBitsOnApi30() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val window = activity.window
        val expectedVis = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN
        window.decorView.systemUiVisibility = expectedVis

        val snapshot = AndroidSystemBarsController.capture(window)
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE

        AndroidSystemBarsController.restore(window, snapshot)
        assertEquals(expectedVis, window.decorView.systemUiVisibility)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.M])
    @Suppress("DEPRECATION")
    fun modalDialogShowsExplicitNavigationScrimBeforeApi26WhenDarkIconsRequested() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val host = AndroidNuxSegmentHost(
            activity = activity,
            presentationMode = NuxMachinePresentationMode.NATIVE_MODALS,
        )

        val cover = presented(
            instance = 70L,
            route = "light-paywall",
            presentation = NuxMachinePresentation.COVER,
            systemBars = NuxMachineSystemBars(
                statusLightInk = false,
                statusVisible = true,
                homeLightInk = false,
                homeAutoHide = false,
            ),
        )
        host.present(listOf(cover), over = null) {}
        val dialog = host.segmentDialog(cover.shown)!!
        val scrim = dialog.legacyNavBarScrim
        assertNotNull("API 23-25 modal must create an explicit nav-bar scrim view", scrim)
        assertEquals(View.VISIBLE, scrim!!.visibility)

        // Switching to light icons hides the fallback scrim.
        host.updatePresented(
            listOf(
                cover.copy(
                    systemBars = NuxMachineSystemBars(
                        statusLightInk = true,
                        statusVisible = true,
                        homeLightInk = true,
                        homeAutoHide = false,
                    ),
                ),
            ),
        )
        assertEquals(View.GONE, scrim.visibility)

        // Auto-hide hides the fallback scrim too.
        host.updatePresented(
            listOf(
                cover.copy(
                    systemBars = NuxMachineSystemBars(
                        statusLightInk = false,
                        statusVisible = true,
                        homeLightInk = false,
                        homeAutoHide = true,
                    ),
                ),
            ),
        )
        assertEquals(View.GONE, scrim.visibility)
        host.onReleased()
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.R])
    @Suppress("DEPRECATION")
    fun rootSheetCoordinatesVisibilityWithImmersiveHostActivityAndRestoresOnDismiss() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val hostWindow = activity.window
        val immersiveVis = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        hostWindow.decorView.systemUiVisibility = immersiveVis
        hostWindow.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)

        val host = AndroidNuxSegmentHost(
            activity = activity,
            presentationMode = NuxMachinePresentationMode.NATIVE_MODALS,
        )
        val sheet = presented(
            instance = 80L,
            route = "root-sheet",
            presentation = NuxMachinePresentation.SHEET,
            systemBars = NuxMachineSystemBars(
                statusLightInk = false,
                statusVisible = false,
                homeLightInk = false,
                homeAutoHide = false,
            ),
        )
        host.present(listOf(sheet), over = null) {}
        val hostController = WindowInsetsControllerCompat(hostWindow, hostWindow.decorView)
        assertEquals(
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE,
            hostController.systemBarsBehavior,
        )

        // Dismissing the root sheet restores the host Activity's original immersive state.
        host.dismiss(sheet.shown, animated = false) {}
        assertEquals(immersiveVis, hostWindow.decorView.systemUiVisibility)
        assertTrue(
            "Host Activity FLAG_FULLSCREEN must be restored after root sheet dismiss",
            (hostWindow.attributes.flags and WindowManager.LayoutParams.FLAG_FULLSCREEN) != 0,
        )
        host.onReleased()
    }
}
