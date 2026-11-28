package dev.aicamera.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.camera.core.CameraSelector
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import dev.aicamera.core.DailyPhotoSettings
import java.util.concurrent.Executors

internal enum class VendorPhotoEffect(val mode: Int) {
    HDR(ExtensionMode.HDR), NIGHT(ExtensionMode.NIGHT), BOKEH(ExtensionMode.BOKEH);

    companion object {
        fun preferred(shooting: ShootingMode, hdr: Boolean, bokeh: Boolean): List<VendorPhotoEffect> = when (shooting) {
            ShootingMode.PRO -> emptyList()
            ShootingMode.NIGHT -> listOf(NIGHT)
            ShootingMode.PHOTO -> if (hdr) listOf(HDR) else emptyList()
            ShootingMode.PORTRAIT -> buildList {
                if (hdr) add(HDR)
                if (bokeh) add(BOKEH)
            }
        }
    }
}

internal data class LensExtension(val cameraId: String, val effect: VendorPhotoEffect, val width: Int?, val height: Int?, val aspect: String) {
    companion object {
        fun select(cameraId: String, mode: ShootingMode, hdr: Boolean, bokeh: Boolean, format: DailyPhotoSettings,
                   supported: Set<VendorPhotoEffect>, allowed: (LensExtension) -> Boolean): LensExtension? =
            VendorPhotoEffect.preferred(mode, hdr, bokeh).asSequence().filter { it in supported }
                .map { LensExtension(cameraId, it, format.width, format.height, format.aspect.name) }
                .firstOrNull(allowed)
    }
}

/** OEM discovery is optional. All lifecycle and catalogue state is confined to the main thread. */
internal class VendorPhotoExtensions(private val context: Context) {
    private companion object {
        // An unresponsive OEM initializer must not occupy capture, export or thumbnail workers.
        val discovery = Executors.newSingleThreadExecutor { work -> Thread(work, "camera-extensions").apply { isDaemon = true } }
    }
    private val main = ContextCompat.getMainExecutor(context)
    private val callbacks = mutableListOf<() -> Unit>()
    private val advertised = mutableMapOf<String, Set<VendorPhotoEffect>>()
    private val rejected = mutableSetOf<LensExtension>()
    private var loading = false
    var ready = false
        private set
    private var manager: ExtensionsManager? = null

    fun load(provider: ProcessCameraProvider, complete: () -> Unit) {
        if (ready) { complete(); return }
        callbacks.add(complete)
        if (loading) return
        loading = true
        // Some OEM initializers never invoke their callback. Keep the ordinary camera available.
        val handler = Handler(Looper.getMainLooper())
        val timeout = Runnable { finish(null) }
        handler.postDelayed(timeout, 2000)
        discovery.execute {
            val future = runCatching { ExtensionsManager.getInstanceAsync(context, provider) }.getOrNull()
            if (future == null) main.execute { handler.removeCallbacks(timeout); finish(null) }
            else future.addListener({
                handler.removeCallbacks(timeout)
                finish(runCatching { future.get() }.getOrNull())
            }, main)
        }
    }

    private fun finish(value: ExtensionsManager?) {
        // A late OEM result is available at the next user action. The timeout has already
        // released and cleared all waiters, so the running camera is left alone.
        if (ready) {
            if (manager == null && value != null) manager = value
            return
        }
        manager = value
        ready = true
        callbacks.toList().also { callbacks.clear() }.forEach { it() }
    }

    fun supported(cameraId: String, selector: CameraSelector): Set<VendorPhotoEffect> {
        val api = manager ?: return emptySet()
        return advertised.getOrPut(cameraId) {
            VendorPhotoEffect.entries.filterTo(mutableSetOf()) {
                runCatching { api.isExtensionAvailable(selector, it.mode) }.getOrDefault(false)
            }
        }
    }

    fun allowed(choice: LensExtension) = choice !in rejected
    fun reject(choice: LensExtension) { rejected.add(choice) }
    fun selector(base: CameraSelector, choice: LensExtension): CameraSelector =
        checkNotNull(manager).getExtensionEnabledCameraSelector(base, choice.effect.mode)
}
