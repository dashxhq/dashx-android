package com.dashx.android.push

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.os.Build
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Posts Live Notifications and reads back what the system shows. */
@RunWith(AndroidJUnit4::class)
class LiveNotificationRenderingTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val key = "order_rendering_test"
    private val now = System.currentTimeMillis() / 1000

    @Before
    fun setUp() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        manager.cancelAll()
        context.getSharedPreferences("com.dashx.android.live_notifications", 0).edit().clear().commit()
    }

    @After
    fun tearDown() {
        LiveNotificationManager.unregisterHandler(LOCAL_TYPE)
    }

    private fun push(event: String, sequence: Int, state: String, extra: String = "") {
        LiveNotificationManager.handlePush(
            context,
            """
            {
              "notificationKey": "$key",
              "notificationType": "DashXDefaultActivityAttributes",
              "event": "$event",
              "sequence": $sequence,
              "timestamp": ${now + sequence},
              "expiresAt": ${now + 3600},
              "state": $state,
              "android": { "smallIcon": "ic_live_notification_test", "deepLinkUrl": "myapp://orders/1" }
              $extra
            }
            """
        )
    }

    /** Posting reaches the system asynchronously. */
    private fun shown(until: (Notification?) -> Boolean): Notification? {
        val deadline = SystemClock.uptimeMillis() + 3000
        while (true) {
            val notification = manager.activeNotifications
                .firstOrNull { it.tag == LiveNotificationRenderer.trayTag(key) }?.notification
            if (until(notification) || SystemClock.uptimeMillis() > deadline) return notification
            SystemClock.sleep(50)
        }
    }

    private fun Notification?.progress() = this?.extras?.getInt(Notification.EXTRA_PROGRESS, -1)

    @Test
    fun aLiveNotificationRunsFromStartThroughItsUpdatesToItsEnd() {
        push("START", 1, """{"title":"Preparing","body":"Kitchen started","shortCriticalText":"14 min","progress":{"current":25,"total":100}}""")
        val started = shown { it != null }
        assertNotNull(started)
        started!!
        assertEquals("Preparing", started.extras.getString(Notification.EXTRA_TITLE))
        assertTrue("ongoing while running", started.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals(25, started.progress())
        assertNotNull("a tap opens through NotificationReceiver", started.contentIntent)
        assertNotNull("a swipe is reported", started.deleteIntent)
        if (Build.VERSION.SDK_INT >= 36) {
            assertTrue(started.extras.getBoolean("android.requestPromotedOngoing"))
            assertEquals(Notification.ProgressStyle::class.java.name, started.extras.getString(Notification.EXTRA_TEMPLATE))
            assertEquals("14 min", started.shortCriticalText)
            // Promotion is on from Android 16 QPR1, Build.VERSION_CODES_FULL.BAKLAVA_1.
            if (Build.VERSION.SDK_INT_FULL >= 3_600_001) {
                assertTrue(Api36LiveNotificationHelper.canPostPromotedNotifications(context))
                assertTrue("the system promoted it", started.flags and Notification.FLAG_PROMOTED_ONGOING != 0)
            }
        }

        push("UPDATE", 3, """{"title":"On the way","progress":{"current":60,"total":100}}""")
        assertEquals(60, shown { it.progress() == 60 }.progress())

        push("UPDATE", 2, """{"title":"Late","progress":{"current":40,"total":100}}""")
        SystemClock.sleep(300)
        assertEquals("a late revision is dropped", "On the way", shown { true }?.extras?.getString(Notification.EXTRA_TITLE))

        push("END", 4, """{"title":"Delivered"}""", """, "dismissPolicy": {"kind":"AFTER_SECONDS","afterSeconds":300}, "dismissAt": ${now + 300}""")
        val ended = shown { it?.extras?.getString(Notification.EXTRA_TITLE) == "Delivered" }
        assertNotNull(ended)
        assertFalse("an ended Live Notification can be swiped away", ended!!.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertNull("removing an ended card is no dismissal", ended.deleteIntent)
        if (Build.VERSION.SDK_INT >= 36) {
            assertFalse(ended.extras.getBoolean("android.requestPromotedOngoing"))
            assertFalse("back in the shade", ended.flags and Notification.FLAG_PROMOTED_ONGOING != 0)
        }

        push("END", 5, """{"title":"Delivered"}""", """, "dismissPolicy": {"kind":"IMMEDIATE"}""")
        assertNull("an immediate end removes it", shown { it == null })
    }

    /** The app's own calls, made back to back from the main thread, land in call order. */
    @Test
    fun localCallsMadeBackToBackApplyInOrder() {
        val smallIcon = context.resources.getIdentifier("ic_live_notification_test", "drawable", context.packageName)
        LiveNotificationManager.registerHandler(LOCAL_TYPE) { handlerContext, update ->
            Notification.Builder(handlerContext, LiveNotificationRenderer.CHANNEL_ID)
                .setSmallIcon(smallIcon)
                .setContentTitle(update.title)
                .build()
        }
        fun state(title: String) = kotlinx.serialization.json.buildJsonObject {
            put("title", kotlinx.serialization.json.JsonPrimitive(title))
        }

        instrumentation.runOnMainSync {
            LiveNotificationManager.start(context, key, LOCAL_TYPE, state("Preparing"), null)
            LiveNotificationManager.update(context, key, state("On the way"))
        }
        assertEquals(
            "the update finds the start before it",
            "On the way",
            shown { it?.extras?.getString(Notification.EXTRA_TITLE) == "On the way" }?.extras?.getString(Notification.EXTRA_TITLE)
        )

        instrumentation.runOnMainSync {
            LiveNotificationManager.update(context, key, state("Almost there"))
            LiveNotificationManager.end(context, key, null, DashXLiveNotificationDismissPolicy.IMMEDIATE)
        }
        assertNull("the update before the end does not bring the card back", shown { it == null })
        SystemClock.sleep(500)
        assertNull(shown { true })
    }

    private companion object {
        const val LOCAL_TYPE = "LocalRenderingTest"
    }
}
