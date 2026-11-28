package dev.aicamera.app

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest

internal enum class SceneTreatment(val sceneMode: Int? = null) {
    NIGHT(CaptureRequest.CONTROL_SCENE_MODE_NIGHT),
    PORTRAIT(CaptureRequest.CONTROL_SCENE_MODE_PORTRAIT),
    HIGH_QUALITY_NOISE_REDUCTION,
    AUTOMATIC
}

/** Ordered from the preferred request to the CameraX template for this camera. */
internal class CameraScenePolicy(
    private val scenes: Set<Int> = emptySet(),
    private val highQualityNoiseReduction: Boolean = false
) {
    fun treatments(mode: ShootingMode): List<SceneTreatment> = buildList {
        when (mode) {
            ShootingMode.NIGHT -> {
                if (CaptureRequest.CONTROL_SCENE_MODE_NIGHT in scenes) add(SceneTreatment.NIGHT)
                if (highQualityNoiseReduction) add(SceneTreatment.HIGH_QUALITY_NOISE_REDUCTION)
            }
            ShootingMode.PORTRAIT -> {
                if (CaptureRequest.CONTROL_SCENE_MODE_PORTRAIT in scenes) add(SceneTreatment.PORTRAIT)
            }
            ShootingMode.PHOTO, ShootingMode.PRO -> Unit
        }
        add(SceneTreatment.AUTOMATIC)
    }

    companion object {
        fun from(camera: CameraCharacteristics): CameraScenePolicy {
            val keys = camera.availableCaptureRequestKeys
            val canSelectScene = CaptureRequest.CONTROL_MODE in keys && CaptureRequest.CONTROL_SCENE_MODE in keys &&
                camera[CameraCharacteristics.CONTROL_AVAILABLE_MODES]?.contains(CaptureRequest.CONTROL_MODE_USE_SCENE_MODE) == true
            val scenes = if (canSelectScene) camera[CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES]?.toSet().orEmpty() else emptySet()
            val highQuality = CaptureRequest.NOISE_REDUCTION_MODE in keys &&
                camera[CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES]?.contains(CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY) == true
            return CameraScenePolicy(scenes, highQuality)
        }
    }
}
