package dev.aicamera.app

import android.app.ActivityManager
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Explicit public capabilities and actual stream choices, with no credentials or photo content. */
object CameraDiagnostics {
    @Synchronized fun write(context: Context, selected: JSONObject): File {
        val manager=context.getSystemService(CameraManager::class.java)
        val memory=ActivityManager.MemoryInfo().also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
        val report=JSONObject().put("schemaVersion",1).put("capturedAtMs",System.currentTimeMillis())
            .put("manufacturer",Build.MANUFACTURER).put("brand",Build.BRAND).put("model",Build.MODEL).put("device",Build.DEVICE)
            .put("androidRelease",Build.VERSION.RELEASE).put("sdk",Build.VERSION.SDK_INT).put("build",Build.DISPLAY)
            .put("fingerprint",Build.FINGERPRINT).put("ramBytes",memory.totalMem)
            .put("selected",selected).put("memory",memory(context))
        val cameras=JSONArray()
        for (id in manager.cameraIdList) {
            val item=JSONObject().put("id",id)
            try {
                val c=manager.getCameraCharacteristics(id)
                fun <T> put(name: String,key: CameraCharacteristics.Key<T>) { item.put(name,c.get(key) ?: JSONObject.NULL) }
                put("lensFacing",CameraCharacteristics.LENS_FACING)
                put("hardwareLevel",CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                put("sensorOrientation",CameraCharacteristics.SENSOR_ORIENTATION)
                put("maxDigitalZoom",CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
                put("aeLock",CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE)
                put("awbLock",CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE)
                put("maxAfRegions",CameraCharacteristics.CONTROL_MAX_REGIONS_AF)
                put("maxAeRegions",CameraCharacteristics.CONTROL_MAX_REGIONS_AE)
                put("maxAwbRegions",CameraCharacteristics.CONTROL_MAX_REGIONS_AWB)
                put("flash",CameraCharacteristics.FLASH_INFO_AVAILABLE)
                put("focusMinimumDiopters",CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
                c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)?.let { item.put("exposureIndex",JSONArray(listOf(it.lower,it.upper))) }
                c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.let { item.put("exposureEvStep",it.toDouble()) }
                c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.let {
                    item.put("fpsRanges",JSONArray(it.map { range -> JSONArray(listOf(range.lower,range.upper)) }))
                }
                item.put("antibandingModes",JSONArray(c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES)?.toList().orEmpty()))
                item.put("noiseReductionModes",JSONArray(c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.toList().orEmpty()))
                item.put("edgeModes",JSONArray(c.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)?.toList().orEmpty()))
                item.put("whiteBalanceModes",JSONArray(c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.toList().orEmpty()))
                item.put("afModes",JSONArray(c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toList().orEmpty()))
                item.put("focalLengthsMm",JSONArray(c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.toList().orEmpty()))
                item.put("capabilities",JSONArray(c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList().orEmpty()))
                item.put("physicalIds",JSONArray(c.physicalCameraIds.toList()))
                item.put("opticalStabilizationModes",JSONArray(c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.toList().orEmpty()))
                item.put("videoStabilizationModes",JSONArray(c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.toList().orEmpty()))
                val map=c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                fun sizes(name: String,values: Array<android.util.Size>?) {
                    item.put(name,JSONArray(values.orEmpty().map { size -> JSONObject().put("width",size.width).put("height",size.height) }))
                }
                sizes("jpegSizes",map?.getOutputSizes(ImageFormat.JPEG))
                sizes("previewSizes",map?.getOutputSizes(SurfaceTexture::class.java))
                if (Build.VERSION.SDK_INT>=30) c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let {
                    item.put("zoomRatioRange",JSONArray(listOf(it.lower,it.upper)))
                }
                if (Build.VERSION.SDK_INT>=31) {
                    item.put("camera2Extensions",runCatching {
                        val extensions=manager.getCameraExtensionCharacteristics(id)
                        JSONArray(extensions.supportedExtensions.map { mode ->
                            JSONObject().put("mode",mode).put("appPipelineCombination","NOT_TESTED")
                                .put("jpegSizes",runCatching { JSONArray(extensions.getExtensionSupportedSizes(mode,ImageFormat.JPEG).map {
                                    size -> JSONObject().put("width",size.width).put("height",size.height)
                                }) }.getOrElse { JSONObject.NULL })
                                .put("previewSizes",runCatching { JSONArray(extensions.getExtensionSupportedSizes(mode,SurfaceTexture::class.java).map {
                                    size -> JSONObject().put("width",size.width).put("height",size.height)
                                }) }.getOrElse { JSONObject.NULL })
                        })
                    }.getOrElse { JSONObject.NULL })
                }
            } catch (_: Exception) { item.put("queryFailed",true) }
            cameras.put(item)
        }
        report.put("cameras",cameras)
        val directory=File(context.filesDir,"diagnostics").apply { mkdirs() }
        val path=File(directory,"camera-capabilities.json"); val atomic=AtomicFile(path); val out=atomic.startWrite()
        try { out.write(report.toString(2).toByteArray()); out.fd.sync(); atomic.finishWrite(out) }
        catch (failure: Exception) { atomic.failWrite(out); throw failure }
        return path
    }
    fun memory(context: Context): JSONObject {
        val info=Debug.MemoryInfo(); Debug.getMemoryInfo(info)
        val runtime=Runtime.getRuntime()
        return JSONObject().put("totalPssKb",info.totalPss).put("javaPssKb",info.dalvikPss)
            .put("nativePssKb",info.nativePss).put("otherPssKb",info.otherPss)
            .put("javaHeapUsedBytes",runtime.totalMemory()-runtime.freeMemory()).put("javaHeapMaxBytes",runtime.maxMemory())
            .put("graphicsPssKb",info.getMemoryStat("summary.graphics")?.toLongOrNull() ?: JSONObject.NULL)
            .put("thermalStatus",context.getSystemService(PowerManager::class.java).currentThermalStatus)
    }
}
