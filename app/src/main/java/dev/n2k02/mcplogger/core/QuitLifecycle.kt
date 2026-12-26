package dev.n2k02.mcplogger.core

/** One explicit Quit owns teardown. A new foreground launch may resume only after it ends. */
internal class QuitLifecycle {
    var quitting = false
        private set
    private var reopen = false

    fun requestQuit() { quitting = true; reopen = false }
    fun beginServiceQuit() { if (!quitting) requestQuit() }
    fun requestOpen(): Boolean {
        if (!quitting) return true
        reopen = true
        return false
    }
    fun finishQuit(): Boolean {
        val resume = reopen
        quitting = false
        reopen = false
        return resume
    }
}
