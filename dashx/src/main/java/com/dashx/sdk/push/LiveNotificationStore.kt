package com.dashx.android.push

import android.content.Context
import android.content.SharedPreferences
import com.dashx.android.DashXLog
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * What each Live Notification last showed, so a revision FCM delivers late or twice never
 * replaces a newer one, and a card the user dismissed stays gone for the rest of its run.
 *
 * Revisions are ordered by `(timestamp, sequence)` rather than by sequence alone: every run of a
 * notification key restarts its sequence at 1, while its timestamps keep increasing across runs.
 */
internal class LiveNotificationStore(private val preferences: SharedPreferences) {
    @Serializable
    internal data class Entry(
        val timestamp: Long,
        val sequence: Int,
        val dismissed: Boolean = false,
        /** The revision last shown, which a local update or end renders from. */
        val shown: DashXLiveNotification? = null,
        val savedAt: Long,
        /** The run of the revision recorded; null for one the app started itself until DashX records it. */
        val liveNotificationId: String? = null,
        /** A card the app started whose run DashX has not named yet. */
        val awaitingJoin: Boolean = false,
        /** The dismissed run has ended since. */
        val ended: Boolean = false,
        /** Recorded while the app was in the foreground, for a Live Notification shown only while it is away. */
        val deferred: Boolean = false,
    )

    /**
     * A dismissal that hides every run of a key on this device until [heldUntil], DashX releases it,
     * or the user signs out. Kept apart from the entries, so the retention never forgets it.
     */
    @Serializable
    internal data class Hold(
        val liveNotificationId: String,
        val heldUntil: Long,
        /** The dismissal has not reached DashX yet, so DashX does not know of the hold. */
        val reportPending: Boolean = false,
        /** Other runs DashX sent before it knew of the hold, which stay hidden with it. */
        val heldRuns: List<String> = emptyList(),
    )

    internal enum class PushDecision { DROP, SHOW, DEFER }

    private val lock = Any()

    /**
     * What to do with a revision DashX sent. A held key drops every run DashX sent before it knew
     * of the hold; a later run means DashX released it. A revision admitted in the foreground for a
     * Live Notification shown only while the app is away is recorded and deferred.
     */
    fun admitPush(update: DashXLiveNotification, nowSeconds: Long, foreground: Boolean): PushDecision = synchronized(lock) {
        val key = update.notificationKey
        activeHold(key, nowSeconds)?.let { hold ->
            val run = update.liveNotificationId
            when {
                run == null || run == hold.liveNotificationId || run in hold.heldRuns -> return PushDecision.DROP
                hold.reportPending -> {
                    writeHold(key, hold.copy(heldRuns = hold.heldRuns + run))
                    return PushDecision.DROP
                }
                else -> preferences.edit().remove(HOLD_PREFIX + key).apply()
            }
        }
        val defer = foreground && update.presence == DashXLiveNotificationPresence.WHILE_AWAY
        when {
            !admit(update, nowSeconds, defer) -> PushDecision.DROP
            defer -> PushDecision.DEFER
            else -> PushDecision.SHOW
        }
    }

    /**
     * Whether [update] is to be shown, recording it when it is. A revision no newer than the one
     * recorded is dropped, as is the rest of a run the user dismissed; only a newer start shows
     * again. A start or update past `expiresAt` is dropped too.
     */
    fun admit(update: DashXLiveNotification, nowSeconds: Long, defer: Boolean = false): Boolean = synchronized(lock) {
        val expired = update.expiresAt?.let { it <= nowSeconds } == true
        if (expired && update.event != DashXLiveNotification.Event.END) return false
        val previous = read(update.notificationKey)
        if (previous != null) {
            val newer = update.timestamp > previous.timestamp ||
                (update.timestamp == previous.timestamp && update.sequence > previous.sequence)
            if (!newer) return false
            // A dismissal ends only its own run. FCM may hand an offline phone only a new run's
            // update, having collapsed that run's start into it.
            val sameRun = update.liveNotificationId == null || previous.liveNotificationId == null ||
                update.liveNotificationId == previous.liveNotificationId
            if (previous.dismissed && sameRun && update.event != DashXLiveNotification.Event.START) {
                write(
                    update.notificationKey,
                    previous.copy(
                        timestamp = update.timestamp,
                        sequence = update.sequence,
                        savedAt = nowSeconds,
                        ended = previous.ended || update.event == DashXLiveNotification.Event.END,
                    )
                )
                return false
            }
        }
        write(
            update.notificationKey,
            Entry(
                timestamp = update.timestamp,
                sequence = update.sequence,
                shown = update,
                savedAt = nowSeconds,
                liveNotificationId = update.liveNotificationId,
                deferred = defer,
            )
        )
        true
    }

