package com.dashx.android.push

import com.dashx.android.InMemorySharedPreferences
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveNotificationTest {
    private val now = 1_796_365_200L

    private fun update(
        event: DashXLiveNotification.Event = DashXLiveNotification.Event.UPDATE,
        sequence: Int,
        timestamp: Long,
        key: String = "order_1",
        expiresAt: Long? = now + 3600,
        run: String? = null,
    ) = DashXLiveNotification(
        liveNotificationId = run,
        notificationKey = key,
        notificationType = "DashXDefaultActivityAttributes",
        event = event,
        sequence = sequence,
        timestamp = timestamp,
        expiresAt = expiresAt,
        state = JsonObject(mapOf("title" to JsonPrimitive("#$sequence"))),
    )

    @Test
    fun `parses the payload DashX sends`() {
        val parsed = LiveNotificationManager.parse(
            """
            {
              "liveNotificationId": "5d0c1f4e-7f63-4f8f-9a55-6c1a2b3c4d5e",
              "notificationKey": "order_1",
              "notificationType": "DashXDefaultActivityAttributes",
              "event": "END",
              "sequence": 3,
              "timestamp": 1796365200,
              "expiresAt": 1796394000,
              "state": {
                "title": "Delivered",
                "body": "Enjoy",
                "shortCriticalText": "Done",
                "etaTimestamp": 1796365100,
                "progress": {
                  "current": 25, "total": 100, "color": "#10B981", "trackerIcon": "ic_bike",
                  "segments": [{ "length": 25, "color": "#10B981" }, { "length": 75 }],
                  "points": [{ "position": 50, "color": "#9CA3AF" }]
                }
              },
              "android": { "channelId": "orders", "deepLinkUrl": "myapp://orders/1" },
              "alert": { "title": { "loc-key": "ORDER_TITLE" }, "body": "Delivered" },
              "dismissAt": 1796365500,
              "dismissPolicy": { "kind": "AFTER_SECONDS", "afterSeconds": 300 },
              "addedLater": true
            }
            """
        )

        assertNotNull(parsed)
        parsed!!
        assertEquals("5d0c1f4e-7f63-4f8f-9a55-6c1a2b3c4d5e", parsed.liveNotificationId)
        assertEquals(DashXLiveNotification.Event.END, parsed.event)
        assertEquals(3, parsed.sequence)
        assertEquals("Delivered", parsed.title)
        assertEquals("Done", parsed.shortCriticalText)
        assertEquals(1_796_365_100L, parsed.etaTimestamp)
        assertNull("a localized alert title is for iOS", parsed.alertTitle)
        assertEquals("Delivered", parsed.alertBody)
        assertEquals("myapp://orders/1", parsed.android?.deepLinkUrl)
        assertEquals(DashXLiveNotificationDismissPolicy.afterSeconds(300), parsed.dismissPolicy)
        val progress = parsed.progress!!
        assertEquals(25.0, progress.current)
        assertEquals(listOf(DashXLiveNotification.Progress.Segment(25.0, "#10B981"), DashXLiveNotification.Progress.Segment(75.0, null)), progress.segments)
        assertEquals(listOf(DashXLiveNotification.Progress.Point(50.0, "#9CA3AF")), progress.points)
    }

    @Test
    fun `an eta written as a double is read`() {
        val update = LiveNotificationManager.parse(
            """{"notificationKey":"k","notificationType":"t","event":"UPDATE","state":{"etaTimestamp":1.7963652E9}}"""
        )
        assertEquals(1_796_365_200L, update?.etaTimestamp)
    }

    @Test
    fun `an unreadable payload is dropped`() {
        assertNull(LiveNotificationManager.parse("""{ "notificationKey": "order_1" }"""))
        assertNull(LiveNotificationManager.parse("not json"))
    }

    @Test
    fun `a revision no newer than the one shown is dropped`() {
        val store = LiveNotificationStore(InMemorySharedPreferences())

        assertTrue(store.admit(update(DashXLiveNotification.Event.START, 1, now), now))
        assertTrue(store.admit(update(sequence = 3, timestamp = now + 2), now))
        assertFalse("late", store.admit(update(sequence = 2, timestamp = now + 1), now))
        assertFalse("duplicate", store.admit(update(sequence = 3, timestamp = now + 2), now))
        assertTrue("same second, later sequence", store.admit(update(sequence = 4, timestamp = now + 2), now))
        assertEquals(4, store.shown("order_1")?.sequence)
    }

    @Test
    fun `a new run of the key shows although its sequence starts again`() {
        val store = LiveNotificationStore(InMemorySharedPreferences())
        store.admit(update(DashXLiveNotification.Event.START, 1, now), now)
        store.admit(update(DashXLiveNotification.Event.END, 5, now + 10), now)

        assertTrue(store.admit(update(DashXLiveNotification.Event.START, 1, now + 60), now))
    }

    @Test
    fun `a dismissed run stays gone until the key starts again`() {
        val store = LiveNotificationStore(InMemorySharedPreferences())
        store.admit(update(DashXLiveNotification.Event.START, 1, now), now)
        store.markDismissed("order_1", null, now)

        assertFalse(store.admit(update(sequence = 2, timestamp = now + 1), now))
        assertFalse(store.admit(update(DashXLiveNotification.Event.END, 3, now + 2), now))
        assertFalse("still older than the dropped end", store.admit(update(DashXLiveNotification.Event.START, 1, now + 1), now))
        assertTrue(store.admit(update(DashXLiveNotification.Event.START, 1, now + 60), now))
        assertTrue(store.admit(update(sequence = 2, timestamp = now + 61), now))
    }

    @Test
    fun `a dismissal ends only its own run, even when FCM delivers a new run's update alone`() {
        val store = LiveNotificationStore(InMemorySharedPreferences())
        store.admit(update(DashXLiveNotification.Event.START, 1, now, run = "run-1"), now)
        store.markDismissed("order_1", "run-1", now)

        assertFalse(store.admit(update(sequence = 2, timestamp = now + 1, run = "run-1"), now))
        assertTrue(
            "FCM collapsed the new run's start into this update",
            store.admit(update(sequence = 2, timestamp = now + 60, run = "run-2"), now)
        )
    }

    @Test
    fun `a swipe of an earlier run's card leaves the run shown now`() {
        val store = LiveNotificationStore(InMemorySharedPreferences())
        store.admit(update(DashXLiveNotification.Event.START, 1, now, run = "run-2"), now)

        store.markDismissed("order_1", "run-1", now)

        assertTrue(store.admit(update(sequence = 2, timestamp = now + 1, run = "run-2"), now))
    }

    @Test
    fun `a card the app started takes the run DashX recorded for it`() {
        val store = LiveNotificationStore(InMemorySharedPreferences())
        store.recordLocal(update(DashXLiveNotification.Event.START, 0, now), now)

        store.attachRun("order_1", now + 1, "run-elsewhere")
        assertNull("another revision is shown now", store.shown("order_1")?.liveNotificationId)
        store.attachRun("order_1", now, "run-1")
        store.recordLocal(store.shown("order_1")!!.copy(event = DashXLiveNotification.Event.UPDATE), now)
        store.markDismissed("order_1", "run-1", now)

        assertEquals("run-1", store.shown("order_1")?.liveNotificationId)
        assertFalse(store.admit(update(sequence = 2, timestamp = now + 1, run = "run-1"), now))
    }

    @Test
    fun `a swipe before DashX records a card the app started is left for the join to report`() {
        val store = LiveNotificationStore(InMemorySharedPreferences())
        store.recordLocal(update(DashXLiveNotification.Event.START, 0, now), now)
        assertTrue(store.awaitingJoin("order_1"))
        store.markDismissed("order_1", null, now)

        assertTrue("the join reports the swipe with the run it names", store.attachRun("order_1", now, "run-1"))
        assertFalse(store.awaitingJoin("order_1"))
        assertFalse("reported once", store.attachRun("order_1", now, "run-1"))
    }

    @Test
    fun `signing out hides every card until its key starts again`() {
        val store = LiveNotificationStore(InMemorySharedPreferences())
        store.admit(update(DashXLiveNotification.Event.START, 1, now, run = "run-1"), now)
        store.recordLocal(update(DashXLiveNotification.Event.START, 0, now, key = "local"), now)

        assertEquals(setOf("order_1", "local"), store.dismissAll(now).toSet())

        assertTrue(store.isDismissed("local"))
        assertFalse(
            "a revision still on its way",
            store.admit(update(sequence = 2, timestamp = now + 1, run = "run-1"), now)
        )
    }

    @Test
    fun `only an end is shown past expiresAt`() {
        val store = LiveNotificationStore(InMemorySharedPreferences())

        assertFalse(store.admit(update(DashXLiveNotification.Event.START, 1, now, expiresAt = now), now))
        assertTrue(store.admit(update(DashXLiveNotification.Event.END, 2, now, expiresAt = now), now))
    }

    @Test
    fun `a revision the app shows itself never blocks one DashX sends`() {
        val store = LiveNotificationStore(InMemorySharedPreferences())
        store.admit(update(DashXLiveNotification.Event.START, 1, now), now)
        store.markDismissed("order_1", null, now)

        store.recordLocal(update(DashXLiveNotification.Event.START, 0, now + 500), now)

        assertEquals(0, store.shown("order_1")?.sequence)
        assertTrue("local start clears the dismissal", store.admit(update(sequence = 2, timestamp = now + 1), now))
    }

    @Test
    fun `Live Notifications untouched for a week are forgotten`() {
        val preferences = InMemorySharedPreferences()
        val store = LiveNotificationStore(preferences)
        store.admit(update(DashXLiveNotification.Event.START, 1, now, key = "old"), now)

        val later = now + LiveNotificationStore.RETENTION_SECONDS + 1
        store.admit(update(DashXLiveNotification.Event.START, 1, later, key = "new", expiresAt = later + 60), later)

        assertNull(store.shown("old"))
        assertNotNull(store.shown("new"))
    }

    @Test
    fun `an end removes the card now, later, or leaves it to the user`() {
        fun end(policy: DashXLiveNotificationDismissPolicy?, dismissAt: Long?) =
            LiveNotificationPresentation.of(
                update(DashXLiveNotification.Event.END, 4, now).copy(dismissPolicy = policy, dismissAt = dismissAt),
                now
            )

        assertTrue(end(DashXLiveNotificationDismissPolicy.IMMEDIATE, null).cancel)
        assertTrue("dismissAt already passed", end(null, now - 5).cancel)
        val later = end(DashXLiveNotificationDismissPolicy.afterSeconds(300), now + 300)
        assertFalse(later.cancel)
        assertFalse(later.ongoing)
        assertEquals(300_000L, later.timeoutMs)
        assertFalse("removing an ended card is no dismissal", later.reportsDismissal)
        assertNull(end(DashXLiveNotificationDismissPolicy.DEFAULT, null).timeoutMs)
    }

    @Test
    fun `a running Live Notification is ongoing until expiresAt and alerts only with an alert`() {
        val running = LiveNotificationPresentation.of(update(sequence = 2, timestamp = now), now)
        assertTrue(running.ongoing)
        assertTrue(running.reportsDismissal)
        assertEquals(3_600_000L, running.timeoutMs)
        assertEquals(LiveNotificationRenderer.CHANNEL_ID, running.channelId)
        assertFalse(running.alerting)

        val alerted = LiveNotificationPresentation.of(
            update(sequence = 2, timestamp = now).copy(
                state = JsonObject(emptyMap()),
                alert = JsonObject(mapOf("title" to JsonPrimitive("Out for delivery")))
            ),
            now
        )
        assertEquals(LiveNotificationRenderer.ALERT_CHANNEL_ID, alerted.channelId)
        assertTrue(alerted.alerting)
        assertEquals("the alert stands in for a missing title", "Out for delivery", alerted.title)

        val ownChannel = LiveNotificationPresentation.of(
            update(sequence = 2, timestamp = now).copy(android = DashXLiveNotification.AndroidOptions(channelId = "orders")),
            now
        )
        assertEquals("orders", ownChannel.channelId)
    }

    @Test
    fun `progress becomes whole segments with points inside the bar`() {
        fun plan(progress: String) = LiveNotificationPresentation.of(
            update(sequence = 2, timestamp = now).copy(
                state = LiveNotificationManager.parse(
                    """{"notificationKey":"k","notificationType":"t","event":"UPDATE","state":{"progress":$progress}}"""
                )!!.state
            ),
            now
        ).progress

        val fromTotal = plan("""{"current":30.4,"total":100}""")!!
        assertEquals(100, fromTotal.max)
        assertEquals(30, fromTotal.current)
        assertEquals(listOf(100 to null), fromTotal.segments)

        val fromSegments = plan(
            """{"current":500,"segments":[{"length":25,"color":"#10B981"},{"length":75}],
               "points":[{"position":0},{"position":50},{"position":100}]}"""
        )!!
        assertEquals(100, fromSegments.max)
        assertEquals("clamped to the bar", 100, fromSegments.current)
        assertEquals(listOf(50 to null), fromSegments.points)

        assertTrue(plan("""{"indeterminate":true}""")!!.indeterminate)
        assertNull(plan("""{"current":3}"""))
    }
}
