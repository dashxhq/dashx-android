package com.dashx.android

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.math.min
import kotlin.math.pow

/**
 * Offline event queue with persistence and exponential-backoff retry.
 *
 * When the network is unavailable or a track call fails, events are enqueued here.
 * They are persisted to SharedPreferences so they survive app restarts.
 * On flush (called after configure or when network becomes available), events are
 * replayed one-at-a-time through [trackFunction] preserving the original identity
 * and time captured when track() was called.
 */
class EventQueue private constructor() {

    companion object {
        @Volatile
        private var instance: EventQueue? = null

        private const val PREFS_NAME = "com.dashx.android.event_queue"
        private const val PREFS_KEY_EVENTS = "queued_events"

        const val MAX_QUEUE_SIZE = 1000
        const val MAX_RETRIES = 10
        private const val BASE_RETRY_INTERVAL_MS = 2000L
        private const val MAX_DELAY_MS = 300_000L // 5 minutes

        fun shared(): EventQueue {
            return instance ?: synchronized(this) {
                instance ?: EventQueue().also { instance = it }
            }
        }

        /** Visible for testing — resets singleton. */
        internal fun resetForTesting() {
            instance?.stop()
            instance = null
        }
    }

    @Serializable
    data class QueuedEvent(
        val event: String,
        val dataJson: String? = null,
        val accountUid: String? = null,
        val accountAnonymousUid: String? = null,
        /** When track() was called, sent as the event's timestamp on replay. Named for the stored key. */
        val enqueuedAt: Long = System.currentTimeMillis(),
        var retryCount: Int = 0
    )

    /**
     * What the queue stores: [QueuedEvent]'s fields under the same keys, so queues saved by earlier
     * versions still load, plus the campaign the event was tracked with. Internal so [QueuedEvent]
     * keeps its public shape.
     */
    @Serializable
    internal data class QueueRecord(
        val event: String,
        val dataJson: String? = null,
        val accountUid: String? = null,
        val accountAnonymousUid: String? = null,
        val enqueuedAt: Long = System.currentTimeMillis(),
        var retryCount: Int = 0,
        val campaign: DashXCampaign? = null
    )

    /**
     * Guards [pendingEvents], [scope], [retryJob], each event's retryCount and every disk write. Insertion,
     * eviction, the worker's removal and reload never interleave, and the last write is the latest state.
     */
    private val lock = Any()
    private val pendingEvents = ArrayList<QueueRecord>()
    private var scope = newScope()
    private var retryJob: Job? = null
    private var prefs: SharedPreferences? = null
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * The function used to replay events. Set by [DashX.configure].
     * Signature: (event, dataJson, accountUid, accountAnonymousUid, enqueuedAt) -> success
     */
    var trackFunction: (suspend (String, String?, String?, String?, Long) -> Boolean)? = null

    /** The [trackFunction] [setTrackFunctions] installed, replaced by [campaignTrackFunction] on replay. */
    private var defaultTrackFunction: (suspend (String, String?, String?, String?, Long) -> Boolean)? = null

    /** Replays with the event's campaign while [trackFunction] is still the one [setTrackFunctions] installed. */
    private var campaignTrackFunction: (suspend (String, String?, String?, String?, Long, DashXCampaign?) -> Boolean)? = null

    /**
     * Installs the SDK's replay. [trackFunction] stays public and in charge: a caller that later
     * replaces or clears it gets the five-parameter replay it had before campaigns.
     */
    internal fun setTrackFunctions(
        withCampaign: suspend (String, String?, String?, String?, Long, DashXCampaign?) -> Boolean
    ) {
        val plain: suspend (String, String?, String?, String?, Long) -> Boolean =
            { event, dataJson, accountUid, accountAnonymousUid, enqueuedAt ->
                withCampaign(event, dataJson, accountUid, accountAnonymousUid, enqueuedAt, null)
            }
        campaignTrackFunction = withCampaign
        defaultTrackFunction = plain
        trackFunction = plain
    }

