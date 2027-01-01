package ai.nuxie.sdk.nux

import ai.nuxie.sdk.runtime.NativeSemanticAction
import ai.nuxie.sdk.runtime.NuxieIslandFrame
import ai.nuxie.sdk.runtime.NuxiePlayerTextEdit
import ai.nuxie.sdk.runtime.NuxieSceneObject
import ai.nuxie.sdk.runtime.NuxMachineIslandControlKind
import ai.nuxie.sdk.runtime.NuxMachineIslandState
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsAnimation
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.window.BackEvent
import android.window.OnBackAnimationCallback
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.UUID
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Applies resolved Primer `status-bar=` and `home-bar=` appearance to an Android
 * [Window] via [WindowInsetsControllerCompat], preserving exact polarity inversion
 * (`isAppearanceLightStatusBars = !bars.statusLightInk`), preserving legacy API 23-29
 * window flags, and coordinating shared inline ownership per host [Window].
 */
internal object AndroidSystemBarsController {
    @Suppress("DEPRECATION")
    private const val LEGACY_WINDOW_FLAGS_MASK: Int =
        WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS or
            WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION or
            WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS or
            WindowManager.LayoutParams.FLAG_FULLSCREEN

    data class Snapshot(
        val isAppearanceLightStatusBars: Boolean,
        val isAppearanceLightNavigationBars: Boolean,
        val systemBarsBehavior: Int,
        val statusBarVisible: Boolean,
        val navigationBarVisible: Boolean,
        val legacyWindowFlags: Int,
        val decorSystemUiVisibility: Int,
        val statusBarColor: Int,
        val navigationBarColor: Int,
        val fitInsetsTypes: Int,
        val layoutInDisplayCutoutMode: Int,
    )

    private class InlineWindowOwnership {
        var baseline: Snapshot? = null
        val owners = ArrayList<Pair<Any, NuxMachineSystemBars?>>()
    }

    private val inlineOwnership = WeakHashMap<Window, InlineWindowOwnership>()

    private fun resolveThemeBoolean(context: Context, attr: Int): Boolean {
        val typed = context.theme.obtainStyledAttributes(intArrayOf(attr))
        return try {
            typed.getBoolean(0, false)
        } finally {
            typed.recycle()
        }
    }

    fun capture(window: Window): Snapshot {
        val decor = window.decorView
        val controller = WindowInsetsControllerCompat(window, decor)
        val rootInsets = ViewCompat.getRootWindowInsets(decor)
        @Suppress("DEPRECATION")
        val decorVis = decor.systemUiVisibility
        // Before Dialog.show() attaches the decor view on API 30+, PendingInsetsController
        // may not yet reflect the theme's windowLightStatusBar / windowLightNavigationBar.
        val lightStatus = if (decor.isAttachedToWindow || controller.isAppearanceLightStatusBars) {
            controller.isAppearanceLightStatusBars
        } else {
            resolveThemeBoolean(window.context, android.R.attr.windowLightStatusBar)
        }
        val lightNav = if (decor.isAttachedToWindow || controller.isAppearanceLightNavigationBars) {
            controller.isAppearanceLightNavigationBars
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            resolveThemeBoolean(window.context, android.R.attr.windowLightNavigationBar)
        } else {
            false
        }
        @Suppress("DEPRECATION")
        val statusColor = window.statusBarColor
        @Suppress("DEPRECATION")
        val navColor = window.navigationBarColor
        val fitInsetsTypes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.attributes.fitInsetsTypes
        } else {
            0
        }
        val cutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode
        } else {
            0
        }
        return Snapshot(
            isAppearanceLightStatusBars = lightStatus,
            isAppearanceLightNavigationBars = lightNav,
            systemBarsBehavior = controller.systemBarsBehavior,
            statusBarVisible = rootInsets?.isVisible(WindowInsetsCompat.Type.statusBars()) ?: true,
            navigationBarVisible = rootInsets?.isVisible(WindowInsetsCompat.Type.navigationBars()) ?: true,
            legacyWindowFlags = window.attributes.flags and LEGACY_WINDOW_FLAGS_MASK,
            decorSystemUiVisibility = decorVis,
            statusBarColor = statusColor,
            navigationBarColor = navColor,
            fitInsetsTypes = fitInsetsTypes,
            layoutInDisplayCutoutMode = cutoutMode,
        )
    }

    /**
     * Configures a modal dialog window for edge-to-edge system-bar ownership when
     * authored system-bar appearance is active. On API 23-25 where Android cannot
     * draw dark navigation icons, falls back to a dark scrim when dark icons are requested.
     */
    fun applyModalEdgeToEdge(window: Window, bars: NuxMachineSystemBars, isSheet: Boolean) {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        @Suppress("DEPRECATION")
        run {
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = if (!bars.homeLightInk && Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                Color.argb(0x99, 0x00, 0x00, 0x00)
            } else {
                Color.TRANSPARENT
            }
        }
        if (isSheet) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val attrs = window.attributes
                attrs.fitInsetsTypes = WindowInsets.Type.statusBars()
                window.attributes = attrs
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val attrs = window.attributes
            attrs.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                attrs.fitInsetsTypes = 0
            }
            window.attributes = attrs
        }
    }

    /** Restores a modal dialog window's pre-edge-to-edge layout and bar colors. */
    fun restoreModalEdgeToEdge(window: Window, snapshot: Snapshot) {
        WindowCompat.setDecorFitsSystemWindows(window, true)
        @Suppress("DEPRECATION")
        run {
            window.statusBarColor = snapshot.statusBarColor
            window.navigationBarColor = snapshot.navigationBarColor
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val attrs = window.attributes
            attrs.layoutInDisplayCutoutMode = snapshot.layoutInDisplayCutoutMode
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                attrs.fitInsetsTypes = snapshot.fitInsetsTypes
            }
            window.attributes = attrs
        }
    }

    fun apply(window: Window, bars: NuxMachineSystemBars, isSheet: Boolean) {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (isSheet) {
            // Sheets sit below the dimmed host status bar: never hide it, and keep light icons.
            controller.isAppearanceLightStatusBars = false
            controller.show(WindowInsetsCompat.Type.statusBars())
        } else {
            // Android's `isAppearanceLightStatusBars` means dark icons on a light bar background
            // (exact inverse of `statusLightInk`, which means white/light icons on a dark surface).
            controller.isAppearanceLightStatusBars = !bars.statusLightInk
            if (bars.statusVisible) {
                controller.show(WindowInsetsCompat.Type.statusBars())
            } else {
                controller.hide(WindowInsetsCompat.Type.statusBars())
            }
        }
        controller.isAppearanceLightNavigationBars = !bars.homeLightInk
        if (bars.homeAutoHide) {
            controller.hide(WindowInsetsCompat.Type.navigationBars())
        } else {
            controller.show(WindowInsetsCompat.Type.navigationBars())
        }
    }

    fun restore(window: Window, snapshot: Snapshot) {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior = snapshot.systemBarsBehavior
        controller.isAppearanceLightStatusBars = snapshot.isAppearanceLightStatusBars
        controller.isAppearanceLightNavigationBars = snapshot.isAppearanceLightNavigationBars
        if (snapshot.statusBarVisible) {
            controller.show(WindowInsetsCompat.Type.statusBars())
        } else {
            controller.hide(WindowInsetsCompat.Type.statusBars())
        }
        if (snapshot.navigationBarVisible) {
            controller.show(WindowInsetsCompat.Type.navigationBars())
        } else {
            controller.hide(WindowInsetsCompat.Type.navigationBars())
        }
        // Reverse legacy API 23-30 side effects (translucent/fullscreen/draws-backgrounds flags
        // and decor systemUiVisibility bits, including AndroidX Core's API 30 immersive tags).
        val flagsToSet = snapshot.legacyWindowFlags and LEGACY_WINDOW_FLAGS_MASK
        val flagsToClear = LEGACY_WINDOW_FLAGS_MASK and flagsToSet.inv()
        if (flagsToClear != 0) window.clearFlags(flagsToClear)
        if (flagsToSet != 0) window.addFlags(flagsToSet)
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.R) {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = snapshot.decorSystemUiVisibility
        }
    }

    /**
     * Claims, reserves, or updates inline bar ownership for [owner] on [window].
     * Passing `null` registers or suspends [owner]'s bars (e.g., during initial or
     * subsequent loading) without touching [window] until an active owner exists,
     * preserving stack order across sibling inline hosts.
     */
    fun updateInline(window: Window, owner: Any, bars: NuxMachineSystemBars?) {
        val state = inlineOwnership.getOrPut(window) { InlineWindowOwnership() }
        val existingIdx = state.owners.indexOfFirst { it.first === owner }
        if (existingIdx >= 0) {
            state.owners[existingIdx] = owner to bars
        } else {
            state.owners.add(owner to bars)
        }
        val topActive = state.owners.lastOrNull { it.second != null }?.second
        if (topActive != null) {
            if (state.baseline == null) {
                state.baseline = capture(window)
            }
            apply(window, topActive, isSheet = false)
        } else {
            state.baseline?.let { restore(window, it) }
        }
    }

    /**
     * Coordinates system-bar visibility on an immersive host Activity [window] while
     * a root sheet (`NATIVE_MODALS`) is presented above it, preserving the Activity's
     * captured icon polarity while ensuring the status bar is revealed and navigation
     * bar visibility matches [homeAutoHide].
     */
    fun coordinateSheetVisibility(window: Window, owner: Any, homeAutoHide: Boolean) {
        val state = inlineOwnership.getOrPut(window) { InlineWindowOwnership() }
        val baseline = state.baseline ?: capture(window).also { state.baseline = it }
        val coordinated = NuxMachineSystemBars(
            statusLightInk = !baseline.isAppearanceLightStatusBars,
            statusVisible = true,
            homeLightInk = !baseline.isAppearanceLightNavigationBars,
            homeAutoHide = homeAutoHide,
        )
        updateInline(window, owner, coordinated)
    }

    /**
     * Releases inline bar ownership for [owner] on [window]. Releasing a non-top
     * owner leaves the active top owner untouched; releasing the last owner
     * restores the Activity's original pre-experience baseline if it was modified.
     */
    fun releaseInline(window: Window, owner: Any) {
        val state = inlineOwnership[window] ?: return
        val idx = state.owners.indexOfFirst { it.first === owner }
        if (idx < 0) return
        state.owners.removeAt(idx)
        if (state.owners.isEmpty()) {
            inlineOwnership.remove(window)
            state.baseline?.let { restore(window, it) }
        } else {
            val topActive = state.owners.lastOrNull { it.second != null }?.second
            if (topActive != null) {
                apply(window, topActive, isSheet = false)
            } else {
                state.baseline?.let { restore(window, it) }
            }
        }
    }
}

/** Controls how [AndroidNuxSegmentHost] mounts root and child presentation segments. */
internal enum class NuxMachinePresentationMode {
    /** Mount the root segment inline inside the container and present child modals as native dialogs. */
    AUTOMATIC,

    /** Mount all segments (root and child modals) stacked inside the inline container. */
    INLINE_ONLY,

    /** Mount all segments as native [AndroidNuxSegmentDialog] windows over the host Activity. */
    NATIVE_MODALS,
}

/** Reasons a native sheet presentation currently holds interactive dismissal. */
internal enum class NuxMachineModalReason {
    COVER,
    SWIPE_HELD,
    LOADING,
}

/** Callbacks from [AndroidNuxSegmentHost] back into [NuxMachineSheetPresenter]. */
internal interface AndroidNuxSegmentCallbacks {
    fun onSwipeBegan(segmentId: NuxMachineShown)
    fun onSwipeEnded(segmentId: NuxMachineShown, completed: Boolean)
    fun onSwipeRefused(segmentId: NuxMachineShown)
    fun onEdgeSwipeBegan(page: NuxMachineShown)
    fun onEdgeSwipeEnded(page: NuxMachineShown, completed: Boolean)
    fun onEdgeSwipeRefused(page: NuxMachineShown)
    fun onRefreshTapped()
    fun onExitTapped()
    fun onEnvironmentChanged()
    fun onSegmentWindowAttached() {}
    fun onHostDestroyed() {}
    fun onIslandControl(
        shown: NuxMachineShown,
        field: NuxieSceneObject,
        control: NuxMachineControl,
        onDone: () -> Unit,
    ) {
        onDone()
    }
    fun onDrawnFieldEdits(
        pageShown: NuxMachineShown,
        edits: List<NuxiePlayerTextEdit>,
        submitEnter: Boolean,
        onDone: () -> Unit,
    ) {
        onDone()
    }
    fun onIslandNaturalSize(
        pageShown: NuxMachineShown,
        box: NuxieSceneObject,
        widthDp: Float?,
        heightDp: Float?,
    ) {}
    fun onDrawnFieldOffsetAt(
        pageShown: NuxMachineShown,
        field: NuxieSceneObject,
        worldX: Float,
        worldY: Float,
    ): Int? = null
    fun onDrawnFieldOffsetAtAsync(
        pageShown: NuxMachineShown,
        field: NuxieSceneObject,
        worldX: Float,
        worldY: Float,
        onResult: (Int?) -> Unit,
    ) {
        onResult(onDrawnFieldOffsetAt(pageShown, field, worldX, worldY))
    }
    fun onIslandUnplaced(event: NuxMachineUnplacedIsland) {}
    fun onSemanticAction(
        shown: NuxMachineShown,
        captureId: UUID,
        nodeId: Long,
        action: Int,
    ) {}
    fun onSemanticScrollRequests(
        shown: NuxMachineShown,
        requests: List<NuxMachineScrollRequest>,
    ) {}
    fun onSemanticsRequested(shown: NuxMachineShown) {}
}

/**
 * One native page hosted inside an [AndroidNuxSegmentDialog]: layers its
 * runtime surface content, [NuxMachineIslandsView], [ExperienceLoadingView],
 * and scrollable asset-recovery overlay.
 */
