package dev.aicamera.app

import android.content.Context
import android.hardware.camera2.CaptureRequest
import android.graphics.Typeface
import android.view.Gravity
import android.widget.*
import kotlin.math.*

/** Capability-gated sensor controls. Slider commits happen on release; values come from capture results. */
internal object ProfessionalControls {
    fun shutter(ns: Long?): String = when {
        ns==null || ns<=0 -> "—"
        ns>=1_000_000_000 -> String.format(java.util.Locale.ROOT,"%.1f s",ns/1e9)
        else -> "1/${(1e9/ns).roundToInt().coerceAtLeast(1)} s"
    }
    fun add(context: Context,pages: CameraParameterPanel,hardware: CameraHardwareControls,
            refresh: MutableList<() -> Unit>,before: () -> Unit) {
        val density=context.resources.displayMetrics.density
        fun dp(n: Int)=(n*density).toInt()
        fun sensorPage(label: Int,id: Int,min: Double,max: Double,log: Boolean,current: () -> Double,
                       automatic: () -> Boolean,format: (Double) -> String,actual: () -> String,
                       auto: () -> Unit,commit: (Double) -> Unit) {
            val panel=LinearLayout(context).apply { orientation=LinearLayout.VERTICAL }
            var updating=false
            val toggle=Switch(context).apply {
                this.id=R.id.pro_auto_toggle;setText(R.string.pro_auto);isChecked=automatic()
                AiUiStyle.run { applyCompactSwitchStyle(context) }
            }
            val value=TextView(context).apply { textSize=18f;setTextColor(AiUiStyle.TEXT_PRIMARY);typeface=Typeface.MONOSPACE;gravity=Gravity.CENTER }
            val readback=TextView(context).apply { this.id=R.id.pro_readback;textSize=11.5f;setTextColor(AiUiStyle.TEXT_SECONDARY);gravity=Gravity.CENTER }
            fun fromProgress(p: Int)=if (log) exp(ln(min)+(ln(max)-ln(min))*p/1000) else min+(max-min)*p/1000
            fun progress(v: Double)=if(max<=min) 0 else ((if(log) (ln(v.coerceIn(min,max))-ln(min))/(ln(max)-ln(min)) else (v-min)/(max-min))*1000).roundToInt().coerceIn(0,1000)
            val bar=SeekBar(context).apply { this.id=id;this.max=1000;contentDescription=context.getString(label) }
            val update={
                updating=true;toggle.isChecked=automatic();toggle.isEnabled=!hardware.settling
                if (!bar.isPressed) { bar.progress=progress(current());value.textIfChanged(format(current())) }
                bar.isEnabled=!hardware.settling;readback.textIfChanged(actual());updating=false
            }
            toggle.setOnCheckedChangeListener { _,checked -> if (!updating) { before();if(checked) auto() else commit(current());update() } }
            bar.setOnSeekBarChangeListener(object: SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(view: SeekBar?,p: Int,user: Boolean) { if(user) value.text=context.getString(R.string.pro_target,format(fromProgress(p))) }
                override fun onStartTrackingTouch(view: SeekBar?) {}
                override fun onStopTrackingTouch(view: SeekBar?) { before();commit(fromProgress(bar.progress));update() }
            })
            panel.addView(toggle,LinearLayout.LayoutParams(-1,dp(42)))
            panel.addView(value,LinearLayout.LayoutParams(-1,dp(36)))
            panel.addView(readback,LinearLayout.LayoutParams(-1,dp(24)))
            panel.addView(bar,LinearLayout.LayoutParams(-1,dp(48)))
            refresh.refreshWhenVisible(panel,update);update();pages.page(label,panel,when(id) { R.id.pro_iso_slider -> R.id.pro_iso_tab;R.id.pro_shutter_slider -> R.id.pro_shutter_tab;else -> R.id.pro_focus_tab })
        }
        if(hardware.supportsManualExposure) {
            val isoRange=hardware.isoRange!!;val timeRange=hardware.exposureRange!!
            fun iso()=(hardware.professional.iso ?: hardware.frame.iso ?: isoRange.lower).coerceIn(isoRange.lower,isoRange.upper)
            fun ns()=(hardware.professional.exposureNs ?: hardware.frame.exposureNs ?: timeRange.lower).coerceIn(timeRange.lower,timeRange.upper)
            fun readback()=context.getString(R.string.pro_actual,"${if(hardware.frame.aeMode==CaptureRequest.CONTROL_AE_MODE_OFF) "M" else "A"} · ISO ${hardware.frame.iso ?: "—"} · ${shutter(hardware.frame.exposureNs)}")
            sensorPage(R.string.pro_iso,R.id.pro_iso_slider,isoRange.lower.toDouble(),isoRange.upper.toDouble(),true,
                { (hardware.frame.iso ?: iso()).toDouble() },{!hardware.manualExposure},{"${it.roundToInt()}"},::readback,
                {hardware.setManualExposure(null,null)},{hardware.setManualExposure(it.roundToInt().coerceIn(isoRange.lower,isoRange.upper),ns())})
            // Long exposures are explicit user choices and can reduce viewfinder FPS.
            sensorPage(R.string.pro_shutter,R.id.pro_shutter_slider,timeRange.lower.toDouble(),timeRange.upper.toDouble(),true,
                { (hardware.frame.exposureNs ?: ns()).toDouble() },{!hardware.manualExposure},{shutter(it.toLong())},::readback,
                {hardware.setManualExposure(null,null)},{hardware.setManualExposure(iso(),it.toLong().coerceIn(timeRange.lower,timeRange.upper))})
        }
        val modes=listOf(CaptureRequest.CONTROL_AWB_MODE_AUTO to R.string.pro_auto,
            CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT to R.string.wb_daylight,
            CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT to R.string.wb_cloudy,
            CaptureRequest.CONTROL_AWB_MODE_SHADE to R.string.wb_shade,
            CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT to R.string.wb_tungsten,
            CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT to R.string.wb_fluorescent,
            CaptureRequest.CONTROL_AWB_MODE_WARM_FLUORESCENT to R.string.wb_warm_fluorescent,
            CaptureRequest.CONTROL_AWB_MODE_TWILIGHT to R.string.wb_twilight).filter { it.first in hardware.whiteBalanceModes }
        if(modes.size>1) {
            val panel=LinearLayout(context).apply { orientation=LinearLayout.VERTICAL }
            val actual=TextView(context).apply { id=R.id.pro_readback;textSize=12f;setTextColor(0xff9aa0a6.toInt());gravity=Gravity.CENTER }
            val group=ParameterChoiceGrid(context,modes.map { it.second }) { index ->
                before();val mode=modes[index].first
                hardware.setWhiteBalance(if(mode==CaptureRequest.CONTROL_AWB_MODE_AUTO) null else mode)
            }
            refresh.refreshWhenVisible(panel) {
                val index=modes.indexOfFirst { it.first==(hardware.frame.awbMode ?: CaptureRequest.CONTROL_AWB_MODE_AUTO) }
                group.check(index);group.enableEach { !hardware.settling }
                actual.textIfChanged(context.getString(R.string.pro_actual,if(index>=0) context.getString(modes[index].second) else "—"))
            }
            panel.addView(group);panel.addView(actual,LinearLayout.LayoutParams(-1,dp(24)))
            pages.page(R.string.pro_wb,panel,R.id.pro_wb_tab)
        }
        if(hardware.supportsManualFocus) {
            fun formatFocus(value: Double)=if(hardware.calibratedFocus) {
                if(value<.001) "∞" else String.format(java.util.Locale.ROOT,"%.2f D",value)
            } else context.getString(R.string.pro_focus_scale,value)
            sensorPage(R.string.pro_focus,R.id.pro_focus_slider,0.0,hardware.maxFocusDiopters.toDouble(),false,
                { (hardware.frame.focusDiopters ?: 0f).toDouble() },{hardware.professional.focusDiopters==null},
                ::formatFocus,
                { context.getString(R.string.pro_actual,"${if(hardware.frame.afMode==CaptureRequest.CONTROL_AF_MODE_OFF) "MF" else "AF"} · ${hardware.frame.focusDiopters?.let { formatFocus(it.toDouble()) } ?: "—"}") },
                {hardware.setManualFocus(null)},{hardware.setManualFocus(it.toFloat())})
        }
        fun modePage(label: Int,tab: Int,available: List<Int>,choices: List<Pair<Int,Int>>,
                     requested: () -> Int?,readback: () -> Int?,applicable: () -> Boolean={true},commit: (Int?) -> Unit) {
            val modes=choices.filter { it.first in available }
            if(modes.size<2) return
            val panel=LinearLayout(context).apply { orientation=LinearLayout.VERTICAL }
            val actual=TextView(context).apply { id=R.id.pro_readback;textSize=12f;setTextColor(0xff9aa0a6.toInt());gravity=Gravity.CENTER }
            val options=listOf(null to R.string.pro_system)+modes.map { it.first as Int? to it.second }
            val group=ParameterChoiceGrid(context,options.map { it.second }) { index -> before();commit(options[index].first) }
            refresh.refreshWhenVisible(panel) {
                group.check(options.indexOfFirst { it.first==requested() })
                group.enableEach { index -> !hardware.settling && (applicable() || options[index].first==null) }
                val result=modes.firstOrNull { it.first==readback() }?.second
                actual.textIfChanged(if(!applicable()) context.getString(R.string.pro_requires_auto_exposure)
                    else context.getString(R.string.pro_actual,result?.let { context.getString(it) } ?: "—"))
            }
            panel.addView(group);panel.addView(actual,LinearLayout.LayoutParams(-1,dp(28)))
            pages.page(label,panel,tab)
        }
        modePage(R.string.pro_af_mode,R.id.pro_af_mode_tab,hardware.photoAfModes,listOf(
            CaptureRequest.CONTROL_AF_MODE_AUTO to R.string.af_single,
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE to R.string.af_continuous,
            CaptureRequest.CONTROL_AF_MODE_MACRO to R.string.af_macro),
            {hardware.professional.afMode},{hardware.frame.afMode},commit={hardware.setAfMode(it)})
        modePage(R.string.pro_antibanding,R.id.pro_antibanding_tab,hardware.antibandingModes,listOf(
            CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_OFF to R.string.pro_off,
            CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO to R.string.pro_auto,
            CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_50HZ to R.string.antibanding_50,
            CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_60HZ to R.string.antibanding_60),
            {hardware.professional.antibanding},{hardware.frame.antibanding},{!hardware.manualExposure}) { hardware.setAntibanding(it) }
        modePage(R.string.pro_noise_reduction,R.id.pro_noise_tab,hardware.noiseReductionModes,listOf(
            CaptureRequest.NOISE_REDUCTION_MODE_OFF to R.string.pro_off,
            CaptureRequest.NOISE_REDUCTION_MODE_FAST to R.string.processing_fast,
            CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY to R.string.processing_high,
            CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL to R.string.processing_minimal),
            {hardware.professional.noiseReduction},{hardware.frame.noiseReduction},commit={hardware.setNoiseReduction(it)})
        modePage(R.string.pro_edge,R.id.pro_edge_tab,hardware.edgeModes,listOf(
            CaptureRequest.EDGE_MODE_OFF to R.string.pro_off,
            CaptureRequest.EDGE_MODE_FAST to R.string.processing_fast,
            CaptureRequest.EDGE_MODE_HIGH_QUALITY to R.string.processing_high),
            {hardware.professional.edgeMode},{hardware.frame.edgeMode},commit={hardware.setEdgeMode(it)})
    }
}
