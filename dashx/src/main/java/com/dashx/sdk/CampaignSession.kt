package com.dashx.android

import android.content.Context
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

/** An event's campaign, taken when the event happened; [campaign] null means it had none. */
internal class CampaignSnapshot(val campaign: DashXCampaign?)

/**
 * Keeps a campaign for the rest of the session it was set in, with the web SDK's rules: a session
 * ends after 30 minutes without an event or 24 hours after it started, and a new campaign replaces
 * the old one. Saved to its own plain [SharedPreferences] file (see [preferences]), as the web SDK
 * saves it to localStorage, so restarting the app inside the session keeps it.
 */
internal class CampaignSession(private var preferences: SharedPreferences? = null) {

    private var startedAt: Long? = null
    private var lastActivityAt: Long? = null

    /** The [lastActivityAt] on disk; a later one is written once it is [ACTIVITY_SAVE_INTERVAL_MS] ahead. */
    private var savedActivityAt: Long? = null

    private var campaign: DashXCampaign? = null

    /**
     * When [campaign] was set, if no event has happened since. The web SDK reads a landing page's
     * utm_* at each event, so a campaign set between events belongs to the session the next event
     * is in, if that event comes within [IDLE_TIMEOUT_MS] of it.
     */
    private var landingSetAt: Long? = null

    /** Changes made before [attach], applied over the stored session once attached. */
    private var campaignChangedBeforeAttach = false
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
            // No event before configure(): the stored session stands, with any early campaign change or end.
            val earlyCampaign = campaign
            val earlyLandingSetAt = landingSetAt
            load()
            if (pendingEnd) {
                startedAt = null
                lastActivityAt = null
                campaign = null
                landingSetAt = null
            }
            if (campaignChangedBeforeAttach) {
                campaign = earlyCampaign
                landingSetAt = earlyLandingSetAt
            }
            if (pendingEnd || campaignChangedBeforeAttach) save()
        }
        campaignChangedBeforeAttach = false
        pendingEnd = false
    }

    /**
     * Records an event at [now] and returns its campaign, as the web SDK's touchSession() and
     * sessionCampaign() do: the session continues or a new one starts, then [landing], the campaign
     * in the event's link, replaces the session's campaign.
     */
    @Synchronized
    fun touch(now: Long, landing: DashXCampaign? = null): DashXCampaign? {
        val started = startedAt
        val last = lastActivityAt
        val isActive = started != null && last != null &&
            isWithin(IDLE_TIMEOUT_MS, last, now) && isWithin(MAX_LENGTH_MS, started, now)
        val previousCampaign = campaign
        val hadLanding = landingSetAt != null
        if (!isActive) {
            startedAt = now
            // A campaign set without an event in the idle timeout since is a visit that ended.
            val setAt = landingSetAt
            if (setAt == null || !isWithin(IDLE_TIMEOUT_MS, setAt, now)) campaign = null
        }
        // An event timestamped before the latest activity keeps it.
        lastActivityAt = if (isActive && last != null) maxOf(last, now) else now
        if (landing != null) campaign = landing
        landingSetAt = null
        val saved = savedActivityAt
        val onlyActivityChanged = isActive && !hadLanding && campaign == previousCampaign
        if (!onlyActivityChanged || saved == null || now < saved || now - saved >= ACTIVITY_SAVE_INTERVAL_MS) save()
        return campaign
    }

    /** Sets the campaign for the next event's session; it is not an event, so no session times change. */
    @Synchronized
    fun set(campaign: DashXCampaign, now: Long) {
        this.campaign = campaign
        landingSetAt = now
        if (preferences == null) campaignChangedBeforeAttach = true
        save()
    }

    @Synchronized
    fun clear() {
        campaign = null
        landingSetAt = null
        if (preferences == null) campaignChangedBeforeAttach = true
        save()
    }

    /** Ends the session, as the web SDK does on reset(). */
    @Synchronized
    fun end() {
        startedAt = null
        lastActivityAt = null
        campaign = null
        landingSetAt = null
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
        landingSetAt = prefs.getLongOrDefault(KEY_LANDING_SET_AT, -1).takeIf { it >= 0 && campaign != null }
        savedActivityAt = lastActivityAt
    }

    /** Never throws: it runs on every event, including the crash event in the uncaught-exception handler. */
    private fun save() {
        val prefs = preferences ?: return
        val campaign = campaign
        runCatching {
            prefs.edit().apply {
                startedAt?.let { putLong(KEY_STARTED_AT, it) } ?: remove(KEY_STARTED_AT)
                lastActivityAt?.let { putLong(KEY_LAST_ACTIVITY_AT, it) } ?: remove(KEY_LAST_ACTIVITY_AT)
                putString(KEY_NAME, campaign?.name)
                putString(KEY_SOURCE, campaign?.source)
                putString(KEY_MEDIUM, campaign?.medium)
                putString(KEY_TERM, campaign?.term)
                putString(KEY_CONTENT, campaign?.content)
                landingSetAt?.let { putLong(KEY_LANDING_SET_AT, it) } ?: remove(KEY_LANDING_SET_AT)
            }.apply()
            savedActivityAt = lastActivityAt
        }.onFailure { error -> runCatching { DashXLog.e("CampaignSession", "Failed to save the campaign session: ${error.message}") } }
    }

    companion object {
        const val IDLE_TIMEOUT_MS = 30 * 60 * 1000L

        /**
         * How far `now` may fall behind the session's timestamps, as with an NTP correction or events
         * stamped concurrently, before a backward clock jump ends the session. A smaller step back
         * during inactivity can't be told apart from elapsed time.
         */
        const val CLOCK_SKEW_TOLERANCE_MS = 60 * 1000L

        /** Whether [now] is less than [limit] after [start], and no more than [CLOCK_SKEW_TOLERANCE_MS] before it. */
        private fun isWithin(limit: Long, start: Long, now: Long): Boolean {
            val elapsed = now - start
            return elapsed >= -CLOCK_SKEW_TOLERANCE_MS && elapsed < limit
        }

        const val MAX_LENGTH_MS = 24 * 60 * 60 * 1000L

        /**
         * An event that changes only the activity time is written at most this often: pending
         * writes are drained on the main thread when an Activity pauses or stops. A process killed
         * in between restarts with a session this much closer to its idle timeout.
         */
        const val ACTIVITY_SAVE_INTERVAL_MS = 10 * 1000L

        /**
         * A plain file of its own: the session is not identity, and every event writes it, so it
         * stays off the encrypted identity file's per-write crypto.
         */
        private const val PREFS_NAME = "com.dashx.android.campaign_session"

        fun preferences(context: Context): SharedPreferences =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        private const val PREFIX = "$SHARED_PREFERENCES_PREFIX.$DEFAULT_INSTANCE.session"
        private const val KEY_STARTED_AT = "$PREFIX.started_at"
        private const val KEY_LAST_ACTIVITY_AT = "$PREFIX.last_activity_at"
        private const val KEY_NAME = "$PREFIX.campaign_name"
        private const val KEY_SOURCE = "$PREFIX.campaign_source"
        private const val KEY_MEDIUM = "$PREFIX.campaign_medium"
        private const val KEY_TERM = "$PREFIX.campaign_term"
        private const val KEY_CONTENT = "$PREFIX.campaign_content"
        private const val KEY_LANDING_SET_AT = "$PREFIX.campaign_landing_set_at"

        /** The campaign in [url]'s utm_* query parameters, or null when it has none. */
        fun campaignFromUrl(url: String): DashXCampaign? {
            val query = url.trim().substringBefore('#').substringAfter('?', "")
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
