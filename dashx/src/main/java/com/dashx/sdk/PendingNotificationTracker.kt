package com.dashx.android

import android.content.Context
import android.content.SharedPreferences
import com.dashx.android.graphql.generated.type.TrackMessageStatus
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.format.DateTimeFormatter

/**
 * Durable store for notification tracking captured before [DashX.configure] runs — e.g. a push that
 * cold-starts the app straight into the SDK's receiver. Persists to SharedPreferences (only needs a
 * [Context]) so entries survive process death, and replays them with their original timestamps once
 * configured. Persist and flush coordinate under [lock] with a post-persist re-check so an entry
 * written during the configure/flush handoff is never stranded (see [append]). Best-effort:
 * bounded and cleared on flush.
 */
internal object PendingNotificationTracker {

    private const val PREFS_NAME = "com.dashx.android.pending_notification_tracking"
    private const val PREFS_KEY = "pending_entries"
    private const val MAX_ENTRIES = 100
    private const val tag = "PendingNotificationTracker"

    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private val entryListSerializer = ListSerializer(Entry.serializer())

    @Serializable
    internal data class Entry(
        val kind: String,
        val timestamp: String,
        val messageId: String? = null,
        val status: String? = null,
        val event: String? = null,
        val data: Map<String, String>? = null,
        /** The campaign when the event happened, sent on replay. */
        val campaign: DashXCampaign? = null,
        val notificationKey: String? = null,
        /** The run whose Live Notification was dismissed, when DashX sent it. */
        val liveNotificationId: String? = null,
        /** The account that dismissed it, when known; replayed as that account, not the current one. */
        val accountUid: String? = null
    ) {
        companion object {
            const val KIND_MESSAGE = "message"
            const val KIND_EVENT = "event"
            const val KIND_LIVE_NOTIFICATION_DISMISSAL = "live_notification_dismissal"
        }
    }

    /** Persistence backend. Production uses SharedPreferences; tests inject an in-memory fake. */
    internal interface PendingStore {
        fun read(): List<Entry>
        fun write(entries: List<Entry>)
    }

    // --- Seams (production defaults call into DashX / real prefs; overridden in tests) ---

    private val defaultEventReplay: (String, HashMap<String, String>, DashXCampaign?, Pair<String?, String?>?) -> Unit =
        { event, data, campaign, identity ->
            DashX.trackJob(event, data, campaignSnapshot = CampaignSnapshot(campaign), identityOverride = identity)
        }

    /**
     * Whether an entry can be replayed now. Not while configure() is still loading the stored
     * account: the entry belongs to that account, and configure() replays it once it is known.
     */
    internal var isConfiguredProvider: () -> Boolean = { DashX.isConfigured() && DashX.isStorageReady() }
    /** The account entries recorded before configure() belong to; see [DashX.startupReplayIdentity]. */
    internal var replayIdentityProvider: () -> Pair<String?, String?>? = { DashX.startupReplayIdentity() }
    internal var messageReplay: (String, TrackMessageStatus, String) -> Unit =
        { id, status, timestamp -> DashX.trackMessage(id, status, timestamp) }
    /** The last argument is the account the event belongs to, or null for the one current at replay. */
    internal var eventReplay: (String, HashMap<String, String>, DashXCampaign?, Pair<String?, String?>?) -> Unit =
        defaultEventReplay
    private val defaultLiveNotificationDismissalReplay: (String, String?, String?) -> Unit =
        { notificationKey, liveNotificationId, accountUid ->
            DashX.applicationContext()?.let {
                LiveNotificationReporting.reportDismissed(it, notificationKey, liveNotificationId, accountUid)
            }
        }
    /** The notification key, the run dismissed, then the account uid the dismissal belongs to. */
    internal var liveNotificationDismissalReplay: (String, String?, String?) -> Unit = defaultLiveNotificationDismissalReplay

    internal fun resetSeamsForTesting() {
        isConfiguredProvider = { DashX.isConfigured() && DashX.isStorageReady() }
        replayIdentityProvider = { DashX.startupReplayIdentity() }
        messageReplay = { id, status, timestamp -> DashX.trackMessage(id, status, timestamp) }
        eventReplay = defaultEventReplay
        liveNotificationDismissalReplay = defaultLiveNotificationDismissalReplay
    }

    // --- Public API (production, Context-backed) ---

    fun enqueueMessage(context: Context, id: String, status: TrackMessageStatus) =
        enqueueMessage(SharedPrefsStore(context), id, status)

    fun enqueueEvent(context: Context, event: String, data: HashMap<String, String>, campaign: DashXCampaign? = null) =
        enqueueEvent(SharedPrefsStore(context), event, data, campaign)

