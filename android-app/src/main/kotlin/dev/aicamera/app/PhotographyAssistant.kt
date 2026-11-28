package dev.aicamera.app

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.doOnLayout
import androidx.core.widget.doAfterTextChanged
import dev.aicamera.core.PhotographySpeaker
import dev.aicamera.core.PhotographyTurn
import kotlin.math.roundToInt

internal enum class AssistantSubmission { CLOUD, LOCAL, KEEP_DRAFT, NEEDS_CONNECTION }

internal class PhotographyAssistant(
    private val context: Context,
    draft: String,
    private val send: (String) -> AssistantSubmission,
    private val continuousChanged: (Boolean) -> Unit,
    private val apply: () -> Unit,
    private val preferences: () -> Unit,
    private val connection: () -> Unit,
    private val undo: () -> Unit = {}
) {
    private fun dp(value: Int) = (context.resources.displayMetrics.density * value).roundToInt()

    private val panel = LinearLayout(context)
    private var onDismiss: (() -> Unit)? = null
    private var popup: PopupMenu? = null
    private var history: ScrollView? = null
    private var turns = emptyList<PhotographyTurn>()
    private var currentState = 0
    private var canApply = false
    private var canUndo = false
    private val input = EditText(context).apply {
        id = R.id.assistant_input
        background = null
        setHint(R.string.assistant_hint)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        maxLines = 2
        minLines = 1
        minHeight = dp(48)
        setPadding(dp(14), dp(8), dp(2), dp(8))
        textSize = 15f
        setTextColor(0xfff5f4f1.toInt())
        setHintTextColor(0xffb3b4b6.toInt())
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        filters = arrayOf(InputFilter.LengthFilter(500))
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        isSaveEnabled = false
        setText(draft)
        setSelection(length())
    }
    val draft: String get() = input.text.toString()

    private val more = icon(R.id.assistant_more, R.drawable.ic_more, R.string.assistant_more)
    private val dot = View(context).apply {
        id = R.id.assistant_config_dot
        background = rounded(0xffef6664.toInt(), 3)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val status = TextView(context).apply {
        id = R.id.assistant_status
        setTextColor(0xffefefed.toInt())
        textSize = 14f
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        setPadding(0, dp(4), dp(4), dp(4))
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = View.GONE
    }
    private val action = Button(context, null, 0, R.style.CameraButton).apply {
        textSize = 13f
        setTextColor(0xffffd563.toInt())
        setOnClickListener { if (id == R.id.assistant_undo) undo() else apply() }
    }
    private val responseRow = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(11), 0, dp(2), 0)
        addView(status, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addView(action, LinearLayout.LayoutParams(WRAP_CONTENT, dp(48)))
        visibility = View.GONE
    }
    private var configured = false
    private var continuousEnabled = false
    private var submittedDraft: String? = null
    private var parameterText: String? = null

    init {
        val sendButton = icon(R.id.assistant_send, R.drawable.ic_assistant_send, R.string.assistant_send)
        fun updateSendLabel() {
            sendButton.contentDescription = context.getString(
                if (input.text.isNullOrBlank()) R.string.assistant_analyze_frame else R.string.assistant_send
            )
        }
        updateSendLabel()
        input.doAfterTextChanged { updateSendLabel() }
        sendButton.setOnClickListener { submit() }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId != EditorInfo.IME_ACTION_SEND) false else {
                submit()
                true
            }
        }

        val collapse = icon(R.id.assistant_close, R.drawable.ic_assistant_collapse, R.string.assistant_collapse)
        val field = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(0xff2b2c2e.toInt(), 24)
            addView(input, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(sendButton, LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        val menuAnchor = FrameLayout(context).apply {
            addView(more, FrameLayout.LayoutParams(dp(48), dp(48)))
            addView(dot, FrameLayout.LayoutParams(dp(5), dp(5), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(13)
                marginEnd = dp(9)
            })
        }
        val composer = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(collapse, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(field, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(menuAnchor, LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        panel.apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(4), dp(2), dp(4))
            setBackgroundResource(R.drawable.assistant_sheet_surface)
            accessibilityPaneTitle = context.getString(R.string.ai_assistant)
            // Taps on a reply should not focus the scene underneath the panel.
            isClickable = true
            isFocusableInTouchMode = true
            addView(responseRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(composer, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        collapse.setOnClickListener { dismiss() }
        more.setOnClickListener { showMenu() }
    }

    fun show(host: FrameLayout, onDismiss: () -> Unit) {
        if (panel.parent === host) return
        dismiss()
        this.onDismiss = onDismiss
        host.addView(panel, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        host.visibility = View.VISIBLE
        panel.requestFocus()
    }

    fun dismiss() {
        val host = panel.parent as? FrameLayout ?: return
        popup?.dismiss()
        hideKeyboard()
        closeHistory()
        host.removeView(panel)
        if (host.childCount == 0) host.visibility = View.GONE
        val callback = onDismiss
        onDismiss = null
        callback?.invoke()
    }

    private fun hideKeyboard() {
        if (input.hasFocus()) {
            context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(input.windowToken, 0)
            panel.requestFocus()
        }
    }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(color)
    }

    private fun icon(viewId: Int, drawable: Int, label: Int) = ImageButton(context).apply {
        id = viewId
        val ripple = TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)
        setBackgroundResource(ripple.resourceId)
        setImageResource(drawable)
        setPadding(0, 0, 0, 0)
        scaleType = ImageView.ScaleType.CENTER
        contentDescription = context.getString(label)
    }

    private fun submit() {
        val value = input.text.toString().trim()
        when (val result = send(value)) {
            AssistantSubmission.NEEDS_CONNECTION -> connection()
            AssistantSubmission.KEEP_DRAFT -> return
            AssistantSubmission.CLOUD, AssistantSubmission.LOCAL -> {
                submittedDraft = value.takeIf { result == AssistantSubmission.CLOUD }
                input.text.clear()
                input.error = null
                hideKeyboard()
            }
        }
    }

    private fun showMenu() {
        val menuPopup = PopupMenu(context, more, Gravity.END).apply {
            if (turns.isNotEmpty()) menu.add(0, R.id.assistant_history, 0,
                if (history == null) R.string.assistant_history else R.string.assistant_latest)
            menu.add(0, R.id.assistant_connection, 1, R.string.assistant_connection)
            menu.add(0, R.id.ai_enabled, 2, R.string.ai_continuous).apply {
                isCheckable = true
                isChecked = continuousEnabled
                isEnabled = configured
            }
            val shortcuts = menu.addSubMenu(0, R.id.assistant_shortcuts, 3, R.string.assistant_shortcuts)
            shortcuts.add(0, R.id.intent_backlit, 0, R.string.intent_backlit)
            shortcuts.add(0, R.id.intent_natural, 1, R.string.intent_natural)
            shortcuts.add(0, R.id.intent_fullbody, 2, R.string.intent_fullbody)
            menu.add(0, R.id.assistant_preferences, 4, R.string.assistant_preferences)
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    R.id.assistant_history -> {
                        if (history == null) openHistory() else closeHistory()
                        updateResponse()
                    }
                    R.id.assistant_connection -> connection()
                    R.id.ai_enabled -> continuousChanged(!continuousEnabled)
                    R.id.assistant_preferences -> preferences()
                    R.id.intent_backlit -> fillDraft(R.string.assistant_draft_backlit)
                    R.id.intent_natural -> fillDraft(R.string.assistant_draft_natural)
                    R.id.intent_fullbody -> fillDraft(R.string.assistant_draft_fullbody)
                    else -> return@setOnMenuItemClickListener false
                }
                true
            }
        }
        menuPopup.setOnDismissListener { if (popup === it) popup = null }
        popup = menuPopup
        menuPopup.show()
    }

    private fun fillDraft(instruction: Int) {
        input.setText(instruction)
        input.setSelection(input.length())
        input.error = null
    }

    fun render(turns: List<PhotographyTurn>, state: Int, enabled: Boolean, canApply: Boolean, isConfigured: Boolean,
               canUndo: Boolean = false, parameterText: String? = null) {
        this.parameterText = parameterText
        configured = isConfigured
        continuousEnabled = enabled
        more.isSelected = enabled
        dot.visibility = if (configured) View.GONE else View.VISIBLE
        more.contentDescription = context.getString(if (configured) R.string.assistant_more else R.string.assistant_more_unconfigured)
        if (state == 0) submittedDraft = null
        if (state in failureStates) {
            submittedDraft?.takeIf { input.text.isBlank() }?.let {
                input.setText(it)
                input.setSelection(input.length())
            }
            submittedDraft = null
        }
        this.currentState = state
        this.canApply = canApply
        this.canUndo = canUndo
        if (this.turns != turns) {
            this.turns = turns.toList()
            history?.let { scroll ->
                if (turns.isEmpty()) closeHistory() else renderHistory(scroll)
            }
        }
        updateResponse()
    }

    private fun updateResponse() {
        val hasStatus = currentState != 0 && currentState != R.string.ai_off &&
            currentState != R.string.ai_unconfigured
        val latest = turns.lastOrNull { it.role == PhotographySpeaker.ASSISTANT } ?: turns.lastOrNull()
        val text = when {
            parameterText != null -> parameterText
            hasStatus -> context.getString(currentState)
            history == null -> latest?.text
            else -> null
        }
        status.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
        if (text != null) status.textIfChanged(text)
        action.id = if (canApply) R.id.apply_advice else R.id.assistant_undo
        action.textIfChanged(context.getString(if (canApply) R.string.ai_apply else R.string.camera_undo))
        action.visibility = if (canApply || canUndo) View.VISIBLE else View.GONE
        responseRow.visibility = if (!text.isNullOrEmpty() || canApply || canUndo) View.VISIBLE else View.GONE
    }

    private fun openHistory() {
        hideKeyboard()
        val scroll = object : ScrollView(context) {
            override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                val cap = minOf(dp(144), (resources.displayMetrics.heightPixels * .2f).roundToInt())
                val available = if (MeasureSpec.getMode(heightSpec) == MeasureSpec.UNSPECIFIED) cap
                    else minOf(cap, MeasureSpec.getSize(heightSpec))
                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST))
            }
        }
        scroll.id = R.id.assistant_messages
        scroll.addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(4), dp(10), dp(4))
        })
        history = scroll
        panel.addView(scroll, 0, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, 1f))
        renderHistory(scroll)
    }

    private fun closeHistory() {
        history?.let(panel::removeView)
        history = null
    }

    // The activity retains up to twelve turns. Build a transcript only while the user is reading it.
    private fun renderHistory(scroll: ScrollView) {
        val follow = !scroll.canScrollVertically(1) || turns.lastOrNull()?.role == PhotographySpeaker.USER
        val oldY = scroll.scrollY
        val messages = scroll.getChildAt(0) as LinearLayout
        messages.removeAllViews()
        for (turn in turns) {
            val mine = turn.role == PhotographySpeaker.USER
            val message = TextView(context).apply {
                text = turn.text
                textSize = 14f
                setTextColor(if (mine) 0xffc7c7c4.toInt() else Color.WHITE)
                setPadding(0, dp(4), 0, dp(4))
                contentDescription = context.getString(if (mine) R.string.assistant_user else R.string.ai_assistant) + "，" + turn.text
            }
            messages.addView(message, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                gravity = if (mine) Gravity.END else Gravity.START
                if (mine) marginStart = dp(30) else marginEnd = dp(22)
            })
        }
        messages.doOnLayout {
            val bottom = (messages.height - scroll.height).coerceAtLeast(0)
            scroll.scrollTo(0, if (follow) bottom else oldY.coerceIn(0, bottom))
        }
    }

    private companion object {
        val failureStates = setOf(R.string.ai_auth_error, R.string.ai_rate_limit, R.string.ai_config_error,
            R.string.ai_service_error, R.string.ai_response_error, R.string.ai_network_error, R.string.ai_timeout,
            R.string.ai_image_too_large, R.string.ai_memory_error, R.string.ai_frame_error, R.string.ai_expired)
    }
}
