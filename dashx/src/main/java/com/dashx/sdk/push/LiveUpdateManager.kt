package com.dashx.android.push

import android.content.Context
import com.dashx.android.DashXLog
import com.dashx.android.LiveUpdateReporting
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Receives Live Updates from DashX and from the app, and shows the newest of each activity. */
internal object LiveUpdateManager {
    private const val TAG = "LiveUpdateManager"

    /** How long an activity the app starts runs without an end, as DashX records it. */
    internal const val LOCAL_LIFETIME_SECONDS = 8L * 60 * 60

    private val json = Json { ignoreUnknownKeys = true }
    private val handlers = ConcurrentHashMap<String, DashXLiveUpdateHandler>()

    /**
     * Off the caller's thread, since rendering may download a large icon, and one call at a time in
     * call order, so an update never misses the start before it or posts after the end after it.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    internal var clock: () -> Long = { System.currentTimeMillis() / 1000 }

    fun registerHandler(activityType: String, handler: DashXLiveUpdateHandler) {
        handlers[activityType] = handler
    }

    fun unregisterHandler(activityType: String) {
        handlers.remove(activityType)
    }

    fun parse(raw: String): DashXLiveUpdate? = try {
        json.decodeFromString(DashXLiveUpdate.serializer(), raw)
    } catch (t: Throwable) {
        DashXLog.e(TAG, "Failed to parse Live Update: ${t.message}")
        null
    }

    /** Runs on the FCM thread, which a push already holds for its handling. */
    fun handlePush(context: Context, raw: String) {
        val update = parse(raw) ?: return
        val now = clock()
        if (!LiveUpdateStore.get(context).admit(update, now)) {
            DashXLog.d(TAG, "Dropped Live Update ${update.activityKey} #${update.sequence}")
            return
        }
        LiveUpdateRenderer.show(context, update, handlers[update.activityType], now)
    }

    fun start(context: Context, activityKey: String, activityType: String, state: JsonObject, attributes: JsonObject?) {
        val now = clock()
        val update = DashXLiveUpdate(
            activityKey = activityKey,
            activityType = activityType,
            event = DashXLiveUpdate.Event.START,
            timestamp = now,
            expiresAt = now + LOCAL_LIFETIME_SECONDS,
            state = state,
            attributes = attributes ?: JsonObject(emptyMap()),
        )
        val appContext = context.applicationContext
        // Recorded before the join starts, so its answer finds the card to name its run.
        scope.launch {
            showNow(appContext, update)
            LiveUpdateReporting.join(appContext, update)
        }
    }

    fun update(context: Context, activityKey: String, state: JsonObject) {
        reviseLocal(context, activityKey) { shown ->
            shown.copy(event = DashXLiveUpdate.Event.UPDATE, state = state, alert = null)
        }
    }

    fun end(context: Context, activityKey: String, state: JsonObject?, dismissPolicy: DashXLiveUpdateDismissPolicy) {
        reviseLocal(context, activityKey) { shown ->
            val now = clock()
            shown.copy(
                event = DashXLiveUpdate.Event.END,
                state = state ?: shown.state,
                alert = null,
                dismissPolicy = dismissPolicy,
                dismissAt = when (dismissPolicy.kind) {
                    DashXLiveUpdateDismissPolicy.Kind.DEFAULT -> null
                    DashXLiveUpdateDismissPolicy.Kind.IMMEDIATE -> now
                    DashXLiveUpdateDismissPolicy.Kind.AFTER_SECONDS -> now + (dismissPolicy.afterSeconds ?: 0)
                },
            )
        }
    }

    /**
     * The user swiped a running activity away: DashX stops sending that run to this device. The
     * card names its run, or for one the app started, its revision, whose run DashX may have
     * named since; a card no longer recorded whose run is unknown is not reported, as DashX would
     * take it for the key's latest run.
     */
    fun onDismissed(context: Context, activityKey: String, liveActivityId: String?, cardTimestamp: Long?) {
        val store = LiveUpdateStore.get(context)
        val shown = store.shown(activityKey)
        val stillShown = cardTimestamp == null || shown?.timestamp == cardTimestamp
        val run = liveActivityId ?: shown?.liveActivityId?.takeIf { stillShown }
        if (run == null && !stillShown) {
            DashXLog.d(TAG, "The run of the dismissed Live Update $activityKey is unknown; not reported")
            return
        }
        store.markDismissed(activityKey, run, clock())
        // A card the app started is recorded by its join, which reports the swipe once it returns.
        if (run == null && store.awaitingJoin(activityKey)) return
        LiveUpdateReporting.reportDismissedOrPersist(context, activityKey, run)
    }

    /** The user signed out: the cards shown for them leave the device, unreported. */
    fun endAll(context: Context) {
        val appContext = context.applicationContext
        scope.launch {
            // The preferences are unavailable before the first unlock in a direct-boot-aware host.
            runCatching {
                LiveUpdateStore.get(appContext).dismissAll(clock()).forEach { LiveUpdateRenderer.cancel(appContext, it) }
            }.onFailure { DashXLog.e(TAG, "Failed to remove Live Updates on sign-out: ${it.message}") }
        }
    }

    private fun reviseLocal(context: Context, activityKey: String, revise: (DashXLiveUpdate) -> DashXLiveUpdate) {
        val appContext = context.applicationContext
        scope.launch {
            val store = LiveUpdateStore.get(appContext)
            val shown = store.shown(activityKey)
            if (shown == null) {
                DashXLog.e(TAG, "No Live Update $activityKey is shown on this device")
                return@launch
            }
            // A card the user swiped away stays gone; only a new start shows the key again.
            if (store.isDismissed(activityKey)) return@launch
            showNow(appContext, revise(shown))
        }
    }

    private fun showNow(appContext: Context, update: DashXLiveUpdate) {
        val now = clock()
        LiveUpdateStore.get(appContext).recordLocal(update, now)
        LiveUpdateRenderer.show(appContext, update, handlers[update.activityType], now)
    }
}
