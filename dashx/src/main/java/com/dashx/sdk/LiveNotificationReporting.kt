package com.dashx.android

import android.content.Context
import com.apollographql.apollo.api.Optional
import com.dashx.android.graphql.generated.CheckLiveNotificationDismissalsQuery
import com.dashx.android.graphql.generated.TrackLiveNotificationEventMutation
import com.dashx.android.graphql.generated.UpsertLiveNotificationSubscriptionMutation
import com.dashx.android.graphql.generated.type.CheckLiveNotificationDismissalsInput
import com.dashx.android.graphql.generated.type.LiveNotificationDismissalScope
import com.dashx.android.graphql.generated.type.LiveNotificationEventKind
import com.dashx.android.graphql.generated.type.LiveNotificationSubscriptionPlatform
import com.dashx.android.graphql.generated.type.TrackLiveNotificationEventInput
import com.dashx.android.graphql.generated.type.UpsertLiveNotificationSubscriptionInput
import com.dashx.android.push.DashXLiveNotification
import com.dashx.android.push.DashXLiveNotificationDismissalScope
import com.dashx.android.push.DashXLiveNotificationOptions
import com.dashx.android.push.LiveNotificationManager
import com.dashx.android.push.LiveNotificationStore
import com.dashx.android.utils.getDeviceId
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * Tells DashX about this device's Live Notifications. DashX subscribes the device's push
 * contact itself when it starts one; the device reports only a Live Notification it started and a
 * card the user dismissed.
 */
internal object LiveNotificationReporting {
    private const val TAG = "LiveNotificationReporting"

    /** Records a Live Notification the app started, so DashX can update and end it on this device. */
    fun join(context: Context, update: DashXLiveNotification, options: DashXLiveNotificationOptions = DashXLiveNotificationOptions.DEFAULT) {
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
                        dismissalScope = Optional.presentIfNotNull(
                            options.dismissalScope.takeIf { it != DashXLiveNotificationDismissalScope.RUN }?.toGraphql()
                        ),
                        dismissalHoldSeconds = Optional.presentIfNotNull(options.dismissalHoldSeconds),
                    )
                ),
                onError = { DashXLog.e(TAG, "DashX did not record Live Notification ${update.notificationKey}: ${it.message}") }
            ) { response ->
                val recorded = response.data?.upsertLiveNotificationSubscription ?: return@executeMutation
                LiveNotificationManager.onJoined(
                    appContext,
                    update,
                    LiveNotificationManager.Joined(
                        liveNotificationId = recorded.liveNotificationId.toString(),
                        dismissed = recorded.dismissed,
                        dismissalScope = if (recorded.dismissalScope == LiveNotificationDismissalScope.KEY) {
                            DashXLiveNotificationDismissalScope.KEY
                        } else {
                            DashXLiveNotificationDismissalScope.RUN
                        },
                        dismissalHoldSeconds = recorded.dismissalHoldSeconds,
                        heldUntil = epochSeconds(recorded.heldUntil),
                    )
                )
            }
        }
    }

    /** Asks DashX which of [notificationKeys] it holds for this device, and passes on their `heldUntil`. */
    fun checkDismissals(context: Context, notificationKeys: List<String>, onResult: (Map<String, Long>) -> Unit) {
        if (!DashX.isConfigured() || notificationKeys.isEmpty()) return
        val appContext = context.applicationContext
        DashX.launchAfterStorageReady { _ ->
            val snapshot = DashX.account.get()
            if (snapshot.uid == null && snapshot.identityToken == null) return@launchAfterStorageReady
            val deviceUid = getDeviceId(appContext).takeIf { it.isNotEmpty() } ?: return@launchAfterStorageReady
            DashX.executeQuery(
                CheckLiveNotificationDismissalsQuery(
                    CheckLiveNotificationDismissalsInput(
                        accountUid = Optional.presentIfNotNull(snapshot.uid),
                        platform = LiveNotificationSubscriptionPlatform.ANDROID,
                        deviceUid = deviceUid,
                        notificationKeys = notificationKeys,
                    )
                ),
                onError = { DashXLog.d(TAG, "Live Notification holds not checked: ${it.message}") }
            ) { response ->
                val dismissals = response.data?.checkLiveNotificationDismissals?.dismissals ?: return@executeQuery
                onResult(
                    dismissals.mapNotNull { hold -> epochSeconds(hold.heldUntil)?.let { hold.notificationKey to it } }.toMap()
                )
            }
        }
    }

    /** A DashX `Timestamp`, an RFC 3339 string, in epoch seconds. */
    internal fun epochSeconds(value: Any?): Long? {
        val text = value?.toString() ?: return null
        return runCatching { OffsetDateTime.parse(text).toEpochSecond() }
            .recoverCatching { LocalDateTime.parse(text).toEpochSecond(ZoneOffset.UTC) }
            .getOrNull()
    }

    private fun DashXLiveNotificationDismissalScope.toGraphql(): LiveNotificationDismissalScope = when (this) {
        DashXLiveNotificationDismissalScope.RUN -> LiveNotificationDismissalScope.RUN
        DashXLiveNotificationDismissalScope.KEY -> LiveNotificationDismissalScope.KEY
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
        fun settle() {
            runCatching { LiveNotificationStore.get(context).settleReport(notificationKey, liveNotificationId) }
                .onFailure { DashXLog.e(TAG, "Failed to record the report of $notificationKey: ${it.message}") }
        }
        if (accountUid == null && DashX.account.get().identityToken == null) {
            DashXLog.d(TAG, "No identified user; the dismissal of $notificationKey is not reported")
            settle()
            return
        }
        val deviceUid = getDeviceId(context).takeIf { it.isNotEmpty() }
        if (deviceUid == null) {
            settle()
            return
        }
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
                val kept = error.isRetryable && accountUid != null && runCatching {
                    PendingNotificationTracker.enqueueLiveNotificationDismissal(
                        context, notificationKey, liveNotificationId, replayNow = false, accountUid = accountUid
                    )
                }.isSuccess
                if (!kept) settle()
            }
        ) { settle() }
    }
}
