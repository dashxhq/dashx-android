package com.dashx.android.push

import android.content.Context
import com.dashx.android.DashX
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

    private const val MAX_CHECKED_KEYS = 100

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }
    private val handlers = ConcurrentHashMap<String, DashXLiveNotificationHandler>()

    /**
     * Off the caller's thread, since rendering may download a large icon, and one call at a time in
     * call order, so an update never misses the start before it or posts after the end after it.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    internal var clock: () -> Long = { System.currentTimeMillis() / 1000 }

    private fun isForeground(): Boolean = DashX.pushRuntime.get().isForeground

    /** What DashX recorded for a Live Notification the app started. */
    internal data class Joined(
        val liveNotificationId: String,
        val dismissed: Boolean,
        val dismissalScope: DashXLiveNotificationDismissalScope,
        val dismissalHoldSeconds: Int?,
        val heldUntil: Long?,
    )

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
        val store = LiveNotificationStore.get(context)
        when (store.admitPush(update, now, isForeground())) {
            LiveNotificationStore.PushDecision.DROP ->
                DashXLog.d(TAG, "Dropped Live Notification ${update.notificationKey} #${update.sequence}")
            LiveNotificationStore.PushDecision.SHOW ->
                LiveNotificationRenderer.show(context, update, handlers[update.notificationType], now)
            LiveNotificationStore.PushDecision.DEFER -> {
                LiveNotificationRenderer.cancel(context, update.notificationKey)
                if (!isForeground()) showDeferred(context)
            }
        }
    }

    fun start(
        context: Context,
        notificationKey: String,
        notificationType: String,
        state: JsonObject,
        attributes: JsonObject?,
        options: DashXLiveNotificationOptions = DashXLiveNotificationOptions.DEFAULT,
    ) {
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
            if (LiveNotificationStore.get(appContext).hold(notificationKey, now) != null) {
                DashXLog.d(TAG, "The user dismissed Live Notification $notificationKey and it is held; not started")
                return@launch
            }
            showNow(appContext, update)
            LiveNotificationReporting.join(appContext, update, options)
        }
    }

    /**
     * DashX recorded a card the app started. A run this device dismissed already is removed, and a
     * swipe made before DashX named the run is reported now that its scope is known.
     */
    fun onJoined(context: Context, update: DashXLiveNotification, joined: Joined) {
        val appContext = context.applicationContext
        scope.launch {
            val store = LiveNotificationStore.get(appContext)
            val key = update.notificationKey
            val run = joined.liveNotificationId
            val swiped = store.attachRun(key, update.timestamp, run, joined.dismissalScope, joined.dismissalHoldSeconds)
            if (joined.dismissed) {
                if (store.shown(key)?.liveNotificationId == run) {
                    store.markDismissed(key, run, clock())
                    LiveNotificationRenderer.cancel(appContext, key)
                }
                joined.heldUntil?.let { store.recordHold(key, run, it) }
                return@launch
            }
            if (swiped) {
                store.holdDismissedRun(key, run, clock())
                LiveNotificationReporting.reportDismissedOrPersist(appContext, key, run)
            }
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
        val now = clock()
        val shown = store.shown(notificationKey)
        val stillShown = cardTimestamp == null || shown?.timestamp == cardTimestamp
        // The system removes a card at its timeout through the same intent.
        if (stillShown && shown?.expiresAt?.let { it <= now } == true) {
            DashXLog.d(TAG, "Live Notification $notificationKey timed out; not a dismissal")
            return
        }
        val run = liveNotificationId ?: shown?.liveNotificationId?.takeIf { stillShown }
        if (run == null && !stillShown) {
            DashXLog.d(TAG, "The run of the dismissed Live Notification $notificationKey is unknown; not reported")
            DashX.dispatchLiveNotificationDismissed(notificationKey, null)
            return
        }
        store.markDismissed(notificationKey, run, now)
        // A card the app started is recorded by its join, which holds and reports the swipe once it returns.
        val awaitingJoin = run == null && store.awaitingJoin(notificationKey)
        if (run != null) store.holdDismissedRun(notificationKey, run, now)
        DashX.dispatchLiveNotificationDismissed(notificationKey, run)
        if (awaitingJoin) return
        LiveNotificationReporting.reportDismissedOrPersist(context, notificationKey, run)
    }

    fun isDismissed(context: Context, notificationKey: String): Boolean =
        runCatching { LiveNotificationStore.get(context).isUserDismissed(notificationKey, clock()) }
            .onFailure { DashXLog.e(TAG, "Cannot read Live Notification $notificationKey: ${it.message}") }
            .getOrDefault(false)

    fun onForeground(context: Context) = syncHolds(context)

    /** Shows what was deferred while the app was in the foreground. */
    fun onBackground(context: Context) {
        val appContext = context.applicationContext
        scope.launch {
            runCatching { showDeferred(appContext) }
                .onFailure { DashXLog.e(TAG, "Failed to show deferred Live Notifications: ${it.message}") }
        }
    }

    /**
     * Asks DashX which of this device's holds it still keeps, and forgets the others, unless DashX
     * has not heard of them yet. A failure leaves the holds for the next check.
     */
    fun syncHolds(context: Context) {
        val appContext = context.applicationContext
        scope.launch {
            val store = LiveNotificationStore.get(appContext)
            val holds = runCatching { store.holds(clock()) }.getOrElse { return@launch }
            holds.keys.chunked(MAX_CHECKED_KEYS).forEach { keys ->
                LiveNotificationReporting.checkDismissals(appContext, keys) { heldUntil ->
                    scope.launch { store.applyCheck(holds.filterKeys { it in keys }, heldUntil) }
                }
            }
        }
    }

    /** The user signed out: the cards shown for them leave the device, unreported, and their holds go. */
    fun endAll(context: Context) {
        val appContext = context.applicationContext
        scope.launch {
            // The preferences are unavailable before the first unlock in a direct-boot-aware host.
            runCatching {
                val store = LiveNotificationStore.get(appContext)
                store.clearHolds()
                store.dismissAll(clock()).forEach { LiveNotificationRenderer.cancel(appContext, it) }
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
            val revised = revise(shown)
            // A card the user swiped away stays gone; only a new start shows the key again.
            if (store.isDismissed(notificationKey)) {
                if (revised.event == DashXLiveNotification.Event.END) store.markEnded(notificationKey)
                return@launch
            }
            showNow(appContext, revised)
        }
    }

    private fun showNow(appContext: Context, update: DashXLiveNotification) {
        val now = clock()
        val defer = update.presence == DashXLiveNotificationPresence.WHILE_AWAY && isForeground()
        LiveNotificationStore.get(appContext).recordLocal(update, now, defer)
        if (defer) {
            LiveNotificationRenderer.cancel(appContext, update.notificationKey)
        } else {
            LiveNotificationRenderer.show(appContext, update, handlers[update.notificationType], now)
        }
    }

    private fun showDeferred(appContext: Context) {
        val now = clock()
        LiveNotificationStore.get(appContext).takeDeferred(now).forEach { update ->
            LiveNotificationRenderer.show(appContext, update, handlers[update.notificationType], now)
        }
    }
}
