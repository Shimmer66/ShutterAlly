package dev.aicamera.app

import android.hardware.camera2.*
import android.graphics.ImageFormat
import android.os.Handler
import android.os.Looper
import android.util.Size
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.*
import androidx.core.content.ContextCompat
import android.content.Context
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Public Camera2 interop for the pinned CameraX 1.5.3. Results, rather than requested flags, drive lock labels. */
@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
class CameraHardwareControls(context: Context, private val changed: () -> Unit) {
    private val main=Handler(Looper.getMainLooper())
    private val executor=ContextCompat.getMainExecutor(context)
    private val cameraManager=context.getSystemService(CameraManager::class.java)
    private var active: Camera?=null
    private var vendorManaged = false
    @Volatile private var generation=0L
    private var operation=0L
    private var tapFocusOperation = -1L
    internal val tapFocusPending get() = settling && operation == tapFocusOperation
    private var desiredAe=false
    private var desiredAwb=false
    private var desiredAf=false
    private var meteringAf=false
    internal val faces = FaceMetering()
    internal var onFaceSample: ((FaceMetering.Sample) -> Unit)? = null
    var oisRequested=true;private set
    private var oisOverrideRejected=false
    @Volatile var professional=ProfessionalSettings();private set
    @Volatile private var shootingMode = ShootingMode.PHOTO
    private var scenePolicy = CameraScenePolicy()
    private var treatments = scenePolicy.treatments(shootingMode)
    private val treatment get() = treatments.first()
    val manualExposure get()=shootingMode == ShootingMode.PRO && professional.iso!=null
    private var reported=Frame()
    @Volatile private var motionExposure: MotionExposure? = null
    val motionExposureActive get() = motionExposure != null
    @Volatile var settling=false; private set
    var lastFailed=false; private set
    data class Frame(val aeLock: Boolean=false,val awbLock: Boolean=false,val afLock: Boolean=false,
        val aeState: Int?=null,
        val exposureNs: Long?=null,val iso: Int?=null,val sensorTimestampNs: Long?=null,
        val aeMode: Int?=null,val awbMode: Int?=null,val focusDiopters: Float?=null,val afMode: Int?=null,val oisMode: Int?=null,
        val antibanding: Int?=null,val noiseReduction: Int?=null,val edgeMode: Int?=null,
        val controlMode: Int?=null,val sceneMode: Int?=null, val observedAtMs: Long=0L) {
        internal val aeConverged get() = aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
            aeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED
        internal fun needsRefresh(now: Long, immediate: Boolean) =
            immediate || observedAtMs == 0L || now - observedAtMs >= 100
    }
    @Volatile var frame=Frame(); private set
    internal fun meteredFrame(): Frame? = frame.takeIf { reading ->
        !vendorManaged && !manualExposure && reading.aeMode != null && reading.aeMode != CaptureResult.CONTROL_AE_MODE_OFF &&
            (reading.aeConverged || reading.aeState == CaptureResult.CONTROL_AE_STATE_LOCKED) &&
            android.os.SystemClock.elapsedRealtime() - reading.observedAtMs in 0L..500L
    }
    val sceneApplied: Boolean get() {
        val expected = treatment.sceneMode ?: return false
        val result = frame
        return result.controlMode == CaptureResult.CONTROL_MODE_USE_SCENE_MODE && result.sceneMode == expected
    }
    val nightNoiseReductionApplied get() = treatment == SceneTreatment.HIGH_QUALITY_NOISE_REDUCTION &&
        frame.noiseReduction == CaptureResult.NOISE_REDUCTION_MODE_HIGH_QUALITY
    val aeLocked get()=frame.aeLock
    val awbLocked get()=frame.awbLock
    val afLocked get()=frame.afLock
    val exposureProtected get()=manualExposure || desiredAe || aeLocked
    private var cameraInfo: Camera2CameraInfo?=null
    val info get()=cameraInfo
    val supportsAe get()=!vendorManaged && info?.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE)==true
    val supportsAwb get()=!vendorManaged && info?.getCameraCharacteristic(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE)==true
    val supportsAf get()=info?.getCameraCharacteristic(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.contains(CaptureRequest.CONTROL_AF_MODE_AUTO)==true
    val isoRange get()=info?.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
    val exposureRange get()=info?.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
    val supportsManualExposure get()=info?.getCameraCharacteristic(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
        ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)==true && isoRange!=null && exposureRange!=null &&
        info?.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)?.contains(CaptureRequest.CONTROL_AE_MODE_OFF)==true
    val maxFocusDiopters get()=info?.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    val calibratedFocus get()=info?.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION)
        ?.let { it!=CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED }==true
    val supportsManualFocus get()=maxFocusDiopters>0 && info?.getCameraCharacteristic(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        ?.contains(CaptureRequest.CONTROL_AF_MODE_OFF)==true
    val whiteBalanceModes get()=info?.getCameraCharacteristic(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.toList().orEmpty()
    val photoAfModes get()=info?.getCameraCharacteristic(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toList().orEmpty()
        .filter { it in listOf(CaptureRequest.CONTROL_AF_MODE_AUTO,CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,CaptureRequest.CONTROL_AF_MODE_MACRO) }
    val antibandingModes get()=info?.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES)?.toList().orEmpty()
    val noiseReductionModes get()=info?.getCameraCharacteristic(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.toList().orEmpty()
    val edgeModes get()=info?.getCameraCharacteristic(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)?.toList().orEmpty()
    fun setAfMode(mode: Int?) {
        require(mode==null || mode in photoAfModes)
        desiredAf=false;meteringAf=false;active?.cameraControl?.cancelFocusAndMetering()
        updateProfessional(professional.copy(afMode=mode,focusDiopters=null))
    }
    fun setAntibanding(mode: Int?) {
        require(mode==null || !manualExposure && mode in antibandingModes)
        updateProfessional(professional.copy(antibanding=mode))
    }
    fun setNoiseReduction(mode: Int?) {
        require(mode==null || mode in noiseReductionModes)
        updateProfessional(professional.copy(noiseReduction=mode))
    }
    fun setEdgeMode(mode: Int?) {
        require(mode==null || mode in edgeModes)
        updateProfessional(professional.copy(edgeMode=mode))
    }
    val supportsOis get()=!vendorManaged && !oisOverrideRejected && info?.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        ?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)==true
    fun setOisEnabled(value: Boolean) {
        val before=oisRequested;oisRequested=value
        if(active!=null && supportsOis) applyLocks(failed={
            oisRequested=before
            active?.let { Camera2CameraControl.from(it.cameraControl).setCaptureRequestOptions(lockOptions()) }
        })
    }
    fun restoreProfessional(value: ProfessionalSettings) { check(active==null);professional=value }
    fun resetProfessional() { professional=ProfessionalSettings() }
    internal fun setShootingScene(mode: ShootingMode) {
        if (mode == shootingMode) return
        shootingMode = mode
        faces.setMode(mode)
        treatments = scenePolicy.treatments(mode)
        desiredAe = false
        desiredAwb = false
        desiredAf = false
        meteringAf = false
        active?.cameraControl?.cancelFocusAndMetering()
        applyLocks()
    }
    fun setManualExposure(iso: Int?,ns: Long?) {
        require((iso==null)==(ns==null))
        require(iso==null || supportsManualExposure && isoRange!!.contains(iso) && exposureRange!!.contains(ns!!))
        desiredAe=false
        updateProfessional(professional.copy(iso=iso,exposureNs=ns))
    }
    fun setManualFocus(diopters: Float?) {
        require(diopters==null || supportsManualFocus && diopters.isFinite() && diopters in 0f..maxFocusDiopters)
        desiredAf=false;meteringAf=false;active?.cameraControl?.cancelFocusAndMetering()
        updateProfessional(professional.copy(focusDiopters=diopters))
    }
    fun setWhiteBalance(mode: Int?) {
        require(mode==null || mode in whiteBalanceModes && mode!=CaptureRequest.CONTROL_AWB_MODE_OFF)
        desiredAwb=false;updateProfessional(professional.copy(whiteBalance=mode))
    }
    private fun updateProfessional(next: ProfessionalSettings) {
        val before=professional;professional=next
        applyLocks(failed={ professional=before;active?.let { Camera2CameraControl.from(it.cameraControl).setCaptureRequestOptions(lockOptions()) } })
    }
    @Synchronized fun beginBinding(): Long {
        motionExposure = null
        generation++; operation++; active=null; faces.disable(); frame=Frame(); reported=frame;oisOverrideRejected=false
        vendorManaged = false
        scenePolicy = CameraScenePolicy()
        treatments = scenePolicy.treatments(shootingMode)
        cameraInfo=null; desiredAe=false; desiredAwb=false; desiredAf=false;meteringAf=false; settling=false; lastFailed=false
        return generation
    }
    fun attach(camera: Camera, revision: Long, vendorExtension: Boolean = false) {
        if (revision==generation) {
            active=camera; cameraInfo=Camera2CameraInfo.from(camera.cameraInfo)
            val characteristics = runCatching { cameraManager.getCameraCharacteristics(checkNotNull(cameraInfo).cameraId) }.getOrNull()
            vendorManaged = vendorExtension
            faces.configure(characteristics, shootingMode, !vendorExtension)
            if (vendorExtension) {
                // The OEM capture pipeline owns its sensor and processing requests.
                treatments = listOf(SceneTreatment.AUTOMATIC)
                return
            }
            scenePolicy = characteristics?.let(CameraScenePolicy::from) ?: CameraScenePolicy()
            treatments = scenePolicy.treatments(shootingMode)
            professional=professional.copy(
                iso=professional.iso?.takeIf { supportsManualExposure && isoRange!!.contains(it) && exposureRange!!.contains(professional.exposureNs!!) },
                exposureNs=professional.exposureNs?.takeIf { supportsManualExposure && exposureRange!!.contains(it) && isoRange!!.contains(professional.iso!!) },
                focusDiopters=professional.focusDiopters?.takeIf { supportsManualFocus && it in 0f..maxFocusDiopters },
                whiteBalance=professional.whiteBalance?.takeIf { it in whiteBalanceModes && it!=CaptureRequest.CONTROL_AWB_MODE_OFF },
                afMode=professional.afMode?.takeIf { it in photoAfModes },
                antibanding=professional.antibanding?.takeIf { it in antibandingModes },
                noiseReduction=professional.noiseReduction?.takeIf { it in noiseReductionModes },
                edgeMode=professional.edgeMode?.takeIf { it in edgeModes })
            // Submitting the empty profile also clears overrides left on a reused CameraControl.
            applyLocks()
        }
    }
    fun callback(revision: Long)=object : CameraCaptureSession.CaptureCallback() {
        private val faceSamplePending = AtomicBoolean()
        private var lastFaceSampleMs = 0L

        override fun onCaptureCompleted(session: CameraCaptureSession,request: CaptureRequest,result: TotalCaptureResult) {
            if (revision!=generation) return
            val now = android.os.SystemClock.elapsedRealtime()
            if (faces.enabled && now - lastFaceSampleMs >= 220 && faceSamplePending.compareAndSet(false, true)) {
                lastFaceSampleMs = now
                val sample = faces.sample(result, now)
                main.post {
                    faceSamplePending.set(false)
                    if (revision == generation && faces.enabled) onFaceSample?.invoke(sample)
                }
            }
            // Ordinary preview needs a recent AE reading; pending controls need each sensor result.
            if (!frame.needsRefresh(now, settling || motionExposureActive || shootingMode == ShootingMode.PRO)) return
            val af=result.get(CaptureResult.CONTROL_AF_STATE)
            val next=Frame(result.get(CaptureResult.CONTROL_AE_LOCK)==true,result.get(CaptureResult.CONTROL_AWB_LOCK)==true,
                af==CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED,
                result.get(CaptureResult.CONTROL_AE_STATE),
                result.get(CaptureResult.SENSOR_EXPOSURE_TIME),result.get(CaptureResult.SENSOR_SENSITIVITY),result.get(CaptureResult.SENSOR_TIMESTAMP),
                result.get(CaptureResult.CONTROL_AE_MODE),result.get(CaptureResult.CONTROL_AWB_MODE),result.get(CaptureResult.LENS_FOCUS_DISTANCE),result.get(CaptureResult.CONTROL_AF_MODE),result.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE),
                result.get(CaptureResult.CONTROL_AE_ANTIBANDING_MODE),result.get(CaptureResult.NOISE_REDUCTION_MODE),result.get(CaptureResult.EDGE_MODE),
                result.get(CaptureResult.CONTROL_MODE),result.get(CaptureResult.CONTROL_SCENE_MODE), now)
            val transition=synchronized(this@CameraHardwareControls) {
                if (revision!=generation) return
                frame=next
                (next.aeLock!=reported.aeLock || next.awbLock!=reported.awbLock || next.afLock!=reported.afLock ||
                    next.aeMode!=reported.aeMode || next.awbMode!=reported.awbMode || next.afMode!=reported.afMode || next.oisMode!=reported.oisMode ||
                    next.antibanding!=reported.antibanding || next.noiseReduction!=reported.noiseReduction || next.edgeMode!=reported.edgeMode ||
                    next.controlMode!=reported.controlMode || next.sceneMode!=reported.sceneMode ||
                    manualExposure && (next.iso!=reported.iso || next.exposureNs!=reported.exposureNs) ||
                    shootingMode == ShootingMode.PRO && professional.focusDiopters!=null && next.focusDiopters!=reported.focusDiopters).also { if (it) reported=next }
            }
            if (transition) main.post { if (revision==generation) changed() }
        }
    }
    /** Automatic regions keep continuous AF and AE running, without blocking the shutter. */
    internal fun updateFaceMetering(view: androidx.camera.view.PreviewView, sample: FaceMetering.Sample) {
        val camera = active ?: return
        val allowRegionChange = !settling && !motionExposureActive && !desiredAf && !desiredAe
        if (!faces.update(view, sample, allowRegionChange)) return
        val revision = generation
        val control = Camera2CameraControl.from(camera.cameraControl)
        val update = control.setCaptureRequestOptions(lockOptions())
        update.addListener({
            if (revision == generation && faces.enabled) {
                val failure = runCatching { update.get() }.exceptionOrNull()
                val cause = if (failure is java.util.concurrent.ExecutionException) failure.cause else failure
                if (cause != null && cause !is CameraControl.OperationCanceledException &&
                    cause !is java.util.concurrent.CancellationException) {
                    faces.disable()
                    if (!settling && !motionExposureActive) control.setCaptureRequestOptions(lockOptions())
                }
            }
        }, executor)
    }

    fun jpegSizes(): List<Size> = info?.getCameraCharacteristic(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        ?.getOutputSizes(ImageFormat.JPEG).orEmpty().filter { it.width.toLong()*it.height<=40_000_000 }
        .distinct().sortedByDescending { it.width.toLong()*it.height }

    fun focus(point: MeteringPoint, lock: Boolean, alsoExposure: Boolean=true) {
        val camera=active ?: return
        if (vendorManaged) {
            val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
                .apply { if (lock) disableAutoCancel() else setAutoCancelDuration(3, TimeUnit.SECONDS) }.build()
            if (camera.cameraInfo.isFocusMeteringSupported(action)) camera.cameraControl.startFocusAndMetering(action)
            return
        }
        if (settling) camera.cameraControl.cancelFocusAndMetering()
        val token=++operation; val revision=generation
        tapFocusOperation = token
        if (shootingMode == ShootingMode.PRO) professional=professional.copy(focusDiopters=null)
        meteringAf=true
        desiredAf=lock && supportsAf
        if (alsoExposure) desiredAe=lock && supportsAe && !manualExposure
        settling=true; lastFailed=false; changed()
        var successful=true
        fun current()=token==operation && revision==generation
        fun finish() {
            if (!current()) return
            settling=false; lastFailed=!successful; changed()
        }
        fun applyDesiredLocks() {
            if (!current()) return
            meteringAf=desiredAf
            val future=Camera2CameraControl.from(camera.cameraControl).setCaptureRequestOptions(lockOptions())
            future.addListener({
                if (current()) { if (runCatching { future.get() }.isFailure) successful=false; finish() }
            },executor)
        }
        fun waitForMetering(previousTimestamp: Long?, untilMs: Long) {
            if (!current()) return
            val reading = frame
            val metered=reading.sensorTimestampNs!=previousTimestamp && reading.aeConverged
            if (metered) applyDesiredLocks()
            else if (android.os.SystemClock.elapsedRealtime()<untilMs) main.postDelayed({ waitForMetering(previousTimestamp,untilMs) },50)
            else { desiredAe=false; successful=false; applyDesiredLocks() }
        }
        val unlocked=Camera2CameraControl.from(camera.cameraControl).setCaptureRequestOptions(lockOptions(if (alsoExposure) false else null))
        unlocked.addListener(unlockListener@{
            if (!current()) return@unlockListener
            if (runCatching { unlocked.get() }.isFailure) successful=false
            val action=FocusMeteringAction.Builder(point).apply {
                if (lock) disableAutoCancel() else setAutoCancelDuration(3,TimeUnit.SECONDS)
            }.build()
            val focused=camera.cameraControl.startFocusAndMetering(action)
            focused.addListener(focusListener@{
                if (!current()) return@focusListener
                if (!runCatching { focused.get().isFocusSuccessful || !supportsAf }.getOrDefault(false)) successful=false
                if (alsoExposure && desiredAe) waitForMetering(frame.sensorTimestampNs,android.os.SystemClock.elapsedRealtime()+1000)
                else applyDesiredLocks()
            },executor)
        },executor)
        main.postDelayed({ if (current() && settling) {
            operation++; desiredAf=false;meteringAf=false; desiredAe=frame.aeLock
            camera.cameraControl.cancelFocusAndMetering()
            Camera2CameraControl.from(camera.cameraControl).setCaptureRequestOptions(lockOptions())
            settling=false; lastFailed=true; changed()
        } },5000)
    }
    fun setAe(locked: Boolean) { if (supportsAe && !manualExposure) { desiredAe=locked; applyLocks() } }
    fun setAwb(locked: Boolean) { if (supportsAwb) { desiredAwb=locked; applyLocks() } }
    fun unlockForExposure(done: () -> Unit) {
        if (manualExposure) return
        if (!exposureProtected) { done(); return }
        desiredAe=false
        applyLocks(done)
    }
    private fun lockOptions(aeOverride: Boolean?=null): CaptureRequestOptions = CaptureRequestOptions.Builder().apply {
        faces.addOptions(this)
        // Omit unlocked flags so CameraX can run its own flash/3A capture sequence.
        if (supportsAe && (aeOverride ?: desiredAe)) setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK,true)
        if (supportsAwb && desiredAwb) setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK,true)
        if(supportsOis) setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
            if(oisRequested) CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON else CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
        val shot = motionExposure
        if (shot != null) {
            setCaptureRequestOption(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, shot.timeNs)
            setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, shot.iso)
        } else treatment.sceneMode?.let {
            setCaptureRequestOption(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_USE_SCENE_MODE)
            setCaptureRequestOption(CaptureRequest.CONTROL_SCENE_MODE, it)
        }
        if (treatment == SceneTreatment.HIGH_QUALITY_NOISE_REDUCTION) {
            setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
        }
        if (shootingMode != ShootingMode.PRO) return@apply
        professional.iso?.let {
            setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE,CaptureRequest.CONTROL_AE_MODE_OFF)
            setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY,it)
            setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME,professional.exposureNs!!)
            val maxFrame=info?.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION)
            if (maxFrame!=null) setCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION,
                maxOf(33_333_333L,professional.exposureNs!!).coerceAtMost(maxFrame))
        }
        professional.whiteBalance?.let { setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE,it) }
        if(professional.focusDiopters==null && !meteringAf) professional.afMode?.let { setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE,it) }
        professional.antibanding?.let { setCaptureRequestOption(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,it) }
        professional.noiseReduction?.let { setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE,it) }
        professional.edgeMode?.let { setCaptureRequestOption(CaptureRequest.EDGE_MODE,it) }
        professional.focusDiopters?.let {
            setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE,CaptureRequest.CONTROL_AF_MODE_OFF)
            setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE,it)
        }
    }.build()

    /** Change the AE program for at most one still. Never let an optional override block the shutter. */
    internal fun withMotionExposure(targetNs: Long?, ready: (MotionExposure?, Frame?, release: () -> Unit) -> Unit) {
        val camera = active
        val previous = frame
        val eligible = targetNs != null && camera != null && !vendorManaged && !settling && !exposureProtected && !desiredAf &&
            previous.aeMode != null && previous.aeMode != CaptureResult.CONTROL_AE_MODE_OFF &&
            shootingMode in listOf(ShootingMode.PHOTO, ShootingMode.PORTRAIT) && supportsManualExposure &&
            previous.aeConverged && android.os.SystemClock.elapsedRealtime() - previous.observedAtMs in 0L..500L
        val shot = if (eligible && previous.exposureNs != null && previous.iso != null) {
            MotionExposurePolicy.exposure(checkNotNull(targetNs), previous.exposureNs, previous.iso,
                checkNotNull(exposureRange).let { it.lower..it.upper }, checkNotNull(isoRange).let { it.lower..it.upper })
        } else null
        if (shot == null || camera == null) { ready(null, null) {}; return }

        val revision = generation
        val control = Camera2CameraControl.from(camera.cameraControl)
        motionExposure = shot
        fun release() {
            if (generation != revision || active !== camera || motionExposure !== shot) return
            motionExposure = null
            applyLocks()
        }
        var delivered = false
        val timer = Handler(Looper.getMainLooper())
        fun deliver(matched: Frame?) {
            if (delivered) return
            delivered = true
            timer.removeCallbacksAndMessages(null)
            if (matched == null) release()
            ready(shot, matched, ::release)
        }
        // A pending ticket must also finish if the Activity closes, so its deadline outlives the controller's UI callbacks.
        timer.postDelayed({ deliver(null) }, 220)
        fun checkReadback() {
            if (delivered) return
            val latest = frame
            when {
                generation != revision || active !== camera || motionExposure !== shot -> deliver(null)
                latest.aeMode == CaptureResult.CONTROL_AE_MODE_OFF && shot.matches(latest.exposureNs, latest.iso) -> deliver(latest)
                else -> timer.postDelayed({ checkReadback() }, 16)
            }
        }
        try {
            val future = control.setCaptureRequestOptions(lockOptions())
            future.addListener({
                if (runCatching { future.get() }.isSuccess) checkReadback() else deliver(null)
            }, executor)
        } catch (_: RuntimeException) {
            deliver(null)
        }
    }
    private fun applyLocks(done: (() -> Unit)?=null,failed: (() -> Unit)?=null) {
        if (vendorManaged) { done?.invoke(); return }
        val camera=active ?: return
        val token=++operation; val revision=generation
        settling=true; lastFailed=false; changed()
        fun retryable(error: Throwable) = error !is CameraControl.OperationCanceledException &&
            error !is java.util.concurrent.CancellationException
        fun submitTreatment() {
            val previousOisRejection = oisOverrideRejected
            CaptureOptionSubmission(
                current={ token==operation && revision==generation && active===camera },
                submit={ _,complete ->
                    val future=Camera2CameraControl.from(camera.cameraControl).setCaptureRequestOptions(lockOptions())
                    future.addListener({ complete(runCatching { future.get() }.exceptionOrNull()?.let { error ->
                        if(error is java.util.concurrent.ExecutionException) error.cause ?: error else error
                    }) },executor)
                    val exposureNs = if (manualExposure) professional.exposureNs ?: 0L else 0L
                    main.postDelayed({ complete(java.util.concurrent.TimeoutException()) }, 3000+exposureNs/1_000_000*2)
                },
                dropOptional={ oisOverrideRejected=true },
                retryable=::retryable,
                finished={ failure ->
                    if (failure != null && retryable(failure) && faces.enabled) {
                        // Some HALs advertise detection but reject it in a particular stream combination.
                        faces.disable()
                        oisOverrideRejected = previousOisRejection
                        submitTreatment()
                    } else if (failure != null && retryable(failure) && treatments.size > 1) {
                        // Both attempts for this treatment failed. Try the next treatment with the original OIS preference.
                        oisOverrideRejected = previousOisRejection
                        treatments = treatments.drop(1)
                        submitTreatment()
                    } else {
                        settling=false;lastFailed=failure!=null
                        if(failure!=null) failed?.invoke()
                        changed()
                        if(failure==null) done?.invoke()
                    }
                }
            ).start(withOptional=supportsOis)
        }
        submitTreatment()
    }

    fun close() { generation++; operation++; active=null; motionExposure=null; main.removeCallbacksAndMessages(null) }
    fun consumeFailure(): Boolean=lastFailed.also { lastFailed=false }
}
