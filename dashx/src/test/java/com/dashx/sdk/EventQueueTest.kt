package com.dashx.android

import com.dashx.android.utils.trackTimestamp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class EventQueueTest {

    private val json = Json { ignoreUnknownKeys = true }

    @After
    fun tearDown() {
        EventQueue.resetForTesting()
    }

    // --- QueuedEvent serialization ---

    @Test
    fun queuedEvent_serialization_roundTrip() {
        val event = EventQueue.QueuedEvent(
            event = "button_click",
            dataJson = """{"key":"value"}""",
            accountUid = "user_123",
            accountAnonymousUid = "anon_456",
            enqueuedAt = 1700000000000,
            retryCount = 3
        )

        val serialized = json.encodeToString(event)
        val deserialized = json.decodeFromString<EventQueue.QueuedEvent>(serialized)

        assertEquals(event.event, deserialized.event)
        assertEquals(event.dataJson, deserialized.dataJson)
        assertEquals(event.accountUid, deserialized.accountUid)
        assertEquals(event.accountAnonymousUid, deserialized.accountAnonymousUid)
        assertEquals(event.enqueuedAt, deserialized.enqueuedAt)
        assertEquals(event.retryCount, deserialized.retryCount)
    }

    @Test
    fun queuedEvent_minimalFields() {
        val event = EventQueue.QueuedEvent(event = "page_view")
        assertEquals("page_view", event.event)
        assertNull(event.dataJson)
        assertNull(event.accountUid)
        assertNull(event.accountAnonymousUid)
        assertEquals(0, event.retryCount)
        assertTrue(event.enqueuedAt > 0)
    }

    @Test
    fun queuedEvent_retryCountMutable() {
        val event = EventQueue.QueuedEvent(event = "test")
        assertEquals(0, event.retryCount)
        event.retryCount = 5
        assertEquals(5, event.retryCount)
    }

    @Test
    fun queuedEventList_serialization() {
        val events = listOf(
            EventQueue.QueuedEvent(event = "event_1", accountUid = "u1"),
            EventQueue.QueuedEvent(event = "event_2", dataJson = """{"a":"b"}""")
        )

        val serialized = json.encodeToString(events)
        val deserialized = json.decodeFromString<List<EventQueue.QueuedEvent>>(serialized)

        assertEquals(2, deserialized.size)
        assertEquals("event_1", deserialized[0].event)
        assertEquals("u1", deserialized[0].accountUid)
        assertEquals("event_2", deserialized[1].event)
        assertEquals("""{"a":"b"}""", deserialized[1].dataJson)
    }

    // --- Event time ---

    @Test
    fun enqueue_keepsOccurredAt_andReplaysIt() = runBlocking {
        val queue = EventQueue.shared()
        val replayedAt = CompletableDeferred<Long>()
        queue.trackFunction = { _, _, _, _, enqueuedAt ->
            replayedAt.complete(enqueuedAt)
            true
        }

        queue.enqueue("button_click", occurredAt = 1700000000123)
        queue.flush()

        assertEquals(1700000000123, withTimeout(5000) { replayedAt.await() })
    }

    // --- Campaign ---

    @Test
    fun campaign_isSavedWithTheEvent_andReplayedAfterRestart() = runBlocking {
        val prefs = InMemorySharedPreferences()
        val campaign = DashXCampaign(name = "spring", source = "newsletter", medium = "email")
        val first = EventQueue.shared()
        first.configure(prefs)
        first.stop()
        first.enqueueWithCampaign("signup", null, "u1", null, 1700000000123, campaign)
        EventQueue.resetForTesting()

        val queue = EventQueue.shared()
        queue.configure(prefs)
        val replayed = CompletableDeferred<DashXCampaign?>()
        queue.setTrackFunctions { _, _, _, _, _, c ->
            replayed.complete(c)
            true
        }
        queue.flush()

        assertEquals(campaign, withTimeout(5000) { replayed.await() })
    }

    @Test
    fun queueSavedBeforeCampaigns_stillLoads() = runBlocking {
        val prefs = InMemorySharedPreferences()
        val old = listOf(EventQueue.QueuedEvent(event = "legacy", accountUid = "u1", enqueuedAt = 42))
        prefs.edit().putString("queued_events", json.encodeToString(old)).apply()
        val queue = EventQueue.shared()
        queue.configure(prefs)
        val replayed = CompletableDeferred<Pair<String, DashXCampaign?>>()
        queue.setTrackFunctions { event, _, _, _, _, c ->
            replayed.complete(event to c)
            true
        }
        queue.flush()

        assertEquals("legacy" to null, withTimeout(5000) { replayed.await() })
    }

    @Test
    fun trackFunctionSetAfterTheSdks_stillReplays() = runBlocking {
        val queue = EventQueue.shared()
        queue.setTrackFunctions { _, _, _, _, _, _ -> fail("the caller's trackFunction must win"); true }
        val replayed = CompletableDeferred<String>()
        queue.trackFunction = { event, _, _, _, _ ->
            replayed.complete(event)
            true
        }

        queue.enqueueWithCampaign("custom", null, null, null, 1L, DashXCampaign(source = "ads"))

        assertEquals("custom", withTimeout(5000) { replayed.await() })
    }

    @Test
    fun publicQueueApi_keepsItsPreCampaignJvmShape() {
        val ctor = EventQueue.QueuedEvent::class.java.constructors.map { c -> c.parameterTypes.map { it.simpleName } }
        assertTrue(ctor.contains(listOf("String", "String", "String", "String", "long", "int")))
        assertTrue(EventQueue.QueuedEvent::class.java.methods.none { it.name.contains("ampaign") })
        val enqueues = EventQueue::class.java.methods.filter { it.name == "enqueue" }
        assertEquals(listOf(listOf("String", "String", "String", "String", "long")),
            enqueues.map { m -> m.parameterTypes.map { it.simpleName } })
        val getter = EventQueue::class.java.getMethod("getTrackFunction")
        assertEquals("kotlin.jvm.functions.Function6", getter.returnType.name)
    }

    // --- Retry worker ---

    @Test
    fun enqueue_startsTheWorker_withoutAnExplicitFlush() = runBlocking {
        val queue = EventQueue.shared()
        val replayed = CompletableDeferred<String>()
        queue.trackFunction = { event, _, _, _, _ ->
            replayed.complete(event)
            true
        }

        queue.enqueue("screen_view")

        assertEquals("screen_view", withTimeout(5000) { replayed.await() })
        withTimeout(5000) { while (queue.size() > 0) delay(10) }
    }

    @Test
    fun enqueue_duringBackoff_doesNotRestartTheWorker() = runBlocking {
        val queue = EventQueue.shared()
        val attempts = AtomicInteger(0)
        val firstAttempt = CompletableDeferred<Unit>()
        queue.trackFunction = { _, _, _, _, _ ->
            attempts.incrementAndGet()
            firstAttempt.complete(Unit)
            false
        }

        queue.enqueue("first")
        withTimeout(5000) { firstAttempt.await() }
        repeat(5) { queue.enqueue("during_outage_$it") }
        delay(500)

        // The first retry is at least 2s out; a restarted worker would have retried at once.
        assertEquals(1, attempts.get())
        assertEquals(6, queue.size())
    }

    @Test
    fun enqueue_afterTheQueueDrains_startsANewWorker() = runBlocking {
        val queue = EventQueue.shared()
        val replayed = Channel<String>(Channel.UNLIMITED)
        queue.trackFunction = { event, _, _, _, _ ->
            replayed.send(event)
            true
        }

        queue.enqueue("first")
        assertEquals("first", withTimeout(5000) { replayed.receive() })
        withTimeout(5000) { while (queue.size() > 0) delay(10) }

        queue.enqueue("second")
        assertEquals("second", withTimeout(5000) { replayed.receive() })
    }

    // --- Reconfiguration (DashX.shutdown() stops the queue, configure() follows) ---

    @Test
    fun configure_afterStop_resumesDelivery() = runBlocking {
        val queue = EventQueue.shared()
        val prefs = InMemorySharedPreferences()
        queue.configure(prefs)
        queue.stop()
        queue.configure(prefs)
        val replayed = CompletableDeferred<String>()
        queue.trackFunction = { event, _, _, _, _ ->
            replayed.complete(event)
            true
        }

        queue.enqueue("after_reconfigure")

        assertEquals("after_reconfigure", withTimeout(5000) { replayed.await() })
    }

    @Test
    fun eventsQueuedBeforeConfigure_followTheSavedOnes_andAreSaved() = runBlocking {
        val prefs = InMemorySharedPreferences()
        val earlier = EventQueue.shared()
        earlier.configure(prefs)
        earlier.stop()
        earlier.enqueue("saved")
        EventQueue.resetForTesting()

        val queue = EventQueue.shared()
        queue.enqueue("before_configure")
        queue.configure(prefs)

        val saved = prefs.getString("queued_events", null)!!
        assertTrue("saved: $saved", saved.indexOf("\"saved\"") in 0 until saved.indexOf("\"before_configure\""))
        val replayed = java.util.concurrent.CopyOnWriteArrayList<String>()
        val both = CompletableDeferred<Unit>()
        queue.trackFunction = { event, _, _, _, _ ->
            replayed.add(event)
            if (replayed.size == 2) both.complete(Unit)
            true
        }
        queue.flush()

        withTimeout(5000) { both.await() }
        assertEquals(listOf("saved", "before_configure"), replayed.toList())
    }

    @Test
    fun eventsQueuedBeforeConfigure_surviveAQueueFileThatCannotBeRead() = runBlocking {
        val unreadable = object : android.content.SharedPreferences by InMemorySharedPreferences() {
            override fun getString(key: String?, defValue: String?): String? =
                throw ClassCastException("not a string")
        }
        val queue = EventQueue.shared()
        queue.deferFlushUntilConfigured()
        queue.enqueue("before_configure")

        queue.configure(unreadable)

        assertEquals(1, queue.size())
        val replayed = CompletableDeferred<String>()
        queue.trackFunction = { event, _, _, _, _ ->
            replayed.complete(event)
            true
        }
        queue.flush()
        assertEquals("before_configure", withTimeout(5000) { replayed.await() })
    }

    @Test
    fun aQueueFileThatCannotBeRead_isNotWrittenOverByConfigure_andIsReadByTheNextOne() = runBlocking {
        val file = InMemorySharedPreferences()
        val earlier = EventQueue.shared()
        earlier.configure(file)
        earlier.stop()
        earlier.enqueue("saved")
        EventQueue.resetForTesting()
        val savedQueue = file.getString("queued_events", null)

        val readable = AtomicBoolean(false)
        val sometimesUnreadable = object : android.content.SharedPreferences by file {
            override fun getString(key: String?, defValue: String?): String? =
                if (readable.get()) file.getString(key, defValue) else throw ClassCastException("not a string")
        }
        val queue = EventQueue.shared()
        queue.deferFlushUntilConfigured()
        queue.enqueue("before_configure")
        queue.configure(sometimesUnreadable)

        assertEquals("the saved events are not written over", savedQueue, file.getString("queued_events", null))

        readable.set(true)
        queue.configure(sometimesUnreadable)

        val replayed = CopyOnWriteArrayList<String>()
        val both = CompletableDeferred<Unit>()
        queue.trackFunction = { event, _, _, _, _ ->
            replayed.add(event)
            if (replayed.size == 2) both.complete(Unit)
            true
        }
        queue.flush()
        withTimeout(5000) { both.await() }
        assertEquals(listOf("saved", "before_configure"), replayed.toList())
    }

    @Test
    fun aDeferredFlush_waitsForConfigure_andSendsTheSavedEventsFirst() = runBlocking {
        val prefs = InMemorySharedPreferences()
        val earlier = EventQueue.shared()
        earlier.configure(prefs)
        earlier.stop()
        earlier.enqueue("saved")
        EventQueue.resetForTesting()

        val queue = EventQueue.shared()
        val replayed = java.util.concurrent.CopyOnWriteArrayList<String>()
        val both = CompletableDeferred<Unit>()
        queue.trackFunction = { event, _, _, _, _ ->
            replayed.add(event)
            if (replayed.size == 2) both.complete(Unit)
            true
        }
        queue.deferFlushUntilConfigured()
        queue.enqueue("before_configure")
        queue.flush()
        delay(300)
        assertTrue("Nothing is sent before the saved events are loaded", replayed.isEmpty())

        queue.configure(prefs)
        queue.flush()

        withTimeout(5000) { both.await() }
        assertEquals(listOf("saved", "before_configure"), replayed.toList())
    }

    @Test
    fun eventsQueuedWhileStopped_waitForConfigure_thenSend() = runBlocking {
        val queue = EventQueue.shared()
        val prefs = InMemorySharedPreferences()
        queue.configure(prefs)
        queue.stop()
        val replayed = CompletableDeferred<String>()
        queue.trackFunction = { event, _, _, _, _ ->
            replayed.complete(event)
            true
        }

        queue.enqueue("while_stopped")
        delay(300)
        assertFalse("A stopped queue must not send", replayed.isCompleted)

        queue.configure(prefs)
        queue.flush()

        assertEquals("while_stopped", withTimeout(5000) { replayed.await() })
    }

    @Test
    fun enqueue_atCapacity_whileTheWorkerDrains_neverThrows() {
        val queue = EventQueue.shared()
        val failures = CopyOnWriteArrayList<Throwable>()
        repeat(200) {
            val gate = CompletableDeferred<Unit>()
            queue.trackFunction = { _, _, _, _, _ ->
                gate.await()
                true
            }
            repeat(EventQueue.MAX_QUEUE_SIZE) { queue.enqueue("fill") }

            val start = CountDownLatch(1)
            val producers = (1..8).map {
                thread {
                    start.await()
                    repeat(20) {
                        try {
                            queue.enqueue("burst")
                        } catch (t: Throwable) {
                            failures.add(t)
                        }
                    }
                }
            }
            start.countDown()
            gate.complete(Unit)
            producers.forEach { it.join() }
            runBlocking { withTimeout(10_000) { while (queue.size() > 0) delay(5) } }
        }
        assertEquals(emptyList<Throwable>(), failures)
    }

    @Test
    fun enqueue_concurrently_atCapacity_keepsTheQueueAtItsCap() {
        val queue = EventQueue.shared()
        val gate = CompletableDeferred<Unit>()
        queue.trackFunction = { _, _, _, _, _ ->
            gate.await()
            true
        }
        repeat(EventQueue.MAX_QUEUE_SIZE) { queue.enqueue("fill") }

        val start = CountDownLatch(1)
        val producers = (1..8).map {
            thread {
                start.await()
                repeat(200) { queue.enqueue("burst") }
            }
        }
        start.countDown()
        producers.forEach { it.join() }

        assertEquals(EventQueue.MAX_QUEUE_SIZE, queue.size())
        gate.complete(Unit)
    }

    @Test
    fun trackTimestamp_isIsoInstantInUtc() {
        assertEquals("2023-11-14T22:13:20Z", trackTimestamp(1700000000000))
        assertEquals("2023-11-14T22:13:20.123Z", trackTimestamp(1700000000123))
    }

    // --- Backoff calculation ---

    @Test
    fun calculateBackoff_increasesExponentially() {
        val queue = EventQueue.shared()
        val b0 = queue.calculateBackoff(0)
        val b1 = queue.calculateBackoff(1)
        val b2 = queue.calculateBackoff(2)

        // Base is 2000ms * 2^retryCount + jitter(0-1000)
        // retry 0: 2000-3000
        assertTrue("Backoff at retry 0 should be >= 2000, was $b0", b0 >= 2000)
        assertTrue("Backoff at retry 0 should be <= 3000, was $b0", b0 <= 3000)

        // retry 1: 4000-5000
        assertTrue("Backoff at retry 1 should be >= 4000, was $b1", b1 >= 4000)
        assertTrue("Backoff at retry 1 should be <= 5000, was $b1", b1 <= 5000)

        // retry 2: 8000-9000
        assertTrue("Backoff at retry 2 should be >= 8000, was $b2", b2 >= 8000)
        assertTrue("Backoff at retry 2 should be <= 9000, was $b2", b2 <= 9000)
    }

    @Test
    fun calculateBackoff_cappedAtMaxDelay() {
        val queue = EventQueue.shared()
        // retry 20: 2000 * 2^20 = 2,097,152,000ms — should be capped at 300,000ms
        val backoff = queue.calculateBackoff(20)
        assertTrue("Backoff should be capped at 300000ms, was $backoff", backoff <= 300_000)
    }

    // --- Constants ---

    @Test
    fun maxQueueSize_is1000() {
        assertEquals(1000, EventQueue.MAX_QUEUE_SIZE)
    }

    @Test
    fun maxRetries_is10() {
        assertEquals(10, EventQueue.MAX_RETRIES)
    }
}
