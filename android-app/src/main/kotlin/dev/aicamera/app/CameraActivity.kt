package dev.aicamera.app

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.content.res.Configuration
import android.view.KeyEvent
import android.view.GestureDetector
import android.widget.FrameLayout
import androidx.core.view.doOnLayout
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import org.json.JSONObject
import android.provider.Settings
import android.util.Log
import android.util.Size
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import dev.aicamera.core.*
import java.util.UUID
import java.util.concurrent.Executors
import android.view.ScaleGestureDetector
import android.widget.SeekBar
import android.widget.Switch
import android.widget.ScrollView

/** Native camera with user-configured cloud photography; no local inference or template fallback. */
@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
class CameraActivity : ComponentActivity() {
    private lateinit var preview: PreviewView
    private lateinit var zoomWheel: ZoomWheelView
    private lateinit var overlay: GuideOverlay
    private lateinit var status: TextView
    private lateinit var permissionButton: Button
    private lateinit var shutter: ImageButton
    private lateinit var gallery: ImageButton
    private lateinit var flip: Button
    private lateinit var flash: Button
    private lateinit var hardware: CameraHardwareControls
    private val main=Handler(Looper.getMainLooper())
    private val countdown=PhotoCountdown()
    private var countdownTick: Runnable?=null
    private var queuedShutterId: String? = null
    private val submitQueuedShutter = Runnable {
        val id = queuedShutterId ?: return@Runnable
        queuedShutterId = null
        if (canAcceptShutter()) takePhoto(id) else metrics.event("shutter_canceled", mapOf("captureId" to id))
        updateControls()
    }