    /** Records a revision the app rendered itself, which never blocks one DashX sends later. */
    fun recordLocal(update: DashXLiveNotification, nowSeconds: Long, defer: Boolean = false) = synchronized(lock) {
        val previous = read(update.notificationKey)
        write(
            update.notificationKey,
            Entry(
                timestamp = previous?.timestamp ?: 0,
                sequence = previous?.sequence ?: 0,
                shown = update,
                savedAt = nowSeconds,
                liveNotificationId = update.liveNotificationId,
                awaitingJoin = update.liveNotificationId == null,
                deferred = defer,
            )
        )
    }

    /** The latest deferred revision of each key that is still to be shown, now that the app is away. */
    fun takeDeferred(nowSeconds: Long): List<DashXLiveNotification> = synchronized(lock) {
        entryKeys().mapNotNull { key ->
            val entry = read(key)?.takeIf { it.deferred } ?: return@mapNotNull null
            write(key, entry.copy(deferred = false))
            entry.shown?.takeIf {
                !entry.dismissed &&
                    it.event != DashXLiveNotification.Event.END &&
                    it.expiresAt?.let { expiresAt -> expiresAt <= nowSeconds } != true
            }
        }
    }

    fun markEnded(notificationKey: String) = synchronized(lock) {
        read(notificationKey)?.let { write(notificationKey, it.copy(ended = true)) }
    }

    /** Marks the run dismissed, unless [liveNotificationId] names another run than the one recorded. */
    fun markDismissed(notificationKey: String, liveNotificationId: String?, nowSeconds: Long) = synchronized(lock) {
        val entry = read(notificationKey) ?: return@synchronized
        if (liveNotificationId != null && entry.liveNotificationId != null && liveNotificationId != entry.liveNotificationId) {
            return@synchronized
        }
        write(notificationKey, entry.copy(dismissed = true, savedAt = nowSeconds))
    }

    fun awaitingJoin(notificationKey: String): Boolean = synchronized(lock) { read(notificationKey)?.awaitingJoin == true }

    /**
     * Names the run DashX recorded for a card the app started itself, if that card is still shown.
     * Returns whether the user already dismissed it, a swipe left for the caller to report.
     */
    fun attachRun(
        notificationKey: String,
        timestamp: Long,
        liveNotificationId: String,
        dismissalScope: DashXLiveNotificationDismissalScope = DashXLiveNotificationDismissalScope.RUN,
        dismissalHoldSeconds: Int? = null,
    ): Boolean = synchronized(lock) {
        val entry = read(notificationKey) ?: return@synchronized false
        val shown = entry.shown ?: return@synchronized false
        if (shown.timestamp != timestamp || entry.liveNotificationId != null) return@synchronized false
        write(
            notificationKey,
            entry.copy(
                liveNotificationId = liveNotificationId,
                shown = shown.copy(
                    liveNotificationId = liveNotificationId,
                    dismissalScope = dismissalScope,
                    dismissalHoldSeconds = dismissalHoldSeconds,
                ),
                awaitingJoin = false,
            )
        )
        entry.dismissed
    }

    fun shown(notificationKey: String): DashXLiveNotification? = synchronized(lock) { read(notificationKey)?.shown }

    fun isDismissed(notificationKey: String): Boolean = synchronized(lock) { read(notificationKey)?.dismissed == true }

    /** Whether the key is held, or the user dismissed its latest run and that run has not ended or expired since. */
    fun isUserDismissed(notificationKey: String, nowSeconds: Long): Boolean = synchronized(lock) {
        if (activeHold(notificationKey, nowSeconds) != null) return true
        val entry = read(notificationKey) ?: return false
        entry.dismissed && !entry.ended && entry.shown?.expiresAt?.let { it <= nowSeconds } != true
    }

    /**
     * Marks every Live Notification recorded dismissed and returns their keys: the device left the
     * account they were shown for, and a revision of their runs still on its way must not show
     * them again.
     */
    fun dismissAll(nowSeconds: Long): List<String> = synchronized(lock) {
        val keys = entryKeys()
        for (key in keys) {
            read(key)?.let { write(key, it.copy(dismissed = true, ended = true, deferred = false, savedAt = nowSeconds)) }
        }
        keys
    }

    fun hold(notificationKey: String, nowSeconds: Long): Hold? = synchronized(lock) { activeHold(notificationKey, nowSeconds) }

    /** Holds the key when the run the user dismissed hides every run of it, until DashX hears of it. */
    fun holdDismissedRun(notificationKey: String, liveNotificationId: String, nowSeconds: Long) = synchronized(lock) {
        val shown = read(notificationKey)?.shown?.takeIf { it.liveNotificationId == liveNotificationId } ?: return@synchronized
        if (shown.dismissalScope != DashXLiveNotificationDismissalScope.KEY) return@synchronized
        val seconds = shown.dismissalHoldSeconds?.toLong() ?: MAX_HOLD_SECONDS
        writeHold(notificationKey, Hold(liveNotificationId, nowSeconds + seconds, reportPending = true))
    }

