package com.dashx.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.dashx.android.graphql.generated.type.TrackMessageStatus
import com.dashx.android.push.LiveNotificationManager
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

class NotificationDismissedReceiver : BroadcastReceiver() {
    private val dashXClient = DashX
    private val json = Json { ignoreUnknownKeys = true }

    companion object {
        private val tag = NotificationDismissedReceiver::class.java.simpleName
        const val ACTION_DISMISS_NOTIFICATION = "com.dashx.android.ACTION_DISMISS_NOTIFICATION"
        const val EXTRA_NOTIFICATION_ID = "com.dashx.android.EXTRA_NOTIFICATION_ID"
        const val EXTRA_DASHX_PAYLOAD_JSON = "com.dashx.android.EXTRA_DASHX_PAYLOAD_JSON"
        internal const val ACTION_DISMISS_LIVE_NOTIFICATION = "com.dashx.android.ACTION_DISMISS_LIVE_NOTIFICATION"
        internal const val EXTRA_LIVE_NOTIFICATION_KEY = "com.dashx.android.EXTRA_LIVE_NOTIFICATION_KEY"
        internal const val EXTRA_LIVE_NOTIFICATION_ID = "com.dashx.android.EXTRA_LIVE_NOTIFICATION_ID"
        internal const val EXTRA_LIVE_NOTIFICATION_TIMESTAMP = "com.dashx.android.EXTRA_LIVE_NOTIFICATION_TIMESTAMP"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_DISMISS_LIVE_NOTIFICATION) {
            intent.getStringExtra(EXTRA_LIVE_NOTIFICATION_KEY)?.let { notificationKey ->
                // A receiver's throw kills the process: the preferences are unavailable before the
                // first unlock in a direct-boot-aware host.
                val liveNotificationId = intent.getStringExtra(EXTRA_LIVE_NOTIFICATION_ID)
                val timestamp = intent.getLongExtra(EXTRA_LIVE_NOTIFICATION_TIMESTAMP, -1).takeIf { it >= 0 }
                runCatching { LiveNotificationManager.onDismissed(context, notificationKey, liveNotificationId, timestamp) }
                    .onFailure { DashXLog.e(tag, "Failed to record a Live Notification dismissal: ${it.message}") }
            }
            return
        }
        if (intent.action == ACTION_DISMISS_NOTIFICATION) {
            val notificationId = intent.getStringExtra(EXTRA_NOTIFICATION_ID)
            val payloadJson = intent.getStringExtra(EXTRA_DASHX_PAYLOAD_JSON)
            val payload: DashXPayload? = when {
                payloadJson != null -> try {
                    json.decodeFromString<DashXPayload>(payloadJson)
                } catch (e: Throwable) {
                    DashXLog.e(tag, "Failed to deserialize DashX payload: ${e.message}")
                    null
                }
                else -> null
            } ?: notificationId?.let { DashXPayload(id = it) }

            notificationId?.let { id ->
                dashXClient.trackMessageOrPersist(context, id, TrackMessageStatus.DISMISSED)
            }

            payload?.let { DashX.dispatchNotificationDismissed(it) }

            DashXLog.d(tag, "Notification dismissed: $notificationId")
        }
    }
}
