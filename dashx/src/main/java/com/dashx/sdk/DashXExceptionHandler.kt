package com.dashx.android

class DashXExceptionHandler(private val mainExceptionHandler: Thread.UncaughtExceptionHandler) :
    Thread.UncaughtExceptionHandler {

    companion object {
        fun enable() {
            val defaultExceptionHandler = Thread.getDefaultUncaughtExceptionHandler()
            if (defaultExceptionHandler is DashXExceptionHandler) {
                return
            }

            if (defaultExceptionHandler != null) {
                val dashXExceptionHandler = DashXExceptionHandler(defaultExceptionHandler)
                Thread.setDefaultUncaughtExceptionHandler(dashXExceptionHandler)
            }
        }
    }

    override fun uncaughtException(thread: Thread, exception: Throwable) {
        try {
            DashX.trackAppCrashed(exception)
        } catch (_: Throwable) {
            // The crash being reported is the one that matters.
        } finally {
            mainExceptionHandler.uncaughtException(thread, exception)
        }
    }
}
