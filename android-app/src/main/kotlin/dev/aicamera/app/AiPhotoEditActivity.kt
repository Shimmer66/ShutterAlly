package dev.aicamera.app

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import dev.aicamera.core.*
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

/** Selected-photo editing only. Network results stay private until the user chooses Save. */
class AiPhotoEditActivity: ComponentActivity() {
    private val photos by lazy { PhotoRepository.get(this) }
    private lateinit var source: PhotoRepository.Entry
    private lateinit var draft: ImageEditDraft
    private var sourceEdit=PhotoEdit()
    private lateinit var image: PhotoZoomView
    private lateinit var message: TextView
    private lateinit var prompt: EditText
    private lateinit var bokeh: Button
    private val bokehLabels = intArrayOf(R.string.bokeh_off, R.string.bokeh_light, R.string.bokeh_natural, R.string.bokeh_strong)
    private var bokehLevel = 0
    private lateinit var send: Button
    private lateinit var save: Button
    private lateinit var undo: Button
    private lateinit var cancel: Button
    private lateinit var connection: Button
    private lateinit var configurationDot: View
    private val worker=Executors.newSingleThreadExecutor()
    private var client: CloudImageEditClient?=null
    @Volatile private var revision=0
    private var previewRevision=0
    private var loading=false
    private var working=false
    private var saving=false
    @Volatile private var closed=false
    private var preview: Bitmap?=null
    private var original: Bitmap?=null
    private var comparing=false
    private var restoringState: Bundle?=null
    private var exitDialog: AlertDialog?=null
    private val settings=registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { updateControls() }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        onBackPressedDispatcher.addCallback(this,object: androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { confirmExit() }
        })
        restoringState=state
        val sourceId=state?.getString("sourceId") ?: intent.getStringExtra("photoId")
        fun open() {
            val selected=sourceId?.let(photos::entry)
            if(selected==null) finish() else createEditor(state,selected)
        }
        if(photos.busy) {
            setContentView(TextView(this).apply { setText(R.string.photo_loading);gravity=Gravity.CENTER })
            photos.status.observe(this) { if(!it.busy) { photos.status.removeObservers(this);open() } }
        } else open()
    }
    private fun createEditor(state: Bundle?,selected: PhotoRepository.Entry) {
        source=selected
        val savedEdit = state?.getString("sourceEdit") ?: intent.getStringExtra("photoEdit")
        sourceEdit = savedEdit?.let { runCatching { OpenAiPhotography.json.decodeFromString<PhotoEdit>(it) }.getOrNull() } ?: source.edit
        bokehLevel = (state?.getInt("bokehLevel") ?: 0).coerceIn(bokehLabels.indices)
        draft=ImageEditDraft(this,source.id,state?.getString("draftId"))
        WindowCompat.setDecorFitsSystemWindows(window,false)
        val root=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;setBackgroundColor(0xff08090a.toInt()) }
        fun button(label: Int,id: Int,action: () -> Unit)=Button(this,null,0,R.style.CameraButton).apply { this.id=id;setText(label);setOnClickListener { action() } }
        val header=LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL }
        header.addView(button(R.string.close,View.NO_ID,::confirmExit))
        header.addView(button(R.string.photo_compare,R.id.image_edit_compare) {}.apply {
            setOnTouchListener { view,event ->
                when(event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { comparing=true;original?.let(image::display) }
                    MotionEvent.ACTION_UP,MotionEvent.ACTION_CANCEL -> { comparing=false;preview?.let(image::display);view.performClick() }
                };true
            }
        })
        header.addView(Space(this),LinearLayout.LayoutParams(0,1,1f))
        connection=CameraIconButton(this).apply {
            id=R.id.image_edit_connection;setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_more,0,0,0)
            contentDescription=getString(R.string.image_edit_connection)
            setOnClickListener { settings.launch(Intent(this@AiPhotoEditActivity,ApiSettingsActivity::class.java)) }
        }
        configurationDot=View(this).apply {
            id=R.id.image_edit_config_dot;importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
            background=android.graphics.drawable.GradientDrawable().apply { shape=android.graphics.drawable.GradientDrawable.OVAL;setColor(0xfff07878.toInt()) }
        }
        header.addView(FrameLayout(this).apply {
            addView(connection,FrameLayout.LayoutParams(dp(48),dp(48)))
            addView(configurationDot,FrameLayout.LayoutParams(dp(6),dp(6),Gravity.TOP or Gravity.END).apply { topMargin=dp(9);rightMargin=dp(8) })
        },LinearLayout.LayoutParams(dp(48),dp(48)))
        save=button(R.string.photo_save_copy,R.id.image_edit_save,::saveResult);header.addView(save)
        root.addView(header,LinearLayout.LayoutParams(-1,dp(56)))
        image=PhotoZoomView(this).apply { id=R.id.image_edit_preview;contentDescription=getString(R.string.ai_image_edit) }
        image.compare={ value -> comparing=value;(if(value) original else preview)?.let(image::display) }
        root.addView(image,LinearLayout.LayoutParams(-1,0,1f))
        message=TextView(this).apply { id=R.id.image_edit_status;setTextColor(Color.WHITE);gravity=Gravity.CENTER;accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE }
        root.addView(message)
        val row=LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL;setPadding(dp(8),0,dp(8),0) }
        prompt=EditText(this).apply {
            id=R.id.image_edit_prompt;setHint(R.string.image_edit_hint);maxLines=3;isSaveEnabled=false
            inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            filters=arrayOf(android.text.InputFilter.LengthFilter(1500))
        }
        row.addView(prompt,LinearLayout.LayoutParams(0,-2,1f))
        send=button(R.string.assistant_send,R.id.image_edit_send,::submit);row.addView(send,LinearLayout.LayoutParams(dp(64),dp(56)))
        root.addView(row)
        val actions=LinearLayout(this)
        bokeh = button(R.string.bokeh_tool, R.id.image_edit_bokeh, ::chooseBokeh)
        actions.addView(bokeh,LinearLayout.LayoutParams(-2,dp(48)))
        undo=button(R.string.image_edit_undo,R.id.image_edit_undo) {
            if(!working && !saving) runCatching { draft.undo();loadPreview() }.onFailure { message.setText(R.string.image_edit_invalid) }
        }
        cancel=button(R.string.image_edit_cancel,R.id.image_edit_cancel,::cancelRequest)
        actions.addView(undo,LinearLayout.LayoutParams(0,dp(48),1f));actions.addView(cancel,LinearLayout.LayoutParams(0,dp(48),1f))
        root.addView(actions)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view,insets ->
            val safe=insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(safe.left,safe.top,safe.right,safe.bottom);insets
        }
        setContentView(root)
        photos.status.observe(this) { status ->
            val saved=draft.current?.nameWithoutExtension?.let(photos::entry)
            if(!status.busy && saved?.uri!=null && saved.kind=="AI_EDIT" && saved.parentId==source.id) {
                setResult(RESULT_OK,Intent().putExtra("photoId",saved.id));finish()
            } else updateControls()
        }
        loadPreview()
    }
    private fun confirmExit() {
        if(saving || !::draft.isInitialized || draft.current==null) { finish();return }
        if(exitDialog?.isShowing==true) return
        exitDialog=AlertDialog.Builder(this).setMessage(R.string.image_edit_discard_question)
            .setNegativeButton(R.string.image_edit_keep_working,null)
            .setPositiveButton(R.string.image_edit_discard) { _,_ -> finish() }.show()
    }
    private fun updateControls() {
        if(!::send.isInitialized) return
        val configured=ApiSettingsStore(this).readProfiles().imageApi!=null
        configurationDot.visibility=if(configured) View.GONE else View.VISIBLE
        connection.contentDescription=getString(if(configured) R.string.image_edit_connection else R.string.image_edit_unconfigured)
        connection.isEnabled=!working && !saving
        bokeh.isEnabled = !working && !saving && !loading && !photos.busy
        bokeh.isSelected = bokehLevel > 0
        bokeh.text = if (bokehLevel == 0) getString(R.string.bokeh_tool) else
            getString(R.string.bokeh_selected, getString(bokehLabels[bokehLevel]))
        send.isEnabled=!working && !saving && !loading && !photos.busy
        save.isEnabled=!working && !saving && !loading && draft.current!=null && !photos.busy
        undo.visibility=if(draft.canUndo) View.VISIBLE else View.GONE
        undo.isEnabled=!working && !saving && !loading && !photos.busy
        cancel.visibility=if(working) View.VISIBLE else View.GONE
        prompt.isEnabled=!working && !saving && !photos.busy
    }
    private fun chooseBokeh() {
        PopupMenu(this, bokeh).apply {
            bokehLabels.forEachIndexed { index, label -> menu.add(0, index + 1, index, label) }
            menu.setGroupCheckable(0, true, true)
            menu.findItem(bokehLevel + 1).isChecked = true
            setOnMenuItemClickListener { item ->
                bokehLevel = item.itemId - 1
                prompt.error = null
                updateControls()
                true
            }
        }.show()
    }
    private fun loadPreview() {
        val ticket=++previewRevision
        loading=true
        val current=draft.current
        updateControls()
        worker.execute {
            var rendered: Bitmap?=null;var raw: Bitmap?=null
            try {
                rendered=if(current!=null) PhotoImagePipeline.decode(current,1280) else PhotoImagePipeline.render(source.original,sourceEdit,1280)
                if(original==null) raw=PhotoImagePipeline.decode(photos.originalAncestor(source).original,1280)
            } catch(_: Exception) {} catch(_: OutOfMemoryError) {}
            val value=rendered;val baseline=raw
            runOnUiThread {
                if(closed || previewRevision!=ticket) { value?.recycle();baseline?.recycle();return@runOnUiThread }
                loading=false
                if(value!=null) {
                    val old=preview;preview=value
                    baseline?.let { original?.recycle();original=it }
                    (if(comparing) original else preview)?.let(image::display);old?.recycle()
                } else message.setText(R.string.image_edit_invalid)
                updateControls()
            }
        }
    }
    private fun submit() {
        if(working || saving || loading) return
        val value = buildList {
            if (bokehLevel > 0) {
                val strength = getString(bokehLabels[bokehLevel])
                add("将人像背景虚化调整至“$strength”强度，按景深自然过渡。保留人物五官、发丝和眼镜边缘细节，正确区分手臂缝隙与背景，保持同一焦平面上的人物清晰。")
            }
            prompt.text.toString().trim().takeIf { it.isNotEmpty() }?.let(::add)
        }.joinToString("\n")
        if(value.isBlank()) { prompt.error=getString(R.string.image_edit_hint);return }
        val api=ApiSettingsStore(this).readProfiles().imageApi
        if(api==null) { settings.launch(Intent(this,ApiSettingsActivity::class.java));return }
        working=true;message.setText(R.string.image_edit_working);updateControls()
        val ticket=++revision
        val base=draft.current
        val service=CloudImageEditClient();client=service
        val input=draft.temporary("input.jpg");val output=draft.temporary("jpg")
        worker.execute {
            if(closed || ticket!=revision) return@execute
            var error: Int?=null
            try {
                val bitmap=if(base!=null) PhotoImagePipeline.decode(base,2048) else PhotoImagePipeline.render(source.original,sourceEdit,2048)
                try { FileOutputStream(input).use { check(bitmap.compress(Bitmap.CompressFormat.JPEG,95,it)) } } finally { bitmap.recycle() }
                if(closed || ticket!=revision) throw java.util.concurrent.CancellationException()
                service.edit(api,input,"以这张照片为基础，仅按要求修改；未要求时保持人物身份、外观和构图。要求：$value",output)
            } catch(failure: Exception) { error=(failure as? CloudPhotoFailure)?.label ?: R.string.image_edit_network_error }
              catch(_: OutOfMemoryError) { error=R.string.image_edit_memory_error }
            finally { input.delete() }
            val failure=error
            runOnUiThread {
                if(closed || ticket!=revision) { output.delete();return@runOnUiThread }
                working=false;client=null
                if(failure==null) {
                    runCatching { draft.accept(output) }.onSuccess {
                        prompt.text.clear();bokehLevel=0;message.setText(R.string.image_edit_result);loadPreview()
                    }.onFailure { output.delete();message.setText(R.string.image_edit_invalid) }
                } else { output.delete();message.setText(failure) }
                updateControls()
            }
        }
    }
    private fun cancelRequest() {
        revision++;client?.cancel();client=null;working=false
        message.setText(R.string.image_edit_canceled);updateControls()
    }
    private fun saveResult() {
        val result=draft.current ?: return
        if(working || saving || loading) return
        saving=true;message.setText(R.string.photo_saving);updateControls()
        val accepted=photos.createAiCopy(source.id,result) { saved ->
            saving=false
            if(closed) {
                if(!isChangingConfigurations) draft.directory.deleteRecursively()
                return@createAiCopy
            }
            if(saved==null) { message.setText(R.string.save_incomplete);updateControls() }
            else {
                setResult(RESULT_OK,Intent().putExtra("photoId",saved.id));finish()
            }
        }
        if(!accepted) { saving=false;message.setText(R.string.photo_saving);updateControls() }
    }
    override fun onSaveInstanceState(state: Bundle) {
        if(::source.isInitialized) {
            state.putString("sourceId",source.id);state.putString("sourceEdit",OpenAiPhotography.json.encodeToString(PhotoEdit.serializer(),sourceEdit))
            state.putString("draftId",draft.id)
            state.putInt("bokehLevel", bokehLevel)
        } else restoringState?.let(state::putAll)
        super.onSaveInstanceState(state)
    }
    override fun onDestroy() {
        closed=true;revision++;client?.cancel();client=null
        exitDialog?.dismiss();exitDialog=null
        if(::image.isInitialized) image.setImageDrawable(null)
        preview?.recycle();original?.recycle()
        if(::draft.isInitialized && !isChangingConfigurations && !saving) worker.execute { draft.directory.deleteRecursively() }
        worker.shutdown()
        super.onDestroy()
    }
    private fun dp(value: Int)=(value*resources.displayMetrics.density).toInt()
}