    /** Records a hold DashX already keeps for this device. */
    fun recordHold(notificationKey: String, liveNotificationId: String, heldUntil: Long) = synchronized(lock) {
        writeHold(notificationKey, Hold(liveNotificationId, heldUntil))
    }

    /** The dismissal of [liveNotificationId] reached DashX, or will never reach it. */
    fun settleReport(notificationKey: String, liveNotificationId: String?) = synchronized(lock) {
        val hold = readHold(notificationKey) ?: return@synchronized
        if (hold.reportPending && hold.liveNotificationId == liveNotificationId) {
            writeHold(notificationKey, hold.copy(reportPending = false))
        }
    }

    /** The active holds, to check with DashX; expired ones are forgotten. */
    fun holds(nowSeconds: Long): Map<String, Hold> = synchronized(lock) {
        val editor = preferences.edit()
        val active = holdKeys().mapNotNull { key ->
            val hold = readHold(key)
            if (hold == null || hold.heldUntil <= nowSeconds) {
                editor.remove(HOLD_PREFIX + key)
                null
            } else {
                key to hold
            }
        }.toMap()
        editor.apply()
        active
    }

    /**
     * Applies DashX's answer for the [checked] holds, [heldUntil] by key: a hold DashX no longer
     * keeps is dropped, unless DashX has not heard of it yet or it changed while the check ran.
     */
    fun applyCheck(checked: Map<String, Hold>, heldUntil: Map<String, Long>) = synchronized(lock) {
        for ((key, asChecked) in checked) {
            val current = readHold(key) ?: continue
            val until = heldUntil[key]
            when {
                until != null -> writeHold(key, current.copy(heldUntil = until))
                current == asChecked && !current.reportPending -> preferences.edit().remove(HOLD_PREFIX + key).apply()
            }
        }
    }

    fun clearHolds() = synchronized(lock) {
        val editor = preferences.edit()
        holdKeys().forEach { editor.remove(HOLD_PREFIX + it) }
        editor.apply()
    }

    private fun activeHold(notificationKey: String, nowSeconds: Long): Hold? =
        readHold(notificationKey)?.takeIf { it.heldUntil > nowSeconds }

    private fun readHold(notificationKey: String): Hold? {
        val raw = preferences.getString(HOLD_PREFIX + notificationKey, null) ?: return null
        return runCatching { json.decodeFromString(Hold.serializer(), raw) }
            .onFailure { DashXLog.e(TAG, "Dropping an unreadable Live Notification hold: ${it.message}") }
            .getOrNull()
    }

    private fun writeHold(notificationKey: String, hold: Hold) {
        preferences.edit().putString(HOLD_PREFIX + notificationKey, json.encodeToString(Hold.serializer(), hold)).apply()
    }

    private fun entryKeys(): List<String> =
        preferences.all.keys.filter { it.startsWith(KEY_PREFIX) }.map { it.removePrefix(KEY_PREFIX) }

    private fun holdKeys(): List<String> =
        preferences.all.keys.filter { it.startsWith(HOLD_PREFIX) }.map { it.removePrefix(HOLD_PREFIX) }

    private fun read(notificationKey: String): Entry? {
        val raw = preferences.getString(KEY_PREFIX + notificationKey, null) ?: return null
        return try {
            json.decodeFromString(Entry.serializer(), raw)
        } catch (t: Throwable) {
            DashXLog.e(TAG, "Dropping an unreadable Live Notification record: ${t.message}")
            null
        }
    }

    /** Also forgets Live Notifications untouched for [RETENTION_SECONDS], longer than any can run. */
    private fun write(notificationKey: String, entry: Entry) {
        val editor = preferences.edit()
        for ((key, value) in preferences.all) {
            if (!key.startsWith(KEY_PREFIX) || key == KEY_PREFIX + notificationKey) continue
            val savedAt = (value as? String)
                ?.let { runCatching { json.decodeFromString(Entry.serializer(), it).savedAt }.getOrNull() }
            if (savedAt == null || entry.savedAt - savedAt > RETENTION_SECONDS) editor.remove(key)
        }
        editor.putString(KEY_PREFIX + notificationKey, json.encodeToString(Entry.serializer(), entry)).apply()
    }

    companion object {
        private const val TAG = "LiveNotificationStore"
        private const val PREFS_NAME = "com.dashx.android.live_notifications"
        private const val KEY_PREFIX = "notification:"
        private const val HOLD_PREFIX = "hold:"
        internal const val RETENTION_SECONDS = 7L * 24 * 60 * 60
        internal const val MAX_HOLD_SECONDS = DashXLiveNotificationOptions.MAX_DISMISSAL_HOLD_SECONDS.toLong()
        private val json = Json { ignoreUnknownKeys = true }

        @Volatile private var shared: LiveNotificationStore? = null

        fun get(context: Context): LiveNotificationStore = shared ?: synchronized(this) {
            shared ?: LiveNotificationStore(
                context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ).also { shared = it }
        }
    }
}