    private var daily=DailyPhotoSettings()
    private var framing="自由"
    private var photographyRequest=""
    private val intentStore by lazy { PhotographyIntentStore(this) }
    private var resumeAi=false
    private var restoring=false
    private var restoredZoom: Float?=null
    private var restoredExposure: Int?=null
    @Volatile private var previewGeneration=0L
    private var bindingRevision=0L
    private var reportedRevision=0L
    private var bindingStartedMs=0L
    private var openedAfterMs: Long?=null
    private var streamedAfterMs: Long?=null
    private val dialogs=mutableSetOf<AlertDialog>()
    private val lockRefresh=mutableSetOf<() -> Unit>()
    private lateinit var colorProcessor: ColorSurfaceProcessor
    private var colorFailed = false
    private var color = PhotoColor()
    private var undoState: PhotoCameraState? = null
    private val metrics by lazy { CameraMetrics.get(this) }
    private val presetStore by lazy { ProfessionalPresetStore(this) }
    private var metricSample: AutoCloseable?=null
    private val photos by lazy { PhotoRepository.get(this) }
    private lateinit var guidance: GuidanceSession
    private var expression = ExpressionGoal.NEUTRAL
    private var shownStatus = 0
    private var statusUntilMs = 0L
    private val expireFeedback = Runnable { if (!isDestroyed) updateCloudButtons() }
    private var quickMenu: android.widget.PopupWindow? = null
    private var composingWithKeyboard = false
    private var parameterNotice: String? = null
    private var proposalSummary: String? = null
    private var aiStatus=R.string.ai_unconfigured
    private var currentAdvice: PhotoAdviceEnvelope? = null
    private var chatRevision: Long? = null
    private var chatCommand: CameraAdjustmentCommand? = null
    private val aiUndo = AiParameterUndo()
    private var aiAdjustmentSummary: String? = null
    private val canUndoAiAdjustment get() = !applying && cameraOpen && aiUndo.pending?.fields?.any {
        it != PhotoControl.EXPOSURE || !hardware.exposureProtected
    } == true
    private var assistant: PhotographyAssistant? = null
    private val assistantBack = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() { assistant?.dismiss() }
    }
    private var assistantDraft: String? = null
    private var reopenAssistantAfterSettings=false
    private val assistantTurns=mutableListOf<PhotographyTurn>()
    private var photographyHistory=emptyList<PhotographyTurn>()
    private var adviceUntilNs = 0L
    private var applying = false
    private lateinit var modeStrip: ShootingModeStrip
    private var shootingMode = ShootingMode.PHOTO
    private val professionalMode get() = shootingMode == ShootingMode.PRO
    private var inlineWheel: QuickParameterWheel? = null
    private var inlineControl = View.NO_ID
    private var pendingProAction: (() -> Unit)? = null
    private var autoApply = false
    private var controlPanels = 0
    private val manualLocks = mutableSetOf<PhotoControl>()
    private val performanceExport=registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri!=null && !thumbnailExecutor.isShutdown) thumbnailExecutor.execute {
            val success=runCatching { contentResolver.openOutputStream(uri,"w")!!.use { metrics.export(it) } }.isSuccess
            runOnUiThread { if (!isDestroyed) toast(if (success) R.string.report_saved else R.string.report_failed) }
        }
    }
    private val reportExport=registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri!=null && !thumbnailExecutor.isShutdown) thumbnailExecutor.execute {
            val success=runCatching {
                val file=java.io.File(filesDir,"diagnostics/camera-capabilities.json")
                contentResolver.openOutputStream(uri,"w")!!.use { out -> file.inputStream().use { it.copyTo(out) } }
            }.isSuccess
            runOnUiThread { if (!isDestroyed) toast(if (success) R.string.report_saved else R.string.report_failed) }
        }
    }
    private val settingsRequest = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        resumeAi=false; guidance.configure(ApiSettingsStore(this).read())
        currentAdvice = null;updateCloudButtons()
        if(reopenAssistantAfterSettings) {
            reopenAssistantAfterSettings=false
            findViewById<View>(R.id.root).post { if(!isDestroyed && !isFinishing) showAssistant() }
        }
    }
    private lateinit var coordinator: CaptureCoordinator
    private var contextVersion = ContextVersion(UUID.randomUUID().toString(), 0, 0)
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var capture: ImageCapture? = null
    private var livePreview: Preview? = null
    private val extensions by lazy { VendorPhotoExtensions(applicationContext) }
    private var boundExtension: LensExtension? = null
    private val vendorExtensionActive get() = boundExtension != null
    private var boundLensId: String? = null
    private var availableVendorEffects = emptySet<VendorPhotoEffect>()
    private val photoHdr get() = preferences.getBoolean("photoHdr", false)
    private val portraitBokeh get() = preferences.getBoolean("portraitBokeh", false)
    private var lens = CameraSelector.LENS_FACING_BACK
    private var selectedCameraId: String?=null
    private var aidsActive=false
    private val shakeMonitor by lazy { CameraShakeMonitor(this) }
    private var motionIgnoreUntilMs = 0L
    private val histogramSession by lazy { HistogramSession { sample ->
        findViewById<ExposureHistogramView>(R.id.exposure_histogram).histogram=sample
    } }
    private val levelMonitor by lazy { CameraLevelMonitor(this,
        { (preview.display?.rotation ?: android.view.Surface.ROTATION_0)*90 },
        { overlay.levelDegrees=it }) }
    private var cameraOpen = false
    private var binding = false
    private var flashMode = ImageCapture.FLASH_MODE_OFF
    private var flashIcon=0
    private val thumbnailExecutor = Executors.newSingleThreadExecutor()
    private val preferences by lazy { getSharedPreferences("camera", MODE_PRIVATE) }
    private var mirrorSelfies: Boolean
        get() = preferences.getBoolean(PREF_MIRROR_SELFIES, false)
        set(value) { preferences.edit().putBoolean(PREF_MIRROR_SELFIES, value).apply() }

    private fun imageCoordinates() = PhotoImageCoordinates.forCamera(
        frontFacing = lens == CameraSelector.LENS_FACING_FRONT,
        mirrorSelfies = mirrorSelfies
    )

    private companion object {
        const val PREF_MIRROR_SELFIES = "mirrorSelfies"
        // Limit the app's wait for a tap scan; CameraX still runs its normal still-capture pipeline.
        const val TAP_FOCUS_SHUTTER_WAIT_MS = 250L
    }
    private val permissionRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera() else showPermission()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_camera)
        onBackPressedDispatcher.addCallback(this, assistantBack)
        window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.statusBars())
        }
        modeStrip = findViewById(R.id.mode_bar)
        shootingMode = ShootingMode.entries.firstOrNull { it.name == savedInstanceState?.getString("shootingMode") } ?: ShootingMode.PHOTO
        modeStrip.setMode(shootingMode)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = if (assistant != null) insets.getInsets(WindowInsetsCompat.Type.ime()).bottom else 0
            val statusInset = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.statusBars()).top
            view.setPadding(bars.left, maxOf(bars.top, statusInset), bars.right, maxOf(bars.bottom, ime))
            val composing = ime > 0 && assistant != null
            if (composingWithKeyboard != composing) {
                composingWithKeyboard = composing
                findViewById<View>(R.id.framing_controls).visibility = if (composing) View.GONE else View.VISIBLE
                val narrowHeight = composing && resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                findViewById<View>(R.id.toolbar).visibility = if (narrowHeight) View.GONE else View.VISIBLE
                modeStrip.visibility = if (narrowHeight) View.GONE else View.VISIBLE
                fitViewfinder()
            }
            insets
        }
        configurePreview(findViewById(R.id.preview))
        overlay = findViewById(R.id.overlay)
        zoomWheel=findViewById(R.id.zoom_wheel)
        zoomWheel.changed=::setDirectZoom
        status = findViewById(R.id.camera_status)
        permissionButton = findViewById(R.id.permission)
        shutter = findViewById(R.id.shutter)
        gallery = findViewById(R.id.gallery)
        flip = findViewById(R.id.flip)
        flash = findViewById(R.id.flash)
        daily=(savedInstanceState?.getString("daily") ?: preferences.getString("daily",null))?.let {
            runCatching { OpenAiPhotography.json.decodeFromString<DailyPhotoSettings>(it) }.getOrNull()
        } ?: DailyPhotoSettings()
        framing=savedInstanceState?.getString("framing") ?: "自由"
        photographyRequest=intentStore.read()
        resumeAi=savedInstanceState?.getBoolean("aiResume") ?: false
        restoredZoom=savedInstanceState?.takeIf { it.containsKey("zoom") }?.getFloat("zoom")
        restoredExposure=savedInstanceState?.takeIf { it.containsKey("exposure") }?.getInt("exposure")
        autoApply=savedInstanceState?.getBoolean("autoApply") ?: false
        savedInstanceState?.getStringArrayList("manualLocks")?.mapNotNull { runCatching { PhotoControl.valueOf(it) }.getOrNull() }?.let { manualLocks.addAll(it) }
        hardware=CameraHardwareControls(this) {
            if (!isDestroyed) {
                val failed=hardware.consumeFailure()
                if (failed) toast(R.string.lock_failed)
                if(!hardware.settling && hardware.supportsOis && preferences.getBoolean("opticalStabilization",true)!=hardware.oisRequested)
                    preferences.edit().putBoolean("opticalStabilization",hardware.oisRequested).apply()
                overlay.focusState=if (failed) -1 else if (hardware.settling) 0 else if (hardware.afLocked) 1 else 0
                overlay.hold(hardware.aeLocked || hardware.afLocked)
                if (hardware.manualExposure && flashMode!=ImageCapture.FLASH_MODE_OFF) { flashMode=ImageCapture.FLASH_MODE_OFF;capture?.flashMode=flashMode }
                updateLockStatus();lockRefresh.toList().forEach { it() };updateReadout();updateControls()
                maybeProbeCapabilities()
                if (queuedShutterId != null && !hardware.settling) {
                    main.removeCallbacks(submitQueuedShutter)
                    main.post(submitQueuedShutter)
                }
            }
        }
        hardware.onFaceSample = { sample ->
            if (aidsActive && cameraOpen && !binding && !restoring && !applying && controlPanels == 0 &&
                !vendorExtensionActive && !busy() && !countdown.active() && preview.previewStreamState.value == PreviewView.StreamState.STREAMING) {
                hardware.updateFaceMetering(preview, sample)
            }
        }
        hardware.restoreProfessional(ProfessionalSettings.from(savedInstanceState?.getBundle("professional")))
        hardware.setShootingScene(shootingMode)
        hardware.setOisEnabled(preferences.getBoolean("opticalStabilization",true))
        findViewById<View>(R.id.viewfinder).addOnLayoutChangeListener { _,l,t,r,b,ol,ot,oright,ob ->
            if (r-l!=oright-ol || b-t!=ob-ot) fitViewfinder()
        }
        color = savedInstanceState?.getString("color")?.let { runCatching { OpenAiPhotography.json.decodeFromString<PhotoColor>(it) }.getOrNull() } ?: PhotoColor()
        colorProcessor = newColorProcessor()
        expression = if (savedInstanceState?.getBoolean("smile") == true) ExpressionGoal.GENTLE_SMILE else ExpressionGoal.NEUTRAL
        guidance = GuidanceSession(::cloudSnapshot, object : GuidanceSession.Listener {
            override fun state(label: Int) {
                parameterNotice = null
                aiStatus=label
                currentAdvice = null
                updateCloudButtons()
            }
            override fun advice(reply: PhotoAdviceEnvelope) {
                aiStatus=0
                val fromChat = chatRevision == guidance.requestRevision
                val command = if (fromChat) chatCommand else null
                chatCommand = null
                val selection = if (command != null && reply.advice.assessment != PhotoAssessment.CANNOT_JUDGE) {
                    val state = cameraState()
                    val caps = capabilities()
                    if (state != null && caps != null) command.resolve(reply.advice.actions, state, caps) else null
                } else null
                val accepted = if (command == null) reply else reply.copy(advice = reply.advice.copy(actions = selection?.actions))
                currentAdvice = accepted
                parameterNotice = null
                proposalSummary = accepted.advice.actions?.let { actions ->
                    val state = cameraState()
                    val caps = capabilities()
                    if (state == null || caps == null) null else suggestedParameterSummary(actions, state, caps)
                }
                adviceUntilNs = reply.sourceNs + 8_000_000_000L
                if (assistantTurns.lastOrNull()?.let { it.role==PhotographySpeaker.ASSISTANT && it.text==reply.advice.instruction } != true)
                    appendAssistantTurn(PhotographyTurn(PhotographySpeaker.ASSISTANT,reply.advice.instruction))
                updateCloudButtons()
                main.postDelayed({ if(!isDestroyed && currentAdvice===accepted) updateCloudButtons() },
                    ((adviceUntilNs-SystemClock.elapsedRealtimeNanos())/1_000_000+1).coerceAtLeast(1))
                if (command != null) {
                    if (accepted.advice.actions == null) {
                        showCloudState(R.string.parameter_unchanged, getString(R.string.parameter_unchanged) + " · " + accepted.advice.instruction)
                    } else applyAdviceGradually(false, selection?.unadjusted.orEmpty())
                } else if (!fromChat && guidance.continuous() && autoApply) applyAdviceGradually(true)
            }
        })
        guidance.trace={ type,values -> metrics.event(type,values) }
        guidance.configure(ApiSettingsStore(this).read())
        lens = savedInstanceState?.getInt("lens") ?: CameraSelector.LENS_FACING_BACK
        selectedCameraId=savedInstanceState?.getString("selectedCameraId") ?: preferences.getString("cameraId_$lens",null)
        overlay.grid = savedInstanceState?.getBoolean("grid", true) ?: true
        coordinator = CaptureCoordinator(NanoClock { SystemClock.elapsedRealtimeNanos() },
            CaptureDevice { submitted -> captureToLibrary(submitted.request.captureId) }, contextVersion)
        photos.status.observe(this) { state ->
            guidance.suspend(state.busy || controlPanels>0 || countdown.active())
            if (!state.busy) {
                loadLastThumbnail()
                if (state.failed) toast(R.string.save_incomplete)
            }
            updateControls()
        }
        findViewById<Button>(R.id.api_settings).setOnClickListener { showQuickSettings(it) }
        val ai = findViewById<CameraIconButton>(R.id.ai_toggle)
        ai.setOnClickListener {
            if (assistant != null) assistant?.dismiss() else if (guidance.enabled()) showAssistant() else analyzeCurrentFrame()
        }
        ai.setOnLongClickListener { showAssistant(); true }
        ViewCompat.replaceAccessibilityAction(ai,
            androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_LONG_CLICK,
            getString(R.string.camera_chat_action)) { _, _ -> showAssistant(); true }
        findViewById<Button>(R.id.ai_feedback_action).setOnClickListener { button ->
            when (button.tag) {
                R.string.ai_apply -> applyAdvice()
                R.string.camera_undo_short -> restoreAiAdjustment()
                else -> showAssistant()
            }
        }
        findViewById<View>(R.id.ai_feedback).setOnClickListener { showAssistant() }
        modeStrip.onModeSelected = ::selectShootingMode
        modeStrip.onMore = ::showSettings
        listOf(R.id.quick_wb, R.id.quick_focus, R.id.quick_shutter, R.id.quick_iso, R.id.quick_ev).forEach { id ->
            findViewById<Button>(id).setOnClickListener { toggleQuickWheel(id) }
        }
        displayShootingMode()
        permissionButton.setOnClickListener {
            if (hasPermission()) bindAfterLayout(force = true)
            else if (preferences.getBoolean("permissionRequested", false) && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            } else requestCameraPermission()
        }
        flip.setOnClickListener {
            if(!busy()) {
                val facing=if(lens==CameraSelector.LENS_FACING_BACK) CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
                switchLens(facing,preferences.getString("cameraId_$facing",null))
            }
        }
        flash.setOnClickListener {
            val modes=listOf(ImageCapture.FLASH_MODE_OFF,ImageCapture.FLASH_MODE_AUTO,ImageCapture.FLASH_MODE_ON)
            val labels=arrayOf(getString(R.string.flash_off),getString(R.string.flash_auto),getString(R.string.flash_on))
            trackDialog(AlertDialog.Builder(this).setTitle(R.string.flash_control).setSingleChoiceItems(labels,modes.indexOf(flashMode)) { dialog,index ->
                flashMode=modes[index];capture?.flashMode=flashMode;guidance.invalidate(controls=true);currentAdvice=null;updateControls();dialog.dismiss()
            }.show())
        }
        shutter.setOnClickListener { requestShutter() }
        gallery.setOnClickListener { openLastPhoto() }
        installPreviewTouch()
        updateCloudButtons()
        updateControls()
        if (!hasPermission() && !preferences.getBoolean("permissionRequested", false)) requestCameraPermission()
    }

    private fun configurePreview(view: PreviewView) {
        preview=view
        view.implementationMode=PreviewView.ImplementationMode.COMPATIBLE
        view.scaleType=PreviewView.ScaleType.FILL_CENTER
        view.previewStreamState.observe(this) { state ->
            if (view === preview && state==PreviewView.StreamState.STREAMING) {
                if (streamedAfterMs==null) streamedAfterMs=SystemClock.elapsedRealtime()-bindingStartedMs
                maybeProbeCapabilities()
            }
        }
    }
    private fun preparePreviewBinding() {
        cancelQueuedShutter()
        boundExtension = null
        boundLensId = null
        availableVendorEffects = emptySet()
        hideQuickWheel()
        previewGeneration++
        applying=false;undoState=null
        aiUndo.clear(); aiAdjustmentSummary = null
        cameraOpen=false
        overlay.clear();zoomWheel.collapse()
        histogramSession.invalidate();colorProcessor.histogramConsumer=null
        camera?.cameraInfo?.cameraState?.removeObservers(this)
        camera?.cameraInfo?.zoomState?.removeObservers(this)
        provider?.unbindAll()
        val old=preview
        old.previewStreamState.removeObservers(this)
        val container=old.parent as android.view.ViewGroup
        val index=container.indexOfChild(old)
        val params=old.layoutParams
        container.removeView(old)
        val replacement=PreviewView(this).apply { id=R.id.preview; layoutParams=params }
        container.addView(replacement,index)
        configurePreview(replacement); installPreviewTouch()
        colorProcessor.close()
        colorFailed=false; colorProcessor=newColorProcessor()
        updateControls()
    }
    private fun installPreviewTouch() {
        val target=preview
        var point: Pair<Float,Float>?=null
        fun focus(lock: Boolean) {
            if (target !== preview || !cameraOpen || busy() || applying || restoring || countdown.active()) return
            val position=point ?: (target.width/2f to target.height/2f)
            point=null; invalidateControls();overlay.focus(position.first,position.second)
            hardware.faces.userTap(target, position.first, position.second, lock)
            hardware.focus(target.meteringPointFactory.createPoint(position.first,position.second),lock)
        }
        target.setOnClickListener { focus(false) }
        target.setOnLongClickListener { focus(true); true }
        val pinch=ScaleGestureDetector(this,object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            private var requestedRatio = 1.0
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                val zoom = camera?.cameraInfo?.zoomState?.value ?: return false
                requestedRatio = zoom.zoomRatio.toDouble()
                return target === preview && zoom.maxZoomRatio > zoom.minZoomRatio
            }
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val zoom = camera?.cameraInfo?.zoomState?.value ?: return false
                if (target !== preview) return false
                requestedRatio = (requestedRatio * detector.scaleFactor)
                    .coerceIn(zoom.minZoomRatio.toDouble(), zoom.maxZoomRatio.toDouble())
                setDirectZoom(requestedRatio)
                return true
            }
        })
        var wasPinching=false
        var exposureDragging=false
        var exposureStart=0
        val gestures=GestureDetector(this,object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(event: MotionEvent): Boolean {
                hideQuickWheel()
                exposureDragging=false;exposureStart=camera?.cameraInfo?.exposureState?.exposureCompensationIndex ?: 0
                zoomWheel.collapse();return true
            }
            override fun onScroll(first: MotionEvent?,event: MotionEvent,dx: Float,dy: Float): Boolean {
                if (first==null || wasPinching || busy() || applying || countdown.active()) return false
                val caps=capabilities() ?: return false
                if (caps.exposureStep<=0 || kotlin.math.abs(event.y-first.y)<dp(8) || kotlin.math.abs(event.y-first.y)<kotlin.math.abs(event.x-first.x)*1.3) return false
                if (!exposureDragging) {
                    point=first.x to first.y;focus(false);overlay.hold(true);exposureDragging=true
                }
                val steps=((first.y-event.y)/dp(120)/caps.exposureStep).toInt()
                setDirectExposure((exposureStart+steps).coerceIn(caps.minExposureIndex,caps.maxExposureIndex))
                return true
            }
            override fun onSingleTapUp(event: MotionEvent): Boolean {
                if (!wasPinching) { point=event.x to event.y; target.performClick() }
                return true
            }
            override fun onLongPress(event: MotionEvent) {
                if (!wasPinching) { point=event.x to event.y; target.performLongClick() }
            }
        })
        target.setOnTouchListener { _,event ->
            if (event.actionMasked==MotionEvent.ACTION_DOWN) wasPinching=false
            if (event.pointerCount>1) wasPinching=true
            if (!countdown.active() && !hardware.settling) pinch.onTouchEvent(event)
            gestures.onTouchEvent(event)
            if (event.actionMasked==MotionEvent.ACTION_UP || event.actionMasked==MotionEvent.ACTION_CANCEL) {
                if (exposureDragging) overlay.hold(hardware.aeLocked || hardware.afLocked)
            }
            true
        }
    }

    override fun onPause() {
        cancelQueuedShutter()
        pendingProAction = null
        quickMenu?.dismiss()
        hideQuickWheel()
        aidsActive=false;levelMonitor.stop();configureHistogram(colorProcessor)
        syncMotionPreview()
        metricSample?.close();metricSample=null;metrics.event("viewfinder_pause")
        resumeAi=guidance.continuous()
        cancelCountdown()
        guidance.stop(); currentAdvice = null
        showCloudState(if (guidance.ready()) R.string.ai_off else R.string.ai_unconfigured)
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (hasPermission()) bindAfterLayout() else showPermission()
        if (resumeAi && guidance.ready()) guidance.start()
        resumeAi=false
        loadLastThumbnail()
        aidsActive=true;updateCaptureAids()
        syncMotionPreview()
        updateControls()
        restartMetricSampling();metrics.event("viewfinder_resume")
    }
    private fun restartMetricSampling() {
        metricSample?.close()
        metricSample=metrics.sample { previewGeneration to colorProcessor.submittedFrames }
    }

    private fun hasPermission() = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    private fun requestCameraPermission() {
        preferences.edit().putBoolean("permissionRequested", true).apply()
        permissionRequest.launch(Manifest.permission.CAMERA)
    }
    private fun showPermission() {
        cancelQueuedShutter()
        cameraOpen = false
        levelMonitor.stop();histogramSession.invalidate();colorProcessor.histogramConsumer=null
        provider?.unbindAll()
        status.visibility = View.GONE
        permissionButton.visibility = View.VISIBLE
        permissionButton.translationY = 0f
        permissionButton.setText(if (preferences.getBoolean("permissionRequested", false) &&
            !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) R.string.permission_settings else R.string.camera_permission)
        updateControls()
    }

    private fun startCamera(force: Boolean = false) {
        if (isDestroyed || isFinishing || !hasPermission() || binding) return
        if (!force && capture?.let { provider?.isBound(it) } == true) return
        binding = true
        bindingStartedMs=SystemClock.elapsedRealtime(); openedAfterMs=null; streamedAfterMs=null
        cameraOpen = false
        permissionButton.visibility = View.GONE
        status.visibility = View.VISIBLE
        status.setText(R.string.camera_connecting)
        updateControls()
        val generation=previewGeneration
        val future = ProcessCameraProvider.getInstance(applicationContext)
        future.addListener({
            binding = false
            if (generation!=previewGeneration) { bindAfterLayout(); return@addListener }
            if (isDestroyed || isFinishing || !hasPermission()) return@addListener
            try {
                val available = future.get()
                provider = available
                if (!extensions.ready) {
                    val awaitVendor = VendorPhotoEffect.preferred(shootingMode, photoHdr, portraitBokeh).isNotEmpty()
                    if (awaitVendor) binding = true
                    extensions.load(available) {
                        if (awaitVendor) binding = false
                        if (!isDestroyed && !isFinishing && hasPermission()) {
                            if (awaitVendor) {
                                if (generation == previewGeneration) startCamera(force) else bindAfterLayout()
                            } else {
                                refreshVendorCapabilities()
                                if (cameraOpen) exportDiagnostics(false)
                            }
                        }
                    }
                    if (awaitVendor) return@addListener
                }
                camera?.cameraInfo?.cameraState?.removeObservers(this)
                camera?.cameraInfo?.zoomState?.removeObservers(this)
                available.unbindAll()
                if (colorFailed) { colorProcessor.close(); colorFailed=false; colorProcessor=newColorProcessor() }
                var selector=CameraLensCatalog.selector(lens,selectedCameraId)
                if(!available.hasCamera(selector)) { selectedCameraId=null;selector=CameraLensCatalog.selector(lens,null) }
                if (!available.hasCamera(selector)) {
                    lens = if (lens == CameraSelector.LENS_FACING_BACK) CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
                    selectedCameraId=null;selector=CameraLensCatalog.selector(lens,null)
                }
                // Pin capability discovery and the actual request to the same CameraX device.
                val cameraId = androidx.camera.camera2.interop.Camera2CameraInfo.from(
                    selector.filter(available.availableCameraInfos).first()).cameraId
                selector = CameraLensCatalog.selector(lens, cameraId)
                boundLensId = cameraId
                availableVendorEffects = extensions.supported(cameraId, selector)
                boundExtension = extensionFor(shootingMode)
                boundExtension?.let { selector = extensions.selector(selector, it) }
                val resolution = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(if (daily.aspect==PhotoAspect.SIXTEEN_NINE) AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY else AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(if (daily.width!=null) ResolutionStrategy(Size(daily.width!!,daily.height!!),ResolutionStrategy.FALLBACK_RULE_NONE)
                        else ResolutionStrategy(Size(4000,3000),ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)).build()
                val displayRotation = preview.display?.rotation ?: android.view.Surface.ROTATION_0
                val revision=hardware.beginBinding(); bindingRevision=revision
                hardware.setShootingScene(shootingMode)
                updateLockStatus()
                // CameraX mirrors front previews by default; saving is controlled separately.
                val liveBuilder=Preview.Builder().setTargetRotation(displayRotation)
                if (!vendorExtensionActive)
                    Camera2Interop.Extender(liveBuilder).setSessionCaptureCallback(hardware.callback(revision))
                val live = liveBuilder.build()
                livePreview=live
                live.surfaceProvider = preview.surfaceProvider
                val photo = ImageCapture.Builder().setResolutionSelector(resolution)
                    .setCaptureMode(if (shootingMode == ShootingMode.NIGHT) ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY else ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).setJpegQuality(daily.jpegQuality)
                    .setTargetRotation(displayRotation).build()
                val group = UseCaseGroup.Builder().addUseCase(live).addUseCase(photo).addEffect(colorProcessor.effect)
                preview.viewPort?.let { group.setViewPort(it) }
                camera = available.bindToLifecycle(this, selector, group.build())
                capture = photo
                hardware.attach(camera!!, revision, vendorExtensionActive)
                displayShootingMode()
                restoreParameters(camera!!,revision)
                var lastZoom = camera!!.cameraInfo.zoomState.value?.zoomRatio
                camera!!.cameraInfo.zoomState.observe(this) { state ->
                    if (lastZoom?.let { kotlin.math.abs(it - state.zoomRatio) > .001f } == true)
                        motionIgnoreUntilMs = SystemClock.elapsedRealtime() + 700
                    lastZoom = state.zoomRatio
                    updateReadout()
                }
                if (hardware.manualExposure || camera?.cameraInfo?.hasFlashUnit() != true) flashMode = ImageCapture.FLASH_MODE_OFF
                photo.flashMode = effectiveFlashMode()
                camera!!.cameraInfo.cameraState.observe(this) { state ->
                    cameraOpen = state.type == CameraState.Type.OPEN
                    if (!cameraOpen) cancelQueuedShutter()
                    if (cameraOpen && openedAfterMs==null) openedAfterMs=SystemClock.elapsedRealtime()-bindingStartedMs
                    if (state.error != null) {
                        if (state.error!!.code == CameraState.ERROR_STREAM_CONFIG &&
                            retryVendorFallback("stream configuration")) return@observe
                        showCameraError()
                    }
                    else {
                        status.setText(R.string.camera_connecting)
                        status.visibility = if (cameraOpen) View.GONE else View.VISIBLE
                        if (cameraOpen) permissionButton.visibility = View.GONE
                    }
                    updateControls()
                    maybeProbeCapabilities()
                }
            } catch (failure: Exception) {
                if (retryVendorFallback("bind: ${failure.javaClass.simpleName}")) return@addListener
                if (daily.width!=null) {
                    daily=daily.copy(width=null,height=null); persistDaily(); toast(R.string.resolution_unavailable)
                    preview.post { bindAfterLayout(force=true) }
                } else if(selectedCameraId!=null) {
                    selectedCameraId=null;preferences.edit().remove("cameraId_$lens").apply()
                    toast(R.string.lens_unavailable);preview.post { bindAfterLayout(force=true) }
                } else {
                    Log.e("AiCamera", "Camera binding failed", failure)
                    showCameraError()
                }
            }
            updateControls()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun refreshVendorCapabilities() {
        val id = boundLensId ?: return
        availableVendorEffects = extensions.supported(id, CameraLensCatalog.selector(lens, id))
    }

    private fun extensionFor(mode: ShootingMode): LensExtension? {
        val id = boundLensId ?: return null
        return LensExtension.select(id, mode, photoHdr, portraitBokeh, daily, availableVendorEffects, extensions::allowed)
    }

    // Retry only the failed vendor/format combination, before reducing user-selected resolution.
    private fun retryVendorFallback(reason: String): Boolean {
        val failed = boundExtension ?: return false
        extensions.reject(failed)
        boundExtension = null
        Log.w("AiCamera", "${failed.effect} unavailable on camera ${failed.cameraId} ($reason)")
        val generation = previewGeneration
        cameraOpen = false
        updateControls()
        preview.post {
            if (generation == previewGeneration && !isDestroyed && !isFinishing && hasPermission())
                bindAfterLayout(force = true)
        }
        return true
    }

    private fun showCameraError() {
        cancelQueuedShutter()
        cameraOpen = false
        syncMotionPreview()
        levelMonitor.stop();histogramSession.invalidate();colorProcessor.histogramConsumer=null
        cancelCountdown(); guidance.invalidate(camera=true); currentAdvice=null
        status.setText(R.string.camera_unavailable)
        status.visibility = View.VISIBLE
        permissionButton.setText(R.string.camera_retry)
        permissionButton.translationY = dp(48).toFloat()
        permissionButton.visibility = View.VISIBLE
        updateCloudButtons()
    }
    private fun newColorProcessor(): ColorSurfaceProcessor {
        lateinit var result: ColorSurfaceProcessor
        result=ColorSurfaceProcessor {
            runOnUiThread {
                if (!isDestroyed && colorProcessor === result && !colorFailed) {
                    colorFailed=true
                    if (!retryVendorFallback("preview surface")) { provider?.unbindAll(); showCameraError() }
                }
            }
        }.apply { recipe=color }
        configureHistogram(result)
        return result
    }
    private fun busy() = coordinator.inFlightId() != null || photos.busy

    private fun canAcceptShutter() = aidsActive && !isFinishing && !isDestroyed && cameraOpen && capture != null && !binding && !busy() &&
        !applying && !restoring && (!hardware.settling || hardware.tapFocusPending)

    private fun cancelQueuedShutter() {
        val id = queuedShutterId ?: return
        queuedShutterId = null
        main.removeCallbacks(submitQueuedShutter)
        metrics.event("shutter_canceled", mapOf("captureId" to id))
        updateControls()
    }

    private fun captureAfterFocus() {
        if (queuedShutterId != null || !canAcceptShutter()) return
        val id = UUID.randomUUID().toString()
        metrics.event("shutter", mapOf("captureId" to id))
        if (hardware.tapFocusPending) {
            queuedShutterId = id
            main.postDelayed(submitQueuedShutter, TAP_FOCUS_SHUTTER_WAIT_MS)
            updateControls()
        } else takePhoto(id)
    }

    private fun takePhoto(id: String) {
        if (!hasPermission()) { showPermission(); return }
        hideQuickWheel()
        guidance.suspend(true); currentAdvice = null; updateCloudButtons()
        capture?.targetRotation = preview.display?.rotation ?: android.view.Surface.ROTATION_0
        val result = coordinator.submit(CaptureRequest(id, id, contextVersion, Recipe("native-original", "neutral", 0.0)))
        if (result is Submission.DeviceFailure) {
            // Quiesce the adapter before releasing a failed submission fence.
            provider?.unbindAll()
            coordinator.settle(id)
            guidance.suspend(false)
            showCameraError()
            toast(R.string.capture_failed)
        }
        updateControls()
    }

    private fun captureToLibrary(id: String) {
        val photo = checkNotNull(capture)
        val night = shootingMode == ShootingMode.NIGHT
        val motion = motionAtShutter()
        val frozen = PhotoEdit(color = color,jpegQuality=daily.jpegQuality)
        val mirrored = imageCoordinates().savedPhotoMirrored
        val accepted = photos.prepare(frozen,captureId=id) { result ->
            val ticket = result.getOrNull()
            if (ticket == null) {
                coordinator.settle(id)
                if (!isDestroyed) { guidance.suspend(false); updateControls() }
                return@prepare
            }
            if (isDestroyed || isFinishing) {
                photos.captureFailed(ticket); coordinator.settle(id); return@prepare
            }
            val metadata = ImageCapture.Metadata().apply { isReversedHorizontal = mirrored }
            val output = ImageCapture.OutputFileOptions.Builder(ticket.file).setMetadata(metadata).build()
            if (night) findViewById<View>(R.id.night_exposing).visibility = View.VISIBLE
            hardware.withMotionExposure(motion.targetNs) { requested, measured, release ->
                if (metrics.enabled) metrics.event("capture_motion", mapOf(
                    "captureId" to id, "motionKind" to motion.name, "targetTimeNs" to motion.targetNs,
                    "requestedTimeNs" to requested?.timeNs, "requestedIso" to requested?.iso,
                    "previewTimeNs" to measured?.exposureNs, "previewIso" to measured?.iso,
                    "status" to when {
                        measured != null -> "preview_confirmed"
                        requested != null -> "fallback"
                        else -> "automatic"
                    }))
                fun failure(errorCode: Int?) {
                    release()
                    if (night) findViewById<View>(R.id.night_exposing).visibility = View.GONE
                    coordinator.settle(id); photos.captureFailed(ticket)
                    if (!isDestroyed) {
                        toast(R.string.capture_failed)
                        if (photo === capture && errorCode == ImageCapture.ERROR_CAPTURE_FAILED)
                            retryVendorFallback("capture")
                        updateControls()
                    }
                }
                if (isFinishing || isDestroyed || photo !== capture || !cameraOpen) {
                    failure(null)
                } else try {
                    photo.takePicture(output, ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageSavedCallback {
                        override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                            release()
                            if (night) findViewById<View>(R.id.night_exposing).visibility = View.GONE
                            coordinator.settle(id); photos.captured(ticket)
                        }
                        override fun onError(exception: ImageCaptureException) = failure(exception.imageCaptureError)
                    })
                } catch (_: RuntimeException) { failure(null) }
            }
        }
        check(accepted) { "Photo processor busy" }
    }

    private fun showExpression() {
        for (dialog in dialogs) dialog.findViewById<Button>(R.id.expression)?.setText(if (expression==ExpressionGoal.NEUTRAL) R.string.natural else R.string.smile)
    }
    private fun showCloudState(label: Int, detail: String? = null) {
        parameterNotice = detail
        shownStatus = 0
        aiStatus=label
        currentAdvice = null
        updateCloudButtons()
    }
    private fun analyzeCurrentFrame() {
        if (!guidance.ready()) { showAssistant(); return }
        if (!cameraOpen) { toast(R.string.camera_connecting); return }
        guidance.refresh(); guidance.requestOnce(); updateCloudButtons()
    }
    private fun updateCloudButtons() {
        val ai = findViewById<CameraIconButton>(R.id.ai_toggle)
        ai.showDot = !guidance.ready() && assistant == null
        ai.isSelected = guidance.enabled()
        ai.contentDescription = getString(if (guidance.ready() && !guidance.enabled())
            R.string.ai_analyze_frame else R.string.camera_chat_action)

        val actionable = currentAdvice?.advice?.actions?.empty == false && proposalSummary != null
        val fresh = SystemClock.elapsedRealtimeNanos() < adviceUntilNs
        val canApply = actionable && fresh && cameraOpen && !busy() && !applying && !restoring &&
            !hardware.settling && !countdown.active()
        val receipt = when (aiStatus) {
            R.string.ai_applied -> aiAdjustmentSummary
            R.string.ai_adjustment_undone, R.string.ai_apply_failed -> aiAdjustmentSummary?.let { getString(aiStatus) + " · " + it }
            else -> null
        }
        val parameterText = parameterNotice ?: receipt ?: proposalSummary?.takeIf { canApply }?.let {
            val proposed = getString(R.string.parameter_suggestion, it)
            val instruction = currentAdvice?.advice?.instruction
            if (instruction.isNullOrEmpty()) proposed else "$proposed\n$instruction"
        }
        val activeActor = if (currentAdvice != null && fresh && aiStatus == 0) currentAdvice?.advice?.actor else null
        assistant?.render(assistantTurns, aiStatus, guidance.continuous(), canApply, guidance.ready(), canUndoAiAdjustment, parameterText, activeActor)
        val now = SystemClock.uptimeMillis()
        val pending = aiStatus == R.string.ai_analyzing || aiStatus == R.string.ai_waiting
        val terminal = aiStatus != 0 && !pending && aiStatus != R.string.ai_off && aiStatus != R.string.ai_unconfigured
        if (shownStatus != aiStatus) {
            shownStatus = aiStatus
            main.removeCallbacks(expireFeedback)
            if (terminal) {
                statusUntilMs = now + 8000
                main.postAtTime(expireFeedback, statusUntilMs)
            }
        }
        val feedback = findViewById<View>(R.id.ai_feedback)
        if (!cameraOpen || busy() || countdown.active() || assistant != null || controlPanels > 0 || quickMenu != null) {
            feedback.visibility = View.GONE
            return
        }
        val text = when {
            currentAdvice != null && fresh -> parameterText ?: currentAdvice?.advice?.instruction
            pending && guidance.enabled() -> getString(aiStatus)
            terminal && now < statusUntilMs && (aiStatus != R.string.ai_applied || canUndoAiAdjustment) -> parameterText ?: getString(aiStatus)
            else -> null
        }
        feedback.visibility = if (text == null) View.GONE else View.VISIBLE
        if (text != null) {
            findViewById<TextView>(R.id.ai_feedback_role).visibility =
                if (activeActor == CoachActor.SUBJECT) View.VISIBLE else View.GONE
            findViewById<TextView>(R.id.ai_feedback_text).textIfChanged(text)
            val action = when {
                canApply -> R.string.ai_apply
                canUndoAiAdjustment && (aiStatus == R.string.ai_applied || aiStatus == R.string.ai_apply_failed) -> R.string.camera_undo_short
                else -> R.string.camera_chat
            }
            findViewById<Button>(R.id.ai_feedback_action).apply {
                tag = action
                textIfChanged(getString(action))
            }
        }
    }
    private fun effectiveFlashMode() = if (shootingMode == ShootingMode.NIGHT) ImageCapture.FLASH_MODE_OFF else flashMode
    private fun defaultModeZoom(sameCamera: Boolean = true): Float {
        if (!sameCamera || shootingMode != ShootingMode.PORTRAIT || lens != CameraSelector.LENS_FACING_BACK || hardware.manualExposure) return 1f
        val frame = hardware.meteredFrame() ?: return 1f
        return MotionExposurePolicy.portraitStartZoom(frame.exposureNs, frame.iso)
    }

    private fun syncMotionPreview() {
        if (!::colorProcessor.isInitialized) return
        val enabled = aidsActive && cameraOpen && !vendorExtensionActive && !colorFailed &&
            (shootingMode == ShootingMode.PHOTO || shootingMode == ShootingMode.PORTRAIT) &&
            effectiveFlashMode() == ImageCapture.FLASH_MODE_OFF && hardware.supportsManualExposure
        if (enabled && colorProcessor.motionSampler == null) colorProcessor.motionSampler = LumaMotionSampler()
        if (!enabled) colorProcessor.motionSampler = null
        shakeMonitor.enable(enabled)
    }

    private fun motionAtShutter(): MotionRisk {
        val sampler = colorProcessor.motionSampler ?: return MotionRisk.NOT_SAMPLED
        if (vendorExtensionActive || hardware.exposureProtected || PhotoControl.EXPOSURE in manualLocks) return MotionRisk.NOT_SAMPLED
        val now = SystemClock.elapsedRealtime()
        if (now < motionIgnoreUntilMs) return MotionRisk.REFRAMING
        return MotionExposurePolicy.movement(sampler.subjectMoving(now), shakeMonitor.moving(now))
    }

    private fun selectShootingMode(next: ShootingMode) {
        if (next == shootingMode || !cameraOpen || busy() || applying || restoring || binding || countdown.active()) return
        cancelQueuedShutter()
        refreshVendorCapabilities()
        assistant?.dismiss()
        val previous = shootingMode
        val zoom = camera?.cameraInfo?.zoomState?.value?.zoomRatio
        val keepManualZoom = PhotoControl.ZOOM in manualLocks && next in listOf(ShootingMode.PORTRAIT, ShootingMode.PHOTO)
        shootingMode = next
        pendingProAction = null
        hideQuickWheel()
        zoomWheel.collapse()
        undoState = null
        aiUndo.clear(); aiAdjustmentSummary = null
        currentAdvice = null
        manualLocks.retainAll(setOf(PhotoControl.COLOR))
        if (keepManualZoom) manualLocks.add(PhotoControl.ZOOM)
        guidance.invalidate(camera = true)
        contextVersion = contextVersion.copy(transformRevision = contextVersion.transformRevision + 1)
        coordinator.reconfigure(contextVersion)
        val sceneTransition = previous == ShootingMode.NIGHT || next == ShootingMode.NIGHT ||
            previous == ShootingMode.PORTRAIT || next == ShootingMode.PORTRAIT
        restoredZoom = if (sceneTransition && !keepManualZoom) defaultModeZoom() else zoom
        restoredExposure = if (sceneTransition) 0 else null
        displayShootingMode()
        if (previous == ShootingMode.NIGHT || next == ShootingMode.NIGHT || extensionFor(next) != boundExtension ||
            !extensions.ready && VendorPhotoEffect.preferred(next, photoHdr, portraitBokeh).isNotEmpty()) {
            bindAfterLayout(force = true)
        } else {
            reportedRevision = -1
            hardware.setShootingScene(next)
            capture?.flashMode = effectiveFlashMode()
            camera?.let { restoreParameters(it, bindingRevision) }
            updateControls()
            maybeProbeCapabilities()
        }
    }

    private fun displayShootingMode() {
        modeStrip.setMode(shootingMode)
        findViewById<View>(R.id.quick_live_controls).visibility = if (professionalMode) View.VISIBLE else View.GONE
        val choices = if (professionalMode) provider?.let { CameraLensCatalog.list(it,lens) }.orEmpty() else emptyList()
        findViewById<View>(R.id.lens_selector).visibility = if (choices.size > 1) View.VISIBLE else View.GONE
        val strip = findViewById<LinearLayout>(R.id.lens_selector_items)
        strip.removeAllViews()
        if (choices.size < 2) return
        val current = hardware.info?.cameraId
        choices.sortedBy { it.focalLengthMm ?: Float.MAX_VALUE }.forEachIndexed { index, item ->
            val label = item.focalLengthMm?.let { String.format(java.util.Locale.ROOT, "%.1f mm", it) }
                ?: getString(R.string.camera_lens_number, index + 1)
            strip.addView(Button(this).apply {
                text = label
                textSize = 12f
                setPadding(dp(4),0,dp(4),0)
                isSelected = item.id == current
                setTextColor(if (isSelected) Color.rgb(237,196,120) else Color.WHITE)
                setOnClickListener {
                    if (item.id != current && cameraOpen && !busy() && !countdown.active() && !applying && !restoring) switchLens(lens,item.id)
                }
            }, LinearLayout.LayoutParams(dp(68),dp(44)))
        }
    }

    private fun hideQuickWheel() {
        if (inlineWheel == null) return
        findViewById<View>(inlineControl)?.isSelected = false
        findViewById<FrameLayout>(R.id.inline_parameter_host).apply { removeAllViews(); visibility = View.GONE }
        inlineControl = View.NO_ID
        inlineWheel = null
    }

    private fun toggleQuickWheel(id: Int) {
        val closing = id == inlineControl
        hideQuickWheel()
        val active = camera ?: return
        if (closing || !professionalMode || !cameraOpen || busy() || applying || restoring || countdown.active()) return
        val wheel = QuickParameterWheel(this)
        if (!wheel.showFor(id,hardware,active,{ undoState = null; invalidateControls() },::setDirectExposure)) return
        zoomWheel.collapse()
        inlineControl = id
        inlineWheel = wheel
        findViewById<View>(id).isSelected = true
        findViewById<FrameLayout>(R.id.inline_parameter_host).apply { addView(wheel); visibility = View.VISIBLE }
    }
    private fun appendAssistantTurn(turn: PhotographyTurn) {
        assistantTurns+=turn
        while(assistantTurns.size>12) assistantTurns.removeAt(0)
    }
    private fun submitPhotographyRequest(value: String): AssistantSubmission {
        if (value.length > 500 || value.any { it.isISOControl() && it != '\n' && it != '\t' }) {
            showCloudState(R.string.assistant_send_failed)
            return AssistantSubmission.KEEP_DRAFT
        }
        val command = CameraAdjustmentCommand.parse(value)
        val active = camera
        val state = cameraState()
        val caps = capabilities()
        if (command != null) {
            if (!cameraOpen || active == null || state == null || caps == null) {
                showCloudState(R.string.camera_connecting)
                return AssistantSubmission.KEEP_DRAFT
            }
            val numeric = command.numericTargets(state, caps)
            if (numeric != null) {
                if (busy() || applying || restoring || hardware.settling || countdown.active()) {
                    showCloudState(R.string.parameter_busy)
                    return AssistantSubmission.KEEP_DRAFT
                }
                // Validate explicit values before transmitting a mixed request or changing any field.
                if (guidance.continuous()) guidance.invalidate(controls = true) else guidance.stop()
                chatRevision = null
                chatCommand = null
                val rejection = exactParameterRejection(numeric, caps)
                if (rejection != null) {
                    showCloudState(R.string.parameter_unavailable, rejection)
                    return AssistantSubmission.KEEP_DRAFT
                }
                if (command.fullyNumeric) {
                    appendAssistantTurn(PhotographyTurn(PhotographySpeaker.USER, value))
                    if (numeric.exposureEv != null && numeric.exposureEv != state.exposureIndex * caps.exposureStep &&
                        suggestedParameterSummary(numeric, state, caps) == null) {
                        val number = java.text.DecimalFormat("0.##", java.text.DecimalFormatSymbols.getInstance(java.util.Locale.ROOT))
                        val detail = getString(R.string.parameter_ev_detent, number.format(state.exposureIndex * caps.exposureStep),
                            number.format(caps.exposureStep))
                        showCloudState(R.string.ai_adjustment_current, detail)
                    } else {
                        parameterNotice = null
                        changeAiParameters(active, caps, numeric, gradual = false)
                    }
                    return AssistantSubmission.LOCAL
                }
            }
        }
        if (!guidance.ready()) return AssistantSubmission.NEEDS_CONNECTION
        val request = value.ifBlank { getString(R.string.assistant_analyze_frame) }
        val turn = PhotographyTurn(PhotographySpeaker.USER, request)
        val repeated = assistantTurns.lastOrNull() == turn
        if (runCatching { intentStore.save(request) }.isFailure) {
            showCloudState(R.string.assistant_send_failed)
            return AssistantSubmission.KEEP_DRAFT
        }
        photographyHistory = (if (repeated) assistantTurns.dropLast(1) else assistantTurns).takeLast(3)
        photographyRequest = request
        guidance.invalidate(intent = true)
        if (!repeated) appendAssistantTurn(turn)
        val continuous = guidance.continuous()
        guidance.refresh()
        if (!continuous) guidance.requestOnce()
        chatRevision = guidance.requestRevision
        chatCommand = command
        return AssistantSubmission.CLOUD
    }

    private fun exactParameterRejection(actions: PhotoActions, caps: PhotoCapabilities): String? {
        val locks = effectiveLocks()
        if (actions.zoomRatio != null && PhotoControl.ZOOM in locks) return getString(R.string.parameter_locked, getString(R.string.zoom))
        if (actions.exposureEv != null && PhotoControl.EXPOSURE in locks) return getString(R.string.parameter_locked, getString(R.string.exposure))
        if (PhotoActionRules.permitted(actions, caps, locks)) return null
        val number = java.text.DecimalFormat("0.##", java.text.DecimalFormatSymbols.getInstance(java.util.Locale.ROOT))
        if (actions.zoomRatio?.let { it !in caps.minZoom..caps.maxZoom } == true) {
            return getString(R.string.parameter_zoom_range, number.format(caps.minZoom), number.format(caps.maxZoom))
        }
        if (caps.exposureStep <= 0) return getString(R.string.parameter_no_ev)
        return getString(R.string.parameter_ev_range, number.format(caps.minExposureIndex * caps.exposureStep),
            number.format(caps.maxExposureIndex * caps.exposureStep))
    }

    private fun showAssistant() {
        if(assistant!=null) return
        lateinit var sheet: PhotographyAssistant
        fun connect() {
            sheet.dismiss();guidance.stop();resumeAi=false;reopenAssistantAfterSettings=true
            settingsRequest.launch(Intent(this,ApiSettingsActivity::class.java))
        }
        sheet=PhotographyAssistant(this,assistantDraft ?: if(assistantTurns.isEmpty()) photographyRequest else "",send=::submitPhotographyRequest,continuousChanged={ value ->
            if(value && guidance.ready()) guidance.start() else { guidance.stop();showCloudState(if(guidance.ready()) R.string.ai_off else R.string.ai_unconfigured) }
            updateCloudButtons()
        },apply=::applyAdvice,preferences={ sheet.dismiss();showAIControls() },connection=::connect,undo=::restoreAiAdjustment)
        assistant = sheet
        assistantBack.isEnabled = true
        sheet.show(findViewById(R.id.assistant_host)) {
            assistantDraft = sheet.draft
            assistant = null
            assistantBack.isEnabled = false
            ViewCompat.requestApplyInsets(findViewById(R.id.root))
            updateCloudButtons()
        }
        updateCloudButtons()
    }
    private fun capabilities(): PhotoCapabilities? {
        val info = camera?.cameraInfo ?: return null
        val zoom = info.zoomState.value ?: return null
        val ev = info.exposureState
        return PhotoCapabilities(zoom.minZoomRatio.toDouble(), zoom.maxZoomRatio.toDouble(),
            ev.exposureCompensationRange.lower, ev.exposureCompensationRange.upper,
            if (ev.isExposureCompensationSupported && !hardware.manualExposure) ev.exposureCompensationStep.toDouble() else 0.0,
            info.hasFlashUnit(), if (lens == CameraSelector.LENS_FACING_BACK) "back" else "front", supportsColor = true)
    }
    private fun cameraState(): PhotoCameraState? {
        val info = camera?.cameraInfo ?: return null
        return PhotoCameraState(info.zoomState.value?.zoomRatio?.toDouble() ?: return null,
            info.exposureState.exposureCompensationIndex, color)
    }
    private fun cloudSnapshot(): GuidanceSession.Snapshot? {
        if (queuedShutterId != null || composingWithKeyboard || !cameraOpen || busy() || applying || restoring || hardware.settling || countdown.active() || controlPanels>0 || isDestroyed ||
            preview.previewStreamState.value != PreviewView.StreamState.STREAMING) return null
        val caps = capabilities() ?: return null
        val state = cameraState() ?: return null
        val source = SystemClock.elapsedRealtimeNanos()
        val frame = preview.bitmap ?: return null
        return GuidanceSession.Snapshot(
            bitmap = frame,
            sourceNs = source,
            capabilities = caps,
            camera = state,
            intent = PhotoIntent(expression, framing = framing, request = photographyRequest, history = photographyHistory),
            locks = effectiveLocks(),
            imageCoordinates = imageCoordinates()
        )
    }
    private fun invalidateControls() {
        cancelQueuedShutter()
        aiUndo.relinquish(manualLocks)
        aiAdjustmentSummary = null
        guidance.invalidate(controls = true); currentAdvice = null; updateCloudButtons()
    }
    private fun applyAdvice() = applyAdviceGradually(false)

    private fun applyAdviceGradually(gradual: Boolean, unadjusted: List<String> = emptyList()) {
        val reply = currentAdvice ?: return
        val actions = reply.advice.actions ?: return
        val caps = capabilities() ?: return
        val active = camera ?: return
        if (!guidance.sceneStillMatches(reply, adviceUntilNs)) {
            showCloudState(R.string.ai_expired)
            return
        }
        changeAiParameters(active, caps, actions, gradual, unadjusted = unadjusted)
    }

    private fun changeAiParameters(active: Camera, caps: PhotoCapabilities, actions: PhotoActions,
                                   gradual: Boolean, undoStep: AiParameterUndo.Adjustment? = null,
                                   unadjusted: List<String> = emptyList()) {
        if (queuedShutterId != null || active !== camera || !cameraOpen || isFinishing || isDestroyed || busy() || applying ||
            restoring || hardware.settling || countdown.active()) return
        aiAdjustmentSummary = null
        if (!PhotoActionRules.permitted(actions, caps, effectiveLocks())) {
            showCloudState(R.string.ai_apply_failed)
            return
        }
        val before = cameraState() ?: return
        val desired = parameterTargets(before, actions, caps)
        val target = if (gradual) desired.copy(
            zoomRatio = desired.zoomRatio.coerceIn(before.zoomRatio / 1.2, before.zoomRatio * 1.2),
            exposureIndex = desired.exposureIndex.coerceIn(before.exposureIndex - 1, before.exposureIndex + 1),
            color = smoothColor(before.color, desired.color)
        ) else desired
        val requested = buildSet {
            if (actions.zoomRatio != null) add(PhotoControl.ZOOM)
            if (actions.exposureEv != null) add(PhotoControl.EXPOSURE)
            if (actions.color != null) add(PhotoControl.COLOR)
        }
        val changedTargets = requested.filterNot { before.matches(target, it) }.toSet()
        val revision = bindingRevision
        val generation = previewGeneration
        applying = true
        guidance.suspend(true, preservePrevious = true)
        currentAdvice = null
        updateControls()

        val acknowledged = mutableSetOf<PhotoControl>()
        val pending = mutableMapOf<PhotoControl, com.google.common.util.concurrent.ListenableFuture<*>>()
        fun submit(control: PhotoControl, write: () -> com.google.common.util.concurrent.ListenableFuture<*>) {
            if (control !in changedTargets) return
            try { pending[control] = write() } catch (_: RuntimeException) {
                // Some camera controls reject an unsupported operation synchronously.
            }
        }
        if (PhotoControl.COLOR in changedTargets) {
            colorProcessor.recipe = target.color
            color = target.color
            acknowledged += PhotoControl.COLOR
        }
        submit(PhotoControl.ZOOM) { active.cameraControl.setZoomRatio(target.zoomRatio.toFloat()) }
        submit(PhotoControl.EXPOSURE) { active.cameraControl.setExposureCompensationIndex(target.exposureIndex) }

        fun finish() {
            if (isDestroyed || active !== camera || generation != previewGeneration || revision != bindingRevision) return
            applying = false
            val after = cameraState()
            val reached = requested.filterTo(mutableSetOf()) { control ->
                (control !in changedTargets || control in acknowledged) && after?.matches(target, control) == true
            }
            val changed = changedTargets.filterTo(mutableSetOf()) { control ->
                control in acknowledged && after != null && !before.matches(after, control)
            }
            if (undoStep == null) {
                after?.let { aiUndo.record(before, it, changed) }
                if (PhotoControl.COLOR in changed) undoState = null
            } else {
                aiUndo.restored(undoStep, reached)
            }
            aiAdjustmentSummary = after?.let { describeParameterChanges(before, it, caps.exposureStep, changed) }
            val label = when {
                reached.size != requested.size -> R.string.ai_apply_failed
                undoStep != null -> R.string.ai_adjustment_undone
                changed.isEmpty() -> R.string.ai_adjustment_current
                else -> R.string.ai_applied
            }
            guidance.suspend(!aidsActive || controlPanels > 0 || photos.busy || countdown.active())
            val detail = if (unadjusted.isEmpty()) null else {
                val result = if (label == R.string.ai_applied) aiAdjustmentSummary else
                    listOfNotNull(getString(label), aiAdjustmentSummary).joinToString(" · ")
                listOfNotNull(result, getString(R.string.parameter_fields_unchanged, unadjusted.joinToString("、")))
                    .joinToString(" · ")
            }
            showCloudState(label, detail)
            refreshUndoButtons()
            updateReadout()
            updateControls()
        }
        var remaining = pending.size
        if (remaining == 0) finish()
        else for ((control, future) in pending) future.addListener({
            val result = runCatching { future.get() }
            if (result.isSuccess && (control != PhotoControl.EXPOSURE || result.getOrNull() == target.exposureIndex))
                acknowledged += control
            if (--remaining == 0) finish()
        }, ContextCompat.getMainExecutor(this))
    }
    private fun bottomPanel(dialog: AlertDialog) {
        dialog.window?.apply {
            if (resources.configuration.orientation==Configuration.ORIENTATION_LANDSCAPE) {
                setGravity(android.view.Gravity.END);setLayout(minOf(dp(360),resources.displayMetrics.widthPixels/2),-1)
            } else { setGravity(android.view.Gravity.BOTTOM);setLayout(-1,-2) }
            setBackgroundDrawable(ContextCompat.getDrawable(this@CameraActivity,R.drawable.camera_sheet))
            setDimAmount(.25f)
        }
    }
    private fun switchLens(facing: Int,id: String?) {
        cancelQueuedShutter()
        lens=facing;selectedCameraId=id
        preferences.edit().apply { if(id==null) remove("cameraId_$facing") else putString("cameraId_$facing",id) }.apply()
        cancelCountdown();hardware.resetProfessional()
        daily=daily.copy(width=null,height=null);persistDaily();restoredZoom=defaultModeZoom(sameCamera=false);restoredExposure=null
        guidance.invalidate(camera=true);currentAdvice=null;manualLocks.retainAll(setOf(PhotoControl.COLOR))
        contextVersion=contextVersion.copy(transformRevision=contextVersion.transformRevision+1)
        coordinator.reconfigure(contextVersion);bindAfterLayout(force=true)
    }
    private fun configureHistogram(processor: ColorSurfaceProcessor) {
        if(!aidsActive || !hasPermission() || !preferences.getBoolean("previewHistogram",false)) {
            histogramSession.invalidate();processor.histogramConsumer=null;return
        }
        processor.histogramConsumer=histogramSession.consumer(
            current={ !isDestroyed && aidsActive && colorProcessor===processor && preferences.getBoolean("previewHistogram",false) },
            dispatch={ main.post(it) },
            failed={
                preferences.edit().putBoolean("previewHistogram",false).apply()
                updateCaptureAids();toast(R.string.histogram_unavailable)
            }
        )
    }
    private fun updateCaptureAids() {
        if(aidsActive && hasPermission() && preferences.getBoolean("cameraLevel",false)) levelMonitor.start() else levelMonitor.stop()
        findViewById<ExposureHistogramView>(R.id.exposure_histogram).visibility=
            if(aidsActive && hasPermission() && preferences.getBoolean("previewHistogram",false)) View.VISIBLE else View.GONE
        configureHistogram(colorProcessor)
    }
    private fun captureAidsPanel(): LinearLayout {
        val wrapper=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;setPadding(dp(14),dp(6),dp(14),dp(6)) }
        val card=AiUiStyle.card(this) {
            var count=0
            fun addSwitch(id: Int,label: Int,checked: Boolean,onChanged: (Boolean) -> Unit) {
                if (count++>0) addView(AiUiStyle.hairline(this@CameraActivity, 0))
                addView(AiUiStyle.switchRow(this@CameraActivity,id,label,checked,onChanged),LinearLayout.LayoutParams(-1,-2))
            }
            if(levelMonitor.available) addSwitch(R.id.level_enabled,R.string.camera_level,preferences.getBoolean("cameraLevel",false)) { value ->
                preferences.edit().putBoolean("cameraLevel",value).apply();updateCaptureAids()
            }
            addSwitch(R.id.histogram_enabled,R.string.preview_histogram,preferences.getBoolean("previewHistogram",false)) { value ->
                preferences.edit().putBoolean("previewHistogram",value).apply();updateCaptureAids()
            }
            addSwitch(R.id.settings_grid,R.string.grid,this@CameraActivity.overlay.grid) { value ->
                this@CameraActivity.overlay.grid=value
            }
        }
        wrapper.addView(card,LinearLayout.LayoutParams(-1,-2))
        return wrapper
    }
    private fun showCaptureAids() {
        val dialog=AlertDialog.Builder(this).setTitle(R.string.capture_aids).setView(captureAidsPanel()).setPositiveButton(R.string.close,null).show()
        trackDialog(dialog);bottomPanel(dialog)
    }
    private fun showAspectChoices() {
        val dialog=AlertDialog.Builder(this).setTitle(R.string.quick_aspect)
            .setSingleChoiceItems(PhotoAspect.entries.map { it.label }.toTypedArray(),PhotoAspect.entries.indexOf(daily.aspect)) { d,i ->
                d.dismiss();changeFormat(daily.copy(aspect=PhotoAspect.entries[i]))
            }.show()
        trackDialog(dialog);bottomPanel(dialog)
    }
    private fun showTimerChoices() {
        val values=listOf(0,3,10)
        val dialog=AlertDialog.Builder(this).setTitle(R.string.quick_timer)
            .setSingleChoiceItems(arrayOf(getString(R.string.timer_off),getString(R.string.timer_three),getString(R.string.timer_ten)),values.indexOf(daily.timerSeconds)) { d,i ->
                daily=daily.copy(timerSeconds=values[i]);persistDaily();updateControls();d.dismiss()
            }.show()
        trackDialog(dialog);bottomPanel(dialog)
    }
    private fun showQuickSettings(anchor: View) {
        if (quickMenu != null || busy() || applying) return
        cancelQueuedShutter()
        assistant?.dismiss()
        val row = LinearLayout(this).apply { setPadding(dp(6), dp(3), dp(6), dp(3)) }
        val width = minOf(dp(360), findViewById<View>(R.id.root).width - dp(16)).coerceAtLeast(1)
        val menu = android.widget.PopupWindow(row, width, dp(68), true).apply {
            setBackgroundDrawable(android.graphics.drawable.GradientDrawable().apply {
                setColor(0xF21C1C1E.toInt())
                cornerRadius = dp(14).toFloat()
            })
            isOutsideTouchable = true
            elevation = dp(3).toFloat()
        }
        fun option(id: Int, value: String, label: Int, click: () -> Unit) {
            val button = Button(this, null, 0, R.style.CameraButton).apply {
                this.id = id
                setPadding(0,0,0,0)
                text = android.text.SpannableString(value + "\n" + getString(label)).apply {
                    setSpan(android.text.style.RelativeSizeSpan(.76f), value.length + 1, length, 0)
                    setSpan(android.text.style.ForegroundColorSpan(0xFFBFBFBF.toInt()), value.length + 1, length, 0)
                }
                textSize = 15f
                isSingleLine = false
                gravity = android.view.Gravity.CENTER
                isAllCaps = false
                setOnClickListener { menu.dismiss(); click() }
            }
            row.addView(button, LinearLayout.LayoutParams(0,-1,1f))
        }
        option(R.id.quick_aspect, daily.aspect.label, R.string.quick_aspect, ::showAspectChoices)
        val timer = if (daily.timerSeconds == 0) getString(R.string.camera_quick_disabled) else getString(R.string.camera_timer_seconds, daily.timerSeconds)
        option(R.id.quick_timer, timer, R.string.quick_timer, ::showTimerChoices)
        option(R.id.settings_grid, getString(if (overlay.grid) R.string.camera_quick_enabled else R.string.camera_quick_disabled),
            R.string.grid) { overlay.grid = !overlay.grid }
        option(View.NO_ID, "···", R.string.camera_more_settings, ::showSettings)
        menu.setOnDismissListener {
            quickMenu = null
            anchor.rotation = 0f
            if (!isDestroyed) updateCloudButtons()
        }
        quickMenu = menu
        anchor.rotation = 180f
        menu.showAsDropDown(anchor, (anchor.width - width) / 2, 0)
        updateCloudButtons()
    }
    private fun showSettings() {
        assistant?.dismiss()
        refreshVendorCapabilities()
        val panel=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;setPadding(dp(14),dp(2),dp(14),dp(8)) }
        lateinit var dialog: AlertDialog

        fun addCardRows(card: LinearLayout, builders: List<() -> View>) {
            builders.forEachIndexed { index, create ->
                if (index>0) card.addView(AiUiStyle.hairline(this, 0))
                card.addView(create(),LinearLayout.LayoutParams(-1,-2))
            }
        }

        val resolutionSummary = daily.width?.let { w ->
            val (fitW, fitH) = PhotoViewfinderGeometry.fit(w, daily.height!!, daily.aspect, true)
            getString(R.string.resolution_value, fitW, fitH)
        } ?: getString(R.string.resolution_auto)
        val activeAids = buildList {
            if (overlay.grid) add(getString(R.string.grid))
            if (preferences.getBoolean("previewHistogram", false)) add(getString(R.string.preview_histogram))
            if (levelMonitor.available && preferences.getBoolean("cameraLevel", false)) add(getString(R.string.camera_level))
        }
        val aidsSummary = if (activeAids.isEmpty()) getString(R.string.settings_aids_off) else activeAids.joinToString(" · ")

        panel.addView(AiUiStyle.sectionTitle(this, R.string.settings_section_capture))
        val captureRows = mutableListOf<() -> View>()
        captureRows += { AiUiStyle.actionRow(this, R.string.resolution, resolutionSummary) { dialog.dismiss(); chooseResolution() } }
        fun extensionRow(viewId: Int, label: Int, key: String, checked: Boolean): () -> View = {
            AiUiStyle.switchRow(this, viewId, label, checked) { value ->
                preferences.edit().putBoolean(key, value).apply()
                dialog.dismiss()
                changeFormat(daily)
            }
        }
        if (shootingMode in listOf(ShootingMode.PHOTO, ShootingMode.PORTRAIT) && VendorPhotoEffect.HDR in availableVendorEffects)
            captureRows += extensionRow(R.id.photo_hdr, R.string.photo_hdr, "photoHdr", photoHdr)
        if (shootingMode == ShootingMode.PORTRAIT && VendorPhotoEffect.BOKEH in availableVendorEffects)
            captureRows += extensionRow(R.id.portrait_bokeh, R.string.portrait_bokeh, "portraitBokeh", portraitBokeh)
        captureRows += { AiUiStyle.switchRow(this, R.id.settings_mirror_selfies, R.string.mirror_selfies, mirrorSelfies) { mirrorSelfies = it } }
        captureRows += { AiUiStyle.actionRow(this, R.string.capture_aids, aidsSummary) { dialog.dismiss(); showCaptureAids() } }
        panel.addView(AiUiStyle.card(this) { addCardRows(this, captureRows) })

        panel.addView(AiUiStyle.sectionTitle(this, R.string.settings_section_pro))
        val presetCount = presetStore.names().size
        val presetSummary = if (presetCount == 0) getString(R.string.professional_preset_empty) else getString(R.string.settings_preset_count, presetCount)
        panel.addView(AiUiStyle.card(this) {
            addCardRows(this, listOf(
                { AiUiStyle.actionRow(this, R.string.camera_controls,
                    if (professionalMode) getString(R.string.settings_mode_active) else null,
                    accentSummary = professionalMode) { dialog.dismiss(); inProfessionalMode { showCameraControls() } } },
                { AiUiStyle.actionRow(this, R.string.professional_presets, presetSummary) { dialog.dismiss(); inProfessionalMode(::showProfessionalPresets) } }
            ))
        })

        panel.addView(AiUiStyle.sectionTitle(this, R.string.settings_section_ai))
        val aiReady = guidance.ready()
        panel.addView(AiUiStyle.card(this) {
            addCardRows(this, listOf(
                { AiUiStyle.actionRow(this, R.string.assistant_connection,
                    getString(if (aiReady) R.string.settings_configured else R.string.settings_unconfigured),
                    accentSummary = !aiReady) {
                    dialog.dismiss()
                    settingsRequest.launch(Intent(this@CameraActivity, ApiSettingsActivity::class.java))
                } },
                { AiUiStyle.actionRow(this, R.string.ai_controls) { dialog.dismiss(); showAIControls() } }
            ))
        })

        val diagnosticsCard = AiUiStyle.card(this) {
            addCardRows(this, listOf(
                { AiUiStyle.switchRow(this@CameraActivity, R.id.performance_recording, R.string.performance_recording, metrics.enabled) { value ->
                    metrics.enable(value); restartMetricSampling()
                } },
                { AiUiStyle.actionRow(this@CameraActivity, R.string.performance_export) { performanceExport.launch("AICamera_性能记录.zip") } },
                { AiUiStyle.actionRow(this@CameraActivity, R.string.diagnostics) { exportDiagnostics() } }
            ))
        }.apply { visibility = View.GONE }
        val chevron = TextView(this).apply { text = "▸"; textSize = 11f; setTextColor(AiUiStyle.TEXT_MUTED) }
        val diagHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(10), dp(4), dp(4))
            isClickable = true
            addView(TextView(this@CameraActivity).apply {
                setText(R.string.settings_section_diagnostics); textSize = 11f; setTextColor(AiUiStyle.TEXT_MUTED)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(chevron)
            setOnClickListener {
                val expand = diagnosticsCard.visibility != View.VISIBLE
                diagnosticsCard.visibility = if (expand) View.VISIBLE else View.GONE
                chevron.text = if (expand) "▾" else "▸"
            }
        }
        panel.addView(diagHeader)
        panel.addView(diagnosticsCard)

        dialog=AlertDialog.Builder(this).setTitle(R.string.settings).setView(ScrollView(this).apply {
            isVerticalScrollBarEnabled=false; addView(panel)
        }).setPositiveButton(R.string.close,null).show()
        trackDialog(dialog);bottomPanel(dialog)
    }
    private fun inProfessionalMode(action: () -> Unit) {
        if (!cameraOpen) { toast(R.string.camera_connecting); return }
        if (busy() || restoring || applying || countdown.active()) { toast(R.string.parameter_busy); return }
        selectShootingMode(ShootingMode.PRO)
        if (!professionalMode) return
        pendingProAction = action
        updateControls()
    }
    private fun showProfessionalPresets() {
        val wrapper=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;setPadding(dp(14),dp(4),dp(14),dp(8)) }
        val listHost=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
        wrapper.addView(listHost)
        lateinit var dialog: AlertDialog
        fun summarize(value: ProfessionalSettings?): String {
            if (value == null) return getString(R.string.pro_auto)
            val parts = buildList {
                if (value.iso != null) add("ISO ${value.iso}")
                if (value.exposureNs != null) add(ProfessionalControls.shutter(value.exposureNs))
                if (value.focusDiopters != null) add(String.format(java.util.Locale.ROOT, "%.2f D", value.focusDiopters))
                if (value.whiteBalance != null) add("WB")
            }
            return if (parts.isEmpty()) getString(R.string.pro_auto) else parts.joinToString(" · ")
        }
        fun rebuildPresets() {
            listHost.removeAllViews()
            val names=presetStore.names()
            if (names.isEmpty()) {
                listHost.addView(AiUiStyle.card(this) {
                    addView(TextView(this@CameraActivity).apply {
                        setText(R.string.professional_preset_empty)
                        textSize=12f; setTextColor(AiUiStyle.TEXT_MUTED); gravity=android.view.Gravity.CENTER
                        setPadding(0, dp(16), 0, dp(16))
                    }, LinearLayout.LayoutParams(-1, -2))
                })
                return
            }
            listHost.addView(AiUiStyle.card(this) {
                names.forEachIndexed { index, name ->
                    if (index > 0) addView(AiUiStyle.hairline(this@CameraActivity, 0))
                    val preset = presetStore.load(name)
                    val row = LinearLayout(this@CameraActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        setPadding(dp(2), dp(6), dp(2), dp(6))
                    }
                    val info = LinearLayout(this@CameraActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        isClickable = true
                        setBackgroundResource(AiUiStyle.itemRipple(this@CameraActivity))
                        setPadding(0, dp(2), dp(8), dp(2))
                        addView(TextView(this@CameraActivity).apply {
                            text = name; textSize = 12.5f; setTextColor(AiUiStyle.TEXT_PRIMARY)
                        })
                        addView(TextView(this@CameraActivity).apply {
                            text = summarize(preset); textSize = 11f; setTextColor(AiUiStyle.TEXT_SECONDARY)
                        })
                        setOnClickListener {
                            if (preset != null) runCatching {
                                hardware.setManualExposure(preset.iso, preset.exposureNs)
                                hardware.setManualFocus(preset.focusDiopters)
                                hardware.setWhiteBalance(preset.whiteBalance)
                                hardware.setAfMode(preset.afMode)
                                hardware.setAntibanding(preset.antibanding)
                                hardware.setNoiseReduction(preset.noiseReduction)
                                hardware.setEdgeMode(preset.edgeMode)
                                updateReadout(); dialog.dismiss()
                            }.onFailure { toast(R.string.ai_apply_failed) }
                        }
                    }
                    val deleteBtn = Button(this@CameraActivity, null, 0, R.style.CameraButton).apply {
                        setText(R.string.settings_delete_short)
                        textSize = 11.5f; setTextColor(AiUiStyle.TEXT_DANGER)
                        minHeight = dp(34); minimumHeight = dp(34); setPadding(dp(8), 0, dp(4), 0)
                        setOnClickListener { presetStore.delete(name); rebuildPresets() }
                    }
                    row.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
                    row.addView(deleteBtn, LinearLayout.LayoutParams(-2, dp(34)))
                    addView(row, LinearLayout.LayoutParams(-1, -2))
                }
            })
        }
        rebuildPresets()
        dialog=AlertDialog.Builder(this).setTitle(R.string.professional_presets)
            .setView(ScrollView(this).apply { isVerticalScrollBarEnabled=false; addView(wrapper) })
            .setNegativeButton(R.string.close,null)
            .setPositiveButton(R.string.professional_preset_save,null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val input=EditText(this).apply {
                    setHint(R.string.professional_preset_name);setSingleLine()
                    AiUiStyle.run { applyCompactFieldStyle(this@CameraActivity) }
                }
                val box=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;setPadding(dp(16),dp(8),dp(16),dp(4));addView(input) }
                AlertDialog.Builder(this).setTitle(R.string.professional_preset_save).setView(box)
                    .setNegativeButton(R.string.close,null).setPositiveButton(R.string.save) { _,_ ->
                        val name=input.text.toString().trim().ifBlank { "预设 ${presetStore.names().size+1}" }
                        presetStore.save(name,hardware.professional)
                        rebuildPresets()
                    }.show().also { trackDialog(it); bottomPanel(it) }
            }
        }
        trackDialog(dialog);dialog.show();bottomPanel(dialog)
    }
    private fun showPhotographyIntent() {
        val panel=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;setPadding(dp(16),dp(8),dp(16),dp(8)) }
        val input=android.widget.EditText(this).apply {
            id=R.id.intent_text;setHint(R.string.intent_hint);setText(photographyRequest)
            minLines=2;maxLines=4;filters=arrayOf(android.text.InputFilter.LengthFilter(500));isSaveEnabled=false
            inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            AiUiStyle.run { applyCompactFieldStyle(this@CameraActivity) }
            gravity=android.view.Gravity.TOP or android.view.Gravity.START
        }
        val choices=LinearLayout(this).apply { setPadding(0,0,0,dp(8)) }
        val presets=listOf(Triple(R.string.intent_backlit,R.id.intent_backlit,"逆光人像，人物亮一点，背景不要过曝，颜色自然"),
            Triple(R.string.intent_natural,View.NO_ID,"自然暖色，保留真实肤色和人物外观"),
            Triple(R.string.intent_fullbody,View.NO_ID,"全身人像，构图自然，注意脚部与头顶留白"))
        for ((idx,entry) in presets.withIndex()) {
            val (label,id,value)=entry
            choices.addView(Button(this).apply {
                this.id=id;setText(label)
                AiUiStyle.run { applyPillStyle(this@CameraActivity, textSp=11.5f, heightDp=34) }
                setOnClickListener { input.setText(value) }
            },LinearLayout.LayoutParams(0,dp(34),1f).apply { if(idx>0) marginStart=dp(6) })
        }
        panel.addView(choices);panel.addView(input)
        fun apply(value: String,reset: Boolean=false) {
            intentStore.save(value);photographyRequest=value;assistantDraft=value;photographyHistory=emptyList();assistantTurns.clear()
            if (reset) { expression=ExpressionGoal.NEUTRAL;framing="自由";showExpression() }
            guidance.invalidate(intent=true)
            showCloudState(if(guidance.enabled()) R.string.ai_waiting else if(guidance.ready()) R.string.ai_off else R.string.ai_unconfigured)
        }
        val dialog=AlertDialog.Builder(this).setTitle(R.string.photography_intent).setView(panel)
            .setPositiveButton(R.string.intent_apply,null)
            .setNeutralButton(R.string.intent_clear,null).setNegativeButton(R.string.close,null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).id=R.id.intent_apply
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).id=R.id.intent_clear
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            runCatching { apply(input.text.toString().trim()) }.onSuccess { dialog.dismiss() }
                .onFailure { input.error=getString(R.string.intent_save_failed) }
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            runCatching { apply("",true) }.onSuccess { dialog.dismiss() }
                .onFailure { input.error=getString(R.string.intent_save_failed) }
        }
        trackDialog(dialog);bottomPanel(dialog)
    }
    private fun showAIControls() {
        val panel=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;setPadding(dp(16),dp(6),dp(16),dp(6)) }
        lateinit var dialog: AlertDialog
        fun sectionLabel(title: Int) {
            panel.addView(TextView(this).apply {
                setText(title);textSize=11f;setTextColor(AiUiStyle.TEXT_MUTED)
                setPadding(dp(2),dp(6),dp(2),dp(4))
            })
        }
        sectionLabel(R.string.ai_pref_expression)
        panel.addView(Button(this).apply {
            id=R.id.expression;setText(if (expression==ExpressionGoal.NEUTRAL) R.string.natural else R.string.smile)
            AiUiStyle.run { applyPillStyle(this@CameraActivity, textColor=AiUiStyle.ACCENT, textSp=12.5f, heightDp=38) }
            gravity=android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
            setOnClickListener { expression=if(expression==ExpressionGoal.NEUTRAL) ExpressionGoal.GENTLE_SMILE else ExpressionGoal.NEUTRAL
                guidance.invalidate(intent=true);showExpression() }
        },LinearLayout.LayoutParams(-1,dp(38)))
        sectionLabel(R.string.ai_pref_framing)
        val framingRow=LinearLayout(this)
        val framingValues=listOf(getString(R.string.framing_free),getString(R.string.framing_half),getString(R.string.framing_full))
        for ((idx,value) in framingValues.withIndex()) framingRow.addView(Button(this).apply {
            text=value;isSelected=framing==value
            AiUiStyle.run { applyPillStyle(this@CameraActivity,
                fill=if (isSelected) 0x26FFD348 else AiUiStyle.BG_FIELD,
                textColor=if (isSelected) AiUiStyle.ACCENT else AiUiStyle.TEXT_PRIMARY,
                stroke=if (isSelected) 0x66FFD348 else AiUiStyle.STROKE_SUBTLE,
                textSp=12f, heightDp=36) }
            setOnClickListener { framing=value;guidance.invalidate(intent=true)
                for (i in 0 until framingRow.childCount) (framingRow.getChildAt(i) as Button).apply {
                    val active=text.toString()==value;isSelected=active
                    AiUiStyle.run { applyPillStyle(this@CameraActivity,
                        fill=if (active) 0x26FFD348 else AiUiStyle.BG_FIELD,
                        textColor=if (active) AiUiStyle.ACCENT else AiUiStyle.TEXT_PRIMARY,
                        stroke=if (active) 0x66FFD348 else AiUiStyle.STROKE_SUBTLE,
                        textSp=12f, heightDp=36) }
                }
            }
        },LinearLayout.LayoutParams(0,dp(36),1f).apply { if(idx>0) marginStart=dp(6) })
        panel.addView(framingRow)
        panel.addView(AiUiStyle.hairline(this, 8))
        panel.addView(Button(this).apply {
            id=R.id.photography_intent;setText(R.string.photography_intent)
            AiUiStyle.run { applyPillStyle(this@CameraActivity, textSp=12.5f, heightDp=38) }
            gravity=android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
            setOnClickListener { dialog.dismiss();showPhotographyIntent() }
        },LinearLayout.LayoutParams(-1,dp(38)))
        panel.addView(Switch(this).apply {
            setText(R.string.ai_auto);isChecked=autoApply
            AiUiStyle.run { applyCompactSwitchStyle(this@CameraActivity) }
            setOnCheckedChangeListener { _,value -> autoApply=value }
        },LinearLayout.LayoutParams(-1,dp(44)).apply { topMargin=dp(4) })
        if (manualLocks.isNotEmpty()) panel.addView(Button(this).apply {
            setText(R.string.ai_resume_controls)
            AiUiStyle.run { applyPillStyle(this@CameraActivity, textColor=AiUiStyle.ACCENT, textSp=12f, heightDp=36) }
            setOnClickListener { manualLocks.clear();invalidateControls();guidance.refresh();isEnabled=false }
        },LinearLayout.LayoutParams(-1,dp(36)).apply { topMargin=dp(4) })
        dialog=AlertDialog.Builder(this).setTitle(R.string.ai_controls).setView(android.widget.ScrollView(this).apply { addView(panel) }).setPositiveButton(R.string.close,null).show()
        trackDialog(dialog);bottomPanel(dialog)
    }
    private fun showCameraControls(initialGroup: Int?=null,initialPage: Int?=null,singleLabel: Int?=null) {
        val active=camera ?: return
        val caps=capabilities() ?: return
        if (busy() || applying || countdown.active()) return
        // The full professional sheet owns its parameter choices; only a single-item sheet needs the quick row.
        hideQuickWheel()
        val panel=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(16),dp(8),dp(16),dp(8)) }
        lateinit var dialog: AlertDialog
        val adjustments=CameraParameterPanel(this,grouped=singleLabel==null,singleLabel=singleLabel)
        val localRefresh=mutableListOf<() -> Unit>()
        ProfessionalControls.add(this,adjustments,hardware,localRefresh) { undoState=null;invalidateControls() }
        val lensChoices=provider?.let { CameraLensCatalog.list(it,lens) }.orEmpty().sortedWith(compareBy(nullsLast()) { it.focalLengthMm })
        if (lensChoices.size>1) {
            val lensPanel=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
            fun semantic(index: Int,item: CameraLensCatalog.Lens)=when {
                item.focalLengthMm!=null && item.focalLengthMm<2.5f -> "UW"
                item.focalLengthMm!=null && item.focalLengthMm>5f -> "T"
                index==0 -> "W"
                else -> "L${index+1}"
            }
            val buttons=lensChoices.mapIndexed { index,item ->
                val name=semantic(index,item);val label=item.focalLengthMm?.let { "$name · ${String.format(java.util.Locale.ROOT,"%.0fmm",it)}" } ?: name
                Button(this).apply { text=label;textSize=13f;setOnClickListener { switchLens(lens,item.id) } }
            }
            val grid=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL;buttons.forEach { addView(it,LinearLayout.LayoutParams(0,dp(48),1f)) } }
            localRefresh.refreshWhenVisible(lensPanel) {
                val current=camera?.cameraInfo?.let { androidx.camera.camera2.interop.Camera2CameraInfo.from(it).cameraId } ?: selectedCameraId
                buttons.forEachIndexed { index,button -> button.isSelected=lensChoices[index].id==current;button.setTextColor(if(button.isSelected) Color.rgb(237,196,120) else Color.rgb(162,166,169));button.isEnabled=!hardware.settling }
            }
            lensPanel.addView(grid);adjustments.page(R.string.camera_lenses,lensPanel,View.NO_ID)
        }
        if(hardware.supportsOis) {
            val oisPanel=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
            var updating=false
            val toggle=Switch(this).apply {
                id=R.id.ois_enabled;setText(R.string.optical_stabilization)
                AiUiStyle.run { applyCompactSwitchStyle(this@CameraActivity) }
                setOnCheckedChangeListener { _,value -> if(!updating) {
                    invalidateControls();preferences.edit().putBoolean("opticalStabilization",value).apply();hardware.setOisEnabled(value)
                } }
            }
            val readback=TextView(this).apply { id=R.id.ois_readback;textSize=11.5f;setTextColor(AiUiStyle.TEXT_SECONDARY) }
            oisPanel.addView(toggle,LinearLayout.LayoutParams(-1,dp(42)));oisPanel.addView(readback)
            localRefresh.refreshWhenVisible(oisPanel) {
                updating=true;toggle.isChecked=hardware.oisRequested;toggle.isEnabled=!hardware.settling && hardware.supportsOis;updating=false
                val actual=when(hardware.frame.oisMode) {
                    android.hardware.camera2.CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON -> getString(R.string.enabled)
                    android.hardware.camera2.CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF -> getString(R.string.disabled)
                    else -> "—" }
                readback.textIfChanged(getString(if(hardware.supportsOis) R.string.pro_actual else R.string.ois_system_control,actual))
            }
            adjustments.page(R.string.optical_stabilization,oisPanel,R.id.pro_ois_tab)
        }
        val actualStep=active.cameraInfo.exposureState.exposureCompensationStep.toDouble()
        fun slider(label: Int,maximum: Int,current: () -> Int,enabled: Boolean=true,read: () -> String,
                   change: (Int,() -> Unit) -> Unit) {
            val page=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;setPadding(0,dp(8),0,dp(12)) }
            val value=TextView(this).apply { text=read();textSize=18f;setTextColor(Color.rgb(239,239,235));typeface=android.graphics.Typeface.MONOSPACE;gravity=android.view.Gravity.CENTER }
            page.addView(value,LinearLayout.LayoutParams(-1,dp(36)))
            val bar=SeekBar(this).apply {
                max=maximum;progress=current();isEnabled=enabled;contentDescription=getString(label)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar?,next: Int,user: Boolean) {
                        if (user) change(next) { if (!isDestroyed && active===camera) { value.text=read();updateReadout() } }
                    }
                    override fun onStartTrackingTouch(bar: SeekBar?) {}
                    override fun onStopTrackingTouch(bar: SeekBar?) {}
                })
            }
            localRefresh.refreshWhenVisible(page) { value.textIfChanged(read());if (!bar.isPressed) bar.progress=current();bar.isEnabled=enabled && (label!=R.string.exposure || !hardware.manualExposure) }
            page.addView(bar,LinearLayout.LayoutParams(-1,dp(48)))
            adjustments.page(label,page,if(label==R.string.exposure) R.id.pro_ev_tab else View.NO_ID)
        }
        fun actualEv()=String.format(java.util.Locale.ROOT,"%+.1f EV",active.cameraInfo.exposureState.exposureCompensationIndex*actualStep)
        slider(R.string.exposure,caps.maxExposureIndex-caps.minExposureIndex,
            { active.cameraInfo.exposureState.exposureCompensationIndex-caps.minExposureIndex },active.cameraInfo.exposureState.isExposureCompensationSupported,::actualEv) { value,done ->
            manualLocks.add(PhotoControl.EXPOSURE);invalidateControls()
            hardware.unlockForExposure {
                val future=active.cameraControl.setExposureCompensationIndex(value+caps.minExposureIndex)
                future.addListener({ done() },ContextCompat.getMainExecutor(this))
            }
        }
        val zoom=active.cameraInfo.zoomState.value!!
        if (zoom.maxZoomRatio>zoom.minZoomRatio) slider(R.string.zoom,1000,{ ((active.cameraInfo.zoomState.value?.linearZoom ?: zoom.linearZoom)*1000).toInt() },true,
            { String.format(java.util.Locale.ROOT,"%.2f×",active.cameraInfo.zoomState.value?.zoomRatio ?: zoom.zoomRatio) }) { value,done ->
            manualLocks.add(PhotoControl.ZOOM);invalidateControls()
            val future=active.cameraControl.setLinearZoom(value/1000f)
            future.addListener({ done() },ContextCompat.getMainExecutor(this))
        }
        val locks=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
        fun lockSwitch(label: Int,id: Int,supported: Boolean,current: () -> Boolean,change: (Boolean) -> Unit) {
            var updating=false
            val toggle=Switch(this).apply {
                this.id=id; setText(label); isEnabled=supported; isChecked=current()
                AiUiStyle.run { applyCompactSwitchStyle(this@CameraActivity) }
                setOnCheckedChangeListener { _,value -> if (!updating) { invalidateControls(); change(value) } }
            }
            localRefresh.refreshWhenVisible(locks) { updating=true; toggle.isChecked=current(); toggle.isEnabled=supported && !hardware.settling && when(id) {
                R.id.ae_lock -> !hardware.manualExposure;R.id.awb_lock -> hardware.professional.whiteBalance==null;R.id.af_lock -> hardware.professional.focusDiopters==null;else -> true };updating=false }
            locks.addView(toggle,LinearLayout.LayoutParams(-1,dp(42)))
        }
        lockSwitch(R.string.af_lock,R.id.af_lock,hardware.supportsAf,{hardware.afLocked}) { value ->
            hardware.focus(preview.meteringPointFactory.createPoint(preview.width/2f,preview.height/2f),value,alsoExposure=false)
        }
        lockSwitch(R.string.ae_lock,R.id.ae_lock,hardware.supportsAe,{hardware.aeLocked}) { hardware.setAe(it) }
        lockSwitch(R.string.awb_lock,R.id.awb_lock,hardware.supportsAwb,{hardware.awbLocked}) { hardware.setAwb(it) }
        val refresh={ localRefresh.forEach { it() } };lockRefresh+=refresh
        adjustments.onSelectionChanged=refresh
        adjustments.page(R.string.control_locks,locks,R.id.control_locks)
        var colorRecorded=false
        adjustments.page(R.string.color_controls,ColorControls.panel(this,color,localRefresh,{color}) { next ->
            if (!busy() && !applying) {
                if(!colorRecorded || undoState==null) { undoState=cameraState();colorRecorded=true }
                manualLocks.add(PhotoControl.COLOR);invalidateControls();color=next;colorProcessor.recipe=next;refreshUndoButtons()
            }
        },R.id.pro_color_tab)
        val quality=android.widget.RadioGroup(this)
        for(value in listOf(85,95,100)) quality.addView(android.widget.RadioButton(this).apply {
            text=getString(R.string.jpeg_quality_value,value);isChecked=daily.jpegQuality==value
            AiUiStyle.run { applyCompactRadioStyle() }
            setOnClickListener { if(value!=daily.jpegQuality) { dialog.dismiss();changeFormat(daily.copy(jpegQuality=value)) } }
        },android.widget.RadioGroup.LayoutParams(-1,dp(40)))
        adjustments.page(R.string.pro_jpeg_quality,quality,R.id.pro_quality_tab)
        adjustments.page(R.string.pro_composition,captureAidsPanel(),R.id.pro_composition_tab)
        panel.addView(adjustments)
        panel.addView(Button(this).apply {
            id=R.id.camera_undo;setText(R.string.camera_undo)
            AiUiStyle.run { applyPillStyle(this@CameraActivity, textColor=AiUiStyle.ACCENT, textSp=12f, heightDp=36) }
            isEnabled=undoState!=null || canUndoAiAdjustment;visibility=if (isEnabled) View.VISIBLE else View.GONE;setOnClickListener { restoreControls() }
        })
        val drawer=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
        val handle=TextView(this).apply {
            id=R.id.professional_drawer_handle;text="—";textSize=22f;gravity=android.view.Gravity.CENTER
            setTextColor(Color.rgb(164,166,169));contentDescription=getString(R.string.professional_drawer_hint)
        }
        if (singleLabel == null) drawer.addView(handle,LinearLayout.LayoutParams(-1,dp(32)))
        drawer.addView(android.widget.ScrollView(this).apply { addView(panel) },LinearLayout.LayoutParams(-1,0,1f))
        val content: View = if (singleLabel == null) drawer else panel
        dialog=AlertDialog.Builder(this).setTitle(singleLabel ?: R.string.camera_controls).setView(content)
            .setPositiveButton(R.string.close,null).show()
        initialGroup?.let { dialog.findViewById<View>(it)?.performClick() }
        initialPage?.let { dialog.findViewById<View>(it)?.performClick() }
        var downY=0f
        handle.setOnTouchListener { _,event ->
            when(event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downY=event.rawY;true }
                MotionEvent.ACTION_UP -> { if(event.rawY-downY>dp(56)) dialog.dismiss();true }
                else -> true
            }
        }
        refresh()
        val poll=object: Runnable { override fun run() { if(dialog.isShowing && !isDestroyed) { refresh();main.postDelayed(this,500) } } }
        main.post(poll)
        trackDialog(dialog) { lockRefresh-=refresh;main.removeCallbacks(poll) }
        bottomPanel(dialog)
        if (singleLabel == null && resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT) {
            dialog.window?.setLayout(-1,(resources.displayMetrics.heightPixels*.58f).toInt())
        }
    }
    private fun smoothColor(from: PhotoColor, target: PhotoColor): PhotoColor {
        fun blend(a: Double, b: Double) = a + (b-a).coerceIn(-.15, .15)
        return PhotoColor(blend(from.temperature, target.temperature), blend(from.tint, target.tint),
            blend(from.contrast, target.contrast), blend(from.saturation, target.saturation),
            blend(from.highlights, target.highlights), blend(from.shadows, target.shadows))
    }
    private fun restoreAiAdjustment() {
        if (!canUndoAiAdjustment || busy() || restoring || hardware.settling || countdown.active()) return
        val active = camera ?: return
        val caps = capabilities() ?: return
        val current = cameraState() ?: return
        val step = aiUndo.stillOwned(current) ?: run {
            aiAdjustmentSummary = null
            showCloudState(R.string.ai_adjustment_current)
            refreshUndoButtons()
            return
        }
        val available = step.fields - effectiveLocks()
        if (available.isEmpty()) return
        val previous = step.before
        val actions = PhotoActions(
            zoomRatio = previous.zoomRatio.takeIf { PhotoControl.ZOOM in available },
            exposureEv = (previous.exposureIndex * caps.exposureStep).takeIf { PhotoControl.EXPOSURE in available },
            color = previous.color.takeIf { PhotoControl.COLOR in available }
        )
        // Avoid immediately repeating the reverted change on a later continuous-guidance tick.
        if (guidance.continuous()) autoApply = false
        changeAiParameters(active, caps, actions, gradual = false, undoStep = step)
    }

    private fun restoreControls() {
        val previous = undoState ?: return restoreAiAdjustment()
        if (busy() || applying) return
        manualLocks.add(PhotoControl.COLOR)
        invalidateControls()
        color = previous.color
        colorProcessor.recipe = color
        undoState = null
        refreshUndoButtons()
        lockRefresh.toList().forEach { it() }
    }

    private fun refreshUndoButtons() {
        val enabled = (undoState != null || canUndoAiAdjustment) && !applying
        for (dialog in dialogs) dialog.findViewById<Button>(R.id.camera_undo)?.apply {
            isEnabled = enabled
            visibility = if (enabled) View.VISIBLE else View.GONE
        }
    }
    private fun effectiveLocks(): Set<PhotoControl> = manualLocks.toSet()+if (hardware.exposureProtected) setOf(PhotoControl.EXPOSURE) else emptySet()
    private fun fitViewfinder() {
        val parent=findViewById<View>(R.id.viewfinder)
        if (parent.width<=0 || parent.height<=0) return
        // Keep the input as wide as the camera when the keyboard leaves a short strip.
        // Only the display crop changes while typing. The bound capture format stays fixed.
        val (w,h) = if (composingWithKeyboard) parent.width to parent.height else
            PhotoViewfinderGeometry.fit(parent.width,parent.height,daily.aspect,resources.configuration.orientation==Configuration.ORIENTATION_LANDSCAPE)
        val bounds=findViewById<View>(R.id.preview_bounds)
        if (bounds.width!=w || bounds.height!=h) bounds.layoutParams=FrameLayout.LayoutParams(w,h,android.view.Gravity.CENTER)
    }
    private fun bindAfterLayout(force: Boolean=false) {
        if (isDestroyed || isFinishing) return
        if (force) preparePreviewBinding()
        val generation=previewGeneration
        findViewById<View>(R.id.viewfinder).doOnLayout {
            if (generation!=previewGeneration || isDestroyed) return@doOnLayout
            fitViewfinder()
            findViewById<View>(R.id.preview_bounds).doOnLayout {
                preview.post { if (!isDestroyed && generation==previewGeneration) startCamera(force) }
            }
        }
    }
    private fun persistDaily() {
        preferences.edit().putString("daily",OpenAiPhotography.json.encodeToString(DailyPhotoSettings.serializer(),daily)).apply()
        if (camera!=null) updateReadout()
    }
    private fun changeFormat(next: DailyPhotoSettings) {
        if (busy() || applying) return
        cancelCountdown(); restoredZoom=camera?.cameraInfo?.zoomState?.value?.zoomRatio
        restoredExposure=camera?.cameraInfo?.exposureState?.exposureCompensationIndex
        daily=next; persistDaily(); guidance.invalidate(camera=true); currentAdvice=null
        contextVersion=contextVersion.copy(transformRevision=contextVersion.transformRevision+1); coordinator.reconfigure(contextVersion)
        bindAfterLayout(force=true)
    }
    private fun chooseResolution() {
        val sizes=hardware.jpegSizes()
        val choices=sizes.filter { it.width.toLong()*it.height>=300_000 }.ifEmpty { sizes }
            .distinctBy { PhotoViewfinderGeometry.fit(it.width,it.height,daily.aspect,true) }
        val entries=listOf(null to getString(R.string.resolution_auto))+choices.map {
            val (w,h)=PhotoViewfinderGeometry.fit(it.width,it.height,daily.aspect,true)
            it to getString(R.string.resolution_value,w,h)
        }
        lateinit var dialog: AlertDialog
        val wrapper=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;setPadding(dp(14),dp(4),dp(14),dp(8)) }
        wrapper.addView(AiUiStyle.card(this) {
            entries.forEachIndexed { index, (size, label) ->
                if (index>0) addView(AiUiStyle.hairline(this@CameraActivity, 0))
                val selected=daily.width==size?.width && daily.height==size?.height
                val row=LinearLayout(this@CameraActivity).apply {
                    orientation=LinearLayout.HORIZONTAL
                    gravity=android.view.Gravity.CENTER_VERTICAL
                    minHeight=dp(42)
                    setBackgroundResource(AiUiStyle.itemRipple(this@CameraActivity))
                    setPadding(dp(4),dp(6),dp(4),dp(6))
                    isClickable=true
                    addView(TextView(this@CameraActivity).apply {
                        text=label
                        textSize=12.5f
                        setTextColor(if (selected) AiUiStyle.ACCENT else AiUiStyle.TEXT_PRIMARY)
                    },LinearLayout.LayoutParams(0,-2,1f))
                    if (selected) addView(TextView(this@CameraActivity).apply {
                        text="✓"; textSize=12.5f; setTextColor(AiUiStyle.ACCENT)
                    })
                    setOnClickListener { dialog.dismiss();changeFormat(daily.copy(width=size?.width,height=size?.height)) }
                }
                addView(row,LinearLayout.LayoutParams(-1,-2))
            }
        })
        dialog=AlertDialog.Builder(this).setTitle(R.string.resolution)
            .setView(ScrollView(this).apply { isVerticalScrollBarEnabled=false; addView(wrapper) })
            .setNegativeButton(R.string.close,null).show()
        trackDialog(dialog);bottomPanel(dialog)
    }
    private fun restoreParameters(active: Camera,revision: Long) {
        val zoom=restoredZoom ?: if (shootingMode == ShootingMode.PORTRAIT) defaultModeZoom() else null; val ev=restoredExposure
        restoredZoom=null; restoredExposure=null
        val futures=mutableListOf<com.google.common.util.concurrent.ListenableFuture<*>>()
        if (zoom!=null) active.cameraInfo.zoomState.value?.let { futures+=active.cameraControl.setZoomRatio(zoom.coerceIn(it.minZoomRatio,it.maxZoomRatio)) }
        val exposure=active.cameraInfo.exposureState
        if (ev!=null && exposure.isExposureCompensationSupported && !hardware.manualExposure) futures+=active.cameraControl.setExposureCompensationIndex(ev.coerceIn(exposure.exposureCompensationRange.lower,exposure.exposureCompensationRange.upper))
        restoring=futures.isNotEmpty()
        var remaining=futures.size
        for (future in futures) future.addListener({
            remaining--
            if (!isDestroyed && revision==bindingRevision && runCatching { future.get() }.isFailure) toast(R.string.ai_apply_failed)
            if (remaining==0 && !isDestroyed && revision==bindingRevision) { restoring=false; updateReadout(); updateControls(); maybeProbeCapabilities() }
        },ContextCompat.getMainExecutor(this))
    }
    private fun setDirectZoom(value: Double) {
        val active=camera ?: return
        if (!cameraOpen || busy() || applying || restoring || countdown.active()) return
        val zoom = active.cameraInfo.zoomState.value ?: return
        manualLocks.add(PhotoControl.ZOOM)
        invalidateControls()
        active.cameraControl.setZoomRatio(value.toFloat().coerceIn(zoom.minZoomRatio, zoom.maxZoomRatio))
    }
    private fun setDirectExposure(index: Int) {
        val active=camera ?: return
        if (!cameraOpen || busy() || applying || restoring || countdown.active()) return
        if (hardware.manualExposure) return
        if (active.cameraInfo.exposureState.exposureCompensationIndex==index && !hardware.exposureProtected) return
        val revision=bindingRevision
        manualLocks.add(PhotoControl.EXPOSURE);invalidateControls()
        hardware.unlockForExposure {
            if (active === camera && revision==bindingRevision) {
                val future=active.cameraControl.setExposureCompensationIndex(index)
                future.addListener({ if (!isDestroyed && active === camera && revision==bindingRevision) updateReadout() },ContextCompat.getMainExecutor(this))
            }
        }
    }
    private fun updateReadout() {
        val info = camera?.cameraInfo ?: return
        val zoom = info.zoomState.value ?: return
        val exposure = info.exposureState
        val step = if (exposure.isExposureCompensationSupported && !hardware.manualExposure)
            exposure.exposureCompensationStep.toDouble() else 0.0
        val ev = exposure.exposureCompensationIndex * step
        zoomWheel.state(zoom.minZoomRatio.toDouble(), zoom.maxZoomRatio.toDouble(), zoom.zoomRatio.toDouble())
        overlay.exposureEv = ev
        overlay.exposureAvailable = step > 0
        zoomWheel.visibility = if (zoom.maxZoomRatio > zoom.minZoomRatio) View.VISIBLE else View.GONE
        val readout = if (hardware.manualExposure) {
            getString(R.string.camera_sensor_values,hardware.frame.iso?.toString() ?: "—",ProfessionalControls.shutter(hardware.frame.exposureNs))+
                if(daily.timerSeconds>0) " · ${daily.timerSeconds}s" else ""
        } else if (daily.timerSeconds==0) getString(R.string.camera_values,zoom.zoomRatio,ev)
            else getString(R.string.camera_values_timer,zoom.zoomRatio,ev,daily.timerSeconds)
        findViewById<TextView>(R.id.camera_readout).apply {
            textIfChanged(readout)
            visibility = if (daily.timerSeconds > 0 || !professionalMode && exposure.exposureCompensationIndex != 0)
                View.VISIBLE else View.GONE
        }
        if (!professionalMode) return
        inlineWheel?.refresh()
        findViewById<Button>(R.id.quick_ev)?.textIfChanged(if(hardware.manualExposure) "M\nEV" else String.format(java.util.Locale.ROOT,"%+.1f\nEV",ev))
        findViewById<Button>(R.id.quick_iso)?.textIfChanged("${hardware.frame.iso ?: if(hardware.manualExposure) "—" else "A"}\nISO")
        findViewById<Button>(R.id.quick_wb)?.textIfChanged(when(hardware.frame.awbMode) {
            android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT -> "日光\nWB"
            android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT -> "阴天\nWB"
            else -> "AUTO\nWB"
        })
        val focus=hardware.frame.focusDiopters
        val focusLabel=if(hardware.supportsManualFocus) "F" else "AF"
        findViewById<Button>(R.id.quick_focus)?.textIfChanged(if(hardware.supportsManualFocus && hardware.professional.focusDiopters!=null && focus!=null)
            "${String.format(java.util.Locale.ROOT,"%.2f",focus)}\n$focusLabel" else "AUTO\n$focusLabel")
        val shutter=hardware.frame.exposureNs?.let(ProfessionalControls::shutter) ?: if(hardware.manualExposure) "—" else "AUTO"
        findViewById<Button>(R.id.quick_shutter)?.textIfChanged("$shutter\nS")
    }
    private fun updateLockStatus() {
        val labels=buildList { if (hardware.afLocked) add(getString(R.string.af_lock)); if (hardware.aeLocked) add(getString(R.string.ae_lock)); if (hardware.awbLocked) add(getString(R.string.awb_lock)) }
        findViewById<TextView>(R.id.lock_status).apply { text=labels.joinToString(" · "); visibility=if (labels.isEmpty()) View.GONE else View.VISIBLE }
    }
    private fun trackDialog(dialog: AlertDialog,pauseAnalysis: Boolean=true,dismissed: () -> Unit={}) {
        cancelQueuedShutter()
        dialogs+=dialog
        if(pauseAnalysis) { controlPanels++;guidance.suspend(true) }
        dialog.setOnDismissListener {
            dialogs-=dialog;if(pauseAnalysis) controlPanels--
            dismissed();refreshUndoButtons()
            if(pauseAnalysis && controlPanels==0 && !isDestroyed) guidance.suspend(photos.busy || countdown.active())
        }
    }
    private fun requestShutter() {
        if (countdown.active()) { cancelCountdown(); return }
        if (queuedShutterId != null || !canAcceptShutter() || dialogs.isNotEmpty() || quickMenu != null) return
        assistant?.dismiss()
        if (daily.timerSeconds==0) { captureAfterFocus(); return }
        val token=countdown.start(daily.timerSeconds,SystemClock.elapsedRealtime())
        guidance.suspend(true); currentAdvice=null
        val tick=object : Runnable {
            override fun run() {
                val remaining=countdown.remaining(token,SystemClock.elapsedRealtime()) ?: return
                val label=findViewById<TextView>(R.id.countdown)
                if (remaining==0 && countdown.consume(token,SystemClock.elapsedRealtime())) {
                    label.visibility=View.GONE; countdownTick=null
                    captureAfterFocus(); updateControls()
                } else {
                    label.visibility=View.VISIBLE
                    if (label.text.toString()!=remaining.toString()) label.text=remaining.toString()
                    main.postDelayed(this,100)
                }
            }
        }
        countdownTick=tick; main.post(tick); updateControls()
    }
    private fun cancelCountdown() {
        countdown.cancel(); countdownTick?.let(main::removeCallbacks); countdownTick=null
        findViewById<TextView>(R.id.countdown)?.visibility=View.GONE
        if (::guidance.isInitialized) guidance.suspend(controlPanels>0 || photos.busy)
        if (::coordinator.isInitialized) updateControls()
    }
    override fun onKeyDown(keyCode: Int,event: KeyEvent): Boolean {
        if (keyCode==KeyEvent.KEYCODE_VOLUME_UP || keyCode==KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.repeatCount==0) requestShutter()
            return true
        }
        return super.onKeyDown(keyCode,event)
    }
    override fun onKeyUp(keyCode: Int,event: KeyEvent): Boolean {
        if (keyCode==KeyEvent.KEYCODE_VOLUME_UP || keyCode==KeyEvent.KEYCODE_VOLUME_DOWN) return true
        return super.onKeyUp(keyCode,event)
    }
    private fun maybeProbeCapabilities() {
        if (cameraOpen && !hardware.settling && !restoring && preview.previewStreamState.value==PreviewView.StreamState.STREAMING && reportedRevision!=bindingRevision) {
            reportedRevision=bindingRevision; exportDiagnostics(false)
        }
    }
    private fun exportDiagnostics(share: Boolean=true) {
        val selected=JSONObject().put("aspect",daily.aspect.name).put("cameraId",hardware.info?.cameraId ?: JSONObject.NULL)
            .put("shootingMode", shootingMode.name).put("captureMode", capture?.captureMode ?: JSONObject.NULL)
            .put("vendorDiscoveryReady", extensions.ready)
            .put("vendorExtensions", org.json.JSONArray(availableVendorEffects.map { it.name }))
            .put("activeVendorExtension", boundExtension?.effect?.name ?: JSONObject.NULL)
            .put("hdrRequested", photoHdr).put("bokehRequested", portraitBokeh)
            .put("bindingRevision",bindingRevision).put("openedAfterMs",openedAfterMs ?: JSONObject.NULL)
            .put("streamedAfterMs",streamedAfterMs ?: JSONObject.NULL)
            .put("requestedBufferWidth",daily.width ?: JSONObject.NULL).put("requestedBufferHeight",daily.height ?: JSONObject.NULL)
        capture?.resolutionInfo?.let { selected.put("jpegBufferWidth",it.resolution.width).put("jpegBufferHeight",it.resolution.height)
            .put("cropWidth",it.cropRect.width()).put("cropHeight",it.cropRect.height()).put("rotationDegrees",it.rotationDegrees) }
        livePreview?.resolutionInfo?.let { selected.put("previewBufferWidth",it.resolution.width).put("previewBufferHeight",it.resolution.height) }
        val state=cameraState(); if (state!=null) selected.put("zoomRatio",state.zoomRatio).put("exposureIndex",state.exposureIndex)
        val frame=hardware.frame
        selected.put("sceneMode", frame.sceneMode ?: JSONObject.NULL).put("controlMode", frame.controlMode ?: JSONObject.NULL)
            .put("sceneApplied", hardware.sceneApplied).put("nightNoiseReductionApplied", hardware.nightNoiseReductionApplied)
        selected.put("hardwareFaceDetectionMode", hardware.faces.reportedMode)
            .put("visibleFaceCount", hardware.faces.visibleCount)
            .put("faceAfRegionApplied", hardware.faces.afRegionApplied).put("faceAeRegionApplied", hardware.faces.aeRegionApplied)
        selected.put("readbackOisMode",frame.oisMode ?: JSONObject.NULL)
        selected.put("readbackAeLock",frame.aeLock).put("readbackAwbLock",frame.awbLock).put("readbackAfLock",frame.afLock)
            .put("sensorExposureNs",frame.exposureNs ?: JSONObject.NULL).put("sensorIso",frame.iso ?: JSONObject.NULL)
        if (thumbnailExecutor.isShutdown) return
        thumbnailExecutor.execute {
            val result=runCatching { CameraDiagnostics.write(applicationContext,selected) }
            runOnUiThread { if (!isDestroyed) {
                if (share) {
                    if (result.isSuccess) runCatching { reportExport.launch("AICamera_相机报告.json") }.onFailure { toast(R.string.report_failed) }
                    else toast(R.string.report_failed)
                }
            } }
        }
    }
    private fun updateControls() {
        if (isDestroyed) return
        syncMotionPreview()
        val taking = busy() || countdown.active()
        shutter.isEnabled = countdown.active() || (queuedShutterId == null && canAcceptShutter())
        shutter.alpha = if (shutter.isEnabled) 1f else .35f
        shutter.setContentDescription(getString(if (countdown.active()) R.string.timer_cancel else if (taking || queuedShutterId != null) R.string.capturing else R.string.capture))
        flip.isEnabled = cameraOpen && !taking && !applying && runCatching {
            provider?.hasCamera(CameraSelector.Builder().requireLensFacing(
                if (lens == CameraSelector.LENS_FACING_BACK) CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK).build()) == true
        }.getOrDefault(false)
        flash.isEnabled = cameraOpen && !taking && !applying && shootingMode != ShootingMode.NIGHT && !hardware.manualExposure && camera?.cameraInfo?.hasFlashUnit() == true
        flip.alpha = if (flip.isEnabled) 1f else .35f
        flash.alpha = if (flash.isEnabled) 1f else .35f
        flash.textIfChanged(getString(when (effectiveFlashMode()) {
            ImageCapture.FLASH_MODE_ON -> R.string.flash_on
            ImageCapture.FLASH_MODE_AUTO -> R.string.flash_auto
            else -> R.string.flash_off
        }))
        val nextFlashIcon=when (effectiveFlashMode()) {
            ImageCapture.FLASH_MODE_AUTO -> R.drawable.ic_flash_auto
            ImageCapture.FLASH_MODE_ON -> R.drawable.ic_flash
            else -> R.drawable.ic_flash_off
        }
        if(flashIcon!=nextFlashIcon) { flashIcon=nextFlashIcon;flash.setCompoundDrawablesRelativeWithIntrinsicBounds(nextFlashIcon,0,0,0) }
        flash.contentDescription=flash.text
        flash.isSelected=effectiveFlashMode()!=ImageCapture.FLASH_MODE_OFF
        val ready = cameraOpen && !taking && !applying && !restoring
        modeStrip.setCaptureModesEnabled(ready)
        if (ready && professionalMode && !hardware.settling) {
            pendingProAction?.let { action ->
                pendingProAction = null
                main.post { if (!isFinishing && !isDestroyed && professionalMode && cameraOpen && dialogs.isEmpty()) action() }
            }
        }
        findViewById<Button>(R.id.ai_toggle).isEnabled = !taking && !applying
        findViewById<Button>(R.id.api_settings).isEnabled = !taking && !applying
        gallery.isEnabled = !taking && !applying
        zoomWheel.isEnabled=cameraOpen && !taking && !applying && !restoring
        updateCloudButtons()
    }

    private fun loadLastThumbnail() {
        val uri = preferences.getString("lastPhoto", null)?.let(Uri::parse) ?: return
        if (thumbnailExecutor.isShutdown) return
        thumbnailExecutor.execute {
            val bitmap = runCatching { contentResolver.loadThumbnail(uri, Size(dp(56), dp(56)), null) }.getOrNull()
            runOnUiThread {
                if (!isDestroyed && bitmap != null) {
                    gallery.scaleType = ImageView.ScaleType.CENTER_CROP
                    gallery.setPadding(0,0,0,0)
                    gallery.setImageBitmap(bitmap)
                }
            }
        }
    }
    private fun openLastPhoto() {
        if (busy() || applying) return
        startActivity(Intent(this, PhotoEditorActivity::class.java))
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("shootingMode", shootingMode.name)
        outState.putBundle("professional",hardware.professional.bundle())
        outState.putString("daily",OpenAiPhotography.json.encodeToString(DailyPhotoSettings.serializer(),daily))
        outState.putString("framing",framing)
        outState.putBoolean("autoApply",autoApply)
        outState.putBoolean("aiResume",guidance.continuous() || resumeAi)
        camera?.cameraInfo?.zoomState?.value?.let { outState.putFloat("zoom",it.zoomRatio) }
        camera?.cameraInfo?.exposureState?.let { outState.putInt("exposure",it.exposureCompensationIndex) }
        outState.putStringArrayList("manualLocks",ArrayList(manualLocks.map { it.name }))
        outState.putString("color", OpenAiPhotography.json.encodeToString(PhotoColor.serializer(), color))
        outState.putBoolean("smile", expression == ExpressionGoal.GENTLE_SMILE)
        outState.putInt("lens", lens)
        outState.putString("selectedCameraId",selectedCameraId)
        outState.putBoolean("grid", overlay.grid)
        super.onSaveInstanceState(outState)
    }
    override fun onDestroy() {
        cancelQueuedShutter()
        assistant?.dismiss()
        main.removeCallbacks(expireFeedback)
        quickMenu?.dismiss()
        aidsActive=false;levelMonitor.stop()
        syncMotionPreview()
        metricSample?.close();metricSample=null
        cancelCountdown()
        for (dialog in dialogs.toList()) { dialog.setOnDismissListener(null); dialog.dismiss() }
        dialogs.clear(); lockRefresh.clear()
        hardware.close()
        guidance.close()
        provider?.unbindAll()
        colorProcessor.close()
        thumbnailExecutor.shutdown()
        super.onDestroy()
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun toast(message: Int) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}
