package dev.aicamera.app

import android.hardware.camera2.CameraCharacteristics
import androidx.camera.core.CameraSelector
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.lifecycle.ProcessCameraProvider

/** Lists only cameras CameraX exposes. Hidden vendor cameras are not forced open. */
@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
internal object CameraLensCatalog {
    data class Lens(val id: String,val focalLengthMm: Float?)
    fun list(provider: ProcessCameraProvider,facing: Int): List<Lens> = provider.availableCameraInfos.mapNotNull { info ->
        val camera=Camera2CameraInfo.from(info)
        if(camera.getCameraCharacteristic(CameraCharacteristics.LENS_FACING)!=facing) null
        else Lens(camera.cameraId,camera.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull())
    }
    fun selector(facing: Int,id: String?): CameraSelector = CameraSelector.Builder().requireLensFacing(facing).apply {
        if(id!=null) addCameraFilter { infos -> infos.filter { Camera2CameraInfo.from(it).cameraId==id } }
    }.build()
}
