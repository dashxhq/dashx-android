package com.dashx.android

import android.app.Activity
import android.content.Intent
import android.os.Bundle

class NotificationReceiver : Activity() {
    companion object {
        const val DASHX_NOTIFICATION_ID = "com.dashx.android.DASHX_NOTIFICATION_ID"
        const val NOTIFICATION_CLICK_ACTION = "com.dashx.android.NOTIFICATION_CLICK_ACTION"
        const val NOTIFICATION_URL = "com.dashx.android.NOTIFICATION_URL"
        const val DASHX_PAYLOAD_JSON = "com.dashx.android.DASHX_PAYLOAD_JSON"
        /** Set for [NotificationCompat.Action] taps; matches [ActionButton.identifier]. */
        const val NOTIFICATION_ACTION_BUTTON_ID = "com.dashx.android.NOTIFICATION_ACTION_BUTTON_ID"
        /** Set for a Live Update tap; it has no DashX message to track. */
        const val LIVE_UPDATE_ACTIVITY_KEY = "com.dashx.android.LIVE_UPDATE_ACTIVITY_KEY"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleClickAndFinish(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleClickAndFinish(intent)
    }

    private fun handleClickAndFinish(intent: Intent?) {
        try {
            if (intent != null) NotificationProcessor.handleClick(this, intent)
        } catch (t: Throwable) {
            DashXLog.e("NotificationReceiver", "Failed to handle the notification tap: ${t.message}")
        } finally {
            finish()
        }
    }

    /**
     * Android 8.0 throws "Only fullscreen opaque activities can request orientation" for a
     * translucent activity, as this one is, when a host forces an orientation on every activity.
     */
    override fun setRequestedOrientation(requestedOrientation: Int) {
        try {
            super.setRequestedOrientation(requestedOrientation)
        } catch (_: IllegalStateException) {
        }
    }
}
