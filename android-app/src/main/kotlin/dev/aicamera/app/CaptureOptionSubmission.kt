package dev.aicamera.app

/** One request, with at most one retry after dropping an optional override. Callbacks run on main. */
internal class CaptureOptionSubmission(
    private val current: () -> Boolean,
    private val submit: (Boolean,(Throwable?) -> Unit) -> Unit,
    private val dropOptional: () -> Unit,
    private val retryable: (Throwable) -> Boolean,
    private val finished: (Throwable?) -> Unit
) {
    fun start(withOptional: Boolean) = attempt(withOptional)

    private fun attempt(withOptional: Boolean) {
        if(!current()) return
        var completed=false
        val complete: (Throwable?) -> Unit = complete@{ failure ->
            if(completed || !current()) return@complete
            completed=true
            if(failure!=null && withOptional && retryable(failure)) {
                dropOptional()
                attempt(false)
            } else finished(failure)
        }
        try { submit(withOptional,complete) } catch(failure: Exception) { complete(failure) }
    }
}
