package ai.nuxie.sdk.primer

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import kotlin.math.abs
import kotlin.math.roundToInt

/** Reasons a native sheet presentation currently holds interactive dismissal. */
internal enum class PrimerMachineModalReason {
    COVER,
    SWIPE_HELD,
    LOADING,
}

/** Callbacks from [AndroidPrimerSegmentHost] back into [PrimerMachineSheetPresenter]. */
internal interface AndroidPrimerSegmentCallbacks {
    fun onSwipeBegan(segmentId: PrimerMachineShown)
    fun onSwipeEnded(segmentId: PrimerMachineShown, completed: Boolean)
    fun onSwipeRefused(segmentId: PrimerMachineShown)
    fun onEdgeSwipeBegan(page: PrimerMachineShown)
    fun onEdgeSwipeEnded(page: PrimerMachineShown, completed: Boolean)
    fun onEdgeSwipeRefused(page: PrimerMachineShown)
    fun onRefreshTapped()
    fun onExitTapped()
    fun onEnvironmentChanged()
    fun onHostDestroyed() {}
}

/**
 * One native page hosted inside an [AndroidPrimerSegmentDialog]: layers its
 * runtime surface content, [PrimerMachineIslandsView], [ExperienceLoadingView],
 * and scrollable asset-recovery overlay.
 */
