package dev.aicamera.app

import dev.aicamera.core.PreviewHistogram

/** Main-thread revision fence for GPU results, including delayed failure callbacks. */
internal class HistogramSession(private val display: (PreviewHistogram?) -> Unit) {
    private var revision=0L
    fun invalidate() { revision++;display(null) }

    fun consumer(current: () -> Boolean,dispatch: (() -> Unit) -> Unit,failed: () -> Unit): (PreviewHistogram?) -> Unit {
        invalidate()
        val ticket=revision
        return { sample -> dispatch {
            if(ticket==revision && current()) {
                display(sample)
                if(sample==null) failed()
            }
        } }
    }
}