internal class AndroidNuxPageView(
    context: Context,
    presented: NuxMachinePresented,
    initialAssets: NuxMachineAssets,
    private val recoveryAffordanceDelayMillis: Long = DEFAULT_RECOVERY_DELAY_MILLIS,
    private val onRefresh: () -> Unit = {},
    private val onExit: () -> Unit = {},
    contentView: View? = null,
    backgroundColor: Int = Color.TRANSPARENT,
    private val onIslandControl: (NuxMachineShown, NuxieSceneObject, NuxMachineControl, () -> Unit) -> Unit = { _, _, _, done -> done() },
    private val onIslandUnplaced: (NuxMachineUnplacedIsland) -> Unit = {},
    private val onDrawnFieldEdits: (NuxMachineShown, List<NuxiePlayerTextEdit>, Boolean, () -> Unit) -> Unit = { _, _, _, done -> done() },
    private val onIslandNaturalSize: (NuxMachineShown, NuxieSceneObject, Float?, Float?) -> Unit = { _, _, _, _ -> },
    private val onDrawnFieldOffsetAt: (NuxMachineShown, NuxieSceneObject, Float, Float) -> Int? = { _, _, _, _ -> null },
    private val onDrawnFieldOffsetAtAsync: ((NuxMachineShown, NuxieSceneObject, Float, Float, (Int?) -> Unit) -> Unit)? = null,
    private val isInlineEmbedded: Boolean = false,
    onShimmerDrawn: (() -> Unit)? = null,
    private val onSafeInsetsChanged: () -> Unit = {},
    private val onSemanticAction: (NuxMachineShown, UUID, Long, Int) -> Unit = { _, _, _, _ -> },
    private val onSemanticScrollRequests: (NuxMachineShown, List<NuxMachineScrollRequest>) -> Unit = { _, _ -> },
    private val onSemanticsRequested: (NuxMachineShown) -> Unit = {},
    private val onRequestFrame: () -> Unit = {},
) : FrameLayout(context) {

    var presented: NuxMachinePresented = presented
        private set

    /** Resolved system bars for the topmost active row rendered on this native page. */
    var effectiveSystemBars: NuxMachineSystemBars? = presented.systemBars
        private set

    /** Effective bars exposed to the host window; suppressed while loading/recovery covers the page. */
    val activeWindowSystemBars: NuxMachineSystemBars?
        get() = if (isLoadingVisible || isRecoveryVisible) null else effectiveSystemBars

    val shown: NuxMachineShown
        get() = presented.shown

    val swipeBack: NuxMachineSwipeWould?
        get() = presented.swipeBack

    var reachable: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            syncContentAccessibilityVisibility()
            if (!value) {
                val focused = islandsView.focusedIsland
                if (focused != null) {
                    val focusId = when (focused) {
                        is NuxMachineIslandField -> focused.islandId
                        is NuxMachineDrawnField -> focused.islandId
                        else -> focusedIslandId
                    }
                    if (focusId != null) {
                        val owner = fieldOwners[focusId] ?: focusId.shown
                        val hadEngineFocus = (focused as? NuxMachineDrawnField)?.hadEngineFocus == true
                        owedFocus = OwedFocus(focusId, owner, hadEngineFocus)
                    }
                    focused.blurWithoutDispatch()
                }
            } else {
                retryPendingDeclarativeFocus()
                payOwedFocus()
            }
        }

    var assets: NuxMachineAssets = initialAssets
        private set

    /** Container holding surface + islands so 12dp keyboard rise shifts both in lockstep. */
    internal val contentContainer: FrameLayout = FrameLayout(context)

    val islandsView: NuxMachineIslandsView = NuxMachineIslandsView(context).apply {
        reach = { this@AndroidNuxPageView.reachable }
        onUnplacedIsland = { event -> this@AndroidNuxPageView.onIslandUnplaced(event) }
    }

    val loadingView: ExperienceLoadingView = ExperienceLoadingView(
        context = context,
        backgroundColor = backgroundColor,
        onShimmerDrawn = onShimmerDrawn,
    )

    /** Notified by hosted island fields when typing begins (`true`) or ends (`false`). */
    internal var onEditingChanged: ((Boolean) -> Unit)? = null

    /** Optional TalkBack focus/scroll hooks wired to [AndroidNuxScreenReaderScrollBridge]. */
    internal var onAccessibilityFocusChanged: ((Long, Boolean) -> Unit)? = null
    internal var onAccessibilityScroll: ((Long, Int) -> Boolean)? = null

    private val accessibilityManager: AccessibilityManager? =
        context.getSystemService(AccessibilityManager::class.java)
    private var accessibilityListenerRegistered: Boolean = false
    private var latestSemantics: NuxMachinePageSemantics? = null
    private var semanticsRequestPending: Boolean = false
    private var scrollRequestsInFlight: Boolean = false
    private var lastPublishedNativeControls: Map<Long, View> = emptyMap()

    internal val screenReaderScrollBridge: AndroidNuxScreenReaderScrollBridge =
        AndroidNuxScreenReaderScrollBridge(
            requestFrame = { onRequestFrame() },
            onImmediateTap = { tap ->
                onSemanticAction(shown, tap.captureId, tap.nodeId, NativeSemanticAction.TAP)
            },
        )

    internal val accessibilityProvider: NuxMachineAccessibilityProvider?

    private val accessibilityStateChangeListener =
        AccessibilityManager.AccessibilityStateChangeListener { enabled ->
            if (enabled && isPageAccessible) {
                requestSemanticsIfNeeded(force = latestSemantics == null)
            }
        }

    private val isPageAccessible: Boolean
        get() = reachable && !isLoadingVisible && !isRecoveryVisible

    private var recoveryView: View? = null
    private val handler = Handler(Looper.getMainLooper())
    private var recoveryRunnable: Runnable? = null
    private var waitingStartedUptimeMillis: Long? = null
    private val pageBackgroundColor = backgroundColor
    internal val pageContentView: View? = contentView

    private val fields = LinkedHashMap<NuxMachineIslandId, NuxMachineIslandField>()
    private val controls = LinkedHashMap<NuxMachineIslandId, Pair<NuxMachineIslandControlKind, NuxMachinePlatformControlView>>()
    private val drawnFields = LinkedHashMap<NuxMachineIslandId, NuxMachineDrawnField>()
    private val fieldOwners = LinkedHashMap<NuxMachineIslandId, NuxMachineShown>()
    private val islandFrames = LinkedHashMap<NuxMachineIslandId, NuxMachineIslandFrame>()
    private val lastNaturalSizesDp = LinkedHashMap<NuxMachineIslandId, Pair<Float, Float>>()
    private data class OwedFocus(
        val islandId: NuxMachineIslandId,
        val owner: NuxMachineShown,
        val hadEngineFocus: Boolean,
    )

    private var focusedIslandId: NuxMachineIslandId? = null
    private var owedFocus: OwedFocus? = null
    private var imeBottomInsetPx: Int = 0
    private var lastReportedSafeInsetsPx: IntArray? = null

    internal val currentKeyboardRisePx: Float
        get() = (-contentContainer.translationY).coerceAtLeast(0f)

    internal val owedFocusIslandId: NuxMachineIslandId?
        get() = owedFocus?.islandId

    val isLoadingVisible: Boolean
        get() = loadingView.visibility == View.VISIBLE

    val isRecoveryVisible: Boolean
        get() = recoveryView != null

    init {
        // Act as a non-IME focus sink so Dialog/Activity windows do not auto-focus
        // newly added island EditTexts or immediately re-focus them on clearFocus().
        isFocusable = true
        isFocusableInTouchMode = true
        descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        // Skip wrapper FrameLayouts in TalkBack while exposing surface virtual nodes & native islands.
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        contentContainer.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        islandsView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        if (contentView != null) {
            contentContainer.addView(
                contentView,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
            )
            if (contentView is AndroidNuxPageSurfaceView) {
                contentView.captureTapDownState = { x, y -> islandsView.captureTapDownSnapshot(x, y) }
                contentView.takesTap = { x, y -> islandsView.takesTap(x, y) }
                contentView.onTapWithSnapshot = { pointerId, x, y, snapshot ->
                    islandsView.tapped(pointerId, x, y, snapshot = snapshot)
                }
                contentView.onTap = { pointerId, x, y -> islandsView.tapped(pointerId, x, y) }
                accessibilityProvider = NuxMachineAccessibilityProvider(
                    host = contentView,
                    isInteractive = { isPageAccessible && contentView.isShown && contentView.isEnabled },
                    onClientQueried = { requestSemanticsIfNeeded(force = false) },
                    onSemanticAction = { captureId, nodeId, action ->
                        handleVirtualSemanticAction(captureId, nodeId, action)
                    },
                    onFocusChanged = { node, focused, capture ->
                        screenReaderScrollBridge.onAccessibilityFocusChanged(node, focused, capture)
                        flushPendingScrollInputs(capture)
                    },
                    onScrollAction = { action, node, capture ->
                        val handled = screenReaderScrollBridge.performScrollAction(action, node, capture)
                        if (handled) {
                            flushPendingScrollInputs(capture)
                        }
                        handled
                    },
                    applyNativeDecorator = { view, decorator ->
                        applyNativeAccessibilityDecorator(view, decorator)
                    },
                ).also { provider ->
                    contentView.accessibilityProvider = provider
                }
            } else {
                accessibilityProvider = null
            }
        } else {
            accessibilityProvider = null
        }
        contentContainer.addView(
            islandsView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )
        addView(contentContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(loadingView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        installKeyboardInsetsHandling()
        applyAssets(initialAssets)
        syncContentAccessibilityVisibility()
    }

    /** Returns the active [NuxMachineIslandField] for [islandId], if any. */
    internal fun fieldFor(islandId: NuxMachineIslandId): NuxMachineIslandField? = fields[islandId]

    /** Returns the active non-input [NuxMachinePlatformControlView] for [islandId], if any. */
    internal fun controlFor(islandId: NuxMachineIslandId): NuxMachinePlatformControlView? =
        controls[islandId]?.second

    /** Returns the active [NuxMachineDrawnField] for [islandId], if any. */
    internal fun drawnFieldFor(islandId: NuxMachineIslandId): NuxMachineDrawnField? =
        drawnFields[islandId]

    /**
     * Applies one stepped frame snapshot from [NuxMachineEdge]: places native
     * platform controls and drawn-field editors, arbitrates surface tap-vs-scroll
     * focus, and releases lifted surface pointer IDs.
     */
    fun applyFrame(frame: NuxMachinePageFrame) {
        if (frame.placed) {
            placeFields(frame.islands, frame.covered, frame.drawnFields)
        }
        islandsView.heard(
            pointers = frame.pointers,
            takenByScroll = frame.takenPointers,
            placed = frame.placed,
            forwarded = frame.touchesForwarded,
        )
        (pageContentView as? AndroidNuxPageSurfaceView)?.released(frame.pointers)
    }

    /**
     * Publishes one engine semantic snapshot into the virtual TalkBack hierarchy
     * and advances [screenReaderScrollBridge] with any completed scroll outcomes.
     */
    fun applySemantics(semantics: NuxMachinePageSemantics) {
        latestSemantics = semantics
        semanticsRequestPending = false
        scrollRequestsInFlight = false
        syncPresentedNativeSemantics(semantics)
        if (!isPageAccessible) return
        val provider = accessibilityProvider
        val nativeControls = resolveNativeControls(semantics.islandNodeIds)
        lastPublishedNativeControls = nativeControls
        provider?.publish(
            captureId = semantics.captureId,
            tree = semantics.tree,
            nativeControls = nativeControls,
        )
        val capture = provider?.currentCaptureForBridge
            ?: NuxMachineSemanticCapture.fromTree(semantics.captureId, semantics.tree)
        screenReaderScrollBridge.onFrameEnded(
            hostView = this,
            scrolled = semantics.scrolled,
            settled = semantics.settled,
            drawn = capture,
        )
        flushPendingScrollInputs(capture)
        if (screenReaderScrollBridge.state().wantsFrames) {
            onRequestFrame()
        }
    }

    private fun syncPresentedNativeSemantics(semantics: NuxMachinePageSemantics) {
        val nodesById = semantics.tree.nodes.associateBy { it.id }
        for ((islandId, field) in fields) {
            val nodeId = semantics.islandNodeIds[islandId]
            val label = nodeId?.let { nodesById[it]?.label?.takeIf(String::isNotBlank) }
            field.applySemantics(nodeId, label)
        }
        for ((islandId, drawn) in drawnFields) {
            val nodeId = semantics.islandNodeIds[islandId]
            val label = nodeId?.let { nodesById[it]?.label?.takeIf(String::isNotBlank) }
            drawn.applyPresentedSemantics(nodeId, label)
        }
        for ((islandId, entry) in controls) {
            val nodeId = semantics.islandNodeIds[islandId]
            val label = nodeId?.let { nodesById[it]?.label?.takeIf(String::isNotBlank) }
            entry.second.applyPresentedSemantics(nodeId, label)
        }
    }

    private fun handleVirtualSemanticAction(
        captureId: UUID,
        nodeId: Long,
        action: Int,
    ): Boolean {
        val capture = accessibilityProvider?.currentCaptureForBridge
        if (action == NativeSemanticAction.TAP && capture != null && capture.id == captureId) {
            val captureNode = capture.nodes.firstOrNull { it.id == nodeId }
            if (captureNode != null && captureNode.scrollRegion != null) {
                val accepted = screenReaderScrollBridge.performActivate(captureNode, capture)
                if (accepted) {
                    flushPendingScrollInputs(capture)
                }
                return accepted
            }
        }
        onSemanticAction(shown, captureId, nodeId, action)
        return true
    }

    private fun handleNativeAccessibilityFocusChanged(nodeId: Long, focused: Boolean) {
        val capture = accessibilityProvider?.currentCaptureForBridge ?: return
        val node = capture.nodes.firstOrNull { it.id == nodeId }
        screenReaderScrollBridge.onAccessibilityFocusChanged(node, focused, capture)
        flushPendingScrollInputs(capture)
    }

    private fun handleNativeAccessibilityScroll(nodeId: Long, action: Int): Boolean {
        val capture = accessibilityProvider?.currentCaptureForBridge ?: return false
        val node = capture.nodes.firstOrNull { it.id == nodeId } ?: return false
        val handled = screenReaderScrollBridge.performScrollAction(action, node, capture)
        if (handled) {
            flushPendingScrollInputs(capture)
        }
        return handled
    }

    private fun flushPendingScrollInputs(capture: NuxMachineSemanticCapture?) {
        if (scrollRequestsInFlight || capture == null) return
        val input = screenReaderScrollBridge.state().take(capture)
        if (input.scrolls.isNotEmpty()) {
            scrollRequestsInFlight = true
            onSemanticScrollRequests(shown, input.scrolls)
        }
        val tap = input.tap
        if (tap != null) {
            onSemanticAction(shown, tap.captureId, tap.nodeId, NativeSemanticAction.TAP)
        }
    }

    private fun resolveNativeControls(
        islandNodeIds: Map<NuxMachineIslandId, Long>,
    ): Map<Long, View> {
        val resolved = LinkedHashMap<Long, View>()
        for ((islandId, nodeId) in islandNodeIds) {
            val view: View = fields[islandId]
                ?: drawnFields[islandId]
                ?: controls[islandId]?.second?.view
                ?: continue
            if (view.parent === islandsView || view.isAttachedToWindow) {
                resolved[nodeId] = view
            }
        }
        for (field in fields.values) {
            val nodeId = field.semanticNodeId ?: continue
            if (nodeId !in resolved && (field.parent === islandsView || field.isAttachedToWindow)) {
                resolved[nodeId] = field
            }
        }
        for (drawn in drawnFields.values) {
            val nodeId = drawn.semanticNodeId ?: continue
            if (nodeId !in resolved && (drawn.parent === islandsView || drawn.isAttachedToWindow)) {
                resolved[nodeId] = drawn
            }
        }
        for ((_, control) in controls.values) {
            val nodeId = control.semanticNodeId ?: continue
            val view = control.view
            if (nodeId !in resolved && (view.parent === islandsView || view.isAttachedToWindow)) {
                resolved[nodeId] = view
            }
        }
        return resolved
    }

    private fun applyNativeAccessibilityDecorator(
        view: View,
        decorator: ((AccessibilityNodeInfo) -> Unit)?,
    ) {
        when (view) {
            is NuxMachineIslandField -> view.accessibilityNodeDecorator = decorator
            is NuxMachineDrawnField -> view.accessibilityNodeDecorator = decorator
            is NuxMachinePlatformControlView -> view.accessibilityNodeDecorator = decorator
        }
    }

    private fun requestSemanticsIfNeeded(force: Boolean) {
        if (!isPageAccessible) return
        if (!force && (semanticsRequestPending || latestSemantics != null)) return
        semanticsRequestPending = true
        onSemanticsRequested(shown)
    }

    private fun syncContentAccessibilityVisibility() {
        val accessible = isPageAccessible
        val target = if (accessible) {
            View.IMPORTANT_FOR_ACCESSIBILITY_NO
        } else {
            View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        if (contentContainer.importantForAccessibility != target) {
            contentContainer.importantForAccessibility = target
        }
        if (!accessible) {
            scrollRequestsInFlight = false
            screenReaderScrollBridge.detach()
            lastPublishedNativeControls = emptyMap()
            accessibilityProvider?.retire()
            return
        }
        val cached = latestSemantics
        if (cached != null) {
            syncPresentedNativeSemantics(cached)
            val provider = accessibilityProvider
            if (provider != null && provider.currentCaptureId == null) {
                val nativeControls = resolveNativeControls(cached.islandNodeIds)
                lastPublishedNativeControls = nativeControls
                provider.publish(
                    captureId = cached.captureId,
                    tree = cached.tree,
                    nativeControls = nativeControls,
                )
                screenReaderScrollBridge.onFrameEnded(
                    hostView = this,
                    scrolled = cached.scrolled,
                    settled = cached.settled,
                    drawn = provider.currentCaptureForBridge,
                )
            }
        } else if (accessibilityManager?.isEnabled == true) {
            requestSemanticsIfNeeded(force = false)
        }
    }

    /** Places, updates, or removes native platform controls and drawn-field overlays for one frame. */
    internal fun placeFields(
        reads: List<NuxMachineIslandRead>,
        covered: Set<NuxMachineShown> = emptySet(),
        drawnReads: List<NuxMachineDrawnFieldRead> = emptyList(),
    ) {
        val density = resources.displayMetrics.density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val incomingInputIds = HashSet<NuxMachineIslandId>(reads.size)
        val incomingControlIds = HashSet<NuxMachineIslandId>(reads.size)
        val incomingDrawnIds = HashSet<NuxMachineIslandId>(drawnReads.size)
        for (read in reads) {
            val id = NuxMachineIslandId(shown = read.shown, objectKey = read.island.box.islandObjectKey())
            if (read.island.controlKind == NuxMachineIslandControlKind.INPUT) {
                incomingInputIds.add(id)
            } else {
                incomingControlIds.add(id)
            }
        }
        for (drawn in drawnReads) {
            incomingDrawnIds.add(
                NuxMachineIslandId(shown = drawn.shown, objectKey = drawn.drawnField.box.islandObjectKey()),
            )
        }
        val incomingFocusableIds = HashSet<NuxMachineIslandId>(incomingInputIds.size + incomingDrawnIds.size).apply {
            addAll(incomingInputIds)
            addAll(incomingDrawnIds)
        }

        // Capture owed focus when a focused text field or drawn field disappears because
        // its presentation is covered by an in-page row (or pending writes).
        val activeFocusId = focusedIslandId
        if (activeFocusId != null && activeFocusId !in incomingFocusableIds) {
            val focusedView: NuxMachineIslandView? = fields[activeFocusId] ?: drawnFields[activeFocusId]
            val owner = fieldOwners[activeFocusId]
            if (focusedView != null && focusedView.isFocusedIsland && owner != null && owner in covered) {
                val hadEngineFocus = (focusedView as? NuxMachineDrawnField)?.hadEngineFocus == true
                owedFocus = OwedFocus(activeFocusId, owner, hadEngineFocus)
            }
        }
        // Discard owed focus if its presentation is uncovered yet the island is gone.
        val claim = owedFocus
        if (claim != null && claim.islandId !in incomingFocusableIds && claim.owner !in covered) {
            owedFocus = null
        }

        // Phase 1 (pre-layout): process outgoing declarative blurs on existing views
        // BEFORE applyLook()/applyConfig()/islandsView.place() can clear focus due
        // to disabled/hidden transitions, suppressing spurious user Blur events and
        // canceling owed focus when the engine explicitly blurred the field.
        val screenInteractive = reachable && !isLoadingVisible && !isRecoveryVisible
        val incomingTransfer = screenInteractive && (
            reads.any { read ->
                read.island.controlKind == NuxMachineIslandControlKind.INPUT &&
                    read.state?.focusDesired == true &&
                    read.look?.disabled != true &&
                    read.focus == NuxMachineFieldFocus.OPEN &&
                    read.frame.visible && read.frame.placeable && !read.frame.coveredByOverlay &&
                    run {
                        val id = NuxMachineIslandId(read.shown, read.island.box.islandObjectKey())
                        val existing = fields[id]
                        existing == null ||
                            (!existing.isFocused && (existing.hasPendingDeclarativeFocus || !existing.hadDeclarativeFocus))
                    }
            } || drawnReads.any { drawn ->
                drawn.inputState?.focused == true &&
                    !drawn.look.disabled &&
                    drawn.focus == NuxMachineFieldFocus.OPEN &&
                    drawn.frame.visible && drawn.frame.placeable && !drawn.frame.coveredByOverlay &&
                    run {
                        val id = NuxMachineIslandId(drawn.shown, drawn.drawnField.box.islandObjectKey())
                        val existing = drawnFields[id]
                        existing == null ||
                            (!existing.isFocused && (existing.hasPendingEngineFocus || !existing.hadEngineFocus))
                    }
            }
        )
        if (incomingTransfer) {
            islandsView.focusedIsland?.blurWithoutDispatch()
        }
        for (read in reads) {
            if (read.island.controlKind != NuxMachineIslandControlKind.INPUT) continue
            val islandId = NuxMachineIslandId(
                shown = read.shown,
                objectKey = read.island.box.islandObjectKey(),
            )
            val existingField = fields[islandId]
            val blurred = existingField?.applyDeclarativeBlur(read.state?.focusDesired) == true
            if ((blurred || read.state?.focusDesired == false) && owedFocus?.islandId == islandId) {
                owedFocus = null
            }
        }
        for (drawn in drawnReads) {
            val engineFocused = drawn.inputState?.focused ?: continue
            val islandId = NuxMachineIslandId(
                shown = drawn.shown,
                objectKey = drawn.drawnField.box.islandObjectKey(),
            )
            val existingDrawn = drawnFields[islandId]
            val blurred = existingDrawn?.applyEngineBlur(engineFocused) == true
            val owedClearedAfterRemount = !engineFocused &&
                owedFocus?.islandId == islandId &&
                owedFocus?.hadEngineFocus == true
            if ((blurred || owedClearedAfterRemount) && owedFocus?.islandId == islandId) {
                owedFocus = null
            }
        }

        val staleInputIds = fields.keys.filter { it !in incomingInputIds }
        for (staleId in staleInputIds) {
            fields.remove(staleId)
            fieldOwners.remove(staleId)
            islandFrames.remove(staleId)
            if (focusedIslandId == staleId) focusedIslandId = null
        }
        val staleControlIds = controls.keys.filter { it !in incomingControlIds }
        for (staleId in staleControlIds) {
            val (_, removed) = controls.remove(staleId) ?: continue
            (removed as? NuxMachineIslandSelect)?.dismissOptionsMenu()
            lastNaturalSizesDp.remove(staleId)
            islandFrames.remove(staleId)
        }
        val staleDrawnIds = drawnFields.keys.filter { it !in incomingDrawnIds }
        for (staleId in staleDrawnIds) {
            drawnFields.remove(staleId)?.finishActionMode()
            fieldOwners.remove(staleId)
            islandFrames.remove(staleId)
            if (focusedIslandId == staleId) focusedIslandId = null
        }

        val placed = ArrayList<NuxMachinePlacedIsland>(reads.size + drawnReads.size)
        islandFrames.clear()
        for (read in reads) {
            val islandId = NuxMachineIslandId(
                shown = read.shown,
                objectKey = read.island.box.islandObjectKey(),
            )
            val pxFrame = read.frame.toPxIslandFrame(density)
            islandFrames[islandId] = pxFrame
            if (read.island.controlKind == NuxMachineIslandControlKind.INPUT) {
                val look = read.look ?: continue
                val field = fields.getOrPut(islandId) {
                    makeIslandField(islandId, read.shown, read.island.field)
                }
                fieldOwners[islandId] = read.shown
                field.fieldSceneObject = read.island.field
                field.applyLook(
                    look = NuxMachineTextFieldLook(
                        fontSizeDp = look.fontSize,
                        weight = look.weight,
                        letterSpacing = look.letterSpacing,
                        colorArgb = look.color,
                        placeholderColorArgb = look.placeholderColor,
                        align = look.align,
                        obscured = look.obscured,
                        disabled = look.disabled,
                        maxCharacters = look.maxCharacters,
                    ),
                    placeholder = read.placeholder,
                    kind = read.island.kind,
                    typeface = read.typeface,
                )
                field.applySemantics(
                    nodeId = read.semanticNodeId,
                    label = read.semanticLabel,
                )
                field.takeFocusPolicy(read.focus)
                field.write(read.text)
                placed.add(NuxMachinePlacedIsland(islandId = islandId, field = field, frame = pxFrame))
            } else {
                val existing = controls[islandId]
                val control = if (existing != null && existing.first == read.island.controlKind) {
                    existing.second
                } else {
                    (existing?.second as? NuxMachineIslandSelect)?.dismissOptionsMenu()
                    makePlatformControl(islandId, read.shown, read.island.controlKind, read.island.field).also {
                        controls[islandId] = read.island.controlKind to it
                    }
                }
                control.controlSceneObject = read.island.field
                val state = read.state ?: NuxMachineIslandState(controlKind = read.island.controlKind)
                control.applyState(
                    state = state,
                    semanticNodeId = read.semanticNodeId,
                    semanticLabel = read.semanticLabel,
                )
                val measured = control.measureNaturalSizeDp(density)
                val previousSize = lastNaturalSizesDp[islandId]
                if (previousSize == null ||
                    abs(previousSize.first - measured.first) >= 0.05f ||
                    abs(previousSize.second - measured.second) >= 0.05f
                ) {
                    lastNaturalSizesDp[islandId] = measured
                    onIslandNaturalSize(shown, read.island.box, measured.first, measured.second)
                }
                placed.add(NuxMachinePlacedIsland(islandId = islandId, islandView = control, frame = pxFrame))
            }
        }
        for (drawn in drawnReads) {
            val islandId = NuxMachineIslandId(
                shown = drawn.shown,
                objectKey = drawn.drawnField.box.islandObjectKey(),
            )
            val drawnView = drawnFields.getOrPut(islandId) {
                makeDrawnField(islandId, drawn.drawnField.field)
            }
            fieldOwners[islandId] = drawn.shown
            drawnView.fieldSceneObject = drawn.drawnField.field
            drawnView.applyConfig(
                kind = drawn.drawnField.kind,
                obscured = drawn.look.obscured,
                disabled = drawn.look.disabled,
                maxCharacters = drawn.look.maxCharacters,
                semanticNodeId = drawn.semanticNodeId,
                semanticLabel = drawn.semanticLabel,
            )
            drawnView.takeFocusPolicy(drawn.focus)
            drawnView.reconcile(
                inputState = drawn.inputState,
                sceneText = drawn.text,
                caretRect = drawn.caretRect,
                selectionRects = drawn.selectionRects,
            )
            val pxFrame = drawn.frame.toPxIslandFrame(density)
            islandFrames[islandId] = pxFrame
            placed.add(NuxMachinePlacedIsland(islandId = islandId, islandView = drawnView, frame = pxFrame))
        }
        islandsView.place(placed)
        // Phase 1 (post-layout): initialize false/unbound declarative focus state on
        // newly created fields that did not exist during the pre-layout blur pass.
        for (read in reads) {
            if (read.island.controlKind != NuxMachineIslandControlKind.INPUT) continue
            val islandId = NuxMachineIslandId(
                shown = read.shown,
                objectKey = read.island.box.islandObjectKey(),
            )
            val field = fields[islandId] ?: continue
            if (field.applyDeclarativeBlur(read.state?.focusDesired) && owedFocus?.islandId == islandId) {
                owedFocus = null
            }
        }
        for (drawn in drawnReads) {
            val engineFocused = drawn.inputState?.focused ?: continue
            val islandId = NuxMachineIslandId(
                shown = drawn.shown,
                objectKey = drawn.drawnField.box.islandObjectKey(),
            )
            val drawnView = drawnFields[islandId] ?: continue
            if (drawnView.applyEngineBlur(engineFocused) && owedFocus?.islandId == islandId) {
                owedFocus = null
            }
        }
        // Phase 2: acquire rising declarative focus only when reachable, uncovered
        // by loading/recovery overlays, and visible/placeable; suppress outgoing blur.
        val resignOutgoingWithoutBlur: () -> Unit = {
            islandsView.focusedIsland?.blurWithoutDispatch()
        }
        for (read in reads) {
            if (read.island.controlKind != NuxMachineIslandControlKind.INPUT) continue
            val islandId = NuxMachineIslandId(
                shown = read.shown,
                objectKey = read.island.box.islandObjectKey(),
            )
            val field = fields[islandId] ?: continue
            val frame = islandFrames[islandId]
            val canAcquire = screenInteractive && frame != null && frame.visible && frame.placeable
            if (field.applyDeclarativeFocusAcquisition(
                    desired = read.state?.focusDesired,
                    coveredByOverlay = frame?.coveredByOverlay == true,
                    canAcquireFocus = canAcquire,
                    beforeRequestFocus = resignOutgoingWithoutBlur,
                )
            ) {
                islandsView.noteDeclarativeFocusApplied()
            }
        }
        for (drawn in drawnReads) {
            val engineFocused = drawn.inputState?.focused ?: continue
            val islandId = NuxMachineIslandId(
                shown = drawn.shown,
                objectKey = drawn.drawnField.box.islandObjectKey(),
            )
            val drawnView = drawnFields[islandId] ?: continue
            val frame = islandFrames[islandId]
            val canAcquire = screenInteractive && frame != null && frame.visible && frame.placeable
            if (drawnView.applyEngineFocusAcquisition(
                    focused = engineFocused,
                    coveredByOverlay = frame?.coveredByOverlay == true,
                    canAcquireFocus = canAcquire,
                    beforeRequestFocus = resignOutgoingWithoutBlur,
                )
            ) {
                islandsView.noteDeclarativeFocusApplied()
            }
        }
        updateKeyboardRise()
        payOwedFocus()
        val cachedSemantics = latestSemantics
        val provider = accessibilityProvider
        if (cachedSemantics != null) {
            syncPresentedNativeSemantics(cachedSemantics)
        }
        if (isPageAccessible && cachedSemantics != null && provider != null && provider.currentCaptureId != null) {
            val nativeControls = resolveNativeControls(cachedSemantics.islandNodeIds)
            if (nativeControls != lastPublishedNativeControls) {
                lastPublishedNativeControls = nativeControls
                provider.publish(
                    captureId = cachedSemantics.captureId,
                    tree = cachedSemantics.tree,
                    nativeControls = nativeControls,
                )
            }
        }
    }

    private fun makePlatformControl(
        islandId: NuxMachineIslandId,
        ownerShown: NuxMachineShown,
        controlKind: NuxMachineIslandControlKind,
        initialObject: NuxieSceneObject,
    ): NuxMachinePlatformControlView {
        lateinit var control: NuxMachinePlatformControlView
        val handler: (NuxMachineControl, () -> Unit) -> Unit = { act, done ->
            val targetObj = control.controlSceneObject ?: initialObject
            onIslandControl(ownerShown, targetObj, act, done)
        }
        control = when (controlKind) {
            NuxMachineIslandControlKind.BUTTON -> NuxMachineIslandButton(context, islandId, handler)
            NuxMachineIslandControlKind.TOGGLE -> NuxMachineIslandToggle(context, islandId, handler)
            NuxMachineIslandControlKind.SLIDER -> NuxMachineIslandSlider(context, islandId, handler)
            NuxMachineIslandControlKind.SELECT -> NuxMachineIslandSelect(context, islandId, handler)
            NuxMachineIslandControlKind.INPUT -> error("Unexpected INPUT in makePlatformControl")
        }
        control.controlSceneObject = initialObject
        control.onAccessibilityFocusChanged = { nodeId, focused ->
            onAccessibilityFocusChanged?.invoke(nodeId, focused)
            handleNativeAccessibilityFocusChanged(nodeId, focused)
        }
        control.onAccessibilityScroll = { nodeId, action ->
            if (onAccessibilityScroll?.invoke(nodeId, action) == true) {
                true
            } else {
                handleNativeAccessibilityScroll(nodeId, action)
            }
        }
        return control
    }

    private fun makeDrawnField(
        islandId: NuxMachineIslandId,
        initialFieldObject: NuxieSceneObject,
    ): NuxMachineDrawnField {
        lateinit var drawn: NuxMachineDrawnField
        drawn = NuxMachineDrawnField(
            context = context,
            islandId = islandId,
            onTextEdits = { edits, submitEnter, done ->
                onDrawnFieldEdits(shown, edits, submitEnter, done)
            },
            onOffsetAt = { localX, localY ->
                val targetObj = drawn.fieldSceneObject ?: initialFieldObject
                val density = resources.displayMetrics.density.takeIf { it.isFinite() && it > 0f } ?: 1f
                val fieldToWorld = islandsView.fieldToWorldFor(islandId)
                val (overlayX, overlayY) = fieldToWorld?.mapPoint(localX, localY) ?: (localX to localY)
                onDrawnFieldOffsetAt(shown, targetObj, overlayX / density, overlayY / density)
            },
            onOffsetAtAsync = onDrawnFieldOffsetAtAsync?.let { asyncResolver ->
                { localX, localY, onResult ->
                    val targetObj = drawn.fieldSceneObject ?: initialFieldObject
                    val density = resources.displayMetrics.density.takeIf { it.isFinite() && it > 0f } ?: 1f
                    val fieldToWorld = islandsView.fieldToWorldFor(islandId)
                    val (overlayX, overlayY) = fieldToWorld?.mapPoint(localX, localY) ?: (localX to localY)
                    asyncResolver(shown, targetObj, overlayX / density, overlayY / density, onResult)
                }
            },
        )
        drawn.fieldSceneObject = initialFieldObject
        drawn.worldDpToLocalPx = { worldX, worldY ->
            val density = resources.displayMetrics.density.takeIf { it.isFinite() && it > 0f } ?: 1f
            val invWorld = islandsView.fieldToWorldFor(islandId)?.inverted()
            invWorld?.mapPoint(worldX * density, worldY * density) ?: (worldX * density to worldY * density)
        }
        drawn.onEditingChanged = { began -> handleFieldEditingChanged(islandId, began) }
        drawn.onAccessibilityFocusChanged = { nodeId, focused ->
            onAccessibilityFocusChanged?.invoke(nodeId, focused)
            handleNativeAccessibilityFocusChanged(nodeId, focused)
        }
        drawn.onAccessibilityScroll = { nodeId, action ->
            if (onAccessibilityScroll?.invoke(nodeId, action) == true) {
                true
            } else {
                handleNativeAccessibilityScroll(nodeId, action)
            }
        }
        return drawn
    }

    private fun makeIslandField(
        islandId: NuxMachineIslandId,
        ownerShown: NuxMachineShown,
        initialFieldObject: NuxieSceneObject,
    ): NuxMachineIslandField {
        lateinit var field: NuxMachineIslandField
        field = NuxMachineIslandField(
            context = context,
            islandId = islandId,
            onControl = { control, done ->
                val targetObj = field.fieldSceneObject ?: initialFieldObject
                onIslandControl(ownerShown, targetObj, control, done)
            },
        )
        field.fieldSceneObject = initialFieldObject
        field.onEditingChanged = { began -> handleFieldEditingChanged(islandId, began) }
        field.onAccessibilityFocusChanged = { nodeId, focused ->
            onAccessibilityFocusChanged?.invoke(nodeId, focused)
            handleNativeAccessibilityFocusChanged(nodeId, focused)
        }
        field.onAccessibilityScroll = { nodeId, action ->
            if (onAccessibilityScroll?.invoke(nodeId, action) == true) {
                true
            } else {
                handleNativeAccessibilityScroll(nodeId, action)
            }
        }
        return field
    }

    private fun handleFieldEditingChanged(islandId: NuxMachineIslandId, began: Boolean) {
        if (began) {
            focusedIslandId = islandId
            owedFocus = null
        } else {
            islandsView.clearFocusTapHistory(islandId)
            if (focusedIslandId == islandId) {
                focusedIslandId = null
            }
        }
        updateKeyboardRise()
        onEditingChanged?.invoke(began)
    }

    private fun retryPendingDeclarativeFocus() {
        if (!reachable || isLoadingVisible || isRecoveryVisible) return
        val resignOutgoingWithoutBlur: () -> Unit = {
            islandsView.focusedIsland?.blurWithoutDispatch()
        }
        for ((islandId, field) in fields) {
            if (!field.hasPendingDeclarativeFocus) continue
            val frame = islandFrames[islandId] ?: continue
            if (!frame.visible || !frame.placeable) continue
            if (field.applyDeclarativeFocusAcquisition(
                    desired = true,
                    coveredByOverlay = frame.coveredByOverlay,
                    canAcquireFocus = true,
                    beforeRequestFocus = resignOutgoingWithoutBlur,
                )
            ) {
                islandsView.noteDeclarativeFocusApplied()
            }
        }
        for ((islandId, drawnView) in drawnFields) {
            if (!drawnView.hasPendingEngineFocus) continue
            val frame = islandFrames[islandId] ?: continue
            if (!frame.visible || !frame.placeable) continue
            if (drawnView.applyEngineFocusAcquisition(
                    focused = true,
                    coveredByOverlay = frame.coveredByOverlay,
                    canAcquireFocus = true,
                    beforeRequestFocus = resignOutgoingWithoutBlur,
                )
            ) {
                islandsView.noteDeclarativeFocusApplied()
            }
        }
    }

    private fun payOwedFocus() {
        val claim = owedFocus ?: return
        if (!reachable || isLoadingVisible || isRecoveryVisible) return
        val focusable: NuxMachineIslandView = fields[claim.islandId] ?: drawnFields[claim.islandId] ?: return
        if (fieldOwners[claim.islandId] != claim.owner) return
        val frame = islandFrames[claim.islandId]
        if (frame == null || !frame.visible || !frame.placeable || frame.coveredByOverlay) return
        if (islandsView.focusedIsland != null) {
            owedFocus = null
            return
        }
        owedFocus = null
        focusable.focusAt()
    }

    private fun installKeyboardInsetsHandling() {
        setOnApplyWindowInsetsListener { view, insets ->
            onKeyboardInsetChanged(readImeBottomInsetPx(insets))
            val result = view.onApplyWindowInsets(insets)
            notifySafeInsetsIfChanged(insets)
            result
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Api30ImeAnimation.install(this) { imeBottom ->
                onKeyboardInsetChanged(imeBottom)
            }
        }
    }

    /** Updates the IME bottom inset (in px) and translates [contentContainer] by the 12dp rise. */
    internal fun onKeyboardInsetChanged(bottomInsetPx: Int) {
        val clamped = bottomInsetPx.coerceAtLeast(0)
        if (imeBottomInsetPx == clamped) return
        imeBottomInsetPx = clamped
        updateKeyboardRise()
    }

    internal fun updateKeyboardRise() {
        val focusId = focusedIslandId
        if (imeBottomInsetPx <= 0 || focusId == null || height <= 0) {
            if (contentContainer.translationY != 0f) {
                contentContainer.translationY = 0f
            }
            return
        }
        val box = islandsView.boxInOverlay(focusId)
        if (box == null) {
            if (contentContainer.translationY != 0f) {
                contentContainer.translationY = 0f
            }
            return
        }
        val density = resources.displayMetrics.density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val keyboardTopPx = computeKeyboardTopLocalPx()
        val risePx = computeKeyboardRisePx(
            focusedBoxBottomPx = box.bottom,
            keyboardTopPx = keyboardTopPx,
            density = density,
        )
        contentContainer.translationY = if (risePx > 0f) -risePx else 0f
    }

    private fun computeKeyboardTopLocalPx(): Float {
        if (!isInlineEmbedded) {
            return (height - imeBottomInsetPx).toFloat()
        }
        val rootH = rootView?.height ?: 0
        if (rootH <= 0) {
            return (height - imeBottomInsetPx).toFloat()
        }
        val loc = IntArray(2)
        getLocationInWindow(loc)
        val viewTop = loc[1]
        val windowKeyboardTop = rootH - imeBottomInsetPx
        return (windowKeyboardTop - viewTop).toFloat()
    }

    private fun readImeBottomInsetPx(insets: WindowInsets): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            insets.getInsets(WindowInsets.Type.ime()).bottom
        } else {
            @Suppress("DEPRECATION")
            (insets.systemWindowInsetBottom - insets.stableInsetBottom).coerceAtLeast(0)
        }

    @SuppressLint("NewApi")
    private object Api30ImeAnimation {
        fun install(view: View, onImeBottomPx: (Int) -> Unit) {
            view.setWindowInsetsAnimationCallback(
                object : WindowInsetsAnimation.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                    override fun onProgress(
                        insets: WindowInsets,
                        runningAnimations: MutableList<WindowInsetsAnimation>,
                    ): WindowInsets {
                        onImeBottomPx(insets.getInsets(WindowInsets.Type.ime()).bottom)
                        return insets
                    }

                    override fun onEnd(animation: WindowInsetsAnimation) {
                        val current = view.rootWindowInsets
                        if (current != null) {
                            onImeBottomPx(current.getInsets(WindowInsets.Type.ime()).bottom)
                        }
                    }
                },
            )
        }
    }

    fun follow(next: NuxMachinePresented) {
        if (next.shown != presented.shown) return
        presented = next
    }

    fun applySystemBars(bars: NuxMachineSystemBars?) {
        val previous = effectiveSystemBars
        effectiveSystemBars = bars
        if (previous?.statusVisible != bars?.statusVisible ||
            previous?.homeAutoHide != bars?.homeAutoHide
        ) {
            notifySafeInsetsIfChanged(rootWindowInsets)
        }
    }

    private fun notifySafeInsetsIfChanged(insets: WindowInsets?) {
        val next = readSafeInsetsPx(insets)
        val prev = lastReportedSafeInsetsPx
        if (prev == null || !prev.contentEquals(next)) {
            lastReportedSafeInsetsPx = next
            onSafeInsetsChanged()
        }
    }

    fun applyAssets(next: NuxMachineAssets) {
        assets = next
        cancelRecoveryDelay()
        when (next) {
            NuxMachineAssets.Ready -> {
                waitingStartedUptimeMillis = null
                loadingView.setActive(false)
                loadingView.visibility = View.GONE
                removeRecovery()
                retryPendingDeclarativeFocus()
                payOwedFocus()
            }
            is NuxMachineAssets.Waiting -> {
                removeRecovery()
                loadingView.visibility = View.VISIBLE
                loadingView.setActive(true)
                waitingStartedUptimeMillis = SystemClock.uptimeMillis()
                scheduleRecoveryIfNeeded()
            }
            is NuxMachineAssets.Failed -> {
                waitingStartedUptimeMillis = null
                loadingView.setActive(false)
                loadingView.visibility = View.GONE
                showRecovery(failed = true)
            }
        }
        syncContentAccessibilityVisibility()
    }

    private fun scheduleRecoveryIfNeeded() {
        if (assets !is NuxMachineAssets.Waiting || isRecoveryVisible || recoveryRunnable != null) return
        val started = waitingStartedUptimeMillis ?: SystemClock.uptimeMillis().also {
            waitingStartedUptimeMillis = it
        }
        val elapsed = (SystemClock.uptimeMillis() - started).coerceAtLeast(0L)
        val remaining = (recoveryAffordanceDelayMillis - elapsed).coerceAtLeast(0L)
        if (remaining <= 0L) {
            showRecovery(failed = false)
        } else {
            val runnable = Runnable {
                recoveryRunnable = null
                if (assets is NuxMachineAssets.Waiting) {
                    showRecovery(failed = false)
                }
            }
            recoveryRunnable = runnable
            handler.postDelayed(runnable, remaining)
        }
    }

    /** Current measured screen place in dp, or `null` if not yet laid out with a positive size. */
    fun currentPlace(): NuxMachineScreenPlace? {
        if (width <= 0 || height <= 0) return null
        val density = resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
        val (topPx, rightPx, bottomPx, leftPx) = readSafeInsetsPx()
        return NuxMachineScreenPlace(
            width = width / density,
            height = height / density,
            insetTop = topPx / density,
            insetBottom = bottomPx / density,
            insetLeft = leftPx / density,
            insetRight = rightPx / density,
        )
    }

    fun dispose() {
        unregisterAccessibilityStateListener()
        waitingStartedUptimeMillis = null
        cancelRecoveryDelay()
        owedFocus = null
        focusedIslandId = null
        imeBottomInsetPx = 0
        latestSemantics = null
        semanticsRequestPending = false
        scrollRequestsInFlight = false
        lastPublishedNativeControls = emptyMap()
        screenReaderScrollBridge.detach()
        accessibilityProvider?.retire()
        (pageContentView as? AndroidNuxPageSurfaceView)?.accessibilityProvider = null
        contentContainer.translationY = 0f
        islandsView.focusedIsland?.blurWithoutDispatch()
        for ((_, control) in controls.values) {
            (control as? NuxMachineIslandSelect)?.dismissOptionsMenu()
        }
        for (drawn in drawnFields.values) {
            drawn.finishActionMode()
        }
        fields.clear()
        controls.clear()
        drawnFields.clear()
        fieldOwners.clear()
        islandFrames.clear()
        lastNaturalSizesDp.clear()
        (pageContentView as? AndroidNuxPageSurfaceView)?.dispose()
        loadingView.close()
        removeRecovery()
    }

    private fun readSafeInsetsPx(explicitInsets: WindowInsets? = rootWindowInsets): IntArray {
        val insets = explicitInsets ?: return intArrayOf(0, 0, 0, 0)
        val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            var bottom = bars.bottom
            // Preserve the bottom swipe-up gesture safe area while home-bar="auto-hide"
            // hides the navigation bar, without similarly reserving a hidden status bar.
            if (activeWindowSystemBars?.homeAutoHide == true) {
                val navIgnoring = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())
                if (navIgnoring.bottom > bottom) bottom = navIgnoring.bottom
            }
            intArrayOf(bars.top, bars.right, bottom, bars.left)
        } else {
            @Suppress("DEPRECATION")
            val bottom = if (activeWindowSystemBars?.homeAutoHide == true) {
                maxOf(insets.systemWindowInsetBottom, insets.stableInsetBottom)
            } else {
                insets.systemWindowInsetBottom
            }
            @Suppress("DEPRECATION")
            intArrayOf(
                insets.systemWindowInsetTop,
                insets.systemWindowInsetRight,
                bottom,
                insets.systemWindowInsetLeft,
            )
        }
        if (!isInlineEmbedded) return raw
        // For an embedded inline view, intersect this view's window bounds with each
        // actual system-bar / cutout region so scrolling off-screen never inflates insets.
        val root = rootView ?: return raw
        val winW = root.width
        val winH = root.height
        if (winW <= 0 || winH <= 0 || width <= 0 || height <= 0) return intArrayOf(0, 0, 0, 0)
        val loc = IntArray(2)
        getLocationInWindow(loc)
        val viewLeft = loc[0]
        val viewTop = loc[1]
        val viewRight = viewLeft + width
        val viewBottom = viewTop + height
        val overlapTop = (minOf(viewBottom, raw[0]) - maxOf(viewTop, 0)).coerceAtLeast(0)
        val overlapRight = (minOf(viewRight, winW) - maxOf(viewLeft, winW - raw[1])).coerceAtLeast(0)
        val overlapBottom = (minOf(viewBottom, winH) - maxOf(viewTop, winH - raw[2])).coerceAtLeast(0)
        val overlapLeft = (minOf(viewRight, raw[3]) - maxOf(viewLeft, 0)).coerceAtLeast(0)
        return intArrayOf(overlapTop, overlapRight, overlapBottom, overlapLeft)
    }

    private fun showRecovery(failed: Boolean) {
        removeRecovery()
        val overlay = buildRecoveryOverlay(context, pageBackgroundColor, failed, onRefresh, onExit)
        recoveryView = overlay
        addView(overlay, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        syncContentAccessibilityVisibility()
    }

    private fun removeRecovery() {
        recoveryView?.let { removeView(it) }
        recoveryView = null
        syncContentAccessibilityVisibility()
    }

    private fun cancelRecoveryDelay() {
        recoveryRunnable?.let { handler.removeCallbacks(it) }
        recoveryRunnable = null
    }

    private fun registerAccessibilityStateListener() {
        if (accessibilityListenerRegistered) return
        val mgr = accessibilityManager ?: return
        mgr.addAccessibilityStateChangeListener(accessibilityStateChangeListener)
        accessibilityListenerRegistered = true
    }

    private fun unregisterAccessibilityStateListener() {
        if (!accessibilityListenerRegistered) return
        accessibilityListenerRegistered = false
        accessibilityManager?.removeAccessibilityStateChangeListener(accessibilityStateChangeListener)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        registerAccessibilityStateListener()
        scheduleRecoveryIfNeeded()
        if (isPageAccessible && accessibilityManager?.isEnabled == true && latestSemantics == null) {
            requestSemanticsIfNeeded(force = false)
        }
    }

    override fun onDetachedFromWindow() {
        unregisterAccessibilityStateListener()
        scrollRequestsInFlight = false
        screenReaderScrollBridge.detach()
        cancelRecoveryDelay()
        super.onDetachedFromWindow()
    }

    companion object {
        const val DEFAULT_RECOVERY_DELAY_MILLIS: Long = 5_000L
        const val KEYBOARD_RISE_CLEARANCE_DP: Float = 12f

        /**
         * Distance (in px) to translate the page upward so the focused field's
         * lowest corner sits 12 dp above [keyboardTopPx], and never downward.
         */
        internal fun computeKeyboardRisePx(
            focusedBoxBottomPx: Float,
            keyboardTopPx: Float,
            density: Float,
        ): Float {
            if (!focusedBoxBottomPx.isFinite() || !keyboardTopPx.isFinite()) return 0f
            val safeDensity = if (density.isFinite() && density > 0f) density else 1f
            return (focusedBoxBottomPx + KEYBOARD_RISE_CLEARANCE_DP * safeDensity - keyboardTopPx)
                .coerceAtLeast(0f)
        }

        internal fun NuxieIslandFrame.toPxIslandFrame(density: Float): NuxMachineIslandFrame {
            val s = if (density.isFinite() && density > 0f) density else 1f
            val wt = worldTransform
            return NuxMachineIslandFrame(
                visible = visible,
                placeable = placeable,
                frame = RectF(frameMinX * s, frameMinY * s, frameMaxX * s, frameMaxY * s),
                content = RectF(contentMinX * s, contentMinY * s, contentMaxX * s, contentMaxY * s),
                worldTransform = NuxMachineAffine2D(
                    a = wt[0],
                    b = wt[1],
                    c = wt[2],
                    d = wt[3],
                    tx = wt[4] * s,
                    ty = wt[5] * s,
                ),
                opacity = opacity,
                clips = clips.map { clip ->
                    val ct = clip.transform
                    NuxMachineIslandClip(
                        rect = RectF(clip.minX * s, clip.minY * s, clip.maxX * s, clip.maxY * s),
                        transform = NuxMachineAffine2D(
                            a = ct[0],
                            b = ct[1],
                            c = ct[2],
                            d = ct[3],
                            tx = ct[4] * s,
                            ty = ct[5] * s,
                        ),
                        boundedX = clip.boundedX,
                        boundedY = clip.boundedY,
                        cornerRadii = FloatArray(8) { idx -> clip.radii[idx] * s },
                    )
                },
                coveredByOverlay = coveredByOverlay,
            )
        }

        internal fun buildRecoveryOverlay(
            context: Context,
            backgroundColor: Int,
            failed: Boolean,
            onRefresh: () -> Unit,
            onExit: () -> Unit,
        ): View {
            val density = context.resources.displayMetrics.density
            fun dp(value: Int) = (value * density).roundToInt()

            val light = loadingHighlight(backgroundColor) and 0xffffff != 0
            val foreground = if (light) Color.WHITE else Color.BLACK
            val container = FrameLayout(context)
            val panel = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(20), dp(20), dp(20))
                background = GradientDrawable().apply {
                    setColor(if (light) 0xf21e1e1e.toInt() else 0xf2ffffff.toInt())
                    cornerRadius = dp(16).toFloat()
                }
                elevation = dp(8).toFloat()
            }
            panel.addView(
                TextView(context).apply {
                    text = if (failed) "Unable to load this Experience" else "Still loading"
                    textSize = 20f
                    setTextColor(foreground)
                },
            )
            panel.addView(
                TextView(context).apply {
                    text = if (failed) "Try again, or close this screen." else "You can close this screen while you wait."
                    textSize = 16f
                    setTextColor(foreground)
                    setPadding(0, dp(12), 0, dp(16))
                },
            )
            if (failed) {
                panel.addView(
                    Button(context).apply {
                        text = "Try Again"
                        minHeight = dp(48)
                        setOnClickListener { onRefresh() }
                    },
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
            panel.addView(
                Button(context).apply {
                    text = "Close"
                    minHeight = dp(48)
                    setOnClickListener { onExit() }
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            container.addView(
                ScrollView(context).apply { addView(panel) },
                LayoutParams(
                    LayoutParams.MATCH_PARENT,
                    LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER,
                ),
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                container.accessibilityPaneTitle = "Experience recovery"
            }
            return container
        }
    }
}

/**
 * One native presentation segment (either a bottom-aligned sheet with detent
 * sizing or a full-screen cover) hosting a bottom-first stack of
 * [AndroidNuxPageView]s. Mirrors iOS `NuxieMachineSegmentController`.
 */
internal class AndroidNuxSegmentDialog(
    private val hostActivity: Activity,
    val segmentId: NuxMachineShown,
    initialPages: List<AndroidNuxPageView>,
    private val callbacks: AndroidNuxSegmentCallbacks,
    private val onUserDismissed: (NuxMachineShown) -> Unit = {},
    private val onUserPopped: () -> Unit = {},
) : Dialog(hostActivity) {

    init {
        require(initialPages.isNotEmpty()) { "A segment must hold at least one page" }
    }

    var bottom: NuxMachinePresented = initialPages.first().presented
        private set

    val isSheet: Boolean = bottom.presentation == NuxMachinePresentation.SHEET

    private val _pages = initialPages.toMutableList()
    val pages: List<AndroidNuxPageView>
        get() = _pages.toList()

    val modalReasons: MutableSet<NuxMachineModalReason> = LinkedHashSet()
    private var dialogSystemBarsBaseline: AndroidSystemBarsController.Snapshot? = null
    /**
     * On API 23-25, Android cannot draw dark navigation icons and `DecorView` skips
     * system-bar color views for floating dialogs. Draw an explicit inset-sized dark
     * scrim at the bottom edge whenever a light surface requests dark nav icons.
     */
    internal val legacyNavBarScrim: View? = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
        View(hostActivity).apply {
            setBackgroundColor(Color.argb(0x99, 0x00, 0x00, 0x00))
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = View.GONE
        }
    } else {
        null
    }
    private var legacyNavBarEdgeGravity: Int = Gravity.BOTTOM
    private var legacyNavBarThicknessPx: Int = 0

    private inner class SheetDragContainer(context: Context) : FrameLayout(context) {
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
        private var downRawX = 0f
        private var downRawY = 0f
        private var dragging = false
        private var disallowDragForGesture = false
        private var activeDragSwipeDown: NuxMachineSwipeWould? = null
        private var currentDy = 0f
        private var velocityTracker: VelocityTracker? = null
        private var lastMoveEventTimeMs = 0L
        private var settleAnimator: ValueAnimator? = null

        private fun cancelSettleAnimator() {
            settleAnimator?.cancel()
            settleAnimator = null
        }

        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            this@AndroidNuxSegmentDialog.onVisibilityStateChanged?.invoke()
        }

        override fun onWindowVisibilityChanged(visibility: Int) {
            super.onWindowVisibilityChanged(visibility)
            this@AndroidNuxSegmentDialog.onWindowVisibilityStateChanged?.invoke(visibility)
        }

        private fun recycleVelocityTracker() {
            velocityTracker?.recycle()
            velocityTracker = null
        }

        fun cancelActiveDrag() {
            cancelSettleAnimator()
            if (dragging) {
                finishDrag(allowDismiss = false, releaseVelocityPxPerSec = 0f, immediateReset = true)
            } else {
                recycleVelocityTracker()
                translationY = 0f
            }
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            if (!isSheet || NuxMachineModalReason.LOADING in modalReasons) {
                cancelActiveDrag()
                return false
            }
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelSettleAnimator()
                    recycleVelocityTracker()
                    velocityTracker = VelocityTracker.obtain().also { it.addMovement(ev) }
                    lastMoveEventTimeMs = ev.eventTime
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    dragging = false
                    activeDragSwipeDown = null
                    currentDy = translationY.coerceAtLeast(0f)
                    disallowDragForGesture = canChildConsumeDownwardDrag(this, ev.x, ev.y)
                }
                MotionEvent.ACTION_MOVE -> {
                    velocityTracker?.addMovement(ev)
                    if (disallowDragForGesture) return false
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (abs(dy) > 0.5f) {
                        lastMoveEventTimeMs = ev.eventTime
                    }
                    if (!dragging && dy > touchSlop && dy > abs(dx)) {
                        if (canChildConsumeDownwardDrag(this, ev.x, ev.y)) {
                            disallowDragForGesture = true
                            return false
                        }
                        beginDrag(dy)
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    disallowDragForGesture = false
                    if (!dragging) {
                        recycleVelocityTracker()
                    }
                }
            }
            return super.onInterceptTouchEvent(ev)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!isSheet || NuxMachineModalReason.LOADING in modalReasons) {
                if (dragging) {
                    finishDrag(allowDismiss = false, releaseVelocityPxPerSec = 0f, immediateReset = true)
                    return true
                }
                return false
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelSettleAnimator()
                    recycleVelocityTracker()
                    velocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
                    lastMoveEventTimeMs = event.eventTime
                    downRawX = event.rawX
                    downRawY = event.rawY
                    dragging = false
                    activeDragSwipeDown = null
                    currentDy = translationY.coerceAtLeast(0f)
                    disallowDragForGesture = canChildConsumeDownwardDrag(this, event.x, event.y)
                    return !disallowDragForGesture
                }
                MotionEvent.ACTION_MOVE -> {
                    velocityTracker?.addMovement(event)
                    if (disallowDragForGesture) return false
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (abs(dy - currentDy) > 0.5f) {
                        lastMoveEventTimeMs = event.eventTime
                    }
                    if (!dragging && dy > touchSlop && dy > abs(dx)) {
                        beginDrag(dy)
                    }
                    if (dragging) {
                        updateDrag(dy)
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    disallowDragForGesture = false
                    if (dragging) {
                        val completed = event.actionMasked == MotionEvent.ACTION_UP
                        val liftStillMs = event.eventTime - lastMoveEventTimeMs
                        val velocityY = if (completed && liftStillMs <= LIFT_STILL_MS) {
                            velocityTracker?.let { tracker ->
                                tracker.addMovement(event)
                                tracker.computeCurrentVelocity(1000)
                                tracker.yVelocity
                            } ?: 0f
                        } else {
                            0f
                        }
                        finishDrag(allowDismiss = completed, releaseVelocityPxPerSec = velocityY)
                        return true
                    }
                    recycleVelocityTracker()
                }
            }
            return super.onTouchEvent(event)
        }

        private fun beginDrag(dy: Float) {
            val policy = this@AndroidNuxSegmentDialog.bottom.swipeDown
            activeDragSwipeDown = policy
            dragging = true
            this@AndroidNuxSegmentDialog.personMovedTheSheet()
            if (policy == NuxMachineSwipeWould.CLOSES) {
                callbacks.onSwipeBegan(segmentId)
            }
            updateDrag(dy)
        }

        private fun updateDrag(dy: Float) {
            currentDy = dy.coerceAtLeast(0f)
            translationY = when (activeDragSwipeDown) {
                NuxMachineSwipeWould.CLOSES -> currentDy
                NuxMachineSwipeWould.STAYS, NuxMachineSwipeWould.PRESSES -> currentDy * 0.15f
                null -> 0f
            }
        }

        /**
         * Settle `translationY` back to `0f` using an analytical underdamped/critically damped
         * spring preserving release velocity `v0` (replacing the legacy zero-velocity snap).
         */
        private fun areAnimatorsEnabled(): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                return ValueAnimator.areAnimatorsEnabled()
            }
            val scale = runCatching {
                Settings.Global.getFloat(
                    context.contentResolver,
                    Settings.Global.ANIMATOR_DURATION_SCALE,
                    1f,
                )
            }.getOrDefault(1f)
            return scale != 0f
        }

        private fun springBackToRest(startY: Float, velocityPxPerSec: Float) {
            cancelSettleAnimator()
            if (!areAnimatorsEnabled() || (abs(startY) < 0.5f && abs(velocityPxPerSec) < 1f)) {
                translationY = 0f
                return
            }
            val omega0 = sqrt(300.0)
            val zeta = 30.0 / (2.0 * omega0)
            val wd = omega0 * sqrt((1.0 - zeta * zeta).coerceAtLeast(1e-6))
            val x0 = startY.toDouble()
            val v0 = velocityPxPerSec.toDouble().coerceIn(-8000.0, 8000.0)
            val durationMs = 450L
            val animator = ValueAnimator.ofFloat(0f, durationMs / 1000f).apply {
                duration = durationMs
                interpolator = android.view.animation.LinearInterpolator()
                addUpdateListener { anim ->
                    val t = (anim.animatedValue as Float).toDouble()
                    val decay = exp(-zeta * omega0 * t)
                    val b = (v0 + zeta * omega0 * x0) / wd
                    val x = decay * (x0 * cos(wd * t) + b * sin(wd * t))
                    translationY = x.toFloat().coerceAtLeast(0f)
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        translationY = 0f
                        if (settleAnimator === animation) {
                            settleAnimator = null
                        }
                    }
                })
            }
            settleAnimator = animator
            animator.start()
        }

        private fun finishDrag(
            allowDismiss: Boolean,
            releaseVelocityPxPerSec: Float,
            immediateReset: Boolean = false,
        ) {
            val policy = activeDragSwipeDown
            val finalDy = currentDy
            val startY = translationY
            dragging = false
            activeDragSwipeDown = null
            currentDy = 0f
            recycleVelocityTracker()
            val density = resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
            val threshold = minOf(
                (height * 0.25f).takeIf { it > 0f } ?: (120f * density),
                120f * density,
            ).coerceAtLeast(touchSlop + 1f)
            val flickVelocityThreshold = 600f * density
            val minFlickDistance = (threshold * 0.5f).coerceAtLeast(touchSlop + 1f)
            val pastThreshold = allowDismiss &&
                (finalDy >= threshold || (finalDy >= minFlickDistance && releaseVelocityPxPerSec >= flickVelocityThreshold))
            when (policy) {
                NuxMachineSwipeWould.CLOSES -> {
                    if (pastThreshold) {
                        cancelSettleAnimator()
                        translationY = 0f
                        onUserDismissed(segmentId)
                        dismissProgrammatically()
                        callbacks.onSwipeEnded(segmentId, completed = true)
                    } else {
                        if (immediateReset) {
                            cancelSettleAnimator()
                            translationY = 0f
                        } else {
                            springBackToRest(startY, releaseVelocityPxPerSec)
                        }
                        callbacks.onSwipeEnded(segmentId, completed = false)
                    }
                }
                NuxMachineSwipeWould.STAYS, NuxMachineSwipeWould.PRESSES -> {
                    if (immediateReset) {
                        cancelSettleAnimator()
                        translationY = 0f
                    } else {
                        springBackToRest(startY, releaseVelocityPxPerSec * 0.15f)
                    }
                    if (pastThreshold) {
                        callbacks.onSwipeRefused(segmentId)
                    }
                }
                null -> translationY = 0f
            }
        }

        private fun canChildConsumeDownwardDrag(view: View, x: Float, y: Float): Boolean {
            if (view.visibility != View.VISIBLE) return false
            if (view is NuxMachineIslandsView) {
                return view.consumesDownwardDragAt(x, y)
            }
            if (view is EditText && view.isFocused) return true
            if ((view is SeekBar || view is Switch) && view.isEnabled) return true
            if (view is ViewGroup) {
                val scrolledX = x + view.scrollX
                val scrolledY = y + view.scrollY
                for (index in view.childCount - 1 downTo 0) {
                    val child = view.getChildAt(index)
                    if (child.visibility != View.VISIBLE) continue
                    val left = child.left + child.translationX
                    val top = child.top + child.translationY
                    val right = left + child.width
                    val bottomEdge = top + child.height
                    if (scrolledX >= left && scrolledX <= right &&
                        scrolledY >= top && scrolledY <= bottomEdge
                    ) {
                        if (canChildConsumeDownwardDrag(child, scrolledX - left, scrolledY - top)) {
                            return true
                        }
                    }
                }
            }
            return view !== this && view.canScrollVertically(-1)
        }
    }

    private val pageContainer = SheetDragContainer(hostActivity)
    internal var onVisibilityStateChanged: (() -> Unit)? = null
    internal var onWindowVisibilityStateChanged: ((Int) -> Unit)? = null
    private var backInvokedCallback: Any? = null
    private var measuredContentHeightPx: Int? = null
    private val typingHandler = Handler(Looper.getMainLooper())
    private var typingSpellActive: Boolean = false
    private var typingMovedByUser: Boolean = false
    private var typingRestoreRunnable: Runnable? = null

    internal val sheetContentContainer: ViewGroup
        get() = pageContainer

    internal val isRaisedForTyping: Boolean
        get() = isSheet && typingSpellActive && !typingMovedByUser

    internal var currentWindowHeightPx: Int? = null
        private set

    /**
     * Expands a bottom sheet to its tallest detent when a field begins editing,
     * remembering the resting detent for the whole typing spell so switching
     * between fields keeps the sheet raised. Covers do nothing.
     */
    fun raiseForTyping() {
        cancelTypingRestore()
        if (!isSheet) return
        if (!typingSpellActive) {
            typingSpellActive = true
            typingMovedByUser = false
        }
        if (typingMovedByUser) return
        applyWindowLayout()
    }

    /**
     * Schedules restoring the sheet to its resting detent on the next main-looper
     * turn once editing ends, unless another field starts typing or the user
     * manually dragged the sheet.
     */
    fun typingEnded() {
        if (!typingSpellActive) return
        cancelTypingRestore()
        val runnable = Runnable {
            typingRestoreRunnable = null
            restoreAfterTyping()
        }
        typingRestoreRunnable = runnable
        typingHandler.post(runnable)
    }

    /** Marks that the user dragged/moved the sheet during typing, suppressing automatic restore. */
    fun personMovedTheSheet() {
        if (typingSpellActive) {
            typingMovedByUser = true
        }
    }

    private fun restoreAfterTyping() {
        if (!typingSpellActive) return
        val moved = typingMovedByUser
        typingSpellActive = false
        typingMovedByUser = false
        if (!moved) {
            applyWindowLayout()
        }
    }

    private fun cancelTypingRestore() {
        typingRestoreRunnable?.let { typingHandler.removeCallbacks(it) }
        typingRestoreRunnable = null
    }

    val isModalInPresentation: Boolean
        get() = modalReasons.isNotEmpty()

    /** Whether this sheet rests at its measured content height (`NuxMachineDetent.FitContent`). */
    val fitsContent: Boolean
        get() = isSheet && bottom.detents.contains(NuxMachineDetent.FitContent)

    /**
     * Updates the measured content height (in px) for a fit-content sheet and
     * re-applies window layout when it changes.
     */
    fun updateMeasuredContentHeightPx(heightPx: Int?) {
        if (heightPx == null || heightPx <= 0 || heightPx == measuredContentHeightPx) return
        measuredContentHeightPx = heightPx
        if (fitsContent) {
            applyWindowLayout()
        }
    }

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(
            pageContainer,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        // Always route dismissal attempts explicitly through onBackPressed / OnBackInvokedCallback /
        // drag-to-dismiss / scrim tap rather than Dialog's built-in cancel path.
        setCancelable(false)
        setCanceledOnTouchOutside(false)

        syncPageContainer()
        recomputeModalReasons()
        if (legacyNavBarScrim != null) {
            pageContainer.setOnApplyWindowInsetsListener { v, insets ->
                // On API 23-25, DecorView.updateColorViews() calls consumeStableInsets()
                // before child dispatch; read the unconsumed stable insets from the
                // attached window's rootWindowInsets (falling back to dispatched insets).
                val source = window?.decorView?.rootWindowInsets ?: insets
                @Suppress("DEPRECATION")
                val edge = when {
                    source.stableInsetBottom > 0 -> Gravity.BOTTOM to source.stableInsetBottom
                    source.stableInsetRight > 0 -> Gravity.RIGHT to source.stableInsetRight
                    source.stableInsetLeft > 0 -> Gravity.LEFT to source.stableInsetLeft
                    else -> Gravity.BOTTOM to 0
                }
                val gravity = edge.first
                val thickness = edge.second
                if (gravity != legacyNavBarEdgeGravity || thickness != legacyNavBarThicknessPx) {
                    legacyNavBarEdgeGravity = gravity
                    legacyNavBarThicknessPx = thickness
                    updateLegacyNavBarScrimLayout()
                }
                v.onApplyWindowInsets(insets)
            }
        }
    }

    private fun updateLegacyNavBarScrimLayout() {
        val scrim = legacyNavBarScrim ?: return
        val isVerticalEdge = legacyNavBarEdgeGravity == Gravity.RIGHT || legacyNavBarEdgeGravity == Gravity.LEFT
        val width = if (isVerticalEdge) legacyNavBarThicknessPx else FrameLayout.LayoutParams.MATCH_PARENT
        val height = if (isVerticalEdge) FrameLayout.LayoutParams.MATCH_PARENT else legacyNavBarThicknessPx
        val lp = (scrim.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(width, height, legacyNavBarEdgeGravity)
        if (lp.width != width || lp.height != height || lp.gravity != legacyNavBarEdgeGravity) {
            lp.width = width
            lp.height = height
            lp.gravity = legacyNavBarEdgeGravity
            scrim.layoutParams = lp
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        handleBackPress()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (isSheet && event.action == MotionEvent.ACTION_UP) {
            val decor = window?.decorView
            if (decor != null &&
                (event.x < 0f || event.y < 0f || event.x > decor.width.toFloat() || event.y > decor.height.toFloat())
            ) {
                handleSheetDismissAttempt()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onStart() {
        super.onStart()
        applyWindowLayout()
        syncSystemBars()
        registerBackInvokedCallback()
    }

    override fun onStop() {
        unregisterBackInvokedCallback()
        super.onStop()
    }

    private fun registerBackInvokedCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || backInvokedCallback != null) return
        backInvokedCallback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Api34BackRegistration.register(
                dialog = this,
                onStarted = {
                    pageContainer.translationX = 0f
                },
                onProgressed = { progress ->
                    val clamped = progress.coerceIn(0f, 1f)
                    val travel = (pageContainer.width.toFloat()).takeIf { it > 0f } ?: 300f
                    pageContainer.translationX = clamped * travel * 0.15f
                    pageContainer.alpha = 1f - clamped * 0.12f
                },
                onInvoked = {
                    pageContainer.translationX = 0f
                    pageContainer.alpha = 1f
                    handleBackPress()
                },
                onCancelled = {
                    pageContainer.translationX = 0f
                    pageContainer.alpha = 1f
                },
            )
        } else {
            Api33BackRegistration.register(this) { handleBackPress() }
        }
    }

    private fun unregisterBackInvokedCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val callback = backInvokedCallback ?: return
        backInvokedCallback = null
        Api33BackRegistration.unregister(this, callback)
    }

    @SuppressLint("NewApi")
    private object Api34BackRegistration {
        fun register(
            dialog: Dialog,
            onStarted: () -> Unit,
            onProgressed: (Float) -> Unit,
            onInvoked: () -> Unit,
            onCancelled: () -> Unit,
        ): Any? {
            val callback = object : OnBackAnimationCallback {
                override fun onBackStarted(backEvent: BackEvent) {
                    onStarted()
                }

                override fun onBackProgressed(backEvent: BackEvent) {
                    onProgressed(backEvent.progress)
                }

                override fun onBackInvoked() {
                    onInvoked()
                }

                override fun onBackCancelled() {
                    onCancelled()
                }
            }
            return runCatching {
                dialog.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    callback,
                )
                callback
            }.getOrNull()
        }
    }

    @SuppressLint("NewApi")
    private object Api33BackRegistration {
        fun register(dialog: Dialog, onBack: () -> Unit): Any? {
            val callback = OnBackInvokedCallback { onBack() }
            return runCatching {
                dialog.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    callback,
                )
                callback
            }.getOrNull()
        }

        fun unregister(dialog: Dialog, callback: Any) {
            val typed = callback as? OnBackInvokedCallback ?: return
            runCatching {
                dialog.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(typed)
            }
        }
    }

    fun follow(presented: NuxMachinePresented) {
        if (presented.shown != bottom.shown) return
        bottom = presented
        recomputeModalReasons()
        applyWindowLayout()
        syncSystemBars()
    }

    fun setPages(nextPages: List<AndroidNuxPageView>) {
        if (nextPages.isEmpty()) return
        bottom = nextPages.first().presented
        _pages.clear()
        _pages.addAll(nextPages)
        syncPageContainer()
        recomputeModalReasons()
        applyWindowLayout()
        syncSystemBars()
    }

    fun updateAssets(assets: NuxMachineAssets) {
        for (page in _pages) {
            page.applyAssets(assets)
        }
        recomputeModalReasons()
        syncSystemBars()
    }

    /**
     * Applies the top page's active system bars to this dialog's [Window], or restores
     * baseline when authored system bars are absent (loading/recovery shell or older runtime).
     * When [sheetVisibilityOverride] is non-null on an underlying fullscreen cover dialog,
     * coordinates status/navigation bar visibility so a sheet above can reveal hidden bars.
     */
    fun syncSystemBars(sheetVisibilityOverride: NuxMachineSystemBars? = null) {
        val win = window ?: return
        val rawBars = _pages.lastOrNull()?.activeWindowSystemBars
        if (rawBars == null) {
            legacyNavBarScrim?.visibility = View.GONE
            val baseline = dialogSystemBarsBaseline ?: return
            dialogSystemBarsBaseline = null
            AndroidSystemBarsController.restoreModalEdgeToEdge(win, baseline)
            AndroidSystemBarsController.restore(win, baseline)
            return
        }
        val effectiveBars = if (!isSheet && sheetVisibilityOverride != null) {
            rawBars.copy(
                statusVisible = true,
                homeAutoHide = sheetVisibilityOverride.homeAutoHide,
            )
        } else {
            rawBars
        }
        if (dialogSystemBarsBaseline == null) {
            dialogSystemBarsBaseline = AndroidSystemBarsController.capture(win)
        }
        AndroidSystemBarsController.applyModalEdgeToEdge(win, effectiveBars, isSheet = isSheet)
        AndroidSystemBarsController.apply(win, effectiveBars, isSheet = isSheet)
        if (legacyNavBarScrim != null) {
            val needsScrim = !effectiveBars.homeLightInk && !effectiveBars.homeAutoHide
            if (needsScrim) {
                val rootInsets = win.decorView.rootWindowInsets
                if (rootInsets != null) {
                    @Suppress("DEPRECATION")
                    val edge = when {
                        rootInsets.stableInsetBottom > 0 -> Gravity.BOTTOM to rootInsets.stableInsetBottom
                        rootInsets.stableInsetRight > 0 -> Gravity.RIGHT to rootInsets.stableInsetRight
                        rootInsets.stableInsetLeft > 0 -> Gravity.LEFT to rootInsets.stableInsetLeft
                        else -> Gravity.BOTTOM to 0
                    }
                    legacyNavBarEdgeGravity = edge.first
                    legacyNavBarThicknessPx = edge.second
                }
                updateLegacyNavBarScrimLayout()
                legacyNavBarScrim.visibility = View.VISIBLE
            } else {
                legacyNavBarScrim.visibility = View.GONE
            }
        }
    }

    /** Handles a user attempting to swipe/dismiss a sheet (scrim tap, drag, or Back on bottom sheet page). */
    fun handleSheetDismissAttempt() {
        if (!isSheet) return
        if (NuxMachineModalReason.LOADING in modalReasons) return
        when (bottom.swipeDown) {
            NuxMachineSwipeWould.CLOSES -> {
                callbacks.onSwipeBegan(segmentId)
                onUserDismissed(segmentId)
                dismissProgrammatically()
                callbacks.onSwipeEnded(segmentId, completed = true)
            }
            NuxMachineSwipeWould.STAYS,
            NuxMachineSwipeWould.PRESSES,
            -> callbacks.onSwipeRefused(segmentId)
            null -> Unit
        }
    }

    /** Handles Android Back press / predictive back for pushed pages or sheet dismissal. */
    fun handleBackPress() {
        val top = _pages.lastOrNull() ?: return
        if (_pages.size > 1) {
            when (top.swipeBack) {
                NuxMachineSwipeWould.CLOSES -> {
                    val popped = top.shown
                    callbacks.onEdgeSwipeBegan(popped)
                    _pages.removeAt(_pages.lastIndex)
                    syncPageContainer()
                    recomputeModalReasons()
                    syncSystemBars()
                    onUserPopped()
                    callbacks.onEdgeSwipeEnded(popped, completed = true)
                }
                NuxMachineSwipeWould.STAYS,
                NuxMachineSwipeWould.PRESSES,
                -> callbacks.onEdgeSwipeRefused(top.shown)
                null -> Unit
            }
            return
        }
        if (isSheet) {
            handleSheetDismissAttempt()
        }
    }

    fun dismissProgrammatically() {
        cancelTypingRestore()
        typingSpellActive = false
        typingMovedByUser = false
        unregisterBackInvokedCallback()
        if (isShowing) {
            runCatching { dismiss() }
        }
    }

    private fun syncPageContainer() {
        pageContainer.removeAllViews()
        for (index in _pages.indices) {
            val page = _pages[index]
            (page.parent as? ViewGroup)?.removeView(page)
            page.visibility = if (index == _pages.lastIndex) View.VISIBLE else View.GONE
            page.onEditingChanged = { began ->
                if (began) raiseForTyping() else typingEnded()
            }
            pageContainer.addView(
                page,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        legacyNavBarScrim?.let { scrim ->
            (scrim.parent as? ViewGroup)?.removeView(scrim)
            pageContainer.addView(
                scrim,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    legacyNavBarThicknessPx,
                    legacyNavBarEdgeGravity,
                ),
            )
            updateLegacyNavBarScrimLayout()
        }
    }

    private fun recomputeModalReasons() {
        modalReasons.clear()
        if (!isSheet) {
            modalReasons.add(NuxMachineModalReason.COVER)
        } else if (bottom.swipeDown != NuxMachineSwipeWould.CLOSES) {
            modalReasons.add(NuxMachineModalReason.SWIPE_HELD)
        }
        if (_pages.any { it.assets != NuxMachineAssets.Ready }) {
            modalReasons.add(NuxMachineModalReason.LOADING)
        }
        if (!isSheet || NuxMachineModalReason.LOADING in modalReasons) {
            pageContainer.cancelActiveDrag()
        }
    }

    private fun applyWindowLayout() {
        val win = window ?: return
        win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        val softInputMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        win.setSoftInputMode(softInputMode)
        val metrics = hostActivity.resources.displayMetrics
        val maxHeightPx = metrics.heightPixels.coerceAtLeast(1)
        if (isSheet) {
            val targetHeight = if (isRaisedForTyping) {
                resolveTallestDetentHeightPx(
                    detents = bottom.detents,
                    maxSheetHeightPx = maxHeightPx,
                    density = metrics.density,
                    contentHeightPx = measuredContentHeightPx,
                )
            } else {
                resolveDetentHeightPx(
                    detents = bottom.detents,
                    maxSheetHeightPx = maxHeightPx,
                    density = metrics.density,
                    contentHeightPx = measuredContentHeightPx,
                )
            }
            currentWindowHeightPx = targetHeight
            win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, targetHeight)
            win.setGravity(Gravity.BOTTOM)
            win.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            win.setDimAmount(0.4f)
        } else {
            currentWindowHeightPx = ViewGroup.LayoutParams.MATCH_PARENT
            win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            win.setGravity(Gravity.FILL)
            win.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
    }

    companion object {
        internal const val LIFT_STILL_MS = 40L

        /**
         * Resolves the resting height (in px) for a sheet's [detents] list,
         * clamped to `[1, maxSheetHeightPx]`, defaulting to full sheet height
         * when no detents are specified.
         */
        fun resolveDetentHeightPx(
            detents: List<NuxMachineDetent>,
            maxSheetHeightPx: Int,
            density: Float,
            contentHeightPx: Int? = null,
        ): Int {
            val safeMax = maxSheetHeightPx.coerceAtLeast(1)
            val first = detents.firstOrNull() ?: return safeMax
            return resolveSingleDetentHeightPx(first, safeMax, density, contentHeightPx)
        }

        /**
         * Resolves the tallest detent height (in px) for a sheet raised during typing,
         * clamped to `[1, maxSheetHeightPx]`, defaulting to full sheet height when no
         * detents are specified.
         */
        fun resolveTallestDetentHeightPx(
            detents: List<NuxMachineDetent>,
            maxSheetHeightPx: Int,
            density: Float,
            contentHeightPx: Int? = null,
        ): Int {
            val safeMax = maxSheetHeightPx.coerceAtLeast(1)
            if (detents.isEmpty()) return safeMax
            return detents.maxOf { detent ->
                resolveSingleDetentHeightPx(detent, safeMax, density, contentHeightPx)
            }
        }

        private fun resolveSingleDetentHeightPx(
            detent: NuxMachineDetent,
            safeMax: Int,
            density: Float,
            contentHeightPx: Int?,
        ): Int {
            val safeDensity = if (density.isFinite() && density > 0f) density else 1f
            val rawPx = when (detent) {
                NuxMachineDetent.Medium -> (safeMax * 0.5).roundToInt()
                NuxMachineDetent.Large -> safeMax
                is NuxMachineDetent.Fraction -> {
                    val f = if (detent.value.isFinite()) detent.value.coerceIn(0.0, 1.0) else 1.0
                    (safeMax * f).roundToInt()
                }
                is NuxMachineDetent.Points -> {
                    val pts = if (detent.value.isFinite()) detent.value.coerceAtLeast(0.0) else 0.0
                    (pts * safeDensity).roundToInt()
                }
                NuxMachineDetent.FitContent -> {
                    val measured = contentHeightPx
                    if (measured != null && measured > 0) minOf(measured, safeMax) else safeMax
                }
            }
            return rawPx.coerceIn(1, safeMax)
        }
    }
}