    /** [replayNow] false keeps it for the next configure(), as for one that just failed to send. */
    fun enqueueLiveNotificationDismissal(
        context: Context,
        notificationKey: String,
        liveNotificationId: String?,
        replayNow: Boolean = true,
        accountUid: String? = null
    ) = enqueueLiveNotificationDismissal(SharedPrefsStore(context), notificationKey, liveNotificationId, replayNow, accountUid)

    /**
     * [replayIdentity] is the account the entries belong to when that is not the current one:
     * configure() loads the stored account in the background, and the host may have signed in as
     * someone else by the time the entries recorded before it are replayed.
     */
    fun flush(context: Context, replayIdentity: Pair<String?, String?>? = null) =
        flush(SharedPrefsStore(context), replayIdentity)

    // --- Core (store-backed, unit-testable without Android) ---

    internal fun enqueueMessage(store: PendingStore, id: String, status: TrackMessageStatus) {
        append(
            store,
            Entry(
                kind = Entry.KIND_MESSAGE,
                timestamp = nowIso(),
                messageId = id,
                status = status.rawValue
            )
        )
    }

    internal fun enqueueEvent(
        store: PendingStore,
        event: String,
        data: HashMap<String, String>,
        campaign: DashXCampaign? = null
    ) {
        append(
            store,
            Entry(
                kind = Entry.KIND_EVENT,
                // Navigation events stamp their tap time into `data["timestamp"]`; preserve it.
                timestamp = data["timestamp"] ?: nowIso(),
                event = event,
                data = data,
                campaign = campaign
            )
        )
    }

    internal fun enqueueLiveNotificationDismissal(
        store: PendingStore,
        notificationKey: String,
        liveNotificationId: String?,
        replayNow: Boolean = true,
        accountUid: String? = null
    ) {
        append(
            store,
            Entry(
                kind = Entry.KIND_LIVE_NOTIFICATION_DISMISSAL,
                timestamp = nowIso(),
                notificationKey = notificationKey,
                liveNotificationId = liveNotificationId,
                accountUid = accountUid
            ),
            replayNow
        )
    }

    /** Replay everything persisted, then clear — atomically under [lock] so concurrent flushes
     *  can't double-send. Called after configure() (from [DashX.init]) and from [append]. */
    internal fun flush(store: PendingStore, replayIdentity: Pair<String?, String?>? = null) {
        val entries = synchronized(lock) {
            val current = store.read()
            if (current.isEmpty()) return
            store.write(emptyList())
            current
        }

        for (entry in entries) {
            replay(entry, replayIdentity)
        }
    }

    private fun append(store: PendingStore, entry: Entry, replayNow: Boolean = true) {
        synchronized(lock) {
            val current = store.read().toMutableList()
            current.add(entry)
            while (current.size > MAX_ENTRIES) {
                current.removeAt(0)
            }
            store.write(current)
        }

        // Close the configure/flush handoff race: if configure()'s flush ran before this entry was
        // persisted (saw an empty store), it would sit pending until the next configure(). Re-check
        // and self-flush; [flush] clears under [lock], so a double-take is a harmless no-op.
        if (replayNow && isConfiguredProvider()) {
            flush(store, replayIdentityProvider())
        }
    }

    private fun replay(entry: Entry, replayIdentity: Pair<String?, String?>?) {
        try {
            when (entry.kind) {
                Entry.KIND_MESSAGE -> {
                    val id = entry.messageId ?: return
                    messageReplay(id, TrackMessageStatus.safeValueOf(entry.status ?: ""), entry.timestamp)
                }
                Entry.KIND_EVENT -> {
                    val event = entry.event ?: return
                    eventReplay(event, HashMap(entry.data ?: emptyMap()), entry.campaign, replayIdentity)
                }
                Entry.KIND_LIVE_NOTIFICATION_DISMISSAL -> {
                    val notificationKey = entry.notificationKey ?: return
                    liveNotificationDismissalReplay(
                        notificationKey,
                        entry.liveNotificationId,
                        entry.accountUid ?: replayIdentity?.first ?: DashX.account.get().uid
                    )
                }
            }
        } catch (e: Throwable) {
            DashXLog.e(tag, "Failed to replay pending ${entry.kind}: ${e.message}")
        }
    }

    private fun nowIso(): String = DateTimeFormatter.ISO_INSTANT.format(Instant.now())

    private class SharedPrefsStore(context: Context) : PendingStore {
        private val prefs: SharedPreferences =
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        override fun read(): List<Entry> {
            val raw = prefs.getString(PREFS_KEY, null) ?: return emptyList()
            return try {
                json.decodeFromString(entryListSerializer, raw)
            } catch (e: Throwable) {
                DashXLog.e(tag, "Failed to read pending tracking: ${e.message}")
                emptyList()
            }
        }

        override fun write(entries: List<Entry>) {
            prefs.edit().putString(PREFS_KEY, json.encodeToString(entryListSerializer, entries)).apply()
        }
    }
}
