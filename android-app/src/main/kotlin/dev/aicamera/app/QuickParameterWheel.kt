package dev.aicamera.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.camera.core.Camera
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Commits a single professional parameter on release. Only camera results feed the idle readout. */
@androidx.annotation.OptIn(androidx.camera.camera2.interop.ExperimentalCamera2Interop::class)
class QuickParameterWheel(context: Context) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private val accent = context.getColor(R.color.shooting_mode_accent)
    private var update: () -> Unit = {}

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(4), 0, dp(4), 0)
    }

    fun refresh() = update()

    fun showFor(controlId: Int, hardware: CameraHardwareControls, camera: Camera,
                onManual: () -> Unit, onEvIndex: (Int) -> Unit): Boolean {
        update = {}
        removeAllViews()
        val binding = hardware.info ?: return false
        val ready = { isEnabled && hardware.info === binding && !hardware.settling }
        fun manual(change: () -> Unit) {
            if (ready()) {
                onManual()
                change()
            }
        }
        when (controlId) {
            R.id.quick_wb -> {
                val supported = hardware.whiteBalanceModes
                return choices(WHITE_BALANCE.filter { it.first in supported }, ready, { hardware.frame.awbMode }) {
                    manual { hardware.setWhiteBalance(it.takeUnless { mode -> mode == CaptureRequest.CONTROL_AWB_MODE_AUTO }) }
                }
            }
            R.id.quick_focus -> {
                if (!hardware.supportsManualFocus) {
                    val supported = hardware.photoAfModes
                    return choices(AF_MODES.filter { it.first in supported }, ready, { hardware.frame.afMode }) {
                        manual { hardware.setAfMode(it) }
                    }
                }
                val limit = hardware.maxFocusDiopters.toDouble()
                val calibrated = hardware.calibratedFocus
                val format = { v: Double ->
                    when {
                        !calibrated -> context.getString(R.string.pro_focus_scale, v / limit)
                        v == 0.0 -> "∞"
                        else -> String.format(Locale.ROOT, "%.2f D", v)
                    }
                }
                ruler(R.string.pro_focus, (0..100).map { limit * it / 100 }, format, ready,
                    { hardware.frame.focusDiopters?.toDouble() },
                    { hardware.frame.afMode?.let { it != CaptureRequest.CONTROL_AF_MODE_OFF } },
                    if (hardware.photoAfModes.isNotEmpty()) ({ manual { hardware.setManualFocus(null) } }) else null,
                    { v -> manual { hardware.setManualFocus(v.toFloat()) } })
            }
            R.id.quick_shutter, R.id.quick_iso -> {
                if (!hardware.supportsManualExposure) return false
                val isoRange = hardware.isoRange ?: return false
                val nsRange = hardware.exposureRange ?: return false
                val iso = controlId == R.id.quick_iso
                val low = if (iso) isoRange.lower.toDouble() else nsRange.lower.toDouble()
                val high = if (iso) isoRange.upper.toDouble() else nsRange.upper.toDouble()
                if (low <= 0 || low >= high) return false
                val steps = if (iso) preferredStops(low, high) else preferredStops(1e9 / high, 1e9 / low).map { 1e9 / it }
                val stops = (steps.map { it.roundToLong().toDouble().coerceIn(low, high) } + low + high).distinct().sorted()
                fun companionAvailable() = if (iso) hardware.professional.exposureNs != null || hardware.frame.exposureNs != null
                    else hardware.professional.iso != null || hardware.frame.iso != null
                val supportsAuto = binding.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)
                    ?.any { it != CaptureRequest.CONTROL_AE_MODE_OFF } == true
                ruler(if (iso) R.string.pro_iso else R.string.pro_shutter, stops,
                    { if (iso) it.roundToInt().toString() else shutterLabel(it) },
                    { ready() && companionAvailable() },
                    { if (iso) hardware.frame.iso?.toDouble() else hardware.frame.exposureNs?.toDouble() },
                    { hardware.frame.aeMode?.let { it != CaptureRequest.CONTROL_AE_MODE_OFF } },
                    if (supportsAuto) ({ manual { hardware.setManualExposure(null, null) } }) else null,
                    { v ->
                        val sensitivity = if (iso) v.roundToInt() else hardware.professional.iso ?: hardware.frame.iso
                        val time = if (!iso) v.roundToLong() else hardware.professional.exposureNs ?: hardware.frame.exposureNs
                        if (sensitivity != null && time != null) manual {
                            hardware.setManualExposure(sensitivity.coerceIn(isoRange.lower, isoRange.upper),
                                time.coerceIn(nsRange.lower, nsRange.upper))
                        }
                    })
            }
            R.id.quick_ev -> {
                val state = camera.cameraInfo.exposureState
                val range = state.exposureCompensationRange
                val step = state.exposureCompensationStep.toDouble()
                if (hardware.manualExposure || !state.isExposureCompensationSupported || range.lower >= range.upper ||
                    !step.isFinite() || step <= 0.0) return false
                ruler(R.string.exposure, (range.lower..range.upper).map { it.toDouble() },
                    { String.format(Locale.ROOT, "%+.2f", it * step).trimEnd('0').trimEnd('.') + " EV" },
                    { ready() && !hardware.manualExposure }, { camera.cameraInfo.exposureState.exposureCompensationIndex.toDouble() },
                    { null }, null, { if (ready() && !hardware.manualExposure) onEvIndex(it.roundToInt()) })
            }
            else -> return false
        }
        refresh()
        return true
    }

    private fun ruler(title: Int, stops: List<Double>, format: (Double) -> String, ready: () -> Boolean,
                      actual: () -> Double?, automatic: () -> Boolean?, restoreAuto: (() -> Unit)?,
                      commit: (Double) -> Unit) {
        val auto = restoreAuto?.let { restore ->
            Button(context).apply {
                setText(R.string.pro_auto)
                textSize = 12f
                minWidth = 0
                setPadding(0, 0, 0, 0)
                setOnClickListener { if (ready()) restore() }
                addView(this, LayoutParams(dp(48), dp(50)))
            }
        }
        val readout = TextView(context).apply {
            gravity = Gravity.CENTER
            textSize = 11f
            setTextColor(Color.WHITE)
        }
        var previous: Double? = null
        var needsReadout = true
        val rail = TickRail(context, stops.map(format), accent).apply {
            contentDescription = context.getString(title)
            preview = { index ->
                readout.textIfChanged(context.getString(R.string.pro_target, format(stops[index])))
            }
            released = { index ->
                needsReadout = true
                if (index != null && ready()) commit(stops[index])
                refresh()
            }
        }
        addView(rail, LayoutParams(0, dp(50), 1f))
        addView(readout, LayoutParams(dp(88), dp(50)))
        update = {
            val enabled = ready()
            rail.isEnabled = enabled
            auto?.apply {
                isEnabled = enabled
                val isAuto = automatic() == true
                if (isSelected != isAuto || currentTextColor != if (isAuto) accent else Color.WHITE) {
                    isSelected = isAuto
                    setTextColor(if (isAuto) accent else Color.WHITE)
                }
            }
            if (!rail.tracking) {
                val v = actual()
                if (needsReadout || v != previous) {
                    previous = v
                    needsReadout = false
                    val value = v?.let(format) ?: "—"
                    readout.textIfChanged(context.getString(R.string.pro_actual, value))
                    if (android.os.Build.VERSION.SDK_INT >= 30) rail.stateDescription = readout.text
                    rail.hasReading = v != null
                    if (v != null) rail.progress = nearestIndex(stops, v)
                    rail.invalidate()
                }
            }
        }
    }

    private fun choices(options: List<Pair<Int, Int>>, ready: () -> Boolean,
                        actual: () -> Int?, choose: (Int) -> Unit): Boolean {
        if (options.size < 2) return false
        val row = LinearLayout(context).apply { gravity = Gravity.CENTER }
        val scroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            addView(row)
        }
        val buttons = options.map { (mode, label) ->
            Button(context).apply {
                setText(label)
                textSize = 12f
                setOnClickListener { if (ready()) choose(mode) }
                row.addView(this, LayoutParams(LayoutParams.WRAP_CONTENT, dp(50)))
            }
        }
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, dp(50)))
        var lastMode: Int? = null
        var lastEnabled: Boolean? = null
        update = {
            val mode = actual()
            val enabled = ready()
            if (mode != lastMode || enabled != lastEnabled) {
                lastMode = mode
                lastEnabled = enabled
                buttons.forEachIndexed { index, button ->
                    button.isEnabled = enabled
                    button.isSelected = options[index].first == mode
                    button.setTextColor(if (button.isSelected) accent else Color.WHITE)
                }
            }
        }
        refresh()
        return true
    }

    private fun dp(n: Int) = (n * density).roundToInt()

    private fun preferredStops(low: Double, high: Double): List<Double> = buildList {
        for (exponent in floor(log10(low)).toInt()..floor(log10(high)).toInt()) {
            val decade = 10.0.pow(exponent)
            for (factor in THIRD_STOPS) {
                val value = factor * decade
                if (value in low..high) add(value)
            }
        }
    }

    private fun nearestIndex(stops: List<Double>, value: Double): Int {
        val match = stops.binarySearch(value)
        if (match >= 0) return match
        val after = (-match - 1).coerceIn(stops.indices)
        val before = (after - 1).coerceAtLeast(0)
        return if (value - stops[before] < stops[after] - value) before else after
    }

    private fun shutterLabel(ns: Double): String {
        if (ns < 250_000_000.0) return "1/${(1e9 / ns).roundToLong()} s"
        return String.format(Locale.ROOT, "%.2f", ns / 1e9).trimEnd('0').trimEnd('.') + " s"
    }

    private companion object {
        val THIRD_STOPS = doubleArrayOf(1.0, 1.25, 1.6, 2.0, 2.5, 3.2, 4.0, 5.0, 6.4, 8.0)
        val WHITE_BALANCE = listOf(CaptureRequest.CONTROL_AWB_MODE_AUTO to R.string.pro_auto,
            CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT to R.string.wb_daylight,
            CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT to R.string.wb_cloudy,
            CaptureRequest.CONTROL_AWB_MODE_SHADE to R.string.wb_shade,
            CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT to R.string.wb_tungsten,
            CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT to R.string.wb_fluorescent,
            CaptureRequest.CONTROL_AWB_MODE_WARM_FLUORESCENT to R.string.wb_warm_fluorescent,
            CaptureRequest.CONTROL_AWB_MODE_TWILIGHT to R.string.wb_twilight)
        val AF_MODES = listOf(CaptureRequest.CONTROL_AF_MODE_AUTO to R.string.af_single,
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE to R.string.af_continuous,
            CaptureRequest.CONTROL_AF_MODE_MACRO to R.string.af_macro)
    }
}