    /** Must be called once from [DashX.configure] to enable persistence. */
    fun configure(context: Context) {
        configure(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
    }

    internal fun configure(preferences: SharedPreferences) {
        synchronized(lock) {
            // [DashX.shutdown] stops the queue and documents configure() as the way back.
            if (!scope.isActive) scope = newScope()
            prefs = preferences
            loadFromDisk()
        }
    }

    fun enqueue(
        event: String,
        dataJson: String? = null,
        accountUid: String? = null,
        accountAnonymousUid: String? = null,
        occurredAt: Long = System.currentTimeMillis()
    ) {
        enqueueWithCampaign(event, dataJson, accountUid, accountAnonymousUid, occurredAt, null)
    }

    /** As [enqueue], with the campaign the event was tracked with. */
    internal fun enqueueWithCampaign(
        event: String,
        dataJson: String?,
        accountUid: String?,
        accountAnonymousUid: String?,
        occurredAt: Long,
        campaign: DashXCampaign?
    ) {
        synchronized(lock) {
            if (pendingEvents.size >= MAX_QUEUE_SIZE) {
                pendingEvents.removeAt(0) // drop oldest (FIFO eviction)
            }
            pendingEvents.add(
                QueueRecord(
                    event = event,
                    dataJson = dataJson,
                    accountUid = accountUid,
                    accountAnonymousUid = accountAnonymousUid,
                    enqueuedAt = occurredAt,
                    campaign = campaign
                )
            )
            saveToDisk()
            ensureFlushing()
        }
    }

    /** Attempt to send all queued events, one at a time. */
    fun flush() {
        synchronized(lock) {
            retryJob?.cancel()
            retryJob = scope.launch { flushSequentially() }
        }
    }

    fun size(): Int = synchronized(lock) { pendingEvents.size }

    /** Stops sending until the next [configure]. Events queued meanwhile are kept and saved. */
    fun stop() {
        synchronized(lock) {
            retryJob?.cancel()
            scope.cancel()
        }
    }

    // ---- Internal ----

    private fun newScope() = CoroutineScope(Dispatchers.IO + SupervisorJob())

    /**
     * Starts the worker unless one is running. A running worker keeps its backoff: restarting it per
     * enqueue would retry immediately for every event tracked during an outage.
     */
    private fun ensureFlushing() {
        synchronized(lock) {
            if (retryJob?.isActive == true) return
            retryJob = scope.launch { flushSequentially() }
        }
    }

    private suspend fun flushSequentially() {
        val self = currentCoroutineContext()[Job]
        while (true) {
            // Finding the queue empty and giving up the worker slot happen under one lock, so an
            // event enqueued as the worker drains always finds either this worker or no worker.
            val head = synchronized(lock) {
                pendingEvents.firstOrNull().also { if (it == null && retryJob === self) retryJob = null }
            } ?: return

            if (head.retryCount >= MAX_RETRIES) {
                DashXLog.e("EventQueue", "Dropping event '${head.event}' after $MAX_RETRIES retries")
                synchronized(lock) {
                    pendingEvents.removeIf { it === head }
                    saveToDisk()
                }
                continue
            }

            val fn = trackFunction
            if (fn == null) {
                DashXLog.e("EventQueue", "trackFunction not set, cannot flush")
                return
            }
            val withCampaign = campaignTrackFunction.takeIf { fn === defaultTrackFunction }

            val success = try {
                if (withCampaign != null) {
                    withCampaign(head.event, head.dataJson, head.accountUid, head.accountAnonymousUid, head.enqueuedAt, head.campaign)
                } else {
                    fn(head.event, head.dataJson, head.accountUid, head.accountAnonymousUid, head.enqueuedAt)
                }
            } catch (_: Throwable) {
                false
            }

            val attempt = synchronized(lock) {
                // By identity: a concurrent enqueue's FIFO eviction may already have removed the head.
                if (success) pendingEvents.removeIf { it === head } else head.retryCount++
                saveToDisk()
                head.retryCount
            }
            if (!success) {
                val delayMs = calculateBackoff(attempt)
                DashXLog.d("EventQueue", "Retrying '${head.event}' in ${delayMs}ms (attempt $attempt)")
                delay(delayMs)
                // Loop will re-check head (which may now exceed MAX_RETRIES)
            }
        }
    }

    internal fun calculateBackoff(retryCount: Int): Long {
        val delay = BASE_RETRY_INTERVAL_MS * 2.0.pow(retryCount.toDouble())
        val jitter = (Math.random() * 1000).toLong()
        return min(delay.toLong() + jitter, MAX_DELAY_MS)
    }

    /** Caller holds [lock]. */
    private fun loadFromDisk() {
        val raw = prefs?.getString(PREFS_KEY_EVENTS, null) ?: return
        try {
            val events = json.decodeFromString<List<QueueRecord>>(raw)
            pendingEvents.clear()
            pendingEvents.addAll(events)
        } catch (e: Throwable) {
            DashXLog.e("EventQueue", "Failed to load event queue: ${e.message}")
        }
    }

    /** Caller holds [lock], so writes land in the order the queue changed. */
    private fun saveToDisk() {
        val p = prefs ?: return
        try {
            val raw = json.encodeToString(pendingEvents.toList())
            p.edit().putString(PREFS_KEY_EVENTS, raw).apply()
        } catch (e: Throwable) {
            DashXLog.e("EventQueue", "Failed to save event queue: ${e.message}")
        }
    }
}
