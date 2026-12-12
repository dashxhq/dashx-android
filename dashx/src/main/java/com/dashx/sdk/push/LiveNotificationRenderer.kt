package com.dashx.android.push

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.dashx.android.DashXLog
import com.dashx.android.DashXPayload
import com.dashx.android.NotificationDismissedReceiver
import com.dashx.android.NotificationReceiver
import kotlin.math.roundToInt
import kotlinx.serialization.json.Json

/** How one revision is shown, decided without Android so it can be tested on the JVM. */
internal data class LiveNotificationPresentation(
    /** Remove the notification instead of posting one. */
    val cancel: Boolean,
    val ongoing: Boolean,
    val timeoutMs: Long?,
    val channelId: String,
    val title: String?,
    val text: String?,
    val shortCriticalText: String?,
    val etaMillis: Long?,
    val progress: ProgressPlan?,
    val alerting: Boolean,
    /** Only a running Live Notification reports its dismissal: removing an ended one is no dismissal. */
    val reportsDismissal: Boolean,
) {
    data class ProgressPlan(
        val max: Int,
        val current: Int,
        val indeterminate: Boolean,
        val segments: List<Pair<Int, String?>>,
        val points: List<Pair<Int, String?>>,
        val trackerIcon: String?,
        val color: String?,
    )

    companion object {
        fun of(update: DashXLiveNotification, nowSeconds: Long): LiveNotificationPresentation {
            val ending = update.event == DashXLiveNotification.Event.END
            val dismissNow = ending && (
                update.dismissPolicy?.kind == DashXLiveNotificationDismissPolicy.Kind.IMMEDIATE ||
                    update.dismissAt?.let { it <= nowSeconds } == true
                )
            val removeAt = if (ending) update.dismissAt else update.expiresAt
            return LiveNotificationPresentation(
                cancel = dismissNow,
                ongoing = !ending,
                timeoutMs = removeAt?.let { (it - nowSeconds).coerceAtLeast(1) * 1000 },
                channelId = update.android?.channelId
                    ?: if (update.alert != null) LiveNotificationRenderer.ALERT_CHANNEL_ID else LiveNotificationRenderer.CHANNEL_ID,
                title = update.title ?: update.alertTitle,
                text = update.body ?: update.alertBody,
                shortCriticalText = update.shortCriticalText,
                etaMillis = update.etaTimestamp?.times(1000),
                progress = update.progress?.let(::progressPlan),
                alerting = update.alert != null,
                reportsDismissal = !ending,
            )
        }

        private fun progressPlan(progress: DashXLiveNotification.Progress): ProgressPlan? {
            val segments = progress.segments
                .map { it.length.roundToInt().coerceAtLeast(1) to it.color }
                .ifEmpty {
                    val total = progress.total?.roundToInt()?.takeIf { it > 0 }
                    listOfNotNull(total?.let { it to null })
                }
            val max = segments.sumOf { it.first }
            if (max <= 0) {
                return if (progress.isIndeterminate) {
                    ProgressPlan(0, 0, true, emptyList(), emptyList(), progress.trackerIcon, progress.color)
                } else {
                    null
                }
            }
            return ProgressPlan(
                max = max,
                current = (progress.current?.roundToInt() ?: 0).coerceIn(0, max),
                indeterminate = progress.isIndeterminate,
                segments = segments,
                points = progress.points
                    .map { it.position.roundToInt() to it.color }
                    .filter { it.first in 1 until max },
                trackerIcon = progress.trackerIcon,
                color = progress.color,
            )
        }
    }
}

/**
 * Posts Live Notifications. On Android 16 it builds a [Notification.ProgressStyle] notification that asks
 * to be promoted to an Android Live Update; on Android 8 to 15 an ongoing progress notification.
 */
internal object LiveNotificationRenderer {
    private const val TAG = "LiveNotificationRenderer"
    internal const val CHANNEL_ID = "dashx_live_notifications_channel"
    internal const val ALERT_CHANNEL_ID = "dashx_live_notification_alerts_channel"
    private const val TAG_PREFIX = "dashx_ln:"

    private val json = Json { ignoreUnknownKeys = true }

    fun trayTag(notificationKey: String) = TAG_PREFIX + notificationKey

