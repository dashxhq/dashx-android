package com.dashx.android.push

import android.content.Context
import android.content.SharedPreferences
import com.dashx.android.DashXLog
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * What each activity last showed, so a revision FCM delivers late or twice never replaces a newer
 * one, and a card the user dismissed stays gone for the rest of its run.
 *
 * Revisions are ordered by `(timestamp, sequence)` rather than by sequence alone: every run of an
 * activity key restarts its sequence at 1, while its timestamps keep increasing across runs.
 */
internal class LiveUpdateStore(private val preferences: SharedPreferences) {
    @Serializable
    internal data class Entry(
        val timestamp: Long,
        val sequence: Int,
        val dismissed: Boolean = false,
        /** The revision last shown, which a local update or end renders from. */
        val shown: DashXLiveUpdate? = null,
        val savedAt: Long,
    )

    private val lock = Any()

    /**
     * Whether [update] is to be shown, recording it when it is. A revision no newer than the one
     * recorded is dropped, as is the rest of a run the user dismissed; only a newer start shows
     * again. A start or update past `expiresAt` is dropped too.
     */
    fun admit(update: DashXLiveUpdate, nowSeconds: Long): Boolean = synchronized(lock) {
        val expired = update.expiresAt?.let { it <= nowSeconds } == true
        if (expired && update.event != DashXLiveUpdate.Event.END) return false
        val previous = read(update.activityKey)
        if (previous != null) {
            val newer = update.timestamp > previous.timestamp ||
                (update.timestamp == previous.timestamp && update.sequence > previous.sequence)
            if (!newer) return false
            if (previous.dismissed && update.event != DashXLiveUpdate.Event.START) {
                write(update.activityKey, previous.copy(timestamp = update.timestamp, sequence = update.sequence, savedAt = nowSeconds))
                return false
            }
        }
        write(
            update.activityKey,
            Entry(
                timestamp = update.timestamp,
                sequence = update.sequence,
                shown = update,
                savedAt = nowSeconds,
            )
        )
        true
    }

    /** Records a revision the app rendered itself, which never blocks one DashX sends later. */
    fun recordLocal(update: DashXLiveUpdate, nowSeconds: Long) = synchronized(lock) {
        val previous = read(update.activityKey)
        write(
            update.activityKey,
            Entry(
                timestamp = previous?.timestamp ?: 0,
                sequence = previous?.sequence ?: 0,
                shown = update,
                savedAt = nowSeconds,
            )
        )
    }

    fun markDismissed(activityKey: String, nowSeconds: Long) = synchronized(lock) {
        read(activityKey)?.let { write(activityKey, it.copy(dismissed = true, savedAt = nowSeconds)) }
    }

    fun shown(activityKey: String): DashXLiveUpdate? = synchronized(lock) { read(activityKey)?.shown }

    private fun read(activityKey: String): Entry? {
        val raw = preferences.getString(KEY_PREFIX + activityKey, null) ?: return null
        return try {
            json.decodeFromString(Entry.serializer(), raw)
        } catch (t: Throwable) {
            DashXLog.e(TAG, "Dropping an unreadable Live Update record: ${t.message}")
            null
        }
    }

    /** Also forgets activities untouched for [RETENTION_SECONDS], longer than any can run. */
    private fun write(activityKey: String, entry: Entry) {
        val editor = preferences.edit()
        for ((key, value) in preferences.all) {
            if (!key.startsWith(KEY_PREFIX) || key == KEY_PREFIX + activityKey) continue
            val savedAt = (value as? String)
                ?.let { runCatching { json.decodeFromString(Entry.serializer(), it).savedAt }.getOrNull() }
            if (savedAt == null || entry.savedAt - savedAt > RETENTION_SECONDS) editor.remove(key)
        }
        editor.putString(KEY_PREFIX + activityKey, json.encodeToString(Entry.serializer(), entry)).apply()
    }

    companion object {
        private const val TAG = "LiveUpdateStore"
        private const val PREFS_NAME = "com.dashx.android.live_updates"
        private const val KEY_PREFIX = "activity:"
        internal const val RETENTION_SECONDS = 7L * 24 * 60 * 60
        private val json = Json { ignoreUnknownKeys = true }

        @Volatile private var shared: LiveUpdateStore? = null

        fun get(context: Context): LiveUpdateStore = shared ?: synchronized(this) {
            shared ?: LiveUpdateStore(
                context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ).also { shared = it }
        }
    }
}
