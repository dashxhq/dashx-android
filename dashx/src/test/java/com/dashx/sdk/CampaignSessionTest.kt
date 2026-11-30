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

        session.set(spring, now = 0)
        assertEquals(spring, session.touch(29 * minute))
        // A restart inside the session keeps it.
        assertEquals(spring, CampaignSession(prefs).touch(58 * minute))
        // 30 minutes without an event end the session and its campaign.
        assertNull(session.touch(58 * minute + 30 * minute))

        // A new campaign replaces the old one; a session ends 24 hours after it started however active.
        val day = CampaignSession.MAX_LENGTH_MS
        val summer = DashXCampaign(source = "ads")
        val busy = CampaignSession(InMemorySharedPreferences())
        busy.set(spring, now = 0)
        busy.set(summer, now = minute)
        var now = minute
        while (now + 20 * minute < day) {
            now += 20 * minute
            assertEquals(summer, busy.touch(now))
        }
        assertNull(busy.touch(day))

        // reset() ends the session.
        session.set(spring, now = day)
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
    fun clearBeforeAttach_isKept() {
        val prefs = InMemorySharedPreferences()
        CampaignSession(prefs).set(spring, now = 0)

        val session = CampaignSession()
        session.clear()
        session.attach(prefs)

        assertNull(session.touch(minute))
        assertNull(CampaignSession(prefs).touch(minute))
    }
}