    fun show(context: Context, update: DashXLiveNotification, handler: DashXLiveNotificationHandler?, nowSeconds: Long) {
        val presentation = LiveNotificationPresentation.of(update, nowSeconds)
        val tag = trayTag(update.notificationKey)
        val manager = NotificationManagerCompat.from(context)
        if (presentation.cancel) {
            manager.cancel(tag, tag.hashCode())
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        // On the FCM thread, where a throw crashes the host.
        try {
            ensureChannels(context)
            val notification = if (handler != null) {
                val built = handler.buildNotification(context, update) ?: run {
                    manager.cancel(tag, tag.hashCode())
                    return
                }
                withSdkHandling(context, update, presentation, built)
            } else {
                build(context, update, presentation)
            }
            manager.notify(tag, tag.hashCode(), notification)
        } catch (t: Throwable) {
            DashXLog.e(TAG, "Cannot post Live Notification ${update.notificationKey}: ${t.message ?: t::class.java.simpleName}")
        }
    }

    /**
     * A handler's card is removed when the SDK's own would be, at expiry or as an end's dismissal
     * asks, and a swipe of it is reported like one of the SDK's own unless the app handles it.
     */
    private fun withSdkHandling(
        context: Context,
        update: DashXLiveNotification,
        presentation: LiveNotificationPresentation,
        notification: Notification,
    ): Notification {
        val reportsDismissal = presentation.reportsDismissal && notification.deleteIntent == null
        if (presentation.timeoutMs == null && !reportsDismissal) return notification
        return Notification.Builder.recoverBuilder(context, notification)
            .apply {
                presentation.timeoutMs?.let(::setTimeoutAfter)
                if (reportsDismissal) setDeleteIntent(dismissIntent(context, update))
            }
            .build()
    }

    fun cancel(context: Context, notificationKey: String) {
        val tag = trayTag(notificationKey)
        NotificationManagerCompat.from(context).cancel(tag, tag.hashCode())
    }

    private fun ensureChannels(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Live notifications", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    setSound(null, null)
                    enableVibration(false)
                }
            )
        }
        if (manager.getNotificationChannel(ALERT_CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(ALERT_CHANNEL_ID, "Live notification alerts", NotificationManager.IMPORTANCE_HIGH)
            )
        }
    }

    private fun build(context: Context, update: DashXLiveNotification, presentation: LiveNotificationPresentation): Notification {
        val title = presentation.title ?: appLabel(context)
        val contentIntent = contentIntent(context, update, title, presentation.text)
        val deleteIntent = if (presentation.reportsDismissal) dismissIntent(context, update) else null
        val smallIcon = NotificationRenderer.smallIconFor(context, update.android?.smallIcon)
        val accentColor = parseColor(update.android?.accentColor ?: presentation.progress?.color)
        val largeIcon = update.android?.largeIcon?.let { NotificationRenderer.largeIconFor(context, it) }

        if (Build.VERSION.SDK_INT >= 36) {
            return Api36LiveNotificationHelper.build(
                context, presentation, title, smallIcon, accentColor, largeIcon, contentIntent, deleteIntent
            )
        }

        return NotificationCompat.Builder(context, presentation.channelId)
            .setSmallIcon(smallIcon)
            .setContentTitle(title)
            .setContentText(presentation.text)
            .setSubText(presentation.shortCriticalText)
            .setOngoing(presentation.ongoing)
            .setAutoCancel(!presentation.ongoing)
            .setOnlyAlertOnce(!presentation.alerting)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(contentIntent)
            .apply {
                deleteIntent?.let(::setDeleteIntent)
                largeIcon?.let(::setLargeIcon)
                accentColor?.let(::setColor)
                presentation.timeoutMs?.let(::setTimeoutAfter)
                presentation.etaMillis?.let { eta ->
                    setWhen(eta).setShowWhen(true).setUsesChronometer(true).setChronometerCountDown(true)
                }
                presentation.progress?.let { progress ->
                    setProgress(progress.max, progress.current, progress.indeterminate)
                }
            }
            .build()
    }

    /**
     * Opens through [NotificationReceiver], so a tap reaches `onNotificationClicked` like any
     * DashX notification, with the notification key as its id and `deepLinkUrl` as its url.
     */
    private fun contentIntent(context: Context, update: DashXLiveNotification, title: String, text: String?): PendingIntent {
        val payload = DashXPayload(
            id = update.notificationKey,
            title = title,
            body = text,
            url = update.android?.deepLinkUrl,
            tag = trayTag(update.notificationKey),
        )
        val receiverIntent = Intent(context, NotificationReceiver::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(NotificationReceiver.DASHX_PAYLOAD_JSON, json.encodeToString(DashXPayload.serializer(), payload))
            .putExtra(NotificationReceiver.LIVE_NOTIFICATION_KEY, update.notificationKey)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val requestCode = trayTag(update.notificationKey).hashCode()
        val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: return PendingIntent.getActivity(context, requestCode, receiverIntent, flags)
        launchIntent.setPackage(null)
        launchIntent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
        return PendingIntent.getActivities(context, requestCode, arrayOf(launchIntent, receiverIntent), flags)
    }

    /**
     * Names the card swiped: by the time the receiver runs, a newer revision may have replaced it.
     * Each run, or card the app started, gets its own intent, as a replacement's would otherwise
     * overwrite the extras of the one the user is swiping.
     */
    private fun dismissIntent(context: Context, update: DashXLiveNotification): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            "${trayTag(update.notificationKey)}:${update.liveNotificationId ?: "local:${update.timestamp}"}".hashCode(),
            Intent(context, NotificationDismissedReceiver::class.java)
                .setAction(NotificationDismissedReceiver.ACTION_DISMISS_LIVE_NOTIFICATION)
                .putExtra(NotificationDismissedReceiver.EXTRA_LIVE_NOTIFICATION_KEY, update.notificationKey)
                .putExtra(NotificationDismissedReceiver.EXTRA_LIVE_NOTIFICATION_ID, update.liveNotificationId)
                .putExtra(NotificationDismissedReceiver.EXTRA_LIVE_NOTIFICATION_TIMESTAMP, update.timestamp),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun appLabel(context: Context): String =
        context.applicationInfo.loadLabel(context.packageManager).toString()

    internal fun parseColor(value: String?): Int? =
        value?.let { runCatching { Color.parseColor(it) }.getOrNull() }
}

