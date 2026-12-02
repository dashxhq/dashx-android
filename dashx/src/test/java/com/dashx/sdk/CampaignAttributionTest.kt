package com.dashx.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.dashx.android.utils.EVENT_NOTIFICATION_NAVIGATED
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** Drives a push tap through the SDK's tap path, before configure(), and replays the event it saved. */
class CampaignAttributionTest {

    /** A Context whose SharedPreferences live in memory. */
    private class PrefsContext : ContextWrapper(null) {
        private val files = HashMap<String, SharedPreferences>()
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            files.getOrPut(name) { InMemorySharedPreferences() }
    }

    private val spring = DashXCampaign(name = "spring", source = "newsletter", medium = "email")

    @After
    fun tearDown() {
        PendingNotificationTracker.resetSeamsForTesting()
        DashX.campaignSession.end()
    }

    @Test
    fun aPushTap_carriesTheCampaignOfItsLink_andKeepsItForTheSession() {
        val context = PrefsContext()
        val replayed = CopyOnWriteArrayList<Pair<String, DashXCampaign?>>()
        PendingNotificationTracker.isConfiguredProvider = { false }
        PendingNotificationTracker.eventReplay = { event, _, campaign -> replayed.add(event to campaign) }
        DashX.campaignSession.attach(CampaignSession.preferences(context))
        DashX.setCampaign(source = "ads")

        // The app's onNotificationClicked handles the link, so only the tap is tracked.
        DashX.trackNotificationNavigationOrPersist(
            context,
            NavigationAction.DeepLink("cnh://doctors?utm_source=newsletter&utm_medium=email&utm_campaign=spring"),
            "notification-1"
        )
        PendingNotificationTracker.flush(context)

        assertEquals(listOf(EVENT_NOTIFICATION_NAVIGATED to spring), replayed.toList())
        assertEquals(spring, DashX.campaignSession.touch(System.currentTimeMillis()))
    }
}
