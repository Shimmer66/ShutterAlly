package dev.aicamera.app

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import dev.aicamera.core.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/** Non-destructive editor; every render/save starts from the protected original, not the last JPEG. */
class PhotoEditorActivity : ComponentActivity() {
    private val photos by lazy { PhotoRepository.get(this) }
    private lateinit var image: ImageView
    private lateinit var save: Button
    private lateinit var favorite: Button
    private lateinit var retry: Button
    private lateinit var message: TextView
    private lateinit var styleStrip: LinearLayout
    private var entry: PhotoRepository.Entry? = null
    private var edit = PhotoEdit()
    private var rendered: Bitmap? = null
    private var original: Bitmap? = null
    private var comparisonOriginal: Bitmap? = null
    private var originalId: String? = null
    private var generation = 0
    @Volatile private var closed = false
    private val worker = Executors.newSingleThreadExecutor()
    private data class Render(val entry: PhotoRepository.Entry, val edit: PhotoEdit, val generation: Int, val needsOriginal: Boolean)
    private val pending = AtomicReference<Render?>(null)
    private var rendering = false
    private var comparing = false
    private var saving = false
    private var retryId: String? = null
    private var retrying = false
    private val aiEditor = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            result.data?.getStringExtra("photoId")?.let(photos::entry)?.let { saved ->
                entry = saved
                edit = saved.edit
                favorite.setText(if (photos.isFavorite(saved.id)) R.string.photo_unfavorite else R.string.photo_favorite)
                render()
            }
        }
    }
    private val editButtons = mutableListOf<Button>()
    private val dialogs=mutableSetOf<AlertDialog>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val root = LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setBackgroundColor(Color.rgb(12,17,19)) }
        val toolbar = LinearLayout(this).apply { gravity=android.view.Gravity.CENTER_VERTICAL }
        fun button(label: Int, id: Int = View.NO_ID, action: () -> Unit): Button = Button(this, null, 0, R.style.CameraButton).apply {
            this.id=id; setText(label); setOnClickListener { action() }
        }
        toolbar.addView(button(R.string.close) { finish() })
        toolbar.addView(button(R.string.photo_compare, R.id.photo_compare) {}.apply {
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { comparing=true; (comparisonOriginal ?: original)?.let { showBitmap(it) } }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { comparing=false; rendered?.let { showBitmap(it) }; view.performClick() }
                }
                true
            }
        })
        val rotateButton=button(R.string.photo_rotate,R.id.photo_rotate) { edit=edit.copy(quarterTurns=(edit.quarterTurns+1)%4); render() }
        editButtons+=rotateButton;toolbar.addView(rotateButton)
        favorite=button(R.string.photo_favorite,R.id.photo_favorite) { entry?.let { photos.setFavorite(it.id,!photos.isFavorite(it.id));favorite.text=getString(if(photos.isFavorite(it.id)) R.string.photo_unfavorite else R.string.photo_favorite) } }
        editButtons+=favorite;toolbar.addView(favorite)
        toolbar.addView(button(R.string.photo_share) {
            val uri=entry?.uri
            if (uri!=null) runCatching {
                startActivity(android.content.Intent.createChooser(android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type="image/jpeg";putExtra(android.content.Intent.EXTRA_STREAM,uri);addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                },null))
            }.onFailure { message.setText(R.string.gallery_unavailable) }
        })
        toolbar.addView(button(R.string.photo_delete,R.id.photo_delete) { confirmDelete() })
        toolbar.addView(Space(this), LinearLayout.LayoutParams(0,1,1f))
        retry=button(R.string.photo_retry, R.id.photo_retry) { retryId?.let { retrying=photos.retry(it) } }.apply { visibility=View.GONE }
        toolbar.addView(retry)
        save=button(R.string.photo_save_copy, R.id.photo_save_copy) { saveCopy() }; toolbar.addView(save)
        root.addView(toolbar, LinearLayout.LayoutParams(-1,56.dp))
        image=PhotoZoomView(this).apply { id=R.id.photo_image; contentDescription=getString(R.string.gallery) }
        (image as PhotoZoomView).navigate={ direction ->
            if (!saving && !photos.busy) {
                val entries=photos.entries();val index=entries.indexOfFirst { it.id==entry?.id }
                entries.getOrNull(index+direction)?.let { entry=it;edit=it.edit;favorite.text=getString(if(photos.isFavorite(it.id)) R.string.photo_unfavorite else R.string.photo_favorite);render() }
            }
        }
        (image as PhotoZoomView).compare={ value -> comparing=value;showBitmap(if(value) comparisonOriginal ?: original else rendered) }
        root.addView(image, LinearLayout.LayoutParams(-1,0,1f))
        message=TextView(this).apply { gravity=android.view.Gravity.CENTER; setTextColor(Color.WHITE); textSize=11f }
        root.addView(message,LinearLayout.LayoutParams(-1,28.dp))
        styleStrip=LinearLayout(this).apply { gravity=android.view.Gravity.CENTER_VERTICAL;setPadding(8.dp,0,8.dp,0) }
        root.addView(styleStrip,LinearLayout.LayoutParams(-1,42.dp))
        val tools=LinearLayout(this).apply { gravity=android.view.Gravity.CENTER_VERTICAL }
        fun tool(parent: LinearLayout, label: Int, id: Int = View.NO_ID, action: () -> Unit) {
            val item=button(label,id,action)
            if(id==R.id.photo_ai_edit) { item.textSize=12f;item.setTextColor(0xffedc478.toInt()) }
            editButtons+=item;parent.addView(item,LinearLayout.LayoutParams(0,52.dp,1f))
        }
        // The compact row keeps the image dominant; advanced editing stays behind 更多.
        tool(tools,R.string.color_controls, R.id.photo_color) { track(ColorControls.show(this,edit.color) { edit=edit.copy(color=it); render() }) }
        tool(tools,R.string.photo_crop, R.id.photo_crop) { cropPhoto() }
        tool(tools,R.string.photo_style, R.id.photo_style) { chooseStyle() }
        tool(tools,R.string.photo_sticker, R.id.photo_sticker) { chooseSticker() }
        tool(tools,R.string.ai_image_edit,R.id.photo_ai_edit) {
            val selected = entry ?: return@tool
            aiEditor.launch(Intent(this, AiPhotoEditActivity::class.java).apply {
                putExtra("photoId", selected.id)
                putExtra("photoEdit", OpenAiPhotography.json.encodeToString(PhotoEdit.serializer(), edit))
            })
        }
        root.addView(tools,LinearLayout.LayoutParams(-1,56.dp))
        refreshStyleStrip()
        ViewCompat.setOnApplyWindowInsetsListener(root) { view,insets ->
            val safe=insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(safe.left,safe.top,safe.right,safe.bottom); insets
        }
        setContentView(root)
        val restoredId=savedInstanceState?.getString("photoId") ?: intent.getStringExtra("photoId")
        val restoredEdit=savedInstanceState?.getString("edit")?.let { runCatching { OpenAiPhotography.json.decodeFromString<PhotoEdit>(it) }.getOrNull() }
        photos.status.observe(this) { status ->
            save.isEnabled=!status.busy && entry != null
            editButtons.forEach { it.isEnabled=!status.busy && entry != null }
            retry.isEnabled=!status.busy
            if (entry == null && !status.busy) {
                val latest=restoredId?.let(photos::entry) ?: status.id?.takeIf { status.failed }?.let(photos::entry) ?: photos.latest() ?: photos.entries().firstOrNull()
                if (latest == null) message.setText(R.string.empty_gallery)
                else { entry=latest; edit=restoredEdit ?: latest.edit; favorite.text=getString(if(photos.isFavorite(latest.id)) R.string.photo_unfavorite else R.string.photo_favorite);render() }
            }
            if (status.failed) {
                retrying=false; retryId=status.id
                message.setText(R.string.save_incomplete); retry.visibility=if (retryId!=null) View.VISIBLE else View.GONE
            }
            else if (!status.busy && !saving) { message.text=if(entry?.kind=="AI_EDIT") getString(R.string.ai_image_edit) else ""; retry.visibility=View.GONE }
            if (retrying && !status.busy && !status.failed) {
                retrying=false
                status.id?.let(photos::entry)?.let { entry=it; edit=it.edit; render() }
            }
        }
    }
    private fun saveCopy() {
        val source=entry ?: return
        if (saving || photos.busy) return
        saving=true; message.setText(R.string.photo_saving)
        val accepted=photos.createCopy(source.id,edit) { result ->
            saving=false
            if (closed) return@createCopy
            if (result != null) { entry=result; edit=result.edit; render(); message.setText(R.string.saved); retry.visibility=View.GONE }
            else { message.setText(R.string.save_incomplete); retry.visibility=if (retryId!=null) View.VISIBLE else View.GONE }
            save.isEnabled=!photos.busy
        }
        if (!accepted) { saving=false; message.setText(R.string.photo_saving) }
    }
    private fun confirmDelete() {
        val selected=entry ?: return
        if(saving || photos.busy) return
        AlertDialog.Builder(this).setTitle(R.string.photo_delete_question)
            .setMessage(R.string.photo_delete_detail)
            .setNegativeButton(R.string.close,null)
            .setPositiveButton(R.string.photo_delete) { _,_ ->
                message.setText(R.string.photo_deleting)
                val accepted=photos.delete(selected.id) { success ->
                    if(success && !isDestroyed) finish()
                    else if(!isDestroyed) message.setText(R.string.photo_delete_failed)
                }
                if(!accepted && !isDestroyed) message.setText(R.string.photo_delete_failed)
            }.show().also(::track)
    }
    private fun render() {
        val source=entry ?: return
        refreshStyleStrip()
        generation++
        pending.set(Render(source,edit,generation,originalId != source.id))
        save.isEnabled=!photos.busy
        editButtons.forEach { it.isEnabled=!photos.busy }
        if (rendering) return
        rendering=true
        worker.execute {
            while (!closed) {
                val request=pending.getAndSet(null) ?: break
                val raw=if (request.needsOriginal) runCatching { PhotoImagePipeline.decode(request.entry.original,1280) }.getOrNull() else null
                val comparison=if(request.needsOriginal && request.entry.kind=="AI_EDIT") runCatching {
                    PhotoImagePipeline.decode(photos.originalAncestor(request.entry).original,1280)
                }.getOrNull() else null
                val result=runCatching { PhotoImagePipeline.render(request.entry.original,request.edit,1280) }.getOrNull()
                runOnUiThread {
                    if (closed || request.generation != generation) { raw?.recycle();comparison?.recycle();result?.recycle() }
                    else {
                        if(raw==null) comparison?.recycle()
                        raw?.let { oldRaw ->
                            val before=original;original=oldRaw;originalId=request.entry.id
                            val oldComparison=comparisonOriginal;comparisonOriginal=comparison
                            if(comparing) showBitmap(comparisonOriginal ?: oldRaw)
                            before?.recycle();oldComparison?.recycle()
                        }
                        if (result != null) {
                            val before=rendered; rendered=result
                            showBitmap(if (comparing) comparisonOriginal ?: original else result); before?.recycle()
                            if(request.entry.kind=="AI_EDIT") message.setText(R.string.ai_image_edit)
                        } else message.setText(R.string.gallery_unavailable)
                    }
                }
            }
            runOnUiThread {
                rendering=false
                if (!closed && pending.get()!=null) render()
            }
        }
    }
    private fun showBitmap(bitmap: Bitmap?) { if (bitmap!=null) (image as PhotoZoomView).display(bitmap) }
    private val thumbnails=java.util.concurrent.ThreadPoolExecutor(1,1,10,java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue(16),java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy())
    private val thumbCache=object : android.util.LruCache<String,Bitmap>(4*1024*1024) {
        override fun sizeOf(key: String,value: Bitmap)=value.allocationByteCount
    }
    private fun choosePhoto() {
        val entries=photos.entries();if(entries.isEmpty()) return
        lateinit var dialog: AlertDialog
        val selected=mutableSetOf<String>();var selecting=false
        val delete=Button(this).apply { id=R.id.photo_delete_selected;setText(R.string.photo_delete_selected);visibility=View.GONE }
        val grid=GridView(this).apply { numColumns=3;horizontalSpacing=4.dp;verticalSpacing=4.dp }
        val header=LinearLayout(this).apply { gravity=android.view.Gravity.CENTER_VERTICAL;setPadding(12.dp,0,12.dp,0);addView(delete,LinearLayout.LayoutParams(0,48.dp,1f))
            addView(Button(this@PhotoEditorActivity).apply { setText(R.string.close);setOnClickListener { dialog.dismiss() } },LinearLayout.LayoutParams(-2,48.dp)) }
        val panel=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;addView(header);addView(grid,LinearLayout.LayoutParams(-1,0,1f)) }
        fun refreshSelection(){ delete.visibility=if(selected.isEmpty()) View.GONE else View.VISIBLE;delete.text=getString(R.string.photo_delete_selected)+" (${selected.size})";grid.invalidateViews() }
        grid.adapter=object : android.widget.BaseAdapter() {
            override fun getCount()=entries.size
            override fun getItem(position: Int)=entries[position]
            override fun getItemId(position: Int)=position.toLong()
            override fun getView(position: Int,convert: View?,parent: android.view.ViewGroup): View {
                val item=entries[position]
                val view=(convert as? ImageView ?: ImageView(this@PhotoEditorActivity).apply { layoutParams=android.widget.AbsListView.LayoutParams(-1,110.dp);scaleType=ImageView.ScaleType.CENTER_CROP })
                    .apply { tag=item.id;alpha=if(item.id in selected) .55f else 1f;setImageDrawable(null);contentDescription=SimpleDateFormat("MM-dd HH:mm:ss",Locale.getDefault()).format(Date(item.createdMs)) }
                val cached=thumbCache.get(item.id)
                if(cached!=null) view.setImageBitmap(cached) else if(!thumbnails.isShutdown) thumbnails.execute {
                    val bitmap=runCatching { PhotoImagePipeline.render(item.original,item.edit,180) }.getOrNull()
                    runOnUiThread { if(closed) bitmap?.recycle() else if(bitmap!=null) { thumbCache.put(item.id,bitmap);if(view.tag==item.id) view.setImageBitmap(bitmap) } }
                }
                view.setOnClickListener { if(selecting) { if(!selected.add(item.id)) selected.remove(item.id);refreshSelection() } else { entry=item;edit=item.edit;render();dialog.dismiss() } }
                view.setOnLongClickListener { selecting=true;selected.add(item.id);refreshSelection();true }
                return view
            }
        }
        delete.setOnClickListener { AlertDialog.Builder(this).setTitle(R.string.photo_delete_selected_question).setMessage(R.string.photo_delete_detail)
            .setNegativeButton(R.string.close,null).setPositiveButton(R.string.photo_delete) { _,_ ->
                val ids=selected.toSet();delete.isEnabled=false
                if(!photos.deleteMany(ids) { success -> if(success) { if(entry?.id in ids) finish() else dialog.dismiss() } else delete.isEnabled=true }) delete.isEnabled=true
            }.show().also(::track) }
        dialog=AlertDialog.Builder(this).setTitle(R.string.photo_list).setView(panel).setNegativeButton(R.string.close,null).show()
        dialog.window?.setLayout(-1,(resources.displayMetrics.heightPixels*.7).toInt());track(dialog)
    }
    private fun refreshStyleStrip() {
        if (!::styleStrip.isInitialized) return
        styleStrip.removeAllViews()
        val options=listOf(
            R.string.photo_style_original to "none",
            R.string.photo_style_film to "film",
            R.string.photo_style_date to "date",
            R.string.photo_style_postcard to "postcard")
        options.forEach { (label,id) ->
            styleStrip.addView(Button(this,null,0,R.style.CameraButton).apply {
                setText(label);textSize=12f;setPadding(2.dp,0,2.dp,0);isSelected=edit.styleId==id
                setTextColor(if(isSelected) 0xffedc478.toInt() else 0xffefefeb.toInt())
                setOnClickListener { applyStyle(id) }
            },LinearLayout.LayoutParams(0,42.dp,1f))
        }
        styleStrip.addView(Button(this,null,0,R.style.CameraButton).apply {
            setText(R.string.photo_more);textSize=12f;setPadding(2.dp,0,2.dp,0)
            setOnClickListener { showMoreEditorTools() }
        },LinearLayout.LayoutParams(0,42.dp,1f))
    }
    private fun applyStyle(styleId: String) {
        edit=when(styleId) {
            "film" -> edit.copy(styleId="film",color=PhotoColor(temperature=-.05,contrast=1.08,saturation=.92,highlights=-.12,shadows=.08))
            "date" -> edit.copy(styleId="date",color=PhotoColor(temperature=.12,contrast=1.04,saturation=.96,highlights=-.08,shadows=.08))
            "postcard" -> edit.copy(styleId="postcard",color=PhotoColor(contrast=1.04,saturation=1.05,highlights=-.06,shadows=.06))
            else -> edit.copy(styleId="none",color=PhotoColor())
        }
        render()
    }
    private fun showMoreEditorTools() {
        val labels=arrayOf(getString(R.string.photo_list),getString(R.string.photo_text),getString(R.string.photo_layout),getString(R.string.photo_style_title))
        AlertDialog.Builder(this).setTitle(R.string.photo_more).setItems(labels) { _,which ->
            when(which) { 0 -> choosePhoto();1 -> chooseText();2 -> adjustOverlays();3 -> chooseStyle() }
        }.setNegativeButton(R.string.close,null).show().also(::track)
    }
    private fun cropPhoto() {
        val bitmap=original ?: return
        val crop=PhotoCropView(this,bitmap,edit.crop).apply { id=R.id.crop_canvas }
        track(AlertDialog.Builder(this).setTitle(R.string.photo_crop).setView(FrameLayout(this).apply {
            addView(crop,FrameLayout.LayoutParams(-1,minOf(380.dp,resources.displayMetrics.heightPixels/2)))
        }).setNegativeButton(R.string.close,null).setPositiveButton(R.string.photo_apply) { _,_ -> edit=edit.copy(crop=crop.crop); render() }.show())
    }
    private fun chooseStyle() {
        val labels = arrayOf(
            getString(R.string.photo_style_original), getString(R.string.photo_style_film),
            getString(R.string.photo_style_date), getString(R.string.photo_style_postcard),
            getString(R.string.photo_style_soft))
        track(AlertDialog.Builder(this).setTitle(R.string.photo_style_title).setItems(labels) { _, which ->
            when (which) { 1 -> applyStyle("film");2 -> applyStyle("date");3 -> applyStyle("postcard");4 -> applyStyle("none");else -> applyStyle("none") }
        }.setNegativeButton(R.string.close,null).show())
    }
    private fun chooseSticker() {
        val labels = arrayOf(getString(R.string.photo_sticker_clear), getString(R.string.photo_sticker_heart),
            getString(R.string.photo_sticker_sparkle), getString(R.string.photo_sticker_smile), getString(R.string.photo_sticker_flower))
        track(AlertDialog.Builder(this).setTitle(R.string.photo_sticker_title).setItems(labels) { _, which ->
            if (which == 0) edit=edit.copy(stickers=emptyList())
            else {
                val id = arrayOf("heart","sparkle","smile","flower")[which-1]
                val index=edit.stickers.size
                val x=.22 + (index % 3) * .28; val y=.18 + ((index / 3) % 3) * .22
                edit=edit.copy(stickers=edit.stickers + PhotoSticker(id,x,y,1.0,if(index % 2 == 0) -8.0 else 8.0))
            }
            render()
        }.setNegativeButton(R.string.close,null).show())
    }
    private fun chooseText() {
        val input=EditText(this).apply {
            setHint(R.string.photo_text_hint); setSingleLine(false); maxLines=3
            filters=arrayOf(android.text.InputFilter.LengthFilter(80))
            setPadding(20.dp,12.dp,20.dp,12.dp)
        }
        val panel=FrameLayout(this).apply { setPadding(12.dp,0,12.dp,0); addView(input,FrameLayout.LayoutParams(-1,-2)) }
        track(AlertDialog.Builder(this).setTitle(R.string.photo_text_title).setView(panel)
            .setNegativeButton(R.string.close,null)
            .setPositiveButton(R.string.photo_apply) { _,_ ->
                val value=input.text.toString().trim()
                if(value.isNotEmpty()) {
                    val index=edit.texts.size
                    val y=(.76 + (index % 3) * .08).coerceAtMost(.92)
                    edit=edit.copy(texts=edit.texts + PhotoText(value,.5,y,1.0,Color.WHITE))
                    message.setText(R.string.photo_text_added); render()
                }
            }.show())
    }
    private fun adjustOverlays() {
        if (edit.stickers.isEmpty() && edit.texts.isEmpty()) {
            Toast.makeText(this,R.string.photo_layout_empty,Toast.LENGTH_SHORT).show(); return
        }
        data class Target(val sticker: Int? = null, val text: Int? = null)
        val targets=mutableListOf<Target>()
        val labels=mutableListOf<String>()
        edit.stickers.forEachIndexed { index, sticker ->
            targets+=Target(sticker=index); labels+=getString(R.string.photo_layout_sticker,index+1)
        }
        edit.texts.forEachIndexed { index, text ->
            targets+=Target(text=index); labels+=getString(R.string.photo_layout_text,index+1)+" · "+text.text.take(10)
        }
        val panel=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(20.dp,0,20.dp,0) }
        val selector=Spinner(this)
        selector.adapter=ArrayAdapter(this,android.R.layout.simple_spinner_dropdown_item,labels)
        panel.addView(selector,LinearLayout.LayoutParams(-1,52.dp))
        fun slider(labelId: Int, max: Int): Pair<TextView,SeekBar> {
            val title=TextView(this).apply { setText(labelId); setTextColor(Color.WHITE); setPadding(0,8.dp,0,0) }
            val bar=SeekBar(this).apply { this.max=max }
            panel.addView(title,LinearLayout.LayoutParams(-1,32.dp)); panel.addView(bar,LinearLayout.LayoutParams(-1,44.dp))
            return title to bar
        }
        val x=slider(R.string.photo_layout_position,1000)
        val y=slider(R.string.photo_layout_position,1000)
        val size=slider(R.string.photo_layout_size,275)
        val rotation=slider(R.string.photo_layout_rotation,360)
        fun values(target: Target): DoubleArray {
            return target.sticker?.let { val v=edit.stickers[it]; doubleArrayOf(v.x,v.y,v.scale,v.rotation) }
                ?: target.text?.let { val v=edit.texts[it]; doubleArrayOf(v.x,v.y,v.scale,v.rotation) }
                ?: doubleArrayOf(.5,.5,1.0,0.0)
        }
        fun load(index: Int) {
            val v=values(targets[index]); x.second.progress=(v[0]*1000).roundToInt(); y.second.progress=(v[1]*1000).roundToInt()
            size.second.progress=((v[2]-.25)*100).roundToInt().coerceIn(0,275); rotation.second.progress=(v[3]+180).roundToInt().coerceIn(0,360)
        }
        selector.onItemSelectedListener=object: android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) { load(position) }
        }
        load(0)
        val dialog=AlertDialog.Builder(this).setTitle(R.string.photo_layout_title).setView(ScrollView(this).apply { addView(panel) })
            .setNegativeButton(R.string.close,null)
            .setNeutralButton(R.string.photo_layout_delete,null)
            .setPositiveButton(R.string.photo_apply,null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val target=targets[selector.selectedItemPosition]; val nx=x.second.progress/1000.0; val ny=y.second.progress/1000.0
                val ns=.25+size.second.progress/100.0; val nr=rotation.second.progress-180.0
                if(target.sticker!=null) {
                    val list=edit.stickers.toMutableList(); val old=list[target.sticker]
                    list[target.sticker]=old.copy(x=nx,y=ny,scale=ns,rotation=nr); edit=edit.copy(stickers=list)
                } else if(target.text!=null) {
                    val list=edit.texts.toMutableList(); val old=list[target.text]
                    list[target.text]=old.copy(x=nx,y=ny,scale=ns,rotation=nr); edit=edit.copy(texts=list)
                }
                dialog.dismiss(); render()
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val target=targets[selector.selectedItemPosition]
                if(target.sticker!=null) edit=edit.copy(stickers=edit.stickers.filterIndexed { index, _ -> index!=target.sticker })
                else if(target.text!=null) edit=edit.copy(texts=edit.texts.filterIndexed { index, _ -> index!=target.text })
                dialog.dismiss(); render()
            }
        }
        track(dialog); dialog.show()
    }
    private fun track(dialog: AlertDialog) { dialogs+=dialog; dialog.setOnDismissListener { dialogs-=dialog } }
    override fun onSaveInstanceState(outState: Bundle) {
        entry?.let { outState.putString("photoId",it.id) }
        outState.putString("edit",OpenAiPhotography.json.encodeToString(PhotoEdit.serializer(),edit))
        super.onSaveInstanceState(outState)
    }
    override fun onDestroy() {
        closed=true; generation++; pending.set(null); image.setImageDrawable(null)
        for (dialog in dialogs.toList()) { dialog.setOnDismissListener(null); dialog.dismiss() }; dialogs.clear()
        original?.recycle();comparisonOriginal?.recycle();rendered?.recycle();worker.shutdown();thumbnails.shutdownNow();thumbCache.evictAll()
        super.onDestroy()
    }
    private val Int.dp get()=(this*resources.displayMetrics.density).toInt()
}
