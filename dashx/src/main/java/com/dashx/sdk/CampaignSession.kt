package com.dashx.android

import android.content.SharedPreferences
import com.dashx.android.utils.DEFAULT_INSTANCE
import com.dashx.android.utils.SHARED_PREFERENCES_PREFIX
import com.dashx.android.utils.getLongOrDefault
import com.dashx.android.utils.getStringOrNull
import kotlinx.serialization.Serializable
import java.net.URLDecoder

/**
 * The campaign a session is attributed to, sent as the event context's `campaign`. The API requires
 * every field, so an absent value is empty.
 */
@Serializable
internal data class DashXCampaign(
    val name: String = "",
    val source: String = "",
    val medium: String = "",
    val term: String = "",
    val content: String = ""
) {
    internal fun isEmpty(): Boolean =
        name.isEmpty() && source.isEmpty() && medium.isEmpty() && term.isEmpty() && content.isEmpty()
}

/**
 * Keeps a campaign for the rest of the session it was set in, with the web SDK's rules: a session
 * ends after 30 minutes without an event or 24 hours after it started, and a new campaign replaces
 * the old one. Saved to [SharedPreferences], as the web SDK saves it to localStorage, so restarting
 * the app inside the session keeps it.
 */
internal class CampaignSession(private var preferences: SharedPreferences? = null) {

    private var startedAt: Long? = null
    private var lastActivityAt: Long? = null
    private var campaign: DashXCampaign? = null

    /** [clear] or [end] called before [attach], applied to the stored session once attached. */
    private var pendingClear = false
    private var pendingEnd = false

    init {
        load()
    }

    /** Adopts [preferences]; a session started before configure() is kept and saved there. */
    @Synchronized
    fun attach(preferences: SharedPreferences) {
        if (this.preferences === preferences) return
        this.preferences = preferences
        if (lastActivityAt != null) {
            save()
        } else {
            // No activity before configure(): the stored session stands, less any early clear or end.
            load()
            if (pendingEnd) {
                startedAt = null
                lastActivityAt = null
            }
            if (pendingEnd || pendingClear) {
                campaign = null
                save()
            }
        }
        pendingClear = false
        pendingEnd = false
    }

    /** Records activity now and returns the campaign of the session that is active afterwards. */
    @Synchronized
    fun touch(now: Long): DashXCampaign? {
        val started = startedAt
        val last = lastActivityAt
        val isActive = started != null && last != null &&
            now - last < IDLE_TIMEOUT_MS && now - started < MAX_LENGTH_MS
        if (!isActive) {
            startedAt = now
            campaign = null
        }
        // An event timestamped before the latest activity, such as a delayed launch event, keeps it.
        lastActivityAt = if (isActive && last != null) maxOf(last, now) else now
        save()
        return campaign
    }

    @Synchronized
    fun set(campaign: DashXCampaign, now: Long) {
        touch(now)
        this.campaign = campaign
        save()
    }

    @Synchronized
    fun clear() {
        campaign = null
        if (preferences == null) pendingClear = true
        save()
    }

    /** Ends the session, as the web SDK does on reset(). */
    @Synchronized
    fun end() {
        startedAt = null
        lastActivityAt = null
        campaign = null
        if (preferences == null) pendingEnd = true
        save()
    }

    private fun load() {
        val prefs = preferences ?: return
        // An unreadable value counts as missing, as for the stored identity.
        startedAt = prefs.getLongOrDefault(KEY_STARTED_AT, -1).takeIf { it >= 0 }
        lastActivityAt = prefs.getLongOrDefault(KEY_LAST_ACTIVITY_AT, -1).takeIf { it >= 0 }
        campaign = DashXCampaign(
            name = prefs.getStringOrNull(KEY_NAME) ?: "",
            source = prefs.getStringOrNull(KEY_SOURCE) ?: "",
            medium = prefs.getStringOrNull(KEY_MEDIUM) ?: "",
            term = prefs.getStringOrNull(KEY_TERM) ?: "",
            content = prefs.getStringOrNull(KEY_CONTENT) ?: ""
        ).takeUnless { it.isEmpty() }
    }

    private fun save() {
        val prefs = preferences ?: return
        val campaign = campaign
        prefs.edit().apply {
            startedAt?.let { putLong(KEY_STARTED_AT, it) } ?: remove(KEY_STARTED_AT)
            lastActivityAt?.let { putLong(KEY_LAST_ACTIVITY_AT, it) } ?: remove(KEY_LAST_ACTIVITY_AT)
            putString(KEY_NAME, campaign?.name)
            putString(KEY_SOURCE, campaign?.source)
            putString(KEY_MEDIUM, campaign?.medium)
            putString(KEY_TERM, campaign?.term)
            putString(KEY_CONTENT, campaign?.content)
        }.apply()
    }

    companion object {
        const val IDLE_TIMEOUT_MS = 30 * 60 * 1000L

        const val MAX_LENGTH_MS = 24 * 60 * 60 * 1000L

        private const val PREFIX = "$SHARED_PREFERENCES_PREFIX.$DEFAULT_INSTANCE.session"
        private const val KEY_STARTED_AT = "$PREFIX.started_at"
        private const val KEY_LAST_ACTIVITY_AT = "$PREFIX.last_activity_at"
        private const val KEY_NAME = "$PREFIX.campaign_name"
        private const val KEY_SOURCE = "$PREFIX.campaign_source"
        private const val KEY_MEDIUM = "$PREFIX.campaign_medium"
        private const val KEY_TERM = "$PREFIX.campaign_term"
        private const val KEY_CONTENT = "$PREFIX.campaign_content"

        /** The campaign in [url]'s utm_* query parameters, or null when it has none. */
        fun campaignFromUrl(url: String): DashXCampaign? {
            val query = url.substringBefore('#').substringAfter('?', "")
            if (query.isEmpty()) return null

            // The first occurrence of a parameter wins, as with URLSearchParams.get().
            val params = HashMap<String, String>()
            for (pair in query.split('&')) {
                val key = decode(pair.substringBefore('='))
                if (key !in params) params[key] = decode(pair.substringAfter('=', ""))
            }

            return DashXCampaign(
                name = params["utm_campaign"] ?: "",
                source = params["utm_source"] ?: "",
                medium = params["utm_medium"] ?: "",
                term = params["utm_term"] ?: "",
                content = params["utm_content"] ?: ""
            ).takeUnless { it.isEmpty() }
        }

        private fun decode(value: String): String =
            try {
                URLDecoder.decode(value, "UTF-8")
            } catch (_: IllegalArgumentException) {
                value
            }
    }
}
