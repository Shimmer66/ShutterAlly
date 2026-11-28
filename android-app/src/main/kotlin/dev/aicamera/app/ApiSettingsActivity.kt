package dev.aicamera.app

import android.os.Bundle
import android.text.InputType
import android.view.WindowManager
import android.widget.*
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
    private lateinit var error: TextView
    private lateinit var testStatus: TextView
    private val tester=Executors.newSingleThreadExecutor()
    private var state=ModelProfileState(emptyList(),null)
    private var selectedId: String?=null
    private var changing=false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window,false);window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        store=ApiSettingsStore(this);state=store.readModelState()
        val panel=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;val inset=24.dp;setPadding(inset,inset,inset,inset) }
        fun label(text: Int) { panel.addView(TextView(this).apply { setText(text);textSize=15f },LinearLayout.LayoutParams(-1,36.dp)) }
        fun field(text: Int,id: Int,type: Int): EditText { label(text);return EditText(this).apply {
            this.id=id;inputType=type;setSingleLine();isSaveEnabled=false
            importantForAutofill=android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            panel.addView(this,LinearLayout.LayoutParams(-1,64.dp))
        } }
        label(R.string.model_profiles)
        profileSelector=Spinner(this).apply { id=R.id.model_profile_selector }
        panel.addView(profileSelector,LinearLayout.LayoutParams(-1,56.dp))
        val profileActions=LinearLayout(this)
        profileActions.addView(Button(this).apply { id=R.id.model_profile_new;setText(R.string.model_profile_new) },LinearLayout.LayoutParams(0,52.dp,1f))
        profileActions.addView(Button(this).apply { id=R.id.model_profile_delete;setText(R.string.model_profile_delete) },LinearLayout.LayoutParams(0,52.dp,1f))
        panel.addView(profileActions)
        profileName=field(R.string.model_profile_name,R.id.model_profile_name,InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        analysisEnabled=Switch(this).apply { id=R.id.model_analysis_enabled;setText(R.string.model_analysis_enabled) };panel.addView(analysisEnabled,LinearLayout.LayoutParams(-1,52.dp))
        url=field(R.string.api_url,R.id.api_url,InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI).apply { setHint(R.string.api_url_hint) }
        key=field(R.string.api_key,R.id.api_key,InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        model=field(R.string.api_model,R.id.api_model,InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        imageEnabled=Switch(this).apply { id=R.id.image_enabled;setText(R.string.image_profile) };panel.addView(imageEnabled,LinearLayout.LayoutParams(-1,52.dp))
        imagePanel=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL };panel.addView(imagePanel)
        share=Switch(this).apply { id=R.id.image_share;setText(R.string.image_share) };imagePanel.addView(share,LinearLayout.LayoutParams(-1,52.dp))
        fun imageField(text: Int,id: Int,type: Int): EditText { imagePanel.addView(TextView(this).apply { setText(text);textSize=15f },LinearLayout.LayoutParams(-1,36.dp));return EditText(this).apply {
            this.id=id;inputType=type;setSingleLine();isSaveEnabled=false;importantForAutofill=android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            imagePanel.addView(this,LinearLayout.LayoutParams(-1,64.dp))
        } }
        imageModel=imageField(R.string.image_model,R.id.image_model,InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        imageUrl=imageField(R.string.api_url,R.id.image_url,InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI).apply { setHint(R.string.api_url_hint) }
        imageKey=imageField(R.string.api_key,R.id.image_key,InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        imageEnabled.setOnCheckedChangeListener { _,_ -> refreshImage() };share.setOnCheckedChangeListener { _,_ -> refreshImage() }
        error=TextView(this).apply { setTextColor(android.graphics.Color.rgb(245,150,140)) };panel.addView(error)
        testStatus=TextView(this).apply { id=R.id.model_test_status;setTextColor(android.graphics.Color.rgb(180,190,190));textSize=13f };panel.addView(testStatus,LinearLayout.LayoutParams(-1,42.dp))
        panel.addView(Button(this).apply { id=R.id.model_test_connection;setText(R.string.model_test_connection);setOnClickListener { testConnection() } })
        panel.addView(Button(this).apply { id=R.id.api_save;setText(R.string.save);setOnClickListener { saveCurrent() } })
        panel.addView(Button(this).apply { id=R.id.api_clear;setText(R.string.api_clear);setOnClickListener { store.clear();setResult(RESULT_OK);finish() } })
        panel.addView(Button(this).apply { setText(R.string.close);setOnClickListener { finish() } })
        profileSelector.onItemSelectedListener=object: android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?)=Unit
            override fun onItemSelected(parent: android.widget.AdapterView<*>?,view: android.view.View?,position: Int,id: Long) {
                if(!changing && position<state.profiles.size) { val profile=state.profiles[position];state=state.copy(activeId=profile.id);store.saveModelState(state);load(profile) }
            }
        }
        panel.findViewById<Button>(R.id.model_profile_new).setOnClickListener { val next=ConfiguredModelProfile(UUID.randomUUID().toString(),"新配置");state=state.copy(profiles=state.profiles+next,activeId=next.id);rebuildSelector();load(next) }
        panel.findViewById<Button>(R.id.model_profile_delete).setOnClickListener { deleteCurrent() }
        val scroll=ScrollView(this).apply { setBackgroundColor(android.graphics.Color.rgb(12,17,19));addView(panel) };setContentView(scroll)
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { view,insets -> val safe=insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime() or WindowInsetsCompat.Type.displayCutout());view.setPadding(safe.left,safe.top,safe.right,safe.bottom);insets }
        rebuildSelector();state.profiles.firstOrNull { it.id==state.activeId }?.let(::load) ?: load(ConfiguredModelProfile("default","默认配置"));refreshImage()
    }
    private fun rebuildSelector() { changing=true;profileSelector.adapter=ArrayAdapter(this,android.R.layout.simple_spinner_dropdown_item,state.profiles.map { it.name });val index=state.profiles.indexOfFirst { it.id==state.activeId }.coerceAtLeast(0);if(state.profiles.isNotEmpty()) profileSelector.setSelection(index);changing=false }
    private fun refreshImage() {
        if (!::imagePanel.isInitialized) return
        imagePanel.visibility=if(imageEnabled.isChecked) android.view.View.VISIBLE else android.view.View.GONE
        imageUrl.isEnabled=!share.isChecked;imageKey.isEnabled=!share.isChecked
        imageUrl.visibility=if(share.isChecked) android.view.View.GONE else android.view.View.VISIBLE
        imageKey.visibility=imageUrl.visibility
    }
    private fun load(profile: ConfiguredModelProfile) {
        selectedId=profile.id;profileName.setText(profile.name);analysisEnabled.isChecked=profile.analysisEnabled
        profile.analysis?.let { url.setText(it.baseUrl);model.setText(it.model);key.setText("");key.setHint(R.string.api_keep_key) } ?: run { url.setText("");model.setText("");key.setText("");key.hint=null }
        imageEnabled.isChecked=profile.imageEnabled && (profile.imageModel!=null || profile.separateImageApi!=null);share.isChecked=profile.separateImageApi==null && profile.imageModel!=null
        imageModel.setText(profile.imageModel ?: profile.separateImageApi?.model ?: "");imageUrl.setText(profile.separateImageApi?.baseUrl ?: "");imageKey.setText("");imageKey.hint=if(profile.separateImageApi!=null) getString(R.string.api_keep_key) else null
        refreshImage()
    }
    private fun saveCurrent() {
        try {
            val name=profileName.text.toString().trim().ifBlank { "默认配置" };val old=state.profiles.firstOrNull { it.id==selectedId }
            val address=url.text.toString().trim();val modelName=model.text.toString().trim();val credential=key.text.toString().trim()
            val analysis=if(address.isEmpty() && modelName.isEmpty() && credential.isEmpty() && old?.analysis==null) null else UserPhotoApi(address,credential.ifBlank { old?.analysis?.key ?: "" },modelName)
            val imageName=imageModel.text.toString().trim();val imageAddress=imageUrl.text.toString().trim();val imageCredential=imageKey.text.toString().trim()
            val separate=if(!imageEnabled.isChecked || share.isChecked) null else if(imageAddress.isEmpty() && imageName.isEmpty() && imageCredential.isEmpty() && old?.separateImageApi==null) null else UserPhotoApi(imageAddress,imageCredential.ifBlank { old?.separateImageApi?.key ?: "" },imageName)
            val next=ConfiguredModelProfile(selectedId ?: UUID.randomUUID().toString(),name,analysis,if(imageEnabled.isChecked && share.isChecked) imageName.takeIf { it.isNotBlank() } else null,separate,analysisEnabled.isChecked,imageEnabled.isChecked)
            require(analysis!=null || (imageEnabled.isChecked && (imageName.isNotBlank() || separate!=null)))
            state=ModelProfileState(state.profiles.filterNot { it.id==next.id }+next,next.id);store.saveModelState(state);key.text.clear();imageKey.text.clear();setResult(RESULT_OK);rebuildSelector();load(next)
        } catch(_: Exception) { error.setText(R.string.api_invalid) }
    }
    private fun deleteCurrent() { val id=selectedId ?: return;val list=state.profiles.filterNot { it.id==id };state=ModelProfileState(list,list.firstOrNull()?.id);if(list.isEmpty()) { store.clear();setResult(RESULT_OK);finish() } else { store.saveModelState(state);rebuildSelector();load(list.first()) } }
    private fun testConnection() {
        val old=state.profiles.firstOrNull { it.id==selectedId }
        val analysis=runCatching { UserPhotoApi(url.text.toString().trim(),key.text.toString().trim().ifBlank { old?.analysis?.key ?: "" },model.text.toString().trim()) }.getOrNull()
        val image=if(!imageEnabled.isChecked) null else if(share.isChecked) analysis else runCatching {
            UserPhotoApi(imageUrl.text.toString().trim(),imageKey.text.toString().trim().ifBlank { old?.separateImageApi?.key ?: "" },imageModel.text.toString().trim())
        }.getOrNull()
        if(analysis==null && image==null) { testStatus.setText(R.string.api_invalid);return }
        testStatus.setText(R.string.model_testing);findViewById<Button>(R.id.model_test_connection).isEnabled=false
        tester.execute {
            val results=mutableListOf<String>()
            analysis?.let { results+="摄影分析：${ModelConnectionTester.test(it).let { r -> "${r.label} ${r.elapsedMs}ms" }}" }
            if(image!=null && image!==analysis) results+="图片模型：${ModelConnectionTester.test(image).let { r -> "${r.label} ${r.elapsedMs}ms" }}"
            runOnUiThread { if(!isDestroyed) { testStatus.text=results.joinToString("\n");findViewById<Button>(R.id.model_test_connection).isEnabled=true } }
        }
    }
    override fun onDestroy() { tester.shutdownNow();super.onDestroy() }
    private val Int.dp get()=(this*resources.displayMetrics.density).toInt()
}
