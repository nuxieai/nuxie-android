package ai.nuxie.sdk.nux

import android.app.Activity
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
}