/**
 * Concrete Android [NuxMachineSegmentHost] presenting segments as stacked
 * [AndroidNuxSegmentDialog] windows over a host [Activity] and/or inline inside
 * a host [FrameLayout] container, managing per-page views, loading/recovery
 * overlays, configuration/lifecycle observation, and screen place reporting.
 */
internal class AndroidNuxSegmentHost(
    activity: Activity?,
    colorSchemeMode: NuxMachineColorSchemeMode = NuxMachineColorSchemeMode.SYSTEM,
    private val reducesMotion: Boolean? = null,
    private val recoveryAffordanceDelayMillis: Long = AndroidNuxPageView.DEFAULT_RECOVERY_DELAY_MILLIS,
    private val pageContentFactory: (Context, NuxMachinePresented) -> View? = { _, _ -> null },
    private val onRequestFrame: () -> Unit = {},
    inlineContainer: FrameLayout? = null,
    private val presentationMode: NuxMachinePresentationMode = NuxMachinePresentationMode.NATIVE_MODALS,
    hostContext: Context = activity ?: inlineContainer?.context
        ?: error("AndroidNuxSegmentHost requires an Activity, inlineContainer, or hostContext"),
    private val onShimmerDrawn: (() -> Unit)? = null,
) : NuxMachineSegmentHost {

    private class SettlementObservableFrameLayout(
        context: Context,
        private val onVisibilityStateChanged: () -> Unit,
        private val onWindowVisibilityStateChanged: (Int) -> Unit,
    ) : FrameLayout(context) {
        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            onVisibilityStateChanged()
        }

        override fun onWindowVisibilityChanged(visibility: Int) {
            super.onWindowVisibilityChanged(visibility)
            onWindowVisibilityStateChanged(visibility)
        }
    }

    private class SegmentSettlementWindowObserver(
        private val isHostAlive: () -> Boolean,
        private val onReady: () -> Unit,
    ) {
        private var observedView: View? = null
        private var observedWindowVisibility: Int? = null
        private var drawObserver: ViewTreeObserver? = null
        private var pendingDrawListener: ViewTreeObserver.OnDrawListener? = null
        private var pendingPostDrawRunnable: Runnable? = null
        private var disposed: Boolean = false
        private var ready: Boolean = false

        val isSettledInWindow: Boolean
            get() {
                val view = observedView ?: return false
                return !disposed && ready && isHostAlive() && isVisiblyPresented(view)
            }

        private val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                if (disposed || v !== observedView) return
                onVisibilityStateChanged()
            }

            override fun onViewDetachedFromWindow(v: View) {
                if (v !== observedView) return
                observedWindowVisibility = null
                cancelPendingDrawReadiness(v)
                ready = false
            }
        }

        fun attachTo(view: View?) {
            if (disposed || view == null) return
            if (observedView !== view) {
                detachFromObservedView()
                observedView = view
                view.addOnAttachStateChangeListener(attachListener)
            }
            resetAndScheduleReadiness()
        }

        fun onWindowVisibilityChanged(visibility: Int) {
            observedWindowVisibility = visibility
            onVisibilityStateChanged()
        }

        fun onVisibilityStateChanged() {
            val view = observedView ?: return
            if (disposed) return
            if (!isHostAlive() || !isVisiblyPresented(view)) {
                cancelPendingDrawReadiness(view)
                ready = false
                return
            }
            if (ready || pendingDrawListener != null || pendingPostDrawRunnable != null) {
                return
            }
            scheduleDrawReadiness(view)
        }

        fun resetAndScheduleReadiness() {
            val view = observedView ?: return
            if (disposed) return
            cancelPendingDrawReadiness(view)
            ready = false
            if (isHostAlive() && isVisiblyPresented(view)) {
                scheduleDrawReadiness(view)
            }
        }

        fun dispose() {
            if (disposed) return
            disposed = true
            ready = false
            observedWindowVisibility = null
            detachFromObservedView()
        }

        private fun isVisiblyPresented(view: View): Boolean {
            if (!view.isAttachedToWindow || !view.isShown) return false
            if (view.windowVisibility != View.VISIBLE) return false
            val reportedWindowVis = observedWindowVisibility
            return reportedWindowVis == null || reportedWindowVis == View.VISIBLE
        }

        private fun scheduleDrawReadiness(view: View) {
            cancelPendingDrawReadiness(view)
            val vto = view.viewTreeObserver
            if (vto.isAlive) {
                var drawFired = false
                lateinit var listener: ViewTreeObserver.OnDrawListener
                listener = ViewTreeObserver.OnDrawListener {
                    if (drawFired) return@OnDrawListener
                    drawFired = true
                    // Android forbids calling removeOnDrawListener synchronously inside onDraw;
                    // detach the listener and finalize readiness on the post-draw UI turn.
                    schedulePostDrawReady(view, listenerToRemove = listener)
                }
                drawObserver = vto
                pendingDrawListener = listener
                vto.addOnDrawListener(listener)
                view.requestLayout()
                view.invalidate()
            } else {
                schedulePostDrawReady(view, listenerToRemove = null)
            }
        }

        private fun schedulePostDrawReady(
            view: View,
            listenerToRemove: ViewTreeObserver.OnDrawListener?,
        ) {
            cancelPendingPostDraw(view)
            val runnable = Runnable {
                pendingPostDrawRunnable = null
                listenerToRemove?.let { removeDrawListener(view, it) }
                if (disposed || view !== observedView || !isHostAlive() || !isVisiblyPresented(view)) {
                    return@Runnable
                }
                ready = true
                onReady()
            }
            pendingPostDrawRunnable = runnable
            view.post(runnable)
        }

        private fun removeDrawListener(view: View, listener: ViewTreeObserver.OnDrawListener) {
            val recordedVto = drawObserver
            if (recordedVto != null && recordedVto.isAlive) {
                recordedVto.removeOnDrawListener(listener)
            }
            val currentVto = view.viewTreeObserver
            if (currentVto.isAlive) {
                currentVto.removeOnDrawListener(listener)
            }
            if (pendingDrawListener === listener) {
                pendingDrawListener = null
                drawObserver = null
            }
        }

        private fun cancelPendingPostDraw(view: View) {
            pendingPostDrawRunnable?.let { view.removeCallbacks(it) }
            pendingPostDrawRunnable = null
        }

        private fun cancelPendingDrawReadiness(view: View) {
            pendingDrawListener?.let { removeDrawListener(view, it) }
            cancelPendingPostDraw(view)
        }

        private fun detachFromObservedView() {
            val previous = observedView ?: return
            cancelPendingDrawReadiness(previous)
            previous.removeOnAttachStateChangeListener(attachListener)
            observedView = null
        }
    }

    private sealed interface SegmentSlot {
        val segmentId: NuxMachineShown
        val pages: List<AndroidNuxPageView>
        val isInline: Boolean
        val isSettledInWindow: Boolean

        fun follow(presented: NuxMachinePresented)
        fun setPages(nextPages: List<AndroidNuxPageView>)
        fun updateAssets(assets: NuxMachineAssets)
        fun syncSystemBars(sheetVisibilityOverride: NuxMachineSystemBars? = null) {}
        fun updateMeasuredContentHeightPx(heightPx: Int?) {}
        fun updateContainerHeightPx(containerHeightPx: Int) {}
        fun handleBackPress(): Boolean
        fun dismissProgrammatically()
    }

    private class DialogSegmentSlot(
        val dialog: AndroidNuxSegmentDialog,
        private val onWindowReady: () -> Unit,
    ) : SegmentSlot {
        private val settlementObserver = SegmentSettlementWindowObserver(
            isHostAlive = { dialog.isShowing },
            onReady = onWindowReady,
        )

        override val segmentId: NuxMachineShown
            get() = dialog.segmentId
        override val pages: List<AndroidNuxPageView>
            get() = dialog.pages
        override val isInline: Boolean = false
        override val isSettledInWindow: Boolean
            get() = settlementObserver.isSettledInWindow

        fun observeWindowAttachment() {
            dialog.onVisibilityStateChanged = { settlementObserver.onVisibilityStateChanged() }
            dialog.onWindowVisibilityStateChanged = { vis -> settlementObserver.onWindowVisibilityChanged(vis) }
            settlementObserver.attachTo(dialog.sheetContentContainer)
        }

        fun onVisibilityStateChanged() {
            settlementObserver.onVisibilityStateChanged()
        }

        override fun follow(presented: NuxMachinePresented) = dialog.follow(presented)
        override fun setPages(nextPages: List<AndroidNuxPageView>) {
            val previousIds = dialog.pages.mapTo(HashSet()) { it.shown }
            val hasNewPage = nextPages.any { it.shown !in previousIds }
            dialog.setPages(nextPages)
            if (hasNewPage) {
                settlementObserver.resetAndScheduleReadiness()
            }
        }
        override fun updateAssets(assets: NuxMachineAssets) = dialog.updateAssets(assets)
        override fun syncSystemBars(sheetVisibilityOverride: NuxMachineSystemBars?) =
            dialog.syncSystemBars(sheetVisibilityOverride)
        override fun updateMeasuredContentHeightPx(heightPx: Int?) = dialog.updateMeasuredContentHeightPx(heightPx)
        override fun handleBackPress(): Boolean {
            dialog.handleBackPress()
            return true
        }
        override fun dismissProgrammatically() {
            dialog.onVisibilityStateChanged = null
            dialog.onWindowVisibilityStateChanged = null
            settlementObserver.dispose()
            dialog.dismissProgrammatically()
        }
    }

    private class InlineSegmentSlot(
        private val parentContainer: FrameLayout,
        pageContext: Context,
        override val segmentId: NuxMachineShown,
        private val isChildOverlay: Boolean,
        initialPages: List<AndroidNuxPageView>,
        private val callbacks: AndroidNuxSegmentCallbacks,
        private val onUserDismissed: (NuxMachineShown) -> Unit,
        private val onUserPopped: () -> Unit,
        onWindowReady: () -> Unit,
    ) : SegmentSlot {
        var bottom: NuxMachinePresented = initialPages.first().presented
            private set

        private val isChildSheet: Boolean = isChildOverlay && bottom.presentation == NuxMachinePresentation.SHEET
        private val _pages = initialPages.toMutableList()
        private var measuredContentHeightPx: Int? = null
        private var loadingHeld: Boolean = false

        override val pages: List<AndroidNuxPageView>
            get() = _pages.toList()
        override val isInline: Boolean = true

        private val pageHost: FrameLayout
        private val settlementObserver: SegmentSettlementWindowObserver = SegmentSettlementWindowObserver(
            isHostAlive = { rootView.parent != null },
            onReady = onWindowReady,
        )
        val rootView: FrameLayout = SettlementObservableFrameLayout(
            context = pageContext,
            onVisibilityStateChanged = { settlementObserver.onVisibilityStateChanged() },
            onWindowVisibilityStateChanged = { vis -> settlementObserver.onWindowVisibilityChanged(vis) },
        )

        override val isSettledInWindow: Boolean
            get() = settlementObserver.isSettledInWindow

        init {
            if (isChildSheet) {
                rootView.setBackgroundColor(0x66000000)
                rootView.isClickable = true
                rootView.setOnClickListener { handleSheetDismissAttempt() }
                pageHost = FrameLayout(pageContext).apply {
                    isClickable = true
                }
                rootView.addView(
                    pageHost,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        resolveInlineSheetHeightPx(parentContainer.height),
                        Gravity.BOTTOM,
                    ),
                )
            } else {
                if (isChildOverlay) {
                    rootView.isClickable = true
                }
                pageHost = rootView
            }
            syncPageContainer()
            recomputeLoading()
            settlementObserver.attachTo(rootView)
            parentContainer.addView(
                rootView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            settlementObserver.onVisibilityStateChanged()
        }

        override fun follow(presented: NuxMachinePresented) {
            if (presented.shown != bottom.shown) return
            bottom = presented
            applyInlineSheetLayout(parentContainer.height)
        }

        override fun setPages(nextPages: List<AndroidNuxPageView>) {
            if (nextPages.isEmpty()) return
            val previousIds = _pages.mapTo(HashSet()) { it.shown }
            val hasNewPage = nextPages.any { it.shown !in previousIds }
            bottom = nextPages.first().presented
            _pages.clear()
            _pages.addAll(nextPages)
            syncPageContainer()
            recomputeLoading()
            applyInlineSheetLayout(parentContainer.height)
            if (hasNewPage) {
                settlementObserver.resetAndScheduleReadiness()
            }
        }

        override fun updateAssets(assets: NuxMachineAssets) {
            for (page in _pages) {
                page.applyAssets(assets)
            }
            recomputeLoading()
        }

        override fun updateMeasuredContentHeightPx(heightPx: Int?) {
            if (heightPx == null || heightPx <= 0 || heightPx == measuredContentHeightPx) return
            measuredContentHeightPx = heightPx
            if (isChildSheet && bottom.detents.contains(NuxMachineDetent.FitContent)) {
                applyInlineSheetLayout(parentContainer.height)
            }
        }

        override fun updateContainerHeightPx(containerHeightPx: Int) {
            if (isChildSheet) {
                applyInlineSheetLayout(containerHeightPx)
            }
        }

        override fun handleBackPress(): Boolean {
            val top = _pages.lastOrNull() ?: return false
            if (_pages.size > 1) {
                return when (top.swipeBack) {
                    NuxMachineSwipeWould.CLOSES -> {
                        val popped = top.shown
                        callbacks.onEdgeSwipeBegan(popped)
                        _pages.removeAt(_pages.lastIndex)
                        syncPageContainer()
                        recomputeLoading()
                        onUserPopped()
                        callbacks.onEdgeSwipeEnded(popped, completed = true)
                        true
                    }
                    NuxMachineSwipeWould.STAYS,
                    NuxMachineSwipeWould.PRESSES,
                    -> {
                        callbacks.onEdgeSwipeRefused(top.shown)
                        true
                    }
                    null -> false
                }
            }
            if (isChildSheet) {
                return handleSheetDismissAttempt()
            }
            // A child modal cover blocks back pass-through; a root embedded page
            // lets the host Activity/Fragment handle Back navigation normally.
            return isChildOverlay
        }

        fun handleSheetDismissAttempt(): Boolean {
            if (!isChildSheet) return false
            if (loadingHeld) return true
            return when (bottom.swipeDown) {
                NuxMachineSwipeWould.CLOSES -> {
                    callbacks.onSwipeBegan(segmentId)
                    onUserDismissed(segmentId)
                    dismissProgrammatically()
                    callbacks.onSwipeEnded(segmentId, completed = true)
                    true
                }
                NuxMachineSwipeWould.STAYS,
                NuxMachineSwipeWould.PRESSES,
                -> {
                    callbacks.onSwipeRefused(segmentId)
                    true
                }
                null -> false
            }
        }

        override fun dismissProgrammatically() {
            settlementObserver.dispose()
            pageHost.removeAllViews()
            (rootView.parent as? ViewGroup)?.removeView(rootView)
        }

        private fun syncPageContainer() {
            pageHost.removeAllViews()
            for (index in _pages.indices) {
                val page = _pages[index]
                (page.parent as? ViewGroup)?.removeView(page)
                page.visibility = if (index == _pages.lastIndex) View.VISIBLE else View.GONE
                page.onEditingChanged = null
                pageHost.addView(
                    page,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT,
                    ),
                )
            }
        }

        private fun recomputeLoading() {
            loadingHeld = _pages.any { it.assets != NuxMachineAssets.Ready }
        }

        private fun resolveInlineSheetHeightPx(containerHeightPx: Int): Int {
            val metrics = parentContainer.resources.displayMetrics
            val maxHeightPx = if (containerHeightPx > 0) containerHeightPx else metrics.heightPixels.coerceAtLeast(1)
            return AndroidNuxSegmentDialog.resolveDetentHeightPx(
                detents = bottom.detents,
                maxSheetHeightPx = maxHeightPx,
                density = metrics.density,
                contentHeightPx = measuredContentHeightPx,
            )
        }

        private fun applyInlineSheetLayout(containerHeightPx: Int) {
            if (!isChildSheet) return
            val lp = pageHost.layoutParams as? FrameLayout.LayoutParams ?: return
            val targetHeight = resolveInlineSheetHeightPx(containerHeightPx)
            if (lp.height != targetHeight) {
                lp.height = targetHeight
                pageHost.layoutParams = lp
            }
        }
    }

    private var activityRef: Activity? = activity
    private val app: Application? = (activity?.application ?: hostContext.applicationContext as? Application)
    private val appContext: Context = hostContext.applicationContext ?: hostContext
    private var pageContextRef: Context? = activity ?: inlineContainer?.context ?: hostContext
    private var inlineContainerRef: FrameLayout? = inlineContainer
    @Volatile
    private var currentColorSchemeMode: NuxMachineColorSchemeMode = colorSchemeMode
    private var callbacks: AndroidNuxSegmentCallbacks = NoOpCallbacks
    private val segments = LinkedHashMap<NuxMachineShown, SegmentSlot>()
    private val pages = LinkedHashMap<NuxMachineShown, AndroidNuxPageView>()
    private var currentAssets: NuxMachineAssets = NuxMachineAssets.Ready
    private var released = false

    private var lastInlineWindowX: Int = Int.MIN_VALUE
    private var lastInlineWindowY: Int = Int.MIN_VALUE
    private var scrollListenerRegistered: Boolean = false

    private val inlineScrollChangedListener = ViewTreeObserver.OnScrollChangedListener {
        if (released) return@OnScrollChangedListener
        val container = inlineContainerRef ?: return@OnScrollChangedListener
        val loc = IntArray(2)
        container.getLocationInWindow(loc)
        if (loc[0] != lastInlineWindowX || loc[1] != lastInlineWindowY) {
            lastInlineWindowX = loc[0]
            lastInlineWindowY = loc[1]
            onRequestFrame()
        }
    }

    private val inlineLayoutChangeListener = View.OnLayoutChangeListener { view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
        if (released) return@OnLayoutChangeListener
        val newW = right - left
        val newH = bottom - top
        val oldW = oldRight - oldLeft
        val oldH = oldBottom - oldTop
        val loc = IntArray(2)
        view.getLocationInWindow(loc)
        val windowMoved = loc[0] != lastInlineWindowX || loc[1] != lastInlineWindowY
        lastInlineWindowX = loc[0]
        lastInlineWindowY = loc[1]
        val boundsChanged = windowMoved || left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom
        if (newW != oldW || newH != oldH) {
            for (slot in segments.values) {
                slot.updateContainerHeightPx(newH)
            }
        }
        if (boundsChanged) {
            onRequestFrame()
        }
    }

    private val componentCallbacks = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            if (!released) callbacks.onEnvironmentChanged()
        }

        @Deprecated("Deprecated in Java")
        override fun onLowMemory() = Unit
    }

    private val activityLifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(a: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(a: Activity) = Unit
        override fun onActivityResumed(a: Activity) = Unit
        override fun onActivityPaused(a: Activity) = Unit
        override fun onActivityStopped(a: Activity) = Unit
        override fun onActivitySaveInstanceState(a: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(a: Activity) {
            if (a === activityRef) {
                handleHostActivityDestroyed(isChangingConfigurations = a.isChangingConfigurations)
            }
        }
    }

    private var observersRegistered = false
    private var inlineWindowClaimed: Window? = null

    internal val hasRegisteredObservers: Boolean
        get() = observersRegistered

    internal val retainsHostActivity: Boolean
        get() = activityRef != null

    init {
        registerObservers()
        inlineContainerRef?.let { container ->
            container.addOnLayoutChangeListener(inlineLayoutChangeListener)
            val vto = container.viewTreeObserver
            if (vto.isAlive) {
                vto.addOnScrollChangedListener(inlineScrollChangedListener)
                scrollListenerRegistered = true
            }
        }
    }

    /** Updates the active color scheme override and requests an environment sync if changed. */
    fun setColorSchemeMode(mode: NuxMachineColorSchemeMode) {
        if (currentColorSchemeMode == mode) return
        currentColorSchemeMode = mode
        if (!released) {
            callbacks.onEnvironmentChanged()
        }
    }

    /** Forwards an Android Back press to the topmost active segment, returning `true` if handled. */
    fun handleBackPress(): Boolean {
        if (released) return false
        val top = segments.values.lastOrNull() ?: return false
        return top.handleBackPress()
    }

    /** Connects this host's gesture, recovery, and environment callbacks to [presenter]. */
    fun attach(presenter: NuxMachineSheetPresenter) {
        callbacks = object : AndroidNuxSegmentCallbacks {
            override fun onSwipeBegan(segmentId: NuxMachineShown) = presenter.onSwipeBegan(segmentId)
            override fun onSwipeEnded(segmentId: NuxMachineShown, completed: Boolean) =
                presenter.onSwipeEnded(segmentId, completed)
            override fun onSwipeRefused(segmentId: NuxMachineShown) = presenter.onSwipeRefused(segmentId)
            override fun onEdgeSwipeBegan(page: NuxMachineShown) = presenter.onEdgeSwipeBegan(page)
            override fun onEdgeSwipeEnded(page: NuxMachineShown, completed: Boolean) =
                presenter.onEdgeSwipeEnded(page, completed)
            override fun onEdgeSwipeRefused(page: NuxMachineShown) = presenter.onEdgeSwipeRefused(page)
            override fun onRefreshTapped() = presenter.onRefreshTapped()
            override fun onExitTapped() = presenter.onExitTapped()
            override fun onEnvironmentChanged() = presenter.onEnvironmentChanged()
            override fun onSegmentWindowAttached() = presenter.onSegmentWindowAttached()
            override fun onHostDestroyed() = presenter.onHostDestroyed()
            override fun onIslandControl(
                shown: NuxMachineShown,
                field: NuxieSceneObject,
                control: NuxMachineControl,
                onDone: () -> Unit,
            ) = presenter.onIslandControl(shown, field, control, onDone)
            override fun onDrawnFieldEdits(
                pageShown: NuxMachineShown,
                edits: List<NuxiePlayerTextEdit>,
                submitEnter: Boolean,
                onDone: () -> Unit,
            ) = presenter.onDrawnFieldEdits(pageShown, edits, submitEnter, onDone)
            override fun onIslandNaturalSize(
                pageShown: NuxMachineShown,
                box: NuxieSceneObject,
                widthDp: Float?,
                heightDp: Float?,
            ) = presenter.onIslandNaturalSize(pageShown, box, widthDp, heightDp)
            override fun onDrawnFieldOffsetAt(
                pageShown: NuxMachineShown,
                field: NuxieSceneObject,
                worldX: Float,
                worldY: Float,
            ): Int? = presenter.drawnFieldOffsetAt(pageShown, field, worldX, worldY)
            override fun onDrawnFieldOffsetAtAsync(
                pageShown: NuxMachineShown,
                field: NuxieSceneObject,
                worldX: Float,
                worldY: Float,
                onResult: (Int?) -> Unit,
            ) = presenter.resolveDrawnFieldOffsetAt(pageShown, field, worldX, worldY, onResult)
            override fun onIslandUnplaced(event: NuxMachineUnplacedIsland) =
                presenter.onIslandUnplaced(event)
            override fun onSemanticAction(
                shown: NuxMachineShown,
                captureId: UUID,
                nodeId: Long,
                action: Int,
            ) = presenter.onSemanticAction(shown, captureId, nodeId, action)
            override fun onSemanticScrollRequests(
                shown: NuxMachineShown,
                requests: List<NuxMachineScrollRequest>,
            ) = presenter.onSemanticScrollRequests(shown, requests)
            override fun onSemanticsRequested(shown: NuxMachineShown) =
                presenter.onSemanticsRequested(shown)
        }
    }

    /** Direct callback setter for standalone tests without a presenter. */
    fun setCallbacks(callbacks: AndroidNuxSegmentCallbacks) {
        this.callbacks = callbacks
    }

    /** Exposes the active segment dialog for [segmentId] for inspection/tests. */
    fun segmentDialog(segmentId: NuxMachineShown): AndroidNuxSegmentDialog? =
        (segments[segmentId] as? DialogSegmentSlot)?.dialog

    /** Exposes whether [segmentId] is currently hosted inline inside [inlineContainer]. */
    fun isSegmentInline(segmentId: NuxMachineShown): Boolean =
        segments[segmentId]?.isInline == true

    /** Exposes the inline container view for [segmentId] for inspection/tests. */
    fun inlineSegmentView(segmentId: NuxMachineShown): ViewGroup? =
        (segments[segmentId] as? InlineSegmentSlot)?.rootView

    /** Exposes the active page view for [shown] for inspection/tests. */
    fun pageView(shown: NuxMachineShown): AndroidNuxPageView? = pages[shown]

    val activeSegmentIds: List<NuxMachineShown>
        get() = segments.keys.toList()

    override fun present(
        pages: List<NuxMachinePresented>,
        over: NuxMachineShown?,
        onResult: (NuxMachineSegmentPresentResult) -> Unit,
    ) {
        val first = pages.firstOrNull()
        if (first == null) {
            onResult(
                NuxMachineSegmentPresentResult.Failed(
                    NuxMachineEdgeFault("edge.no-host", "Cannot present an empty segment"),
                ),
            )
            return
        }
        val hostActivity = activityRef
        if (released || (hostActivity != null && (hostActivity.isFinishing || hostActivity.isDestroyed))) {
            onResult(
                NuxMachineSegmentPresentResult.Failed(
                    NuxMachineEdgeFault(
                        code = "edge.no-host",
                        detail = "Host activity is finishing, destroyed, or released for ${first.route}",
                    ),
                ),
            )
            return
        }
        if (over != null && over !in segments) {
            onResult(
                NuxMachineSegmentPresentResult.Failed(
                    NuxMachineEdgeFault(
                        code = "edge.no-host",
                        detail = "Parent segment $over is not presented for ${first.route}",
                    ),
                ),
            )
            return
        }

        val container = inlineContainerRef
        val mountInline = when {
            container == null -> false
            presentationMode == NuxMachinePresentationMode.INLINE_ONLY -> true
            over == null -> true
            presentationMode == NuxMachinePresentationMode.AUTOMATIC -> hostActivity == null
            else -> false
        }

        val segmentId = first.shown
        if (mountInline) {
            val activeContainer = container
            val targetContext = pageContextRef ?: appContext
            if (activeContainer == null) {
                onResult(
                    NuxMachineSegmentPresentResult.Failed(
                        NuxMachineEdgeFault(
                            code = "edge.no-host",
                            detail = "Inline presentation mode requires an inline container for ${first.route}",
                        ),
                    ),
                )
                return
            }
            val pageViews = pages.map { obtainPage(targetContext, it, isInline = true) }
            val slot = InlineSegmentSlot(
                parentContainer = activeContainer,
                pageContext = targetContext,
                segmentId = segmentId,
                isChildOverlay = over != null,
                initialPages = pageViews,
                callbacks = callbacks,
                onUserDismissed = { dismissedId -> removeSegmentsFrom(dismissedId) },
                onUserPopped = { pruneUnreferencedPages() },
                onWindowReady = {
                    if (!released) callbacks.onSegmentWindowAttached()
                },
            )
            segments[segmentId] = slot
            syncInlineAccessibility()
            syncSystemBars()
            onResult(NuxMachineSegmentPresentResult.Presented)
            return
        }

        if (hostActivity == null) {
            onResult(
                NuxMachineSegmentPresentResult.Failed(
                    NuxMachineEdgeFault(
                        code = "edge.no-host",
                        detail = "Modal presentation requires a live host Activity for ${first.route}",
                    ),
                ),
            )
            return
        }

        val pageViews = pages.map { obtainPage(hostActivity, it, isInline = false) }
        val dialog = AndroidNuxSegmentDialog(
            hostActivity = hostActivity,
            segmentId = segmentId,
            initialPages = pageViews,
            callbacks = callbacks,
            onUserDismissed = { dismissedId -> removeSegmentsFrom(dismissedId) },
            onUserPopped = { pruneUnreferencedPages() },
        )
        val dialogSlot = DialogSegmentSlot(
            dialog = dialog,
            onWindowReady = {
                if (!released) callbacks.onSegmentWindowAttached()
            },
        )
        segments[segmentId] = dialogSlot
        try {
            dialogSlot.observeWindowAttachment()
            dialog.show()
            dialogSlot.onVisibilityStateChanged()
            syncSystemBars()
            onResult(NuxMachineSegmentPresentResult.Presented)
        } catch (error: Throwable) {
            segments.remove(segmentId)
            dialogSlot.dismissProgrammatically()
            onResult(
                NuxMachineSegmentPresentResult.Failed(
                    NuxMachineEdgeFault(
                        code = "edge.no-host",
                        detail = error.message ?: error.toString(),
                    ),
                ),
            )
        }
    }

    override fun isSegmentSettledInWindow(segmentId: NuxMachineShown): Boolean {
        if (released) return false
        return segments[segmentId]?.isSettledInWindow == true
    }

    override fun setPages(
        segmentId: NuxMachineShown,
        pages: List<NuxMachinePresented>,
        onComplete: () -> Unit,
    ) {
        setPagesWithResult(segmentId, pages) { result ->
            if (result is NuxMachineSegmentPagesResult.Completed) onComplete()
        }
    }

    override fun setPagesWithResult(
        segmentId: NuxMachineShown,
        pages: List<NuxMachinePresented>,
        allowAnimation: Boolean,
        onResult: (NuxMachineSegmentPagesResult) -> Unit,
    ) {
        if (released) {
            onResult(
                NuxMachineSegmentPagesResult.Failed(
                    NuxMachineEdgeFault(
                        code = "edge.no-host",
                        detail = "Segment host is released for page update on ${segmentId.instance}",
                    ),
                ),
            )
            return
        }
        val slot = segments[segmentId]
        if (slot == null) {
            onResult(
                NuxMachineSegmentPagesResult.Failed(
                    NuxMachineEdgeFault(
                        code = "edge.no-host",
                        detail = "Segment ${segmentId.instance} is no longer mounted on host",
                    ),
                ),
            )
            return
        }
        val targetContext = if (slot.isInline) {
            pageContextRef ?: appContext
        } else {
            activityRef ?: run {
                onResult(
                    NuxMachineSegmentPagesResult.Failed(
                        NuxMachineEdgeFault(
                            code = "edge.no-host",
                            detail = "Host activity is unavailable for page update on ${segmentId.instance}",
                        ),
                    ),
                )
                return
            }
        }
        val nextViews = pages.map { obtainPage(targetContext, it, isInline = slot.isInline) }
        slot.setPages(nextViews)
        pruneUnreferencedPages()
        syncSystemBars()
        onResult(NuxMachineSegmentPagesResult.Completed)
    }

    override fun dismiss(
        segmentId: NuxMachineShown,
        animated: Boolean,
        onComplete: () -> Unit,
    ) {
        removeSegmentsFrom(segmentId)
        onComplete()
    }

    private fun removeSegmentsFrom(segmentId: NuxMachineShown) {
        val keys = segments.keys.toList()
        val startIndex = keys.indexOf(segmentId)
        if (startIndex >= 0) {
            val toDismiss = keys.subList(startIndex, keys.size).asReversed()
            for (key in toDismiss) {
                segments.remove(key)?.dismissProgrammatically()
            }
            syncInlineAccessibility()
            pruneUnreferencedPages()
            syncSystemBars()
        }
    }

    override fun updatePresented(presented: List<NuxMachinePresented>) {
        // Topmost row per native page (including in-page fade/move/none overlays) owns its bars.
        val topSystemBarsByPage = LinkedHashMap<NuxMachineShown, NuxMachineSystemBars?>()
        for (entry in presented) {
            pages[entry.shown]?.follow(entry)
            topSystemBarsByPage[entry.page] = entry.systemBars
            segments[entry.shown]?.follow(entry)
        }
        for ((page, bars) in topSystemBarsByPage) {
            pages[page]?.applySystemBars(bars)
        }
        syncSystemBars()
    }

    private fun syncSystemBars() {
        val topDialog = segments.values.lastOrNull { !it.isInline } as? DialogSegmentSlot
        val activeSheetOverride = if (topDialog != null && topDialog.dialog.isSheet) {
            topDialog.pages.lastOrNull()?.activeWindowSystemBars ?: NuxMachineSystemBars(
                statusLightInk = true,
                statusVisible = true,
                homeLightInk = true,
                homeAutoHide = false,
            )
        } else {
            null
        }
        for (slot in segments.values) {
            if (slot is DialogSegmentSlot) {
                val overrideForSlot = if (slot !== topDialog && !slot.dialog.isSheet) {
                    activeSheetOverride
                } else {
                    null
                }
                slot.syncSystemBars(overrideForSlot)
            }
        }
        val win = activityRef?.window
        val hasInlineSegments = segments.values.any { it.isInline }
        val hasDialogSegments = segments.values.any { !it.isInline }
        val hasCoverDialog = segments.values.any { it is DialogSegmentSlot && !it.dialog.isSheet }
        if (!hasInlineSegments) {
            if (activeSheetOverride != null && !hasCoverDialog && win != null) {
                if (inlineWindowClaimed != null && inlineWindowClaimed !== win) {
                    restoreHostWindowSystemBars()
                }
                inlineWindowClaimed = win
                AndroidSystemBarsController.coordinateSheetVisibility(
                    win,
                    this,
                    homeAutoHide = activeSheetOverride.homeAutoHide,
                )
            } else {
                restoreHostWindowSystemBars()
            }
            return
        }
        if (win == null) return
        val topInline = segments.values.lastOrNull { it.isInline } ?: return
        val rawBars = topInline.pages.lastOrNull()?.activeWindowSystemBars
        if (hasDialogSegments) {
            // Coordinate bar visibility with a sheet presented over an inline host,
            // and suspend inline ownership if the underlying page enters loading.
            if (inlineWindowClaimed === win) {
                if (rawBars == null) {
                    AndroidSystemBarsController.updateInline(win, this, null)
                } else if (activeSheetOverride != null) {
                    AndroidSystemBarsController.updateInline(
                        win,
                        this,
                        rawBars.copy(
                            statusVisible = true,
                            homeAutoHide = activeSheetOverride.homeAutoHide,
                        ),
                    )
                }
            }
            return
        }
        if (inlineWindowClaimed != null && inlineWindowClaimed !== win) {
            restoreHostWindowSystemBars()
        }
        inlineWindowClaimed = win
        AndroidSystemBarsController.updateInline(win, this, rawBars)
    }

    private fun restoreHostWindowSystemBars() {
        val claimed = inlineWindowClaimed ?: return
        inlineWindowClaimed = null
        AndroidSystemBarsController.releaseInline(claimed, this)
    }

    override fun updateReachable(reachable: NuxMachineShown?) {
        for ((shown, pageView) in pages) {
            pageView.reachable = shown == reachable
        }
    }

    override fun updateAssets(assets: NuxMachineAssets) {
        currentAssets = assets
        for (slot in segments.values) {
            slot.updateAssets(assets)
        }
        syncSystemBars()
    }

    override fun currentPlaces(
        shown: List<NuxMachineShown>,
    ): List<Pair<NuxMachineShown, NuxMachineScreenPlace?>> =
        shown.map { id -> id to pages[id]?.currentPlace() }

    override fun currentEnvironment(): NuxMachineEnvironment =
        NuxMachineEnvironment.fromContext(
            context = activityRef ?: pageContextRef ?: appContext,
            colorSchemeMode = currentColorSchemeMode,
            reducesMotion = reducesMotion,
        )

    override fun updateContentHeight(shown: NuxMachineShown, contentHeightDp: Float?) {
        if (contentHeightDp == null || !contentHeightDp.isFinite() || contentHeightDp <= 0f) return
        val context = activityRef ?: pageContextRef ?: appContext
        val density = context.resources.displayMetrics.density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val heightPx = (contentHeightDp * density).roundToInt().coerceAtLeast(1)
        for (slot in segments.values) {
            if (slot.segmentId == shown || slot.pages.lastOrNull()?.shown == shown) {
                slot.updateMeasuredContentHeightPx(heightPx)
            }
        }
    }

    override fun updatePageFrame(shown: NuxMachineShown, frame: NuxMachinePageFrame) {
        pages[shown]?.applyFrame(frame)
    }

    override fun updatePageSemantics(shown: NuxMachineShown, semantics: NuxMachinePageSemantics) {
        pages[shown]?.applySemantics(semantics)
    }

    override fun requestFrame() {
        onRequestFrame()
    }

    private fun handleHostActivityDestroyed(isChangingConfigurations: Boolean = false) {
        val wasReleased = released
        val isEmbeddedRecreation = isChangingConfigurations && inlineContainerRef != null
        onReleased()
        if (!wasReleased && !isEmbeddedRecreation) {
            callbacks.onHostDestroyed()
        }
    }

    override fun onReleased() {
        if (released) return
        released = true
        inlineContainerRef?.let { container ->
            container.removeOnLayoutChangeListener(inlineLayoutChangeListener)
            if (scrollListenerRegistered) {
                scrollListenerRegistered = false
                val vto = container.viewTreeObserver
                if (vto.isAlive) {
                    vto.removeOnScrollChangedListener(inlineScrollChangedListener)
                }
            }
        }
        inlineContainerRef = null
        unregisterObservers()
        dismissAllSegments()
        restoreHostWindowSystemBars()
        for (page in pages.values) {
            page.dispose()
        }
        pages.clear()
        activityRef = null
        pageContextRef = null
    }

    private fun obtainPage(
        targetContext: Context,
        presented: NuxMachinePresented,
        isInline: Boolean,
    ): AndroidNuxPageView {
        val existing = pages[presented.shown]
        if (existing != null) {
            existing.follow(presented)
            return existing
        }
        val created = AndroidNuxPageView(
            context = targetContext,
            presented = presented,
            initialAssets = currentAssets,
            recoveryAffordanceDelayMillis = recoveryAffordanceDelayMillis,
            onRefresh = { callbacks.onRefreshTapped() },
            onExit = { callbacks.onExitTapped() },
            contentView = pageContentFactory(targetContext, presented),
            onIslandControl = { shown, field, control, done ->
                callbacks.onIslandControl(shown, field, control, done)
            },
            onIslandUnplaced = { event ->
                callbacks.onIslandUnplaced(event)
            },
            onDrawnFieldEdits = { pageShown, edits, submitEnter, done ->
                callbacks.onDrawnFieldEdits(pageShown, edits, submitEnter, done)
            },
            onIslandNaturalSize = { pageShown, box, widthDp, heightDp ->
                callbacks.onIslandNaturalSize(pageShown, box, widthDp, heightDp)
            },
            onDrawnFieldOffsetAt = { pageShown, field, worldX, worldY ->
                callbacks.onDrawnFieldOffsetAt(pageShown, field, worldX, worldY)
            },
            onDrawnFieldOffsetAtAsync = { pageShown, field, worldX, worldY, onResult ->
                callbacks.onDrawnFieldOffsetAtAsync(pageShown, field, worldX, worldY, onResult)
            },
            isInlineEmbedded = isInline,
            onShimmerDrawn = onShimmerDrawn,
            onSafeInsetsChanged = { onRequestFrame() },
            onSemanticAction = { shown, captureId, nodeId, action ->
                callbacks.onSemanticAction(shown, captureId, nodeId, action)
            },
            onSemanticScrollRequests = { shown, requests ->
                callbacks.onSemanticScrollRequests(shown, requests)
            },
            onSemanticsRequested = { shown ->
                callbacks.onSemanticsRequested(shown)
            },
            onRequestFrame = { onRequestFrame() },
        )
        pages[presented.shown] = created
        return created
    }

    private fun pruneUnreferencedPages() {
        val referenced = segments.values.flatMapTo(HashSet()) { slot -> slot.pages.map { it.shown } }
        val iterator = pages.entries.iterator()
        while (iterator.hasNext()) {
            val (id, page) = iterator.next()
            if (id !in referenced) {
                page.dispose()
                iterator.remove()
            }
        }
    }

    private fun dismissAllSegments() {
        for (slot in segments.values.toList().asReversed()) {
            slot.dismissProgrammatically()
        }
        segments.clear()
    }

    /** Hides covered inline segments from TalkBack while a stacked inline overlay is active. */
    private fun syncInlineAccessibility() {
        val inlineSlots = segments.values.filterIsInstance<InlineSegmentSlot>()
        if (inlineSlots.isEmpty()) return
        val topIndex = inlineSlots.lastIndex
        for (i in inlineSlots.indices) {
            inlineSlots[i].rootView.importantForAccessibility = if (i == topIndex) {
                View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            } else {
                View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }
        }
    }

    private fun registerObservers() {
        if (observersRegistered) return
        observersRegistered = true
        app?.registerActivityLifecycleCallbacks(activityLifecycleCallbacks)
        app?.registerComponentCallbacks(componentCallbacks)
    }

    private fun unregisterObservers() {
        if (!observersRegistered) return
        observersRegistered = false
        app?.unregisterActivityLifecycleCallbacks(activityLifecycleCallbacks)
        app?.unregisterComponentCallbacks(componentCallbacks)
    }

    private object NoOpCallbacks : AndroidNuxSegmentCallbacks {
        override fun onSwipeBegan(segmentId: NuxMachineShown) = Unit
        override fun onSwipeEnded(segmentId: NuxMachineShown, completed: Boolean) = Unit
        override fun onSwipeRefused(segmentId: NuxMachineShown) = Unit
        override fun onEdgeSwipeBegan(page: NuxMachineShown) = Unit
        override fun onEdgeSwipeEnded(page: NuxMachineShown, completed: Boolean) = Unit
        override fun onEdgeSwipeRefused(page: NuxMachineShown) = Unit
        override fun onRefreshTapped() = Unit
        override fun onExitTapped() = Unit
        override fun onEnvironmentChanged() = Unit
    }
}