/** Android 16 calls, kept apart so nothing older resolves them. */
@RequiresApi(36)
internal object Api36LiveNotificationHelper {
    /** `Notification.EXTRA_REQUEST_PROMOTED_ONGOING`, public from API 36.1; Android 16 reads it already. */
    private const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"

    fun canPostPromotedNotifications(context: Context): Boolean =
        context.getSystemService(NotificationManager::class.java)?.canPostPromotedNotifications() == true

    fun build(
        context: Context,
        presentation: LiveNotificationPresentation,
        title: String,
        smallIcon: Int,
        accentColor: Int?,
        largeIcon: android.graphics.Bitmap?,
        contentIntent: PendingIntent,
        deleteIntent: PendingIntent?,
    ): Notification {
        val builder = Notification.Builder(context, presentation.channelId)
            .setSmallIcon(smallIcon)
            .setContentTitle(title)
            .setContentText(presentation.text)
            .setOngoing(presentation.ongoing)
            .setAutoCancel(!presentation.ongoing)
            .setOnlyAlertOnce(!presentation.alerting)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setContentIntent(contentIntent)
        // Only an ongoing notification can be promoted; an ended one drops back to the shade.
        builder.extras.putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, presentation.ongoing)
        presentation.shortCriticalText?.let(builder::setShortCriticalText)
        deleteIntent?.let(builder::setDeleteIntent)
        largeIcon?.let(builder::setLargeIcon)
        accentColor?.let(builder::setColor)
        presentation.timeoutMs?.let(builder::setTimeoutAfter)
        presentation.etaMillis?.let { eta ->
            builder.setWhen(eta).setShowWhen(true).setUsesChronometer(true).setChronometerCountDown(true)
        }
        presentation.progress?.let { builder.setStyle(progressStyle(context, it)) }
        return builder.build()
    }

    private fun progressStyle(context: Context, plan: LiveNotificationPresentation.ProgressPlan): Notification.ProgressStyle {
        val style = Notification.ProgressStyle()
            .setProgressIndeterminate(plan.indeterminate)
            .setStyledByProgress(true)
        plan.segments.forEach { (length, color) ->
            style.addProgressSegment(Notification.ProgressStyle.Segment(length).apply {
                LiveNotificationRenderer.parseColor(color ?: plan.color)?.let(::setColor)
            })
        }
        plan.points.forEach { (position, color) ->
            style.addProgressPoint(Notification.ProgressStyle.Point(position).apply {
                LiveNotificationRenderer.parseColor(color)?.let(::setColor)
            })
        }
        if (!plan.indeterminate) style.setProgress(plan.current)
        plan.trackerIcon?.let { name ->
            val resourceId = context.resources.getIdentifier(name, "drawable", context.packageName)
            if (resourceId != 0) style.setProgressTrackerIcon(Icon.createWithResource(context, resourceId))
        }
        return style
    }
}
