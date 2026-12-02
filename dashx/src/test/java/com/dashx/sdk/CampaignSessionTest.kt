package com.dashx.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CampaignSessionTest {

    private val minute = 60 * 1000L
    private val spring = DashXCampaign(name = "spring", source = "newsletter", medium = "email")

    @Test
    fun campaign_lastsForTheSession_andIsKeptAcrossRestarts() {
        val prefs = InMemorySharedPreferences()
        val session = CampaignSession(prefs)

        session.set(spring, 0)
        session.touch(0)
        assertEquals(spring, session.touch(29 * minute))
        // A restart inside the session keeps it.
        assertEquals(spring, CampaignSession(prefs).touch(58 * minute))
        // 30 minutes without an event end the session and its campaign.
        assertNull(session.touch(58 * minute + 30 * minute))

        // A new campaign replaces the old one; a session ends 24 hours after it started however active.
        val day = CampaignSession.MAX_LENGTH_MS
        val summer = DashXCampaign(source = "ads")
        val busy = CampaignSession(InMemorySharedPreferences())
        busy.set(spring, 0)
        busy.touch(0)
        busy.set(summer, 0)
        var now = minute
        while (now + 20 * minute < day) {
            now += 20 * minute
            assertEquals(summer, busy.touch(now))
        }
        assertNull(busy.touch(day))

        // reset() ends the session.
        session.set(spring, day)
        session.touch(day)
        session.end()
        assertNull(CampaignSession(prefs).touch(day + minute))
    }

    @Test
    fun campaignFromUrl_readsUtmParameters() {
        assertEquals(
            DashXCampaign(name = "spring sale", source = "newsletter", medium = "email", term = "", content = "a&b"),
            CampaignSession.campaignFromUrl(
                "cnh://doctors?utm_source=newsletter&utm_medium=email&utm_campaign=spring+sale" +
                    "&utm_content=a%26b&utm_source=second&utm_term=#utm_term=fragment"
            )
        )
        assertNull(CampaignSession.campaignFromUrl("https://example.com/path?ref=home#utm_source=x"))
        assertNull(CampaignSession.campaignFromUrl("https://example.com/path"))
    }

    @Test
    fun campaignChangedBeforeAttach_keepsTheStoredSessionStart() {
        val prefs = InMemorySharedPreferences()
        val stored = CampaignSession(prefs)
        stored.set(spring, 0)
        var now = 0L
        while (now < CampaignSession.MAX_LENGTH_MS - 30 * minute) { stored.touch(now); now += 20 * minute }

        // A restart inside the session: clearCampaign() then setCampaign() before configure().
        val session = CampaignSession()
        session.clear()
        val ads = DashXCampaign(source = "ads")
        session.set(ads, now)
        session.attach(prefs)

        assertEquals(ads, session.touch(now))
        // Still the session that started at 0, so it ends 24 hours after that.
        assertNull(session.touch(CampaignSession.MAX_LENGTH_MS))
    }

    @Test
    fun campaignSetBetweenEvents_isNotActivity_andGoesToTheNextEventsSession() {
        val session = CampaignSession(InMemorySharedPreferences())
        session.touch(0)
        session.set(spring, 29 * minute)
        // The set at minute 29 is not an event, so the event at 31 starts a new session, with the campaign.
        assertEquals(spring, session.touch(31 * minute))
        assertEquals(spring, session.touch(55 * minute))
        // Without a new campaign, the next session has none.
        assertNull(session.touch(90 * minute))
    }

    @Test
    fun campaignSetWithoutAnEventInTheIdleTimeout_expires() {
        val session = CampaignSession(InMemorySharedPreferences())
        session.touch(0)
        session.set(spring, 10 * minute)
        // A bounced visit: no event for 30 minutes after the campaign was set, so the next session is organic.
        assertNull(session.touch(10 * minute + CampaignSession.IDLE_TIMEOUT_MS))
    }

    @Test
    fun endBeforeAttach_endsTheStoredSession() {
        val prefs = InMemorySharedPreferences()
        CampaignSession(prefs).apply { set(spring, 0); touch(0) }

        val session = CampaignSession()
        session.end()
        session.attach(prefs)

        assertNull(CampaignSession(prefs).touch(minute))
    }

    @Test
    fun activityOnlyEvents_areSavedAtMostOncePerInterval() {
        val interval = CampaignSession.ACTIVITY_SAVE_INTERVAL_MS
        val idle = CampaignSession.IDLE_TIMEOUT_MS

        val prefs = InMemorySharedPreferences()
        val session = CampaignSession(prefs)
        session.set(spring, 0)
        session.touch(0)
        session.touch(interval - 1)
        // Unsaved: a restart sees the activity at 0, so the session has ended by the idle timeout.
        assertNull(CampaignSession(prefs).touch(idle))

        val spaced = InMemorySharedPreferences()
        CampaignSession(spaced).apply {
            set(spring, 0)
            touch(0)
            touch(interval)
        }
        assertEquals(spring, CampaignSession(spaced).touch(idle))

        // A campaign change is saved at once, however recent the last write.
        val changed = InMemorySharedPreferences()
        val summer = DashXCampaign(source = "ads")
        CampaignSession(changed).apply {
            touch(0)
            touch(1, landing = summer)
        }
        assertEquals(summer, CampaignSession(changed).touch(2))
    }

    @Test
    fun clockSetBackBeyondTheSkewTolerance_endsTheSession() {
        val tolerance = CampaignSession.CLOCK_SKEW_TOLERANCE_MS
        val session = CampaignSession(InMemorySharedPreferences())

        session.set(spring, 10 * minute)
        assertEquals(spring, session.touch(10 * minute))
        assertEquals(spring, session.touch(10 * minute - tolerance))
        assertNull(session.touch(10 * minute - tolerance - 1))

        // Hours back no longer keeps a campaign set between events.
        session.set(spring, 10 * 60 * minute)
        assertNull(session.touch(7 * 60 * minute))
    }
}
