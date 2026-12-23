package ai.nuxie.sdk.preview

import ai.nuxie.sdk.logging.NuxieLog
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.lang.ref.WeakReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Presentation seam for the subtle active Preview pill (`Previewing · Reset · Exit`) and the
 * fail-closed `410` blocking Reconnect-or-Exit dialog.
 */
internal interface PreviewOverlayHost {
    fun render(state: PreviewSessionState)
    fun onActivityResumed(activity: Activity, state: PreviewSessionState)
    fun onActivityPaused(activity: Activity)
    fun dismissAll()
}

/**
 * Native Android View / Dialog implementation of [PreviewOverlayHost].
 *
 * - In [PreviewSessionState.Active]: attaches a compact dark capsule pill at top-center of the
 *   foreground Activity's content view displaying the target (`Draft` or `Production` badge),
 *   a **Reset** button, and an **Exit** button.
 * - In [PreviewSessionState.Ended]: removes the pill and presents a non-cancelable blocking
 *   `AlertDialog` showing the ended reason and requiring the user to explicitly tap
 *   **Exit Preview** or **Reconnect** with a fresh link/code.
 * - In [PreviewSessionState.Inactive]: removes both pill and dialog cleanly.
 */
internal class AndroidPreviewOverlayHost(
    private val activityProvider: () -> Activity?,
    private val scope: CoroutineScope,
    private val onResetRequested: suspend () -> Unit,
    private val onExitRequested: suspend () -> Unit,
    private val onReconnectRequested: suspend (String) -> Result<PreviewSession>,
    private val overlayEnabled: Boolean = true,
) : PreviewOverlayHost {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var currentState: PreviewSessionState = PreviewSessionState.Inactive
    private var pillActivityRef = WeakReference<Activity>(null)
    private var pillViewRef = WeakReference<View>(null)
    private var endedDialogRef = WeakReference<AlertDialog>(null)
    private var endedDialogActivityRef = WeakReference<Activity>(null)
    private var endedDialogKey: String? = null

    override fun render(state: PreviewSessionState) {
        postOnMain {
            currentState = state
            applyStateOnMain(activityProvider(), state)
        }
    }

    override fun onActivityResumed(activity: Activity, state: PreviewSessionState) {
        postOnMain {
            currentState = state
            applyStateOnMain(activity, state)
        }
    }

    override fun onActivityPaused(activity: Activity) {
        postOnMain {
            if (pillActivityRef.get() === activity) {
                removePillOnMain()
            }
            if (endedDialogActivityRef.get() === activity) {
                dismissEndedDialogOnMain()
            }
        }
    }

    override fun dismissAll() {
        postOnMain {
            currentState = PreviewSessionState.Inactive
            removePillOnMain()
            dismissEndedDialogOnMain()
        }
    }

    private fun postOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun applyStateOnMain(activity: Activity?, state: PreviewSessionState) {
        val host = activity?.takeUnless { it.isFinishing || it.isDestroyed }
        when (state) {
            PreviewSessionState.Inactive -> {
                removePillOnMain()
                dismissEndedDialogOnMain()
            }
            is PreviewSessionState.Active -> {
                dismissEndedDialogOnMain()
                if (!overlayEnabled || host == null) {
                    removePillOnMain()
                    return
                }
                showPillOnMain(host, state.session)
            }
            is PreviewSessionState.Ended -> {
                removePillOnMain()
                if (!overlayEnabled || host == null) {
                    return
                }
                showEndedDialogOnMain(host, state)
            }
        }
    }

    private fun showPillOnMain(activity: Activity, session: PreviewSession) {
        val content = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        removePillOnMain()

        val pill = buildPillView(activity, session)
        val params = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL,
        ).apply {
            topMargin = dp(activity, 12)
        }
        try {
            content.addView(pill, params)
            pill.elevation = dp(activity, 12).toFloat()
            pillActivityRef = WeakReference(activity)
            pillViewRef = WeakReference(pill)
        } catch (error: Throwable) {
            NuxieLog.d(LOG_TAG, "Could not attach preview pill overlay", error)
        }
    }

    private fun buildPillView(context: Context, session: PreviewSession): View {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            tag = PILL_VIEW_TAG
            setPadding(dp(context, 10), dp(context, 6), dp(context, 10), dp(context, 6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(context, 999).toFloat()
                setColor(Color.parseColor("#E6161616"))
                setStroke(dp(context, 1), Color.parseColor("#38FFFFFF"))
            }
        }

        val badgeText = if (session.isDraftPreview) "DRAFT" else "PROD"
        val badgeColor = if (session.isDraftPreview) {
            Color.parseColor("#33F59E0B")
        } else {
            Color.parseColor("#3310B981")
        }
        val badgeInk = if (session.isDraftPreview) {
            Color.parseColor("#FBBF24")
        } else {
            Color.parseColor("#34D399")
        }

        val badge = TextView(context).apply {
            text = badgeText
            setTextColor(badgeInk)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(context, 6), dp(context, 2), dp(context, 6), dp(context, 2))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(context, 999).toFloat()
                setColor(badgeColor)
            }
        }
        container.addView(badge)

        val title = TextView(context).apply {
            text = "Previewing ${session.displayLabel}"
            setTextColor(Color.parseColor("#F4F4F5"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(context, 148)
            setPadding(dp(context, 8), 0, dp(context, 8), 0)
        }
        container.addView(title)

        val resetBtn = buildPillAction(context, "Reset", Color.parseColor("#A1A1AA")) {
            scope.launch {
                runCatching { onResetRequested() }
            }
        }
        container.addView(resetBtn)

        val divider = TextView(context).apply {
            text = "·"
            setTextColor(Color.parseColor("#52525B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(context, 4), 0, dp(context, 4), 0)
        }
        container.addView(divider)

        val exitBtn = buildPillAction(context, "Exit", Color.parseColor("#F87171")) {
            scope.launch {
                runCatching { onExitRequested() }
            }
        }
        container.addView(exitBtn)

        return container
    }

    private fun buildPillAction(
        context: Context,
        label: String,
        color: Int,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        text = label
        tag = label
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(context, 4), dp(context, 2), dp(context, 4), dp(context, 2))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun removePillOnMain() {
        val view = pillViewRef.get()
        if (view != null) {
            (view.parent as? ViewGroup)?.removeView(view)
        }
        pillViewRef.clear()
        pillActivityRef.clear()
    }

    private fun showEndedDialogOnMain(activity: Activity, state: PreviewSessionState.Ended) {
        val key = "${state.session?.sessionId.orEmpty()}:${state.reason.wireValue}:${state.rawReason.orEmpty()}"
        val existing = endedDialogRef.get()
        if (existing != null && existing.isShowing &&
            endedDialogActivityRef.get() === activity &&
            endedDialogKey == key
        ) {
            return
        }
        dismissEndedDialogOnMain()

        val inset = dp(activity, 20)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(inset, dp(activity, 12), inset, dp(activity, 8))
        }

        val messageView = TextView(activity).apply {
            text = "${state.reason.humanSummary}\n\nLive Production fallback is blocked to prevent " +
                "unintended live activity. Paste a new preview link or code to reconnect, or tap " +
                "Exit Preview to return cleanly to the configured channel."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }
        content.addView(messageView)

        val codeInput = EditText(activity).apply {
            hint = "Preview link or bootstrap code"
            isSingleLine = true
            tag = RECONNECT_INPUT_TAG
        }
        content.addView(
            codeInput,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(activity, 12) },
        )

        val errorView = TextView(activity).apply {
            setTextColor(Color.parseColor("#EF4444"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            visibility = View.GONE
        }
        content.addView(
            errorView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(activity, 6) },
        )

        val actionsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val exitButton = Button(activity).apply {
            text = "Exit Preview"
            tag = EXIT_PREVIEW_BUTTON_TAG
        }
        val reconnectButton = Button(activity).apply {
            text = "Reconnect"
            tag = RECONNECT_BUTTON_TAG
        }
        actionsRow.addView(exitButton)
        actionsRow.addView(reconnectButton)
        content.addView(
            actionsRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(activity, 12) },
        )

        val dialog = AlertDialog.Builder(activity)
            .setTitle("Preview Session Ended")
            .setView(content)
            .setCancelable(false)
            .create()
        dialog.setCanceledOnTouchOutside(false)

        exitButton.setOnClickListener {
            exitButton.isEnabled = false
            reconnectButton.isEnabled = false
            scope.launch {
                runCatching { onExitRequested() }
            }
        }
        reconnectButton.setOnClickListener {
            val raw = codeInput.text?.toString()?.trim().orEmpty()
            if (raw.isEmpty()) {
                errorView.text = "Enter a preview link or bootstrap code to reconnect."
                errorView.visibility = View.VISIBLE
                return@setOnClickListener
            }
            errorView.visibility = View.GONE
            exitButton.isEnabled = false
            reconnectButton.isEnabled = false
            scope.launch {
                val result = onReconnectRequested(raw)
                result.onFailure { err ->
                    postOnMain {
                        if (dialog.isShowing) {
                            errorView.text = err.message ?: "Could not reconnect preview session."
                            errorView.visibility = View.VISIBLE
                            exitButton.isEnabled = true
                            reconnectButton.isEnabled = true
                        }
                    }
                }
            }
        }

        try {
            dialog.show()
            endedDialogRef = WeakReference(dialog)
            endedDialogActivityRef = WeakReference(activity)
            endedDialogKey = key
        } catch (error: WindowManager.BadTokenException) {
            NuxieLog.d(LOG_TAG, "Could not show preview ended dialog", error)
        }
    }

    private fun dismissEndedDialogOnMain() {
        val existing = endedDialogRef.get()
        if (existing != null) {
            runCatching {
                if (existing.isShowing) {
                    existing.dismiss()
                }
            }
        }
        endedDialogRef.clear()
        endedDialogActivityRef.clear()
        endedDialogKey = null
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    internal companion object {
        const val LOG_TAG = "NuxiePreview"
        const val PILL_VIEW_TAG = "nuxie_preview_pill"
        const val RECONNECT_INPUT_TAG = "nuxie_preview_reconnect_input"
        const val RECONNECT_BUTTON_TAG = "nuxie_preview_reconnect_button"
        const val EXIT_PREVIEW_BUTTON_TAG = "nuxie_preview_exit_button"
    }
}
