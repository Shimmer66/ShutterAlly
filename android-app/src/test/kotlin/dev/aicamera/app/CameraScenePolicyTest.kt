package dev.aicamera.app

import android.hardware.camera2.CaptureRequest
import org.junit.Assert.assertEquals
import org.junit.Test

class CameraScenePolicyTest {
    private val automatic = listOf(SceneTreatment.AUTOMATIC)

    @Test fun nightTriesTheCameraSceneThenSupportedDenoisingThenTheTemplate() {
        val camera = CameraScenePolicy(setOf(CaptureRequest.CONTROL_SCENE_MODE_NIGHT), highQualityNoiseReduction = true)
        assertEquals(listOf(SceneTreatment.NIGHT, SceneTreatment.HIGH_QUALITY_NOISE_REDUCTION, SceneTreatment.AUTOMATIC),
            camera.treatments(ShootingMode.NIGHT))
        assertEquals(automatic, camera.treatments(ShootingMode.PORTRAIT))
    }

    @Test fun selectingAnotherCameraRecomputesBothSceneAndNoiseReductionAvailability() {
        val camera = CameraScenePolicy(setOf(CaptureRequest.CONTROL_SCENE_MODE_PORTRAIT))
        assertEquals(listOf(SceneTreatment.PORTRAIT, SceneTreatment.AUTOMATIC), camera.treatments(ShootingMode.PORTRAIT))
        assertEquals(automatic, camera.treatments(ShootingMode.NIGHT))
        val otherCamera = CameraScenePolicy(highQualityNoiseReduction = true)
        assertEquals(listOf(SceneTreatment.HIGH_QUALITY_NOISE_REDUCTION, SceneTreatment.AUTOMATIC),
            otherCamera.treatments(ShootingMode.NIGHT))
        assertEquals(automatic, otherCamera.treatments(ShootingMode.PORTRAIT))
    }

    @Test fun photoAndProReleaseAllSceneOverrides() {
        val camera = CameraScenePolicy(setOf(CaptureRequest.CONTROL_SCENE_MODE_NIGHT, CaptureRequest.CONTROL_SCENE_MODE_PORTRAIT), true)
        assertEquals(automatic, camera.treatments(ShootingMode.PHOTO))
        assertEquals(automatic, camera.treatments(ShootingMode.PRO))
    }
}