internal class AndroidPrimerPageView(
    context: Context,
    presented: PrimerMachinePresented,
    initialAssets: PrimerMachineAssets,
    private val recoveryAffordanceDelayMillis: Long = DEFAULT_RECOVERY_DELAY_MILLIS,
    private val onRefresh: () -> Unit = {},
    private val onExit: () -> Unit = {},
    contentView: View? = null,
    backgroundColor: Int = Color.TRANSPARENT,
) : FrameLayout(context) {

    var presented: PrimerMachinePresented = presented
        private set

    val shown: PrimerMachineShown
        get() = presented.shown

    val swipeBack: PrimerMachineSwipeWould?
        get() = presented.swipeBack

    var reachable: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (!value) {
                islandsView.focusedField?.blur()
            }
        }

    var assets: PrimerMachineAssets = initialAssets
        private set

    val islandsView: PrimerMachineIslandsView = PrimerMachineIslandsView(context).apply {
        reach = { this@AndroidPrimerPageView.reachable }
    }

    val loadingView: ExperienceLoadingView = ExperienceLoadingView(context, backgroundColor)

    private var recoveryView: View? = null
    private val handler = Handler(Looper.getMainLooper())
    private var recoveryRunnable: Runnable? = null
    private var waitingStartedUptimeMillis: Long? = null
    private val pageBackgroundColor = backgroundColor
    internal val pageContentView: View? = contentView

    val isLoadingVisible: Boolean
        get() = loadingView.visibility == View.VISIBLE

    val isRecoveryVisible: Boolean
        get() = recoveryView != null

    init {
        if (contentView != null) {
            addView(contentView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        addView(islandsView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(loadingView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        applyAssets(initialAssets)
    }

    fun follow(next: PrimerMachinePresented) {
        if (next.shown != presented.shown) return
        presented = next
    }

    fun applyAssets(next: PrimerMachineAssets) {
        assets = next
        cancelRecoveryDelay()
        when (next) {
            PrimerMachineAssets.Ready -> {
                waitingStartedUptimeMillis = null
                loadingView.setActive(false)
                loadingView.visibility = View.GONE
                removeRecovery()
            }
            is PrimerMachineAssets.Waiting -> {
                removeRecovery()
                loadingView.visibility = View.VISIBLE
                loadingView.setActive(true)
                waitingStartedUptimeMillis = SystemClock.uptimeMillis()
                scheduleRecoveryIfNeeded()
            }
            is PrimerMachineAssets.Failed -> {
                waitingStartedUptimeMillis = null
                loadingView.setActive(false)
                loadingView.visibility = View.GONE
                showRecovery(failed = true)
            }
        }
    }

    private fun scheduleRecoveryIfNeeded() {
        if (assets !is PrimerMachineAssets.Waiting || isRecoveryVisible || recoveryRunnable != null) return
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
                if (assets is PrimerMachineAssets.Waiting) {
                    showRecovery(failed = false)
                }
            }
            recoveryRunnable = runnable
            handler.postDelayed(runnable, remaining)
        }
    }

    /** Current measured screen place in dp, or `null` if not yet laid out with a positive size. */
    fun currentPlace(): PrimerMachineScreenPlace? {
        if (width <= 0 || height <= 0) return null
        val density = resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
        val (topPx, rightPx, bottomPx, leftPx) = readSafeInsetsPx()
        return PrimerMachineScreenPlace(
            width = width / density,
            height = height / density,
            insetTop = topPx / density,
            insetBottom = bottomPx / density,
            insetLeft = leftPx / density,
            insetRight = rightPx / density,
        )
    }

    fun dispose() {
        waitingStartedUptimeMillis = null
        cancelRecoveryDelay()
        islandsView.focusedField?.blur()
        (pageContentView as? AndroidPrimerPageSurfaceView)?.dispose()
        loadingView.close()
        removeRecovery()
    }

    private fun readSafeInsetsPx(): IntArray {
        val insets = rootWindowInsets ?: return intArrayOf(0, 0, 0, 0)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            intArrayOf(bars.top, bars.right, bars.bottom, bars.left)
        } else {
            @Suppress("DEPRECATION")
            intArrayOf(
                insets.systemWindowInsetTop,
                insets.systemWindowInsetRight,
                insets.systemWindowInsetBottom,
                insets.systemWindowInsetLeft,
            )
        }
    }

    private fun showRecovery(failed: Boolean) {
        removeRecovery()
        val overlay = buildRecoveryOverlay(context, pageBackgroundColor, failed, onRefresh, onExit)
        recoveryView = overlay
        addView(overlay, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    private fun removeRecovery() {
        recoveryView?.let { removeView(it) }
        recoveryView = null
    }

    private fun cancelRecoveryDelay() {
        recoveryRunnable?.let { handler.removeCallbacks(it) }
        recoveryRunnable = null
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        scheduleRecoveryIfNeeded()
    }

    override fun onDetachedFromWindow() {
        cancelRecoveryDelay()
        super.onDetachedFromWindow()
    }

    companion object {
        const val DEFAULT_RECOVERY_DELAY_MILLIS: Long = 5_000L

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
 * [AndroidPrimerPageView]s. Mirrors iOS `NuxieMachineSegmentController`.
 */
internal class AndroidPrimerSegmentDialog(
    private val hostActivity: Activity,
    val segmentId: PrimerMachineShown,
    initialPages: List<AndroidPrimerPageView>,
    private val callbacks: AndroidPrimerSegmentCallbacks,
    private val onUserDismissed: (PrimerMachineShown) -> Unit = {},
    private val onUserPopped: () -> Unit = {},
) : Dialog(hostActivity) {

    init {
        require(initialPages.isNotEmpty()) { "A segment must hold at least one page" }
    }

    var bottom: PrimerMachinePresented = initialPages.first().presented
        private set

    val isSheet: Boolean = bottom.presentation == PrimerMachinePresentation.SHEET

    private val _pages = initialPages.toMutableList()
    val pages: List<AndroidPrimerPageView>
        get() = _pages.toList()

    val modalReasons: MutableSet<PrimerMachineModalReason> = LinkedHashSet()

    private inner class SheetDragContainer(context: Context) : FrameLayout(context) {
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
        private var downRawX = 0f
        private var downRawY = 0f
        private var dragging = false
        private var disallowDragForGesture = false
        private var activeDragSwipeDown: PrimerMachineSwipeWould? = null
        private var currentDy = 0f

        fun cancelActiveDrag() {
            if (dragging) {
                finishDrag(allowDismiss = false)
            }
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            if (!isSheet || PrimerMachineModalReason.LOADING in modalReasons) {
                cancelActiveDrag()
                return false
            }
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    dragging = false
                    activeDragSwipeDown = null
                    currentDy = 0f
                    disallowDragForGesture = canChildConsumeDownwardDrag(this, ev.x, ev.y)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (disallowDragForGesture) return false
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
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
                }
            }
            return super.onInterceptTouchEvent(ev)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!isSheet || PrimerMachineModalReason.LOADING in modalReasons) {
                if (dragging) {
                    finishDrag(allowDismiss = false)
                    return true
                }
                return false
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    dragging = false
                    activeDragSwipeDown = null
                    currentDy = 0f
                    disallowDragForGesture = canChildConsumeDownwardDrag(this, event.x, event.y)
                    return !disallowDragForGesture
                }
                MotionEvent.ACTION_MOVE -> {
                    if (disallowDragForGesture) return false
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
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
                        finishDrag(allowDismiss = completed)
                        return true
                    }
                }
            }
            return super.onTouchEvent(event)
        }

        private fun beginDrag(dy: Float) {
            val policy = this@AndroidPrimerSegmentDialog.bottom.swipeDown
            activeDragSwipeDown = policy
            dragging = true
            if (policy == PrimerMachineSwipeWould.CLOSES) {
                callbacks.onSwipeBegan(segmentId)
            }
            updateDrag(dy)
        }

        private fun updateDrag(dy: Float) {
            currentDy = dy.coerceAtLeast(0f)
            translationY = when (activeDragSwipeDown) {
                PrimerMachineSwipeWould.CLOSES -> currentDy
                PrimerMachineSwipeWould.STAYS, PrimerMachineSwipeWould.PRESSES -> currentDy * 0.15f
                null -> 0f
            }
        }

        private fun finishDrag(allowDismiss: Boolean) {
            val policy = activeDragSwipeDown
            val finalDy = currentDy
            dragging = false
            activeDragSwipeDown = null
            currentDy = 0f
            translationY = 0f
            val density = resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
            val threshold = minOf(
                (height * 0.25f).takeIf { it > 0f } ?: (120f * density),
                120f * density,
            ).coerceAtLeast(touchSlop + 1f)
            val pastThreshold = allowDismiss && finalDy >= threshold
            when (policy) {
                PrimerMachineSwipeWould.CLOSES -> {
                    if (pastThreshold) {
                        onUserDismissed(segmentId)
                        dismissProgrammatically()
                        callbacks.onSwipeEnded(segmentId, completed = true)
                    } else {
                        callbacks.onSwipeEnded(segmentId, completed = false)
                    }
                }
                PrimerMachineSwipeWould.STAYS, PrimerMachineSwipeWould.PRESSES -> {
                    if (pastThreshold) {
                        callbacks.onSwipeRefused(segmentId)
                    }
                }
                null -> Unit
            }
        }

        private fun canChildConsumeDownwardDrag(view: View, x: Float, y: Float): Boolean {
            if (view.visibility != View.VISIBLE) return false
            if (view is PrimerMachineIslandsView) {
                val focused = view.focusedField
                return focused != null && view.focusTarget(x, y) === focused
            }
            if (view is EditText && view.isFocused) return true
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
    private var backInvokedCallback: Any? = null
    private var measuredContentHeightPx: Int? = null

    internal val sheetContentContainer: ViewGroup
        get() = pageContainer

    val isModalInPresentation: Boolean
        get() = modalReasons.isNotEmpty()

    /** Whether this sheet rests at its measured content height (`PrimerMachineDetent.FitContent`). */
    val fitsContent: Boolean
        get() = isSheet && bottom.detents.contains(PrimerMachineDetent.FitContent)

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
        registerBackInvokedCallback()
    }

    override fun onStop() {
        unregisterBackInvokedCallback()
        super.onStop()
    }

    private fun registerBackInvokedCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || backInvokedCallback != null) return
        backInvokedCallback = Api33BackRegistration.register(this) { handleBackPress() }
    }

    private fun unregisterBackInvokedCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val callback = backInvokedCallback ?: return
        backInvokedCallback = null
        Api33BackRegistration.unregister(this, callback)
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

    fun follow(presented: PrimerMachinePresented) {
        if (presented.shown != bottom.shown) return
        bottom = presented
        recomputeModalReasons()
        applyWindowLayout()
    }

    fun setPages(nextPages: List<AndroidPrimerPageView>) {
        if (nextPages.isEmpty()) return
        bottom = nextPages.first().presented
        _pages.clear()
        _pages.addAll(nextPages)
        syncPageContainer()
        recomputeModalReasons()
        applyWindowLayout()
    }

    fun updateAssets(assets: PrimerMachineAssets) {
        for (page in _pages) {
            page.applyAssets(assets)
        }
        recomputeModalReasons()
    }

    /** Handles a user attempting to swipe/dismiss a sheet (scrim tap, drag, or Back on bottom sheet page). */
    fun handleSheetDismissAttempt() {
        if (!isSheet) return
        if (PrimerMachineModalReason.LOADING in modalReasons) return
        when (bottom.swipeDown) {
            PrimerMachineSwipeWould.CLOSES -> {
                callbacks.onSwipeBegan(segmentId)
                onUserDismissed(segmentId)
                dismissProgrammatically()
                callbacks.onSwipeEnded(segmentId, completed = true)
            }
            PrimerMachineSwipeWould.STAYS,
            PrimerMachineSwipeWould.PRESSES,
            -> callbacks.onSwipeRefused(segmentId)
            null -> Unit
        }
    }

    /** Handles Android Back press / predictive back for pushed pages or sheet dismissal. */
    fun handleBackPress() {
        val top = _pages.lastOrNull() ?: return
        if (_pages.size > 1) {
            when (top.swipeBack) {
                PrimerMachineSwipeWould.CLOSES -> {
                    val popped = top.shown
                    callbacks.onEdgeSwipeBegan(popped)
                    _pages.removeAt(_pages.lastIndex)
                    syncPageContainer()
                    recomputeModalReasons()
                    onUserPopped()
                    callbacks.onEdgeSwipeEnded(popped, completed = true)
                }
                PrimerMachineSwipeWould.STAYS,
                PrimerMachineSwipeWould.PRESSES,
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
            pageContainer.addView(
                page,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
        }
    }

    private fun recomputeModalReasons() {
        modalReasons.clear()
        if (!isSheet) {
            modalReasons.add(PrimerMachineModalReason.COVER)
        } else if (bottom.swipeDown != PrimerMachineSwipeWould.CLOSES) {
            modalReasons.add(PrimerMachineModalReason.SWIPE_HELD)
        }
        if (_pages.any { it.assets != PrimerMachineAssets.Ready }) {
            modalReasons.add(PrimerMachineModalReason.LOADING)
        }
        if (!isSheet || PrimerMachineModalReason.LOADING in modalReasons) {
            pageContainer.cancelActiveDrag()
        }
    }

    private fun applyWindowLayout() {
        val win = window ?: return
        win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        val metrics = hostActivity.resources.displayMetrics
        val maxHeightPx = metrics.heightPixels.coerceAtLeast(1)
        if (isSheet) {
            val targetHeight = resolveDetentHeightPx(
                detents = bottom.detents,
                maxSheetHeightPx = maxHeightPx,
                density = metrics.density,
                contentHeightPx = measuredContentHeightPx,
            )
            win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, targetHeight)
            win.setGravity(Gravity.BOTTOM)
            win.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            win.setDimAmount(0.4f)
        } else {
            win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            win.setGravity(Gravity.FILL)
            win.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
    }

    companion object {
        /**
         * Resolves the resting height (in px) for a sheet's [detents] list,
         * clamped to `[1, maxSheetHeightPx]`, defaulting to full sheet height
         * when no detents are specified.
         */
        fun resolveDetentHeightPx(
            detents: List<PrimerMachineDetent>,
            maxSheetHeightPx: Int,
            density: Float,
            contentHeightPx: Int? = null,
        ): Int {
            val safeMax = maxSheetHeightPx.coerceAtLeast(1)
            val safeDensity = if (density.isFinite() && density > 0f) density else 1f
            val first = detents.firstOrNull() ?: return safeMax
            val rawPx = when (first) {
                PrimerMachineDetent.Medium -> (safeMax * 0.5).roundToInt()
                PrimerMachineDetent.Large -> safeMax
                is PrimerMachineDetent.Fraction -> {
                    val f = if (first.value.isFinite()) first.value.coerceIn(0.0, 1.0) else 1.0
                    (safeMax * f).roundToInt()
                }
                is PrimerMachineDetent.Points -> {
                    val pts = if (first.value.isFinite()) first.value.coerceAtLeast(0.0) else 0.0
                    (pts * safeDensity).roundToInt()
                }
                PrimerMachineDetent.FitContent -> {
                    val measured = contentHeightPx
                    if (measured != null && measured > 0) minOf(measured, safeMax) else safeMax
                }
            }
            return rawPx.coerceIn(1, safeMax)
        }
    }
}

/**
 * Concrete Android [PrimerMachineSegmentHost] presenting segments as stacked
 * [AndroidPrimerSegmentDialog] windows over a host [Activity], managing per-page
 * views, loading/recovery overlays, configuration/lifecycle observation, and
 * screen place reporting.
 */
internal class AndroidPrimerSegmentHost(
    activity: Activity,
    private val colorSchemeMode: PrimerMachineColorSchemeMode = PrimerMachineColorSchemeMode.SYSTEM,
    private val reducesMotion: Boolean? = null,
    private val recoveryAffordanceDelayMillis: Long = AndroidPrimerPageView.DEFAULT_RECOVERY_DELAY_MILLIS,
    private val pageContentFactory: (Context, PrimerMachinePresented) -> View? = { _, _ -> null },
    private val onRequestFrame: () -> Unit = {},
) : PrimerMachineSegmentHost {

    private var activityRef: Activity? = activity
    private val app: Application? = activity.application
    private val appContext: Context = activity.applicationContext
    private var callbacks: AndroidPrimerSegmentCallbacks = NoOpCallbacks
    private val segments = LinkedHashMap<PrimerMachineShown, AndroidPrimerSegmentDialog>()
    private val pages = LinkedHashMap<PrimerMachineShown, AndroidPrimerPageView>()
    private var currentAssets: PrimerMachineAssets = PrimerMachineAssets.Ready
    private var released = false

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
                handleHostActivityDestroyed()
            }
        }
    }

    private var observersRegistered = false

    internal val hasRegisteredObservers: Boolean
        get() = observersRegistered

    internal val retainsHostActivity: Boolean
        get() = activityRef != null

    init {
        registerObservers()
    }

    /** Connects this host's gesture, recovery, and environment callbacks to [presenter]. */
    fun attach(presenter: PrimerMachineSheetPresenter) {
        callbacks = object : AndroidPrimerSegmentCallbacks {
            override fun onSwipeBegan(segmentId: PrimerMachineShown) = presenter.onSwipeBegan(segmentId)
            override fun onSwipeEnded(segmentId: PrimerMachineShown, completed: Boolean) =
                presenter.onSwipeEnded(segmentId, completed)
            override fun onSwipeRefused(segmentId: PrimerMachineShown) = presenter.onSwipeRefused(segmentId)
            override fun onEdgeSwipeBegan(page: PrimerMachineShown) = presenter.onEdgeSwipeBegan(page)
            override fun onEdgeSwipeEnded(page: PrimerMachineShown, completed: Boolean) =
                presenter.onEdgeSwipeEnded(page, completed)
            override fun onEdgeSwipeRefused(page: PrimerMachineShown) = presenter.onEdgeSwipeRefused(page)
            override fun onRefreshTapped() = presenter.onRefreshTapped()
            override fun onExitTapped() = presenter.onExitTapped()
            override fun onEnvironmentChanged() = presenter.onEnvironmentChanged()
            override fun onHostDestroyed() = presenter.onHostDestroyed()
        }
    }

    /** Direct callback setter for standalone tests without a presenter. */
    fun setCallbacks(callbacks: AndroidPrimerSegmentCallbacks) {
        this.callbacks = callbacks
    }

    /** Exposes the active segment dialog for [segmentId] for inspection/tests. */
    fun segmentDialog(segmentId: PrimerMachineShown): AndroidPrimerSegmentDialog? = segments[segmentId]

    /** Exposes the active page view for [shown] for inspection/tests. */
    fun pageView(shown: PrimerMachineShown): AndroidPrimerPageView? = pages[shown]

    val activeSegmentIds: List<PrimerMachineShown>
        get() = segments.keys.toList()

    override fun present(
        pages: List<PrimerMachinePresented>,
        over: PrimerMachineShown?,
        onResult: (PrimerMachineSegmentPresentResult) -> Unit,
    ) {
        val first = pages.firstOrNull()
        if (first == null) {
            onResult(
                PrimerMachineSegmentPresentResult.Failed(
                    PrimerMachineEdgeFault("edge.no-host", "Cannot present an empty segment"),
                ),
            )
            return
        }
        val hostActivity = activityRef
        if (released || hostActivity == null || hostActivity.isFinishing || hostActivity.isDestroyed) {
            onResult(
                PrimerMachineSegmentPresentResult.Failed(
                    PrimerMachineEdgeFault(
                        code = "edge.no-host",
                        detail = "Host activity is finishing, destroyed, or released for ${first.route}",
                    ),
                ),
            )
            return
        }
        if (over != null && over !in segments) {
            onResult(
                PrimerMachineSegmentPresentResult.Failed(
                    PrimerMachineEdgeFault(
                        code = "edge.no-host",
                        detail = "Parent segment $over is not presented for ${first.route}",
                    ),
                ),
            )
            return
        }

        val segmentId = first.shown
        val pageViews = pages.map { obtainPage(hostActivity, it) }
        val dialog = AndroidPrimerSegmentDialog(
            hostActivity = hostActivity,
            segmentId = segmentId,
            initialPages = pageViews,
            callbacks = callbacks,
            onUserDismissed = { dismissedId -> removeSegmentsFrom(dismissedId) },
            onUserPopped = { pruneUnreferencedPages() },
        )
        segments[segmentId] = dialog
        try {
            dialog.show()
            onResult(PrimerMachineSegmentPresentResult.Presented)
        } catch (error: Throwable) {
            segments.remove(segmentId)
            onResult(
                PrimerMachineSegmentPresentResult.Failed(
                    PrimerMachineEdgeFault(
                        code = "edge.no-host",
                        detail = error.message ?: error.toString(),
                    ),
                ),
            )
        }
    }

    override fun setPages(
        segmentId: PrimerMachineShown,
        pages: List<PrimerMachinePresented>,
        onComplete: () -> Unit,
    ) {
        val dialog = segments[segmentId]
        val hostActivity = activityRef
        if (dialog == null || hostActivity == null) {
            onComplete()
            return
        }
        val nextViews = pages.map { obtainPage(hostActivity, it) }
        dialog.setPages(nextViews)
        pruneUnreferencedPages()
        onComplete()
    }

    override fun dismiss(
        segmentId: PrimerMachineShown,
        animated: Boolean,
        onComplete: () -> Unit,
    ) {
        removeSegmentsFrom(segmentId)
        onComplete()
    }

    private fun removeSegmentsFrom(segmentId: PrimerMachineShown) {
        val keys = segments.keys.toList()
        val startIndex = keys.indexOf(segmentId)
        if (startIndex >= 0) {
            val toDismiss = keys.subList(startIndex, keys.size).asReversed()
            for (key in toDismiss) {
                segments.remove(key)?.dismissProgrammatically()
            }
            pruneUnreferencedPages()
        }
    }

    override fun updatePresented(presented: List<PrimerMachinePresented>) {
        for (entry in presented) {
            pages[entry.shown]?.follow(entry)
            segments[entry.shown]?.follow(entry)
        }
    }

    override fun updateReachable(reachable: PrimerMachineShown?) {
        for ((shown, pageView) in pages) {
            pageView.reachable = shown == reachable
        }
    }

    override fun updateAssets(assets: PrimerMachineAssets) {
        currentAssets = assets
        for (dialog in segments.values) {
            dialog.updateAssets(assets)
        }
    }

    override fun currentPlaces(
        shown: List<PrimerMachineShown>,
    ): List<Pair<PrimerMachineShown, PrimerMachineScreenPlace?>> =
        shown.map { id -> id to pages[id]?.currentPlace() }

    override fun currentEnvironment(): PrimerMachineEnvironment =
        PrimerMachineEnvironment.fromContext(
            context = activityRef ?: appContext,
            colorSchemeMode = colorSchemeMode,
            reducesMotion = reducesMotion,
        )

    override fun updateContentHeight(shown: PrimerMachineShown, contentHeightDp: Float?) {
        if (contentHeightDp == null || !contentHeightDp.isFinite() || contentHeightDp <= 0f) return
        val context = activityRef ?: appContext
        val density = context.resources.displayMetrics.density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val heightPx = (contentHeightDp * density).roundToInt().coerceAtLeast(1)
        for (dialog in segments.values) {
            if (dialog.segmentId == shown || dialog.pages.lastOrNull()?.shown == shown) {
                dialog.updateMeasuredContentHeightPx(heightPx)
            }
        }
    }

    override fun requestFrame() {
        onRequestFrame()
    }

    private fun handleHostActivityDestroyed() {
        val wasReleased = released
        onReleased()
        if (!wasReleased) {
            callbacks.onHostDestroyed()
        }
    }

    override fun onReleased() {
        if (released) return
        released = true
        unregisterObservers()
        dismissAllDialogs()
        for (page in pages.values) {
            page.dispose()
        }
        pages.clear()
        activityRef = null
    }

    private fun obtainPage(hostActivity: Activity, presented: PrimerMachinePresented): AndroidPrimerPageView {
        val existing = pages[presented.shown]
        if (existing != null) {
            existing.follow(presented)
            return existing
        }
        val created = AndroidPrimerPageView(
            context = hostActivity,
            presented = presented,
            initialAssets = currentAssets,
            recoveryAffordanceDelayMillis = recoveryAffordanceDelayMillis,
            onRefresh = { callbacks.onRefreshTapped() },
            onExit = { callbacks.onExitTapped() },
            contentView = pageContentFactory(hostActivity, presented),
        )
        pages[presented.shown] = created
        return created
    }

    private fun pruneUnreferencedPages() {
        val referenced = segments.values.flatMapTo(HashSet()) { dialog -> dialog.pages.map { it.shown } }
        val iterator = pages.entries.iterator()
        while (iterator.hasNext()) {
            val (id, page) = iterator.next()
            if (id !in referenced) {
                page.dispose()
                iterator.remove()
            }
        }
    }

    private fun dismissAllDialogs() {
        for (dialog in segments.values.toList().asReversed()) {
            dialog.dismissProgrammatically()
        }
        segments.clear()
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

    private object NoOpCallbacks : AndroidPrimerSegmentCallbacks {
        override fun onSwipeBegan(segmentId: PrimerMachineShown) = Unit
        override fun onSwipeEnded(segmentId: PrimerMachineShown, completed: Boolean) = Unit
        override fun onSwipeRefused(segmentId: PrimerMachineShown) = Unit
        override fun onEdgeSwipeBegan(page: PrimerMachineShown) = Unit
        override fun onEdgeSwipeEnded(page: PrimerMachineShown, completed: Boolean) = Unit
        override fun onEdgeSwipeRefused(page: PrimerMachineShown) = Unit
        override fun onRefreshTapped() = Unit
        override fun onExitTapped() = Unit
        override fun onEnvironmentChanged() = Unit
    }
}
