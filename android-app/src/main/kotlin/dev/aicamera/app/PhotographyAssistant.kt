package dev.aicamera.app

import android.content.Context
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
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
import dev.aicamera.core.CoachActor
import dev.aicamera.core.PhotographySpeaker
import dev.aicamera.core.PhotographyTurn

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
    private fun dp(value: Int) = AiUiStyle.dp(context, value)

    private val accent = context.getColor(R.color.shooting_mode_accent)
    private val panel = LinearLayout(context)
    private var onDismiss: (() -> Unit)? = null
    private var popup: PopupMenu? = null
    private var history: ScrollView? = null
    private var historyDivider: View? = null
    private var turns = emptyList<PhotographyTurn>()
    private var currentState = 0
    private var currentActor: CoachActor? = null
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
        minHeight = dp(40)
        setPadding(dp(12), dp(6), dp(2), dp(6))
        textSize = 13f
        setTextColor(AiUiStyle.TEXT_PRIMARY)
        setHintTextColor(0xff9aa0a6.toInt())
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
        background = AiUiStyle.rounded(0xffef6664.toInt(), 3, context)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val roleTag = TextView(context).apply {
        id = R.id.assistant_role
        setText(R.string.ai_actor_subject)
        setTextColor(accent)
        textSize = 11f
        setPadding(0, 0, dp(5), 0)
        visibility = View.GONE
    }
    private val status = TextView(context).apply {
        id = R.id.assistant_status
        setTextColor(AiUiStyle.TEXT_PRIMARY)
        textSize = 12f
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        setLineSpacing(0f, 1.08f)
        setPadding(0, dp(4), dp(4), dp(4))
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = View.GONE
    }
    private val action = Button(context, null, 0, R.style.CameraButton).apply {
        textSize = 11.5f
        setTextColor(accent)
        minHeight = dp(34)
        minimumHeight = dp(34)
        setPadding(dp(6), 0, dp(6), 0)
        setOnClickListener { if (id == R.id.assistant_undo) undo() else apply() }
    }
    private val responseRow = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(10), dp(1), dp(4), dp(1))
        addView(roleTag, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        addView(status, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addView(action, LinearLayout.LayoutParams(WRAP_CONTENT, dp(34)))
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
            background = AiUiStyle.rounded(0xff26282b.toInt(), 20, context, AiUiStyle.STROKE_SUBTLE)
            addView(input, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(sendButton, LinearLayout.LayoutParams(dp(38), dp(38)))
        }
        val menuAnchor = FrameLayout(context).apply {
            addView(more, FrameLayout.LayoutParams(dp(40), dp(40)))
            addView(dot, FrameLayout.LayoutParams(dp(5), dp(5), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(9)
                marginEnd = dp(7)
            })
        }
        val composer = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(collapse, LinearLayout.LayoutParams(dp(40), dp(40)))
            addView(field, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                marginStart = dp(2)
                marginEnd = dp(2)
            })
            addView(menuAnchor, LinearLayout.LayoutParams(dp(40), dp(40)))
        }
        panel.apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(3), dp(4), dp(3))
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

    private fun icon(viewId: Int, drawable: Int, label: Int) = ImageButton(context).apply {
        id = viewId
        setBackgroundResource(AiUiStyle.borderlessRipple(context))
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
               canUndo: Boolean = false, parameterText: String? = null, actor: CoachActor? = null) {
        this.parameterText = parameterText
        this.currentActor = actor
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
        val showSubjectTag = !text.isNullOrEmpty() && !hasStatus && history == null && currentActor == CoachActor.SUBJECT
        roleTag.visibility = if (showSubjectTag) View.VISIBLE else View.GONE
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
                val cap = minOf(dp(136), (resources.displayMetrics.heightPixels * .2f).toInt())
                val available = if (MeasureSpec.getMode(heightSpec) == MeasureSpec.UNSPECIFIED) cap
                    else minOf(cap, MeasureSpec.getSize(heightSpec))
                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST))
            }
        }
        scroll.id = R.id.assistant_messages
        scroll.isVerticalScrollBarEnabled = false
        scroll.addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
        })
        val divider = View(context).apply { setBackgroundColor(AiUiStyle.HAIRLINE) }
        history = scroll
        historyDivider = divider
        panel.addView(scroll, 0, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, 1f))
        panel.addView(divider, 1, LinearLayout.LayoutParams(MATCH_PARENT, maxOf(1, dp(1))).apply {
            marginStart = dp(8)
            marginEnd = dp(8)
            bottomMargin = dp(2)
        })
        renderHistory(scroll)
    }

    private fun closeHistory() {
        historyDivider?.let(panel::removeView)
        historyDivider = null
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
                textSize = 12f
                setLineSpacing(0f, 1.1f)
                setTextColor(if (mine) 0xffd2d4d6.toInt() else AiUiStyle.TEXT_PRIMARY)
                background = AiUiStyle.rounded(if (mine) 0xff26282b.toInt() else 0xff1c1e21.toInt(), 10, context)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                contentDescription = context.getString(if (mine) R.string.assistant_user else R.string.ai_assistant) + "，" + turn.text
            }
            messages.addView(message, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                gravity = if (mine) Gravity.END else Gravity.START
                topMargin = dp(2)
                bottomMargin = dp(2)
                if (mine) marginStart = dp(36) else marginEnd = dp(28)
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
