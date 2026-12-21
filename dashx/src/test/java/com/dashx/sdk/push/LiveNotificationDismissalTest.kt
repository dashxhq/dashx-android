package com.dashx.android.push

import com.dashx.android.InMemorySharedPreferences
import com.dashx.android.LiveNotificationReporting
import com.dashx.android.push.LiveNotificationStore.PushDecision
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveNotificationDismissalTest {
    private val now = 1_796_365_200L
    private val keyScope = DashXLiveNotificationDismissalScope.KEY
    private val whileAway = DashXLiveNotificationPresence.WHILE_AWAY
    private val store = LiveNotificationStore(InMemorySharedPreferences())

    private fun update(
        event: DashXLiveNotification.Event = DashXLiveNotification.Event.UPDATE,
        sequence: Int = 1,
        timestamp: Long = now,
        key: String = "order_1",
        run: String? = "run-1",
        expiresAt: Long? = now + 3600,
    ) = DashXLiveNotification(
        liveNotificationId = run,
        notificationKey = key,
        notificationType = "DashXDefaultActivityAttributes",
        event = event,
        sequence = sequence,
        timestamp = timestamp,
        expiresAt = expiresAt,
        state = JsonObject(emptyMap()),
    )

    private fun start(timestamp: Long = now, run: String = "run-1", key: String = "order_1") =
        update(DashXLiveNotification.Event.START, 1, timestamp, key, run)

    private fun keyScoped(holdSeconds: Int? = 600, run: String = "run-1") =
        start(run = run).copy(dismissalScope = keyScope, dismissalHoldSeconds = holdSeconds)

    private fun dismiss(run: String, key: String = "order_1") {
        store.markDismissed(key, run, now)
        store.holdDismissedRun(key, run, now)
    }

    @Test
    fun `parses the dismissal scope, hold and presence, and reads an unknown value as the default`() {
        val parsed = LiveNotificationManager.parse(
            """{"notificationKey":"k","notificationType":"t","event":"START",
               "dismissalScope":"KEY","dismissalHoldSeconds":3600,"presence":"WHILE_AWAY"}"""
        )!!
        assertEquals(keyScope, parsed.dismissalScope)
        assertEquals(3600, parsed.dismissalHoldSeconds)
        assertEquals(whileAway, parsed.presence)

        val defaults = LiveNotificationManager.parse(
            """{"notificationKey":"k","notificationType":"t","event":"START","dismissalScope":"DEVICE","presence":"SOMETIMES"}"""
        )!!
        assertEquals(DashXLiveNotificationDismissalScope.RUN, defaults.dismissalScope)
        assertNull(defaults.dismissalHoldSeconds)
        assertEquals(DashXLiveNotificationPresence.ALWAYS, defaults.presence)
    }

    @Test
    fun `options allow a hold only with the KEY scope and within 30 days`() {
        assertNull(DashXLiveNotificationOptions.DEFAULT.invalidReason)
        assertNull(DashXLiveNotificationOptions(keyScope).invalidReason)
        assertNull(DashXLiveNotificationOptions(keyScope, 1).invalidReason)
        assertNull(DashXLiveNotificationOptions(keyScope, 2_592_000).invalidReason)
        assertNotNull(DashXLiveNotificationOptions(DashXLiveNotificationDismissalScope.RUN, 60).invalidReason)
        assertNotNull(DashXLiveNotificationOptions(keyScope, 0).invalidReason)
        assertNotNull(DashXLiveNotificationOptions(keyScope, 2_592_001).invalidReason)
    }

    @Test
    fun `DashX timestamps are read as epoch seconds`() {
        assertEquals(now, LiveNotificationReporting.epochSeconds("2026-12-04T06:20:00+00:00"))
        assertEquals(now, LiveNotificationReporting.epochSeconds("2026-12-04T06:20:00.250Z"))
        assertEquals(now, LiveNotificationReporting.epochSeconds("2026-12-04T11:50:00+05:30"))
        assertEquals(now, LiveNotificationReporting.epochSeconds("2026-12-04T06:20:00"))
        assertNull(LiveNotificationReporting.epochSeconds("tomorrow"))
        assertNull(LiveNotificationReporting.epochSeconds(null))
    }

    @Test
    fun `a KEY-scoped dismissal holds the key until heldUntil`() {
        store.admit(keyScoped(), now)

        dismiss("run-1")

        val hold = store.hold("order_1", now)!!
        assertEquals("run-1", hold.liveNotificationId)
        assertEquals(now + 600, hold.heldUntil)
        assertTrue("DashX has not heard of it yet", hold.reportPending)
        assertTrue(store.isUserDismissed("order_1", now + 599))
        assertNull(store.hold("order_1", now + 600))
    }

    @Test
    fun `a KEY-scoped dismissal without a hold length holds for 30 days`() {
        store.admit(keyScoped(holdSeconds = null), now)

        dismiss("run-1")

        assertEquals(now + 2_592_000, store.hold("order_1", now)?.heldUntil)
    }

    @Test
    fun `a RUN-scoped dismissal holds nothing`() {
        store.admit(start(), now)

        dismiss("run-1")

        assertNull(store.hold("order_1", now))
        assertEquals(PushDecision.SHOW, store.admitPush(start(now + 60, "run-2"), now, foreground = false))
    }

    @Test
    fun `a swipe of an earlier run's card holds nothing`() {
        store.admit(keyScoped(run = "run-2"), now)

        dismiss("run-1")

        assertNull(store.hold("order_1", now))
    }

    @Test
    fun `holds outlive the retention of the records`() {
        store.admit(keyScoped(holdSeconds = null), now)
        dismiss("run-1")

        val later = now + LiveNotificationStore.RETENTION_SECONDS + 1
        store.admit(update(DashXLiveNotification.Event.START, 1, later, key = "other", expiresAt = later + 60), later)

        assertNull(store.shown("order_1"))
        assertNotNull(store.hold("order_1", later))
    }

    @Test
    fun `a held key drops its own run and, until DashX hears of the hold, every run DashX sends`() {
        store.admit(keyScoped(), now)
        dismiss("run-1")

        assertEquals(PushDecision.DROP, store.admitPush(update(sequence = 2, timestamp = now + 1), now, false))
        assertEquals(
            "sent before DashX knew of the hold",
            PushDecision.DROP,
            store.admitPush(start(now + 60, "run-2"), now, false)
        )

        store.settleReport("order_1", "run-1")

        assertEquals(
            "the run hidden with the hold stays hidden",
            PushDecision.DROP,
            store.admitPush(update(sequence = 2, timestamp = now + 61, run = "run-2"), now, false)
        )
        assertEquals(
            "DashX sends a new run only once it released the hold",
            PushDecision.SHOW,
            store.admitPush(start(now + 120, "run-3"), now, false)
        )
        assertNull(store.hold("order_1", now))
        assertFalse(store.isUserDismissed("order_1", now))
    }

    @Test
    fun `a report settles only the hold of its own run`() {
        store.admit(keyScoped(), now)
        dismiss("run-1")

        store.settleReport("order_1", "run-0")
        assertTrue(store.hold("order_1", now)!!.reportPending)
        store.settleReport("order_1", "run-1")
        assertFalse(store.hold("order_1", now)!!.reportPending)
    }

    @Test
    fun `a check drops the holds DashX no longer keeps and refreshes the others`() {
        for (key in listOf("released", "kept", "changed")) store.recordHold(key, "run-$key", now + 600)
        store.admit(keyScoped().copy(notificationKey = "pending"), now)
        dismiss("run-1", key = "pending")
        val checked = store.holds(now)
        store.recordHold("changed", "run-later", now + 900)

        store.applyCheck(checked, mapOf("kept" to now + 1200))

        assertNull(store.hold("released", now))
        assertEquals(now + 1200, store.hold("kept", now)?.heldUntil)
        assertNotNull("DashX has not heard of it yet", store.hold("pending", now))
        assertEquals("recorded while the check ran", "run-later", store.hold("changed", now)?.liveNotificationId)
    }

    @Test
    fun `expired holds are forgotten`() {
        store.recordHold("old", "run-1", now)
        store.recordHold("live", "run-2", now + 1)

        assertEquals(setOf("live"), store.holds(now).keys)
    }

    @Test
    fun `signing out drops every hold and leaves no key dismissed`() {
        store.admit(keyScoped(), now)
        dismiss("run-1")

        store.clearHolds()
        store.dismissAll(now)

        assertNull(store.hold("order_1", now))
        assertFalse(store.isUserDismissed("order_1", now))
    }

    @Test
    fun `a card the app started takes the scope DashX records, and a swipe before then is held`() {
        store.recordLocal(update(DashXLiveNotification.Event.START, 0, run = null), now)
        store.markDismissed("order_1", null, now)

        assertTrue(store.attachRun("order_1", now, "run-1", keyScope, 300))
        store.holdDismissedRun("order_1", "run-1", now)

        assertEquals(keyScope, store.shown("order_1")?.dismissalScope)
        assertEquals(now + 300, store.hold("order_1", now)?.heldUntil)
    }

    @Test
    fun `a dismissed key stops being dismissed once its run ends or expires`() {
        store.admit(start(), now)
        assertFalse(store.isUserDismissed("order_1", now))
        store.markDismissed("order_1", "run-1", now)
        assertTrue(store.isUserDismissed("order_1", now))
        assertFalse("expired", store.isUserDismissed("order_1", now + 3600))

        store.admit(update(DashXLiveNotification.Event.END, 2, now + 1), now)
        assertFalse(store.isUserDismissed("order_1", now))

        store.recordLocal(update(DashXLiveNotification.Event.START, 0, key = "local", run = null), now)
        store.markDismissed("local", null, now)
        assertTrue(store.isUserDismissed("local", now))
        store.markEnded("local")
        assertFalse(store.isUserDismissed("local", now))
    }

    @Test
    fun `a Live Notification shown only while away is deferred in the foreground and shown once away`() {
        val first = start().copy(presence = whileAway)

        assertEquals(PushDecision.DEFER, store.admitPush(first, now, foreground = true))
        assertEquals(
            PushDecision.DEFER,
            store.admitPush(first.copy(event = DashXLiveNotification.Event.UPDATE, sequence = 2), now, foreground = true)
        )

        assertEquals(listOf(2), store.takeDeferred(now).map { it.sequence })
        assertTrue("shown once", store.takeDeferred(now).isEmpty())
        assertEquals(
            PushDecision.SHOW,
            store.admitPush(first.copy(event = DashXLiveNotification.Event.UPDATE, sequence = 3), now, foreground = false)
        )
        assertTrue(store.takeDeferred(now).isEmpty())
    }

    @Test
    fun `a deferred end, expiry or dismissal shows nothing once away`() {
        fun deferred(key: String, expiresAt: Long = now + 3600) =
            start(run = "run-$key", key = key).copy(presence = whileAway, expiresAt = expiresAt)
        store.admitPush(deferred("ended"), now, foreground = true)
        store.admitPush(deferred("ended").copy(event = DashXLiveNotification.Event.END, sequence = 2), now, foreground = true)
        store.admitPush(deferred("expired", expiresAt = now + 10), now, foreground = true)
        store.admitPush(deferred("dismissed"), now, foreground = true)
        store.markDismissed("dismissed", "run-dismissed", now)
        store.admitPush(deferred("shown"), now, foreground = true)

        assertEquals(listOf("shown"), store.takeDeferred(now + 10).map { it.notificationKey })
    }

    @Test
    fun `a Live Notification shown always is shown in the foreground`() {
        assertEquals(PushDecision.SHOW, store.admitPush(start(), now, foreground = true))
        assertTrue(store.takeDeferred(now).isEmpty())
    }
}
