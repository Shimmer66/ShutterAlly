package dev.aicamera.app

import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import dev.aicamera.core.UserPhotoApi
import java.util.UUID
import java.util.concurrent.Executors

/** Encrypted, user-owned model profiles. Analysis and image editing can use different active profiles. */
class ApiSettingsActivity : ComponentActivity() {
    private lateinit var store: ApiSettingsStore
    private lateinit var profileSelector: Spinner
    private lateinit var deleteProfileButton: Button
    private lateinit var profileName: EditText
    private lateinit var analysisEnabled: Switch
    private lateinit var imageEnabled: Switch
    private lateinit var share: Switch
    private lateinit var url: EditText
    private lateinit var key: EditText
    private lateinit var model: EditText
    private lateinit var imageModel: EditText
    private lateinit var imageUrl: EditText
    private lateinit var imageKey: EditText
    private lateinit var imagePanel: LinearLayout
    private lateinit var imageUrlLabel: TextView
    private lateinit var imageKeyLabel: TextView
    private lateinit var error: TextView
    private lateinit var testStatus: TextView
    private val tester = Executors.newSingleThreadExecutor()
    private var state = ModelProfileState(emptyList(), null)
    private var selectedId: String? = null
    private var changing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        store = ApiSettingsStore(this)
        state = store.readModelState()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(AiUiStyle.BG_PAGE)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(6), dp(2))
            addView(ImageButton(this@ApiSettingsActivity).apply {
                setBackgroundResource(AiUiStyle.borderlessRipple(this@ApiSettingsActivity))
                setImageResource(R.drawable.ic_back)
                scaleType = ImageView.ScaleType.CENTER
                contentDescription = getString(R.string.close)
                setOnClickListener { finish() }
            }, LinearLayout.LayoutParams(dp(44), dp(44)))
            addView(TextView(this@ApiSettingsActivity).apply {
                setText(R.string.ai_settings)
                textSize = 14f
                setTextColor(AiUiStyle.TEXT_PRIMARY)
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), 0, 0, 0)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(Button(this@ApiSettingsActivity, null, 0, R.style.CameraButton).apply {
                id = R.id.api_save
                setText(R.string.save)
                textSize = 12.5f
                setTextColor(AiUiStyle.ACCENT)
                minHeight = dp(40)
                minimumHeight = dp(40)
                setPadding(dp(12), 0, dp(12), 0)
                setOnClickListener { saveCurrent() }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)))
        }
        root.addView(header, LinearLayout.LayoutParams(-1, dp(48)))
        root.addView(AiUiStyle.hairline(this, 0))

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(6), dp(14), dp(24))
        }

        fun section(titleRes: Int, build: LinearLayout.() -> Unit): LinearLayout {
            body.addView(TextView(this).apply {
                setText(titleRes)
                textSize = 11f
                setTextColor(AiUiStyle.TEXT_MUTED)
                setPadding(dp(6), dp(8), dp(6), dp(4))
            })
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = AiUiStyle.rounded(AiUiStyle.BG_CARD, 12, this@ApiSettingsActivity, AiUiStyle.STROKE_SUBTLE)
                setPadding(dp(12), dp(8), dp(12), dp(10))
            }
            card.build()
            body.addView(card, LinearLayout.LayoutParams(-1, -2))
            return card
        }

        fun cardField(parent: LinearLayout, labelRes: Int, id: Int, type: Int, hintRes: Int? = null): Pair<TextView, EditText> {
            val label = TextView(this).apply {
                setText(labelRes)
                textSize = 11.5f
                setTextColor(AiUiStyle.TEXT_SECONDARY)
                setPadding(dp(2), dp(6), dp(2), dp(3))
            }
            val edit = EditText(this).apply {
                this.id = id
                inputType = type
                setSingleLine()
                isSaveEnabled = false
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                if (hintRes != null) setHint(hintRes)
                AiUiStyle.run { applyCompactFieldStyle(this@ApiSettingsActivity) }
            }
            parent.addView(label, LinearLayout.LayoutParams(-1, -2))
            parent.addView(edit, LinearLayout.LayoutParams(-1, -2))
            return label to edit
        }

        section(R.string.api_section_profiles) {
            profileSelector = Spinner(this@ApiSettingsActivity).apply {
                id = R.id.model_profile_selector
                background = AiUiStyle.rounded(AiUiStyle.BG_FIELD, 8, this@ApiSettingsActivity, AiUiStyle.STROKE_SUBTLE)
                setPopupBackgroundDrawable(AiUiStyle.rounded(AiUiStyle.BG_FIELD, 10, this@ApiSettingsActivity, AiUiStyle.STROKE_SUBTLE))
                setPadding(dp(4), 0, dp(4), 0)
            }
            val newBtn = Button(this@ApiSettingsActivity).apply {
                id = R.id.model_profile_new
                setText(R.string.model_profile_new)
                AiUiStyle.run { applyPillStyle(this@ApiSettingsActivity, textSp = 11.5f, heightDp = 36) }
            }
            deleteProfileButton = Button(this@ApiSettingsActivity).apply {
                id = R.id.model_profile_delete
                setText(R.string.model_profile_delete)
                AiUiStyle.run { applyPillStyle(this@ApiSettingsActivity, textColor = AiUiStyle.TEXT_DANGER, textSp = 11.5f, heightDp = 36) }
            }
            val selectorRow = LinearLayout(this@ApiSettingsActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(profileSelector, LinearLayout.LayoutParams(0, dp(36), 1f))
                addView(newBtn, LinearLayout.LayoutParams(-2, dp(36)).apply { marginStart = dp(6) })
                addView(deleteProfileButton, LinearLayout.LayoutParams(-2, dp(36)).apply { marginStart = dp(6) })
            }
            addView(selectorRow, LinearLayout.LayoutParams(-1, -2))
            addView(AiUiStyle.hairline(this@ApiSettingsActivity, 8))
            profileName = cardField(this, R.string.model_profile_name, R.id.model_profile_name,
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS).second
        }

        section(R.string.api_section_analysis) {
            analysisEnabled = Switch(this@ApiSettingsActivity).apply {
                id = R.id.model_analysis_enabled
                setText(R.string.model_analysis_enabled)
                AiUiStyle.run { applyCompactSwitchStyle(this@ApiSettingsActivity) }
            }
            addView(analysisEnabled, LinearLayout.LayoutParams(-1, -2))
            addView(AiUiStyle.hairline(this@ApiSettingsActivity, 4))
            url = cardField(this, R.string.api_url, R.id.api_url,
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI, R.string.api_url_hint).second
            key = cardField(this, R.string.api_key, R.id.api_key,
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD).second
            model = cardField(this, R.string.api_model, R.id.api_model,
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS).second
        }

        section(R.string.api_section_image) {
            imageEnabled = Switch(this@ApiSettingsActivity).apply {
                id = R.id.image_enabled
                setText(R.string.image_profile)
                AiUiStyle.run { applyCompactSwitchStyle(this@ApiSettingsActivity) }
            }
            addView(imageEnabled, LinearLayout.LayoutParams(-1, -2))
            imagePanel = LinearLayout(this@ApiSettingsActivity).apply { orientation = LinearLayout.VERTICAL }
            imagePanel.addView(AiUiStyle.hairline(this@ApiSettingsActivity, 4))
            share = Switch(this@ApiSettingsActivity).apply {
                id = R.id.image_share
                setText(R.string.image_share)
                AiUiStyle.run { applyCompactSwitchStyle(this@ApiSettingsActivity) }
            }
            imagePanel.addView(share, LinearLayout.LayoutParams(-1, -2))
            imageModel = cardField(imagePanel, R.string.image_model, R.id.image_model,
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS).second
            val imageUrlPair = cardField(imagePanel, R.string.api_url, R.id.image_url,
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI, R.string.api_url_hint)
            imageUrlLabel = imageUrlPair.first
            imageUrl = imageUrlPair.second
            val imageKeyPair = cardField(imagePanel, R.string.api_key, R.id.image_key,
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
            imageKeyLabel = imageKeyPair.first
            imageKey = imageKeyPair.second
            addView(imagePanel)
        }

        imageEnabled.setOnCheckedChangeListener { _, _ -> refreshImage() }
        share.setOnCheckedChangeListener { _, _ -> refreshImage() }

        error = TextView(this).apply {
            setTextColor(0xFFEF8E86.toInt())
            textSize = 11.5f
            setPadding(dp(4), dp(8), dp(4), 0)
            visibility = View.GONE
        }
        testStatus = TextView(this).apply {
            id = R.id.model_test_status
            setTextColor(AiUiStyle.TEXT_SECONDARY)
            textSize = 11.5f
            setLineSpacing(0f, 1.15f)
            setPadding(dp(4), dp(6), dp(4), 0)
            visibility = View.GONE
        }
        body.addView(error)
        body.addView(testStatus)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        actions.addView(Button(this).apply {
            id = R.id.model_test_connection
            setText(R.string.model_test_connection)
            AiUiStyle.run { applyPillStyle(this@ApiSettingsActivity, fill = AiUiStyle.BG_CARD, textSp = 12.5f, heightDp = 40) }
            setOnClickListener { testConnection() }
        }, LinearLayout.LayoutParams(0, dp(40), 1f))
        actions.addView(Button(this).apply {
            id = R.id.api_clear
            setText(R.string.api_clear)
            AiUiStyle.run { applyPillStyle(this@ApiSettingsActivity, fill = AiUiStyle.BG_CARD, textColor = AiUiStyle.TEXT_DANGER, textSp = 12.5f, heightDp = 40) }
            setOnClickListener { store.clear(); setResult(RESULT_OK); finish() }
        }, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginStart = dp(8) })
        body.addView(actions)

        profileSelector.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!changing && position < state.profiles.size) {
                    val profile = state.profiles[position]
                    state = state.copy(activeId = profile.id)
                    store.saveModelState(state)
                    load(profile)
                }
            }
        }
        findViewById<Button>(R.id.model_profile_new).setOnClickListener {
            val next = ConfiguredModelProfile(UUID.randomUUID().toString(), "新配置")
            state = state.copy(profiles = state.profiles + next, activeId = next.id)
            rebuildSelector()
            load(next)
        }
        deleteProfileButton.setOnClickListener { deleteCurrent() }

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(body)
        }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        rebuildSelector()
        state.profiles.firstOrNull { it.id == state.activeId }?.let(::load) ?: load(ConfiguredModelProfile("default", "默认配置"))
        refreshImage()
    }

    private fun rebuildSelector() {
        changing = true
        val empty = state.profiles.isEmpty()
        val items = if (empty) listOf(getString(R.string.api_profile_empty_choice)) else state.profiles.map { it.name }
        profileSelector.adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = (convertView as? TextView) ?: TextView(context)
                view.text = getItem(position)
                view.textSize = 12.5f
                view.setTextColor(if (empty) AiUiStyle.TEXT_HINT else AiUiStyle.TEXT_PRIMARY)
                view.isSingleLine = true
                view.ellipsize = TextUtils.TruncateAt.END
                view.gravity = Gravity.CENTER_VERTICAL
                view.setPadding(dp(8), 0, dp(20), 0)
                return view
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = (convertView as? TextView) ?: TextView(context)
                view.text = getItem(position)
                view.textSize = 12.5f
                view.setTextColor(if (empty) AiUiStyle.TEXT_HINT else AiUiStyle.TEXT_PRIMARY)
                view.setBackgroundColor(AiUiStyle.BG_FIELD)
                view.minHeight = dp(40)
                view.gravity = Gravity.CENTER_VERTICAL
                view.setPadding(dp(12), dp(8), dp(12), dp(8))
                return view
            }
        }
        val index = state.profiles.indexOfFirst { it.id == state.activeId }.coerceAtLeast(0)
        if (state.profiles.isNotEmpty()) profileSelector.setSelection(index)
        deleteProfileButton.isEnabled = !empty
        deleteProfileButton.alpha = if (empty) 0.4f else 1f
        changing = false
    }

    private fun refreshImage() {
        if (!::imagePanel.isInitialized) return
        imagePanel.visibility = if (imageEnabled.isChecked) View.VISIBLE else View.GONE
        imageUrl.isEnabled = !share.isChecked
        imageKey.isEnabled = !share.isChecked
        val customVisibility = if (share.isChecked) View.GONE else View.VISIBLE
        imageUrlLabel.visibility = customVisibility
        imageUrl.visibility = customVisibility
        imageKeyLabel.visibility = customVisibility
        imageKey.visibility = customVisibility
    }

    private fun load(profile: ConfiguredModelProfile) {
        selectedId = profile.id
        error.text = ""
        error.visibility = View.GONE
        profileName.setText(profile.name)
        analysisEnabled.isChecked = profile.analysisEnabled
        profile.analysis?.let {
            url.setText(it.baseUrl)
            model.setText(it.model)
            key.setText("")
            key.setHint(R.string.api_keep_key)
        } ?: run {
            url.setText("")
            model.setText("")
            key.setText("")
            key.hint = null
        }
        imageEnabled.isChecked = profile.imageEnabled && (profile.imageModel != null || profile.separateImageApi != null)
        share.isChecked = profile.separateImageApi == null && profile.imageModel != null
        imageModel.setText(profile.imageModel ?: profile.separateImageApi?.model ?: "")
        imageUrl.setText(profile.separateImageApi?.baseUrl ?: "")
        imageKey.setText("")
        imageKey.hint = if (profile.separateImageApi != null) getString(R.string.api_keep_key) else null
        refreshImage()
    }

    private fun saveCurrent() {
        try {
            val name = profileName.text.toString().trim().ifBlank { "默认配置" }
            val old = state.profiles.firstOrNull { it.id == selectedId }
            val address = url.text.toString().trim()
            val modelName = model.text.toString().trim()
            val credential = key.text.toString().trim()
            val analysis = if (address.isEmpty() && modelName.isEmpty() && credential.isEmpty() && old?.analysis == null) null
            else UserPhotoApi(address, credential.ifBlank { old?.analysis?.key ?: "" }, modelName)
            val imageName = imageModel.text.toString().trim()
            val imageAddress = imageUrl.text.toString().trim()
            val imageCredential = imageKey.text.toString().trim()
            val separate = if (!imageEnabled.isChecked || share.isChecked) null
            else if (imageAddress.isEmpty() && imageName.isEmpty() && imageCredential.isEmpty() && old?.separateImageApi == null) null
            else UserPhotoApi(imageAddress, imageCredential.ifBlank { old?.separateImageApi?.key ?: "" }, imageName)
            val next = ConfiguredModelProfile(
                selectedId ?: UUID.randomUUID().toString(),
                name,
                analysis,
                if (imageEnabled.isChecked && share.isChecked) imageName.takeIf { it.isNotBlank() } else null,
                separate,
                analysisEnabled.isChecked,
                imageEnabled.isChecked
            )
            require(analysis != null || (imageEnabled.isChecked && (imageName.isNotBlank() || separate != null)))
            state = ModelProfileState(state.profiles.filterNot { it.id == next.id } + next, next.id)
            store.saveModelState(state)
            key.text.clear()
            imageKey.text.clear()
            setResult(RESULT_OK)
            rebuildSelector()
            load(next)
        } catch (_: Exception) {
            error.setText(R.string.api_invalid)
            error.visibility = View.VISIBLE
        }
    }

    private fun deleteCurrent() {
        val id = selectedId ?: return
        val list = state.profiles.filterNot { it.id == id }
        state = ModelProfileState(list, list.firstOrNull()?.id)
        if (list.isEmpty()) {
            store.clear()
            setResult(RESULT_OK)
            finish()
        } else {
            store.saveModelState(state)
            rebuildSelector()
            load(list.first())
        }
    }

    private fun testConnection() {
        val old = state.profiles.firstOrNull { it.id == selectedId }
        val analysis = runCatching {
            UserPhotoApi(url.text.toString().trim(), key.text.toString().trim().ifBlank { old?.analysis?.key ?: "" }, model.text.toString().trim())
        }.getOrNull()
        val image = if (!imageEnabled.isChecked) null else if (share.isChecked) analysis else runCatching {
            UserPhotoApi(imageUrl.text.toString().trim(), imageKey.text.toString().trim().ifBlank { old?.separateImageApi?.key ?: "" }, imageModel.text.toString().trim())
        }.getOrNull()
        if (analysis == null && image == null) {
            testStatus.setText(R.string.api_invalid)
            testStatus.visibility = View.VISIBLE
            return
        }
        testStatus.setText(R.string.model_testing)
        testStatus.visibility = View.VISIBLE
        val testButton = findViewById<Button>(R.id.model_test_connection)
        testButton.isEnabled = false
        tester.execute {
            val results = mutableListOf<String>()
            analysis?.let { results += "摄影分析：${ModelConnectionTester.test(it).let { r -> "${r.label} ${r.elapsedMs}ms" }}" }
            if (image != null && image !== analysis) results += "图片模型：${ModelConnectionTester.test(image).let { r -> "${r.label} ${r.elapsedMs}ms" }}"
            runOnUiThread {
                if (!isDestroyed) {
                    testStatus.text = results.joinToString("\n")
                    testStatus.visibility = View.VISIBLE
                    testButton.isEnabled = true
                }
            }
        }
    }

    override fun onDestroy() {
        tester.shutdownNow()
        super.onDestroy()
    }

    private val Int.dp get() = AiUiStyle.dp(this@ApiSettingsActivity, this)
}
