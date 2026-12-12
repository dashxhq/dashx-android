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
    )

    private val lock = Any()

    /**
     * Whether [update] is to be shown, recording it when it is. A revision no newer than the one
     * recorded is dropped, as is the rest of a run the user dismissed; only a newer start shows
     * again. A start or update past `expiresAt` is dropped too.
     */
    fun admit(update: DashXLiveNotification, nowSeconds: Long): Boolean = synchronized(lock) {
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
                write(update.notificationKey, previous.copy(timestamp = update.timestamp, sequence = update.sequence, savedAt = nowSeconds))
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
            )
        )
        true
    }

    /** Records a revision the app rendered itself, which never blocks one DashX sends later. */
    fun recordLocal(update: DashXLiveNotification, nowSeconds: Long) = synchronized(lock) {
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
            )
        )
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
    fun attachRun(notificationKey: String, timestamp: Long, liveNotificationId: String): Boolean = synchronized(lock) {
        val entry = read(notificationKey) ?: return@synchronized false
        val shown = entry.shown ?: return@synchronized false
        if (shown.timestamp != timestamp || entry.liveNotificationId != null) return@synchronized false
        write(
            notificationKey,
            entry.copy(
                liveNotificationId = liveNotificationId,
                shown = shown.copy(liveNotificationId = liveNotificationId),
                awaitingJoin = false,
            )
        )
        entry.dismissed
    }

    fun shown(notificationKey: String): DashXLiveNotification? = synchronized(lock) { read(notificationKey)?.shown }

    fun isDismissed(notificationKey: String): Boolean = synchronized(lock) { read(notificationKey)?.dismissed == true }

    /**
     * Marks every Live Notification recorded dismissed and returns their keys: the device left the
     * account they were shown for, and a revision of their runs still on its way must not show
     * them again.
     */
    fun dismissAll(nowSeconds: Long): List<String> = synchronized(lock) {
        val keys = preferences.all.keys.filter { it.startsWith(KEY_PREFIX) }.map { it.removePrefix(KEY_PREFIX) }
        for (key in keys) {
            read(key)?.let { write(key, it.copy(dismissed = true, savedAt = nowSeconds)) }
        }
        keys
    }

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
        internal const val RETENTION_SECONDS = 7L * 24 * 60 * 60
        private val json = Json { ignoreUnknownKeys = true }

        @Volatile private var shared: LiveNotificationStore? = null

        fun get(context: Context): LiveNotificationStore = shared ?: synchronized(this) {
            shared ?: LiveNotificationStore(
                context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ).also { shared = it }
        }
    }
}
