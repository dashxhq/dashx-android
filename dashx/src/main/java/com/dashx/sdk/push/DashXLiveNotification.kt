package com.dashx.android.push

import android.app.Notification
import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

/** One revision of a Live Notification, as DashX sends it in the `dashx_live_notification` data value. */
@Serializable
data class DashXLiveNotification(
    val notificationKey: String,
    val notificationType: String,
    val event: Event,
    val sequence: Int = 0,
    /** Epoch seconds; increases with every revision of the Live Notification. */
    val timestamp: Long = 0,
    /** Epoch seconds after which the Live Notification is over even without an end. */
    val expiresAt: Long? = null,
    val state: JsonObject = JsonObject(emptyMap()),
    /** Sent with the start only. */
    val attributes: JsonObject? = null,
    val android: AndroidOptions? = null,
    val alert: JsonObject? = null,
    val staleAt: Long? = null,
    /** Epoch seconds the ended notification is removed at, for an end that set one. */
    val dismissAt: Long? = null,
    val dismissPolicy: DashXLiveNotificationDismissPolicy? = null,
    /** The run this revision belongs to; absent for a Live Notification the app started itself. */
    val liveNotificationId: String? = null,
) {
    @Serializable
    enum class Event { START, UPDATE, END }

    @Serializable
    data class AndroidOptions(
        val channelId: String? = null,
        val smallIcon: String? = null,
        val largeIcon: String? = null,
        val accentColor: String? = null,
        val deepLinkUrl: String? = null,
    )

    val title: String? get() = state.string("title")
    val body: String? get() = state.string("body")
    val shortCriticalText: String? get() = state.string("shortCriticalText")

    /** `etaTimestamp`, in epoch seconds, written as an integer or, as React Native sends it, a double. */
    val etaTimestamp: Long? get() = state.double("etaTimestamp")?.toLong()

    val progress: Progress? get() = (state["progress"] as? JsonObject)?.let(::Progress)

    val alertTitle: String? get() = alert?.string("title")
    val alertBody: String? get() = alert?.string("body")

    /** The `state.progress` object, read leniently: any field may be missing. */
    class Progress internal constructor(val values: JsonObject) {
        val current: Double? get() = values.double("current")
        val total: Double? get() = values.double("total")
        val isIndeterminate: Boolean
            get() = (values["indeterminate"] as? JsonPrimitive)?.booleanOrNull ?: false
        val color: String? get() = values.string("color")
        val trackerIcon: String? get() = values.string("trackerIcon")
        val segments: List<Segment> get() = values.objects("segments").mapNotNull { segment ->
            segment.double("length")?.let { Segment(it, segment.string("color")) }
        }
        val points: List<Point> get() = values.objects("points").mapNotNull { point ->
            point.double("position")?.let { Point(it, point.string("color")) }
        }

        data class Segment(val length: Double, val color: String?)
        data class Point(val position: Double, val color: String?)
    }
}

@Serializable
data class DashXLiveNotificationDismissPolicy(
    val kind: Kind = Kind.DEFAULT,
    val afterSeconds: Int? = null,
) {
    @Serializable
    enum class Kind {
        DEFAULT,
        IMMEDIATE,
        AFTER_SECONDS,
    }

    companion object {
        @JvmField val DEFAULT = DashXLiveNotificationDismissPolicy()
        @JvmField val IMMEDIATE = DashXLiveNotificationDismissPolicy(Kind.IMMEDIATE)

        @JvmStatic
        fun afterSeconds(seconds: Int) = DashXLiveNotificationDismissPolicy(Kind.AFTER_SECONDS, seconds)
    }
}

/**
 * Renders the Live Notifications of one notification type in place of the SDK's notification. DashX still
 * drops revisions older than the one shown, and ends and times them out.
 */
fun interface DashXLiveNotificationHandler {
    /**
     * The notification to post for [update], or null to show nothing for it. Called off the main
     * thread; posted under the Live Notification's tray identity, so it replaces the previous one.
     */
    fun buildNotification(context: Context, update: DashXLiveNotification): Notification?
}

private fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun JsonObject.double(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull

private fun JsonObject.objects(key: String): List<JsonObject> =
    (this[key] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
