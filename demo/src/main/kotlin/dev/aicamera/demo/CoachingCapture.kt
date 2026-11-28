package dev.aicamera.demo

import dev.aicamera.core.*
import dev.aicamera.jvm.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

internal data class CoachingCaptureOutcome(val result: String, val visiblePhotos: Long)

internal fun saveCoachedCapture(
    workspace: Path,
    session: CoachingSession,
    options: CoachingOptions
): CoachingCaptureOutcome {
    val state = session.snapshot()
    val recipe = Recipe("warm-v1")
    val captureId = "coached-capture"
    fun submit() = if (options.automatic) {
        session.captureAutomatically("coached-request", captureId, recipe)
    } else {
        session.captureManually("coached-request", captureId, recipe)
    }

    // The single-threaded replay has no new observations between this check and submit.
    // A refused automatic request must not leave a phantom PREPARED capture on disk.
    if (options.automatic && (!state.autoArmed || !state.automaticEligible)) {
        val refused = submit()
        check(refused is Submission.Rejected)
        return CoachingCaptureOutcome(refused.reason, 0)
    }

    return FileStateStore(workspace.resolve("state")).use { store ->
        val assets = FileAssets(workspace.resolve("private"))
        val journal = FileCaptureJournal(assets)
        val library = FilePhotoLibrary(workspace.resolve("library"))
        val media = MediaCoordinator(store, library, assets, IdSource { UUID.randomUUID().toString() })
        media.createProject("coach")
        media.acquireProjectLease("coach").use {
            // Persist intent before invoking even the simulated capture device.
            journal.prepare(CaptureManifest(projectId = "coach", assetId = "coached-asset",
                captureId = captureId, recipe = recipe, context = state.context))
            val result = when (val submission = submit()) {
                is Submission.Accepted -> {
                    val bytes = options.image?.let { path ->
                        require(Files.size(path) <= 64L * 1024 * 1024)
                        Files.readAllBytes(path)
                    } ?: syntheticJpeg()
                    val saved = journal.recordBytes("coach", captureId, bytes)
                    session.settle(captureId, bytesDurable = saved.state == CaptureFileState.BYTES_DURABLE)
                    check(saved.state == CaptureFileState.BYTES_DURABLE) { "JPEG retained in quarantine" }
                    val rendered = JvmImageProcessor(assets).render("coach", "coached-asset", saved.original!!, recipe)
                    media.registerAsset(AssetRecord("coached-asset", "coach", saved.original, DecodeState.VERIFIED,
                        mapOf(recipe.revision to rendered.payload), setOf(recipe.revision)))
                    val accepted = media.requestExport("coach", "coached-asset", recipe.revision,
                        "public-images:reference", "coached-save") as ExportAcceptance.Accepted
                    check(media.execute(accepted.job.id) is ExportExecution.Saved)
                    "SAVED"
                }
                is Submission.Rejected -> submission.reason
                else -> submission.toString()
            }
            CoachingCaptureOutcome(result, library.visibleCount())
        }
    }
}
