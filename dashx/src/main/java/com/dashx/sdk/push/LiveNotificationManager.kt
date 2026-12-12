package com.dashx.android.push

import android.content.Context
import com.dashx.android.DashXLog
import com.dashx.android.LiveNotificationReporting
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Receives Live Notifications from DashX and from the app, and shows the newest revision of each. */
internal object LiveNotificationManager {
    private const val TAG = "LiveNotificationManager"

    /** How long a Live Notification the app starts runs without an end, as DashX records it. */
    internal const val LOCAL_LIFETIME_SECONDS = 8L * 60 * 60

    private val json = Json { ignoreUnknownKeys = true }
    private val handlers = ConcurrentHashMap<String, DashXLiveNotificationHandler>()

    /**
     * Off the caller's thread, since rendering may download a large icon, and one call at a time in
     * call order, so an update never misses the start before it or posts after the end after it.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    internal var clock: () -> Long = { System.currentTimeMillis() / 1000 }

    fun registerHandler(notificationType: String, handler: DashXLiveNotificationHandler) {
        handlers[notificationType] = handler
    }

    fun unregisterHandler(notificationType: String) {
        handlers.remove(notificationType)
    }

    fun parse(raw: String): DashXLiveNotification? = try {
        json.decodeFromString(DashXLiveNotification.serializer(), raw)
    } catch (t: Throwable) {
        DashXLog.e(TAG, "Failed to parse Live Notification: ${t.message}")
        null
    }

    /** Runs on the FCM thread, which a push already holds for its handling. */
    fun handlePush(context: Context, raw: String) {
        val update = parse(raw) ?: return
        val now = clock()
        if (!LiveNotificationStore.get(context).admit(update, now)) {
            DashXLog.d(TAG, "Dropped Live Notification ${update.notificationKey} #${update.sequence}")
            return
        }
        LiveNotificationRenderer.show(context, update, handlers[update.notificationType], now)
    }

    fun start(context: Context, notificationKey: String, notificationType: String, state: JsonObject, attributes: JsonObject?) {
        val now = clock()
        val update = DashXLiveNotification(
            notificationKey = notificationKey,
            notificationType = notificationType,
            event = DashXLiveNotification.Event.START,
            timestamp = now,
            expiresAt = now + LOCAL_LIFETIME_SECONDS,
            state = state,
            attributes = attributes ?: JsonObject(emptyMap()),
        )
        val appContext = context.applicationContext
        // Recorded before the join starts, so its answer finds the card to name its run.
        scope.launch {
            showNow(appContext, update)
            LiveNotificationReporting.join(appContext, update)
        }
    }

    fun update(context: Context, notificationKey: String, state: JsonObject) {
        reviseLocal(context, notificationKey) { shown ->
            shown.copy(event = DashXLiveNotification.Event.UPDATE, state = state, alert = null)
        }
    }

    fun end(context: Context, notificationKey: String, state: JsonObject?, dismissPolicy: DashXLiveNotificationDismissPolicy) {
        reviseLocal(context, notificationKey) { shown ->
            val now = clock()
            shown.copy(
                event = DashXLiveNotification.Event.END,
                state = state ?: shown.state,
                alert = null,
                dismissPolicy = dismissPolicy,
                dismissAt = when (dismissPolicy.kind) {
                    DashXLiveNotificationDismissPolicy.Kind.DEFAULT -> null
                    DashXLiveNotificationDismissPolicy.Kind.IMMEDIATE -> now
                    DashXLiveNotificationDismissPolicy.Kind.AFTER_SECONDS -> now + (dismissPolicy.afterSeconds ?: 0)
                },
            )
        }
    }

    /**
     * The user swiped a running Live Notification away: DashX stops sending that run to this
     * device. The card names its run, or for one the app started, its revision, whose run DashX may
     * have named since; a card no longer recorded whose run is unknown is not reported, as DashX
     * would take it for the key's latest run.
     */
    fun onDismissed(context: Context, notificationKey: String, liveNotificationId: String?, cardTimestamp: Long?) {
        val store = LiveNotificationStore.get(context)
        val shown = store.shown(notificationKey)
        val stillShown = cardTimestamp == null || shown?.timestamp == cardTimestamp
        val run = liveNotificationId ?: shown?.liveNotificationId?.takeIf { stillShown }
        if (run == null && !stillShown) {
            DashXLog.d(TAG, "The run of the dismissed Live Notification $notificationKey is unknown; not reported")
            return
        }
        store.markDismissed(notificationKey, run, clock())
        // A card the app started is recorded by its join, which reports the swipe once it returns.
        if (run == null && store.awaitingJoin(notificationKey)) return
        LiveNotificationReporting.reportDismissedOrPersist(context, notificationKey, run)
    }

    /** The user signed out: the cards shown for them leave the device, unreported. */
    fun endAll(context: Context) {
        val appContext = context.applicationContext
        scope.launch {
            // The preferences are unavailable before the first unlock in a direct-boot-aware host.
            runCatching {
                LiveNotificationStore.get(appContext).dismissAll(clock()).forEach { LiveNotificationRenderer.cancel(appContext, it) }
            }.onFailure { DashXLog.e(TAG, "Failed to remove Live Notifications on sign-out: ${it.message}") }
        }
    }

    private fun reviseLocal(context: Context, notificationKey: String, revise: (DashXLiveNotification) -> DashXLiveNotification) {
        val appContext = context.applicationContext
        scope.launch {
            val store = LiveNotificationStore.get(appContext)
            val shown = store.shown(notificationKey)
            if (shown == null) {
                DashXLog.e(TAG, "No Live Notification $notificationKey is shown on this device")
                return@launch
            }
            // A card the user swiped away stays gone; only a new start shows the key again.
            if (store.isDismissed(notificationKey)) return@launch
            showNow(appContext, revise(shown))
        }
    }

    private fun showNow(appContext: Context, update: DashXLiveNotification) {
        val now = clock()
        LiveNotificationStore.get(appContext).recordLocal(update, now)
        LiveNotificationRenderer.show(appContext, update, handlers[update.notificationType], now)
    }
}
