package com.dashx.android

import android.content.Context
import com.apollographql.apollo.api.Optional
import com.dashx.android.graphql.generated.TrackLiveActivityEventMutation
import com.dashx.android.graphql.generated.UpsertLiveActivitySubscriptionMutation
import com.dashx.android.graphql.generated.type.LiveActivityEventKind
import com.dashx.android.graphql.generated.type.LiveActivitySubscriptionPlatform
import com.dashx.android.graphql.generated.type.TrackLiveActivityEventInput
import com.dashx.android.graphql.generated.type.UpsertLiveActivitySubscriptionInput
import com.dashx.android.push.DashXLiveUpdate
import com.dashx.android.push.LiveUpdateStore
import com.dashx.android.utils.getDeviceId

/**
 * Tells DashX about this device's Live Updates. DashX subscribes the device's push contact itself
 * when it starts one; the device reports only an activity it started and a card the user dismissed.
 */
internal object LiveUpdateReporting {
    private const val TAG = "LiveUpdateReporting"

    /** Records an activity the app started, so DashX can update and end it on this device. */
    fun join(context: Context, update: DashXLiveUpdate) {
        if (!DashX.isConfigured()) {
            DashXLog.e(TAG, "DashX is not configured; Live Update ${update.activityKey} stays on this device only")
            return
        }
        val appContext = context.applicationContext
        DashX.launchAfterStorageReady { _ ->
            val snapshot = DashX.account.get()
            if (snapshot.uid == null && snapshot.identityToken == null) {
                DashXLog.e(TAG, "No identified user; Live Update ${update.activityKey} stays on this device only")
                return@launchAfterStorageReady
            }
            val deviceUid = getDeviceId(appContext).takeIf { it.isNotEmpty() } ?: return@launchAfterStorageReady
            DashX.executeMutation(
                UpsertLiveActivitySubscriptionMutation(
                    UpsertLiveActivitySubscriptionInput(
                        accountUid = Optional.presentIfNotNull(snapshot.uid),
                        activityKey = update.activityKey,
                        activityType = update.activityType,
                        platform = LiveActivitySubscriptionPlatform.ANDROID,
                        deviceUid = deviceUid,
                        appIdentifier = appContext.packageName,
                        attributes = Optional.presentIfNotNull(update.attributes),
                        state = Optional.Present(update.state),
                    )
                ),
                onError = { DashXLog.e(TAG, "DashX did not record Live Update ${update.activityKey}: ${it.message}") }
            ) { response ->
                val run = response.data?.upsertLiveActivitySubscription?.liveActivityId?.toString()
                    ?: return@executeMutation
                if (LiveUpdateStore.get(appContext).attachRun(update.activityKey, update.timestamp, run)) {
                    reportDismissedOrPersist(appContext, update.activityKey, run)
                }
            }
        }
    }

    /**
     * Reports a dismissal now when DashX is ready, else saves it for after configure(): a swipe
     * can wake the process just for this receiver.
     */
    fun reportDismissedOrPersist(context: Context, activityKey: String, liveActivityId: String?) {
        if (DashX.isConfigured() && DashX.isStorageReady()) {
            reportDismissed(context, activityKey, liveActivityId, DashX.account.get().uid)
        } else {
            try {
                PendingNotificationTracker.enqueueLiveUpdateDismissal(context, activityKey, liveActivityId)
            } catch (t: Throwable) {
                DashXLog.e(TAG, "Failed to persist a Live Update dismissal: ${t.message ?: t::class.java.simpleName}")
            }
        }
    }

    fun reportDismissed(context: Context, activityKey: String, liveActivityId: String?, accountUid: String?) {
        if (accountUid == null && DashX.account.get().identityToken == null) {
            DashXLog.d(TAG, "No identified user; the dismissal of $activityKey is not reported")
            return
        }
        val deviceUid = getDeviceId(context).takeIf { it.isNotEmpty() } ?: return
        DashX.executeMutation(
            TrackLiveActivityEventMutation(
                TrackLiveActivityEventInput(
                    accountUid = Optional.presentIfNotNull(accountUid),
                    activityKey = activityKey,
                    liveActivityId = Optional.presentIfNotNull(liveActivityId),
                    platform = LiveActivitySubscriptionPlatform.ANDROID,
                    deviceUid = deviceUid,
                    kind = LiveActivityEventKind.DISMISSED,
                )
            ),
            onError = { error ->
                DashXLog.e(TAG, "Failed to report the dismissal of $activityKey: ${error.message}")
                // Kept for the next launch: sent again now, it would fail the same way. Without a
                // uid it could replay as whoever is signed in then.
                if (error.isRetryable && accountUid != null) {
                    runCatching {
                        PendingNotificationTracker.enqueueLiveUpdateDismissal(
                            context, activityKey, liveActivityId, replayNow = false, accountUid = accountUid
                        )
                    }
                }
            }
        ) {}
    }
}