/** A native accessible range control with a fixed center mark and a moving scale. */
private class TickRail(context: Context, private val labels: List<String>, private val accent: Int) : SeekBar(context) {
    var preview: (Int) -> Unit = {}
    var released: (Int?) -> Unit = {}
    var tracking = false
        private set
    var hasReading = false
    private val density = resources.displayMetrics.density
    private val stride = 15f * density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 10f * resources.displayMetrics.scaledDensity
    }
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var origin = 0f
    private var originIndex = 0

    init {
        max = labels.lastIndex
        thumb = null
        background = null
        setOnSeekBarChangeListener(object : OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                if (fromUser && !tracking) released(value)
            }
            override fun onStartTrackingTouch(bar: SeekBar) {}
            override fun onStopTrackingTouch(bar: SeekBar) {}
        })
    }

    override fun onDraw(canvas: Canvas) {
        val center = width * 0.5f
        val reach = (center / stride).toInt() + 1
        val baseline = height * 0.48f
        for (i in (progress - reach).coerceAtLeast(0)..(progress + reach).coerceAtMost(max)) {
            val x = center + (i - progress) * stride
            val major = i % 5 == 0
            paint.color = if (isEnabled) Color.LTGRAY else Color.GRAY
            paint.strokeWidth = density
            canvas.drawLine(x, baseline - (if (major) 12f else 6f) * density, x, baseline, paint)
            if (major) canvas.drawText(labels[i], x, baseline + 14f * density, paint)
        }
        if (tracking || hasReading) {
            paint.color = accent
            paint.strokeWidth = 2f * density
            canvas.drawLine(center, baseline - 17f * density, center, baseline + 3f * density, paint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) {
            if (tracking) endGesture(null)
            return false
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                origin = event.x
                originIndex = progress
                tracking = true
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> if (tracking) {
                progress = (originIndex + ((origin - event.x) / stride).roundToInt()).coerceIn(0, max)
                preview(progress)
            }
            MotionEvent.ACTION_UP -> if (tracking) {
                val tap = abs(event.x - origin) < touchSlop
                progress = if (tap) (originIndex + ((event.x - width * 0.5f) / stride).roundToInt()).coerceIn(0, max)
                    else (originIndex + ((origin - event.x) / stride).roundToInt()).coerceIn(0, max)
                if (tap) performClick()
                endGesture(progress)
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> if (tracking) endGesture(null)
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    override fun onDetachedFromWindow() {
        tracking = false
        super.onDetachedFromWindow()
    }

    private fun endGesture(value: Int?) {
        tracking = false
        parent?.requestDisallowInterceptTouchEvent(false)
        released(value)
        invalidate()
    }
}
