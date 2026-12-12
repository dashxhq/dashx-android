package com.dashx.android

import android.content.Context
import com.apollographql.apollo.api.Optional
import com.dashx.android.graphql.generated.TrackLiveNotificationEventMutation
import com.dashx.android.graphql.generated.UpsertLiveNotificationSubscriptionMutation
import com.dashx.android.graphql.generated.type.LiveNotificationEventKind
import com.dashx.android.graphql.generated.type.LiveNotificationSubscriptionPlatform
import com.dashx.android.graphql.generated.type.TrackLiveNotificationEventInput
import com.dashx.android.graphql.generated.type.UpsertLiveNotificationSubscriptionInput
import com.dashx.android.push.DashXLiveNotification
import com.dashx.android.push.LiveNotificationStore
import com.dashx.android.utils.getDeviceId

/**
 * Tells DashX about this device's Live Notifications. DashX subscribes the device's push
 * contact itself when it starts one; the device reports only a Live Notification it started and a
 * card the user dismissed.
 */
internal object LiveNotificationReporting {
    private const val TAG = "LiveNotificationReporting"

    /** Records a Live Notification the app started, so DashX can update and end it on this device. */
    fun join(context: Context, update: DashXLiveNotification) {
        if (!DashX.isConfigured()) {
            DashXLog.e(TAG, "DashX is not configured; Live Notification ${update.notificationKey} stays on this device only")
            return
        }
        val appContext = context.applicationContext
        DashX.launchAfterStorageReady { _ ->
            val snapshot = DashX.account.get()
            if (snapshot.uid == null && snapshot.identityToken == null) {
                DashXLog.e(TAG, "No identified user; Live Notification ${update.notificationKey} stays on this device only")
                return@launchAfterStorageReady
            }
            val deviceUid = getDeviceId(appContext).takeIf { it.isNotEmpty() } ?: return@launchAfterStorageReady
            DashX.executeMutation(
                UpsertLiveNotificationSubscriptionMutation(
                    UpsertLiveNotificationSubscriptionInput(
                        accountUid = Optional.presentIfNotNull(snapshot.uid),
                        notificationKey = update.notificationKey,
                        notificationType = update.notificationType,
                        platform = LiveNotificationSubscriptionPlatform.ANDROID,
                        deviceUid = deviceUid,
                        appIdentifier = appContext.packageName,
                        attributes = Optional.presentIfNotNull(update.attributes),
                        state = Optional.Present(update.state),
                    )
                ),
                onError = { DashXLog.e(TAG, "DashX did not record Live Notification ${update.notificationKey}: ${it.message}") }
            ) { response ->
                val run = response.data?.upsertLiveNotificationSubscription?.liveNotificationId?.toString()
                    ?: return@executeMutation
                if (LiveNotificationStore.get(appContext).attachRun(update.notificationKey, update.timestamp, run)) {
                    reportDismissedOrPersist(appContext, update.notificationKey, run)
                }
            }
        }
    }

    /**
     * Reports a dismissal now when DashX is ready, else saves it for after configure(): a swipe
     * can wake the process just for this receiver.
     */
    fun reportDismissedOrPersist(context: Context, notificationKey: String, liveNotificationId: String?) {
        if (DashX.isConfigured() && DashX.isStorageReady()) {
            reportDismissed(context, notificationKey, liveNotificationId, DashX.account.get().uid)
        } else {
            try {
                PendingNotificationTracker.enqueueLiveNotificationDismissal(context, notificationKey, liveNotificationId)
            } catch (t: Throwable) {
                DashXLog.e(TAG, "Failed to persist a Live Notification dismissal: ${t.message ?: t::class.java.simpleName}")
            }
        }
    }

    fun reportDismissed(context: Context, notificationKey: String, liveNotificationId: String?, accountUid: String?) {
        if (accountUid == null && DashX.account.get().identityToken == null) {
            DashXLog.d(TAG, "No identified user; the dismissal of $notificationKey is not reported")
            return
        }
        val deviceUid = getDeviceId(context).takeIf { it.isNotEmpty() } ?: return
        DashX.executeMutation(
            TrackLiveNotificationEventMutation(
                TrackLiveNotificationEventInput(
                    accountUid = Optional.presentIfNotNull(accountUid),
                    notificationKey = notificationKey,
                    liveNotificationId = Optional.presentIfNotNull(liveNotificationId),
                    platform = LiveNotificationSubscriptionPlatform.ANDROID,
                    deviceUid = deviceUid,
                    kind = LiveNotificationEventKind.DISMISSED,
                )
            ),
            onError = { error ->
                DashXLog.e(TAG, "Failed to report the dismissal of $notificationKey: ${error.message}")
                // Kept for the next launch: sent again now, it would fail the same way. Without a
                // uid it could replay as whoever is signed in then.
                if (error.isRetryable && accountUid != null) {
                    runCatching {
                        PendingNotificationTracker.enqueueLiveNotificationDismissal(
                            context, notificationKey, liveNotificationId, replayNow = false, accountUid = accountUid
                        )
                    }
                }
            }
        ) {}
    }
}
