package com.dashx.android.chat

import com.dashx.android.DashXError
import com.dashx.android.DashXException
import com.dashx.android.realtime.DashXRealtimeChatMessage
import com.dashx.android.realtime.DashXRealtimeChatStream
import com.dashx.android.realtime.DashXRealtimeMessage
import com.dashx.android.realtime.DashXRealtimeSubscription
import com.dashx.android.realtime.SubscriberHandle
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

private fun awaitUntil(timeoutMs: Long = 5000, what: String = "condition", condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (condition()) return
        Thread.sleep(10)
    }
    fail("Timed out waiting for: $what")
}

private fun msg(id: String, seq: Long) = ChatMessage(
    id = id,
    conversationId = "c1",
    externalUid = null,
    senderId = null,
    aiRole = "assistant",
    turnSeq = seq,
    renderedContent = JsonObject(emptyMap()),
    createdAt = "2026-08-25 10:00:00",
    sentAt = null
)

private fun frame(id: String, seq: Long) = DashXRealtimeMessage.InAppChatMessage(
    DashXRealtimeChatMessage(
        id = id,
        externalUid = "e-$id",
        conversationId = "c1",
        turnSeq = seq
    )
)

private class FakeBackend : ChatSessionBackend {
    val handles = CopyOnWriteArrayList<SubscriberHandle>()
    val unsubscribeCount = AtomicInteger(0)
    val summarizeCalls = AtomicInteger(0)
    val fetchPageCalls = CopyOnWriteArrayList<Int>()
    val fetchAfterCursors = CopyOnWriteArrayList<String>()
    val markReadIds = CopyOnWriteArrayList<String>()
    val sentClientMessageIds = CopyOnWriteArrayList<String>()
    /** The committed row the fake server returns for a send, keyed by the client message id. */
    @Volatile var sendResult: (String) -> ChatMessage = { clientMessageId ->
        msg("sent-$clientMessageId", 1_000).copy(externalUid = "in_app_chat:$clientMessageId")
    }

    @Volatile var count = 0
    @Volatile var pages: Map<Int, List<ChatMessage>> = emptyMap()
    @Volatile var after: (String) -> List<ChatMessage> = { emptyList() }
    /** When set, fetchPage suspends until completed — frames arriving meanwhile must buffer. */
    @Volatile var pageGate: CompletableDeferred<Unit>? = null
    /** The pages [pageGate] holds back; null holds back every page. */
    @Volatile var gatedPages: Set<Int>? = null
    @Volatile var pageFailure: DashXError? = null
    /** The identity session the fake account is in; a switch moves it. */
    @Volatile var generation = 0L
    /** When set, fetchAfter suspends until completed — the cursor walk stalls mid-flight. */
    @Volatile var afterGate: CompletableDeferred<Unit>? = null

    override fun subscribe(handle: SubscriberHandle): DashXRealtimeSubscription {
        handles.add(handle)
        return object : DashXRealtimeSubscription {
            override fun unsubscribe() { unsubscribeCount.incrementAndGet() }
        }
    }

    /** Thrown by the next [summarizeMessages] calls while positive; models a failing initial load. */
    @Volatile var summarizeFailures = 0
    @Volatile var summarizeFailure: Throwable = DashXException(DashXError.NetworkError("boom"))
    @Volatile var foreground = true

    override suspend fun summarizeMessages(conversationId: String): Int {
        summarizeCalls.incrementAndGet()
        if (summarizeFailures > 0) { summarizeFailures -= 1; throw summarizeFailure }
        return count
    }

    override fun isAppForeground(): Boolean = foreground

    override fun sessionGeneration(): Long = generation

    override suspend fun fetchPage(conversationId: String, limit: Int, page: Int): List<ChatMessage> {
        fetchPageCalls.add(page)
        if (gatedPages?.contains(page) != false) pageGate?.await()
        pageFailure?.let { throw DashXException(it) }
        return pages[page] ?: emptyList()
    }

    override suspend fun fetchAfter(conversationId: String, limit: Int, afterMessageId: String): List<ChatMessage> {
        fetchAfterCursors.add(afterMessageId)
        afterGate?.await()
        return after(afterMessageId)
    }

    override fun send(
        identityId: String,
        conversationId: String,
        content: JsonObject,
        clientMessageId: String,
        onSuccess: (ChatMessage) -> Unit,
        onError: (DashXError) -> Unit,
        stillValid: () -> Boolean
    ) {
        sentClientMessageIds.add(clientMessageId)
        onSuccess(sendResult(clientMessageId))
    }

    override fun markRead(
        identityId: String,
        conversationId: String,
        lastMessageId: String,
        onSuccess: (Boolean) -> Unit,
        onError: (DashXError) -> Unit
    ) {
        markReadIds.add(lastMessageId)
        onSuccess(true)
    }

    override fun setConversationVisible(conversationId: String, visible: Boolean) {}
    override fun dismissConversationNotifications(conversationId: String) {}
}

class ConversationSessionTest {

    private val key = ChatSessionKey(chatIdentityId = "identity-1", conversationId = "c1")

    private fun readyIds(lease: DashXConversationLease): List<String>? =
        (lease.state.value as? ConversationState.Ready)?.messages?.map { it.id }

    private fun openReady(
        backend: FakeBackend,
        history: List<ChatMessage>,
        streamTimeouts: ReplyStreamTimeouts = ReplyStreamTimeouts()
    ): Pair<ConversationSession, DashXConversationLease> {
        backend.count = history.size
        backend.pages = mapOf(maxOf(1, (history.size + 49) / 50) to history.takeLast(50))
        if (history.size > 50) {
            backend.pages = backend.pages + (1 to history.take(50))
        }
        val session = ConversationSession(key, backend, streamTimeouts)
        val lease = session.newLease()!!
        backend.handles[0].onEstablished(false)
        awaitUntil(what = "initial Ready") { readyIds(lease) == history.takeLast(50).map { it.id } || readyIds(lease) == history.map { it.id } }
        return session to lease
    }

    @Test
    fun initialLoad_transientFailure_retriesAndBecomesReady() {
        val backend = FakeBackend()
        backend.count = 1
        backend.pages = mapOf(1 to listOf(msg("m1", 1)))
        backend.summarizeFailures = 1

        val session = ConversationSession(key, backend)
        val lease = session.newLease()!!
        backend.handles[0].onEstablished(false)

        awaitUntil(what = "first attempt failed") { backend.summarizeCalls.get() == 1 }
        Thread.sleep(100)
        assertTrue("stays Loading while the retry is pending", lease.state.value is ConversationState.Loading)
        awaitUntil(what = "Ready after retry") { readyIds(lease) == listOf("m1") }
        assertEquals(2, backend.summarizeCalls.get())
        session.endSession()
    }

    @Test
    fun initialLoad_terminalFailure_reportsErrorWithoutRetry() {
        val backend = FakeBackend()
        backend.summarizeFailures = 1
        backend.summarizeFailure = DashXException(DashXError.GraphQLError("gone", DashXError.GraphQLError.NOT_FOUND))

        val session = ConversationSession(key, backend)
        val lease = session.newLease()!!
        backend.handles[0].onEstablished(false)

        awaitUntil(what = "Error") { lease.state.value is ConversationState.Error }
        Thread.sleep(1200)
        assertEquals("no retry for a terminal failure", 1, backend.summarizeCalls.get())
        session.endSession()
    }

    @Test
    fun markRead_requiresForegroundAndVisibilityAtMarkTime() {
        val backend = FakeBackend()
        val (session, lease) = openReady(backend, listOf(msg("m1", 1)))

        backend.foreground = false
        lease.setVisible(true)
        Thread.sleep(700)
        assertTrue("backgrounded: nothing marked", backend.markReadIds.isEmpty())

        backend.foreground = true
        session.onAppForegrounded()
        awaitUntil(what = "marked once foregrounded") { backend.markReadIds == listOf("m1") }

        // Hidden during the debounce: the pending mark must not fire.
        backend.handles[0].onFrame(frame("m2", 2))
        awaitUntil(what = "m2 displayed") { readyIds(lease) == listOf("m1", "m2") }
        lease.setVisible(false)
        Thread.sleep(700)
        assertEquals(listOf("m1"), backend.markReadIds.toList())
        session.endSession()
    }

    @Test
    fun framesArrivingDuringSnapshot_bufferAndAppearExactlyOnce() {
        val backend = FakeBackend()
        backend.count = 2
        backend.pages = mapOf(1 to listOf(msg("m1", 1), msg("m2", 2)))
        val gate = CompletableDeferred<Unit>()
        backend.pageGate = gate

        val session = ConversationSession(key, backend)
        val lease = session.newLease()!!
        backend.handles[0].onEstablished(false)
        awaitUntil(what = "fetch started") { backend.fetchPageCalls.size == 1 }

        // Arrives mid-fetch: must be buffered, then merged into the SAME emission as the history.
        backend.handles[0].onFrame(frame("m3", 3))
        Thread.sleep(100)
        assertTrue("no partial emission while the snapshot runs", lease.state.value is ConversationState.Loading)

        gate.complete(Unit)
        awaitUntil(what = "merged Ready") { readyIds(lease) == listOf("m1", "m2", "m3") }
    }

    @Test
    fun concurrentFrames_noneLostOrMisordered() {
        val backend = FakeBackend()
        val (_, lease) = openReady(backend, emptyList())

        val perThread = 50
        val threads = (0 until 4).map { t ->
            Thread {
                repeat(perThread) { i ->
                    val n = t * perThread + i
                    backend.handles[0].onFrame(frame("f%03d".format(n), n.toLong()))
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }

        awaitUntil(what = "all 200 frames merged") { readyIds(lease)?.size == 200 }
        val ids = readyIds(lease)!!
        assertEquals("no frame lost or duplicated", (0 until 200).map { "f%03d".format(it) }, ids)
    }

    @Test
    fun reconnect_fetchesForwardFromTheMark_preservingHistory() {
        val backend = FakeBackend()
        val (_, lease) = openReady(backend, listOf(msg("m1", 1), msg("m2", 2)))

        backend.after = { cursor -> if (cursor == "m2") listOf(msg("m3", 3), msg("m4", 4)) else emptyList() }
        backend.handles[0].onEstablished(true)

        awaitUntil(what = "forward merge") { readyIds(lease) == listOf("m1", "m2", "m3", "m4") }
        assertEquals("reconnect must not re-summarize", 1, backend.summarizeCalls.get())
        assertEquals("reconnect must not refetch pages", 1, backend.fetchPageCalls.size)
        assertEquals(listOf("m2"), backend.fetchAfterCursors)
    }

    @Test
    fun reconnect_gapLargerThanOnePage_loopsUntilShortPage() {
        val backend = FakeBackend()
        val (_, lease) = openReady(backend, listOf(msg("m1", 1), msg("m2", 2)))

        val fullPage = (1..50).map { msg("g%03d".format(it), 100L + it) }
        val shortPage = (51..60).map { msg("g%03d".format(it), 100L + it) }
        backend.after = { cursor ->
            when (cursor) {
                "m2" -> fullPage
                "g050" -> shortPage
                else -> emptyList()
            }
        }
        backend.handles[0].onEstablished(true)

        awaitUntil(what = "both pages merged") { readyIds(lease)?.size == 62 }
        assertEquals(listOf("m2", "g050"), backend.fetchAfterCursors)
        assertEquals("nothing duplicated", 62, readyIds(lease)!!.distinct().size)
    }

    @Test
    fun reconnect_withNoGap_causesNoStateChurn() {
        val backend = FakeBackend()
        val (_, lease) = openReady(backend, listOf(msg("m1", 1)))
        val before = lease.state.value

        backend.handles[0].onEstablished(true)
        awaitUntil(what = "cursor fetch ran") { backend.fetchAfterCursors.size == 1 }
        Thread.sleep(150)
        assertSame("an empty page must not emit a new state", before, lease.state.value)
    }

    @Test
    fun rejectedCursor_rebuildsOnce_andTheNextReconnectUsesAValidCursor() {
        val backend = FakeBackend()
        val (_, lease) = openReady(backend, listOf(msg("m1", 1), msg("m2", 2)))

        // The retained cursor (m2) was deleted server-side: the fetch is rejected, and the rebuilt
        // snapshot no longer contains it.
        backend.after = {
            throw DashXException(DashXError.GraphQLError(
                "`after_message_id` is not a visible message of this conversation.",
                DashXError.GraphQLError.UNPROCESSABLE_ENTITY
            ))
        }
        backend.count = 1
        backend.pages = mapOf(1 to listOf(msg("m1", 1)))
        backend.handles[0].onEstablished(true)

        awaitUntil(what = "rebuilt Ready") { readyIds(lease) == listOf("m1") }
        assertEquals("initial + rebuild", 2, backend.summarizeCalls.get())

        // The mark was recomputed from the replacement: the next reconnect submits m1, not m2.
        backend.after = { emptyList() }
        backend.handles[0].onEstablished(true)
        awaitUntil(what = "second reconnect fetch") { backend.fetchAfterCursors.size == 2 }
        assertEquals("m1", backend.fetchAfterCursors[1])
    }

    @Test
    fun reconnectRejectedByATokenProblem_keepsTheSnapshot_andDoesNotRebuild() {
        val backend = FakeBackend()
        val (_, lease) = openReady(backend, listOf(msg("m1", 1), msg("m2", 2)))

        // UNAUTHORIZED is not a cursor problem: rebuilding would fail the same way, and the auth
        // retry / provider refresh is what recovers it. The loaded list must stay on screen.
        backend.after = {
            throw DashXException(DashXError.GraphQLError(
                "Incorrect Identity Token: Expired.", DashXError.GraphQLError.UNAUTHORIZED
            ))
        }
        backend.handles[0].onEstablished(true)

        awaitUntil(what = "cursor fetch attempted") { backend.fetchAfterCursors.size == 1 }
        Thread.sleep(200)
        assertEquals(listOf("m1", "m2"), readyIds(lease))
        assertEquals("no rebuild for a non-cursor failure", 1, backend.summarizeCalls.get())
    }

    @Test
    fun reconnectRejectedByPermissionLoss_surfacesError_withoutRebuilding() {
        val backend = FakeBackend()
        val (_, lease) = openReady(backend, listOf(msg("m1", 1), msg("m2", 2)))

        backend.after = {
            throw DashXException(DashXError.GraphQLError(
                "You don't have access to this chat conversation.", DashXError.GraphQLError.FORBIDDEN
            ))
        }
        backend.handles[0].onEstablished(true)

        awaitUntil(what = "Error state") { lease.state.value is ConversationState.Error }
        val cause = (lease.state.value as ConversationState.Error).cause
        assertTrue(cause is DashXError.GraphQLError && cause.code == DashXError.GraphQLError.FORBIDDEN)
        assertEquals("no rebuild for a non-cursor failure", 1, backend.summarizeCalls.get())
    }

    @Test
    fun sendMessage_mergesTheCommittedRow_withoutWaitingForAFrame_andReportsTheClientId() {
        val backend = FakeBackend()
        val (_, lease) = openReady(backend, listOf(msg("m1", 1)))
        backend.sendResult = { clientId -> msg("m2", 2).copy(externalUid = "in_app_chat:$clientId") }

        val delivered = AtomicReference<ChatMessage?>(null)
        val clientMessageId = lease.sendMessage(
            JsonObject(emptyMap()),
            onSuccess = { delivered.set(it) },
            onError = { fail("send failed: ${it.message}") }
        )

        awaitUntil(what = "committed row merged") { readyIds(lease) == listOf("m1", "m2") }
        assertEquals(listOf(clientMessageId), backend.sentClientMessageIds)
        assertEquals("the backend's prefix is stripped", clientMessageId, delivered.get()!!.clientMessageId)
        assertEquals("in_app_chat:$clientMessageId", delivered.get()!!.externalUid)

        // Display-only: the merged send must not move the reconnect cursor past m1.
        backend.handles[0].onEstablished(true)
        awaitUntil(what = "reconnect fetch") { backend.fetchAfterCursors.size == 1 }
        assertEquals("m1", backend.fetchAfterCursors[0])
    }

    @Test
    fun clientMessageId_isNullForRowsTheVisitorDidNotSend() {
        assertEquals(null, msg("a", 1).copy(externalUid = "in_app_chat_reply:abc").clientMessageId)
        assertEquals(null, msg("a", 1).copy(externalUid = null).clientMessageId)
        assertEquals("k-1", msg("a", 1).copy(externalUid = "in_app_chat:k-1").clientMessageId)
    }

    private fun sendExpectingSessionEnded(backend: FakeBackend, lease: DashXConversationLease) {
        val error = AtomicReference<DashXError?>(null)
        lease.sendMessage(
            JsonObject(emptyMap()),
            onSuccess = { fail("a refused send must not succeed") },
            onError = { error.set(it) }
        )
        awaitUntil(what = "refusal reported") { error.get() != null }
        assertTrue(error.get() is DashXError.SessionEnded)
        assertTrue("nothing reaches the backend", backend.sentClientMessageIds.isEmpty())
    }

    @Test
    fun sendMessage_afterClose_sendsNothing_andReportsSessionEnded() {
        com.dashx.android.DashX.setCallbackDispatcher(kotlinx.coroutines.Dispatchers.Unconfined)
        val backend = FakeBackend()
        val (session, lease) = openReady(backend, listOf(msg("m1", 1)))
        session.newLease()!! // keeps the session open: only this lease is closed
        lease.close()

        sendExpectingSessionEnded(backend, lease)
        session.endSession()
    }

    @Test
    fun sendMessage_afterTheSessionEnded_sendsNothing_andReportsSessionEnded() {
        com.dashx.android.DashX.setCallbackDispatcher(kotlinx.coroutines.Dispatchers.Unconfined)
        val backend = FakeBackend()
        val (session, lease) = openReady(backend, listOf(msg("m1", 1)))
        session.endSession()

        sendExpectingSessionEnded(backend, lease)
    }

    @Test
    fun sendMessage_afterAnIdentitySwitch_sendsNothing_andReportsSessionEnded() {
        com.dashx.android.DashX.setCallbackDispatcher(kotlinx.coroutines.Dispatchers.Unconfined)
        val backend = FakeBackend()
        val (session, lease) = openReady(backend, listOf(msg("m1", 1)))
        // The account moved to another identity session while this one was still open.
        backend.generation += 1

        sendExpectingSessionEnded(backend, lease)
        session.endSession()
    }

    @Test
    fun partialCursorWalkFailure_keepsTheStableCursor_andRetriesTheWholeWalk() {
        val backend = FakeBackend()
        val (_, lease) = openReady(backend, listOf(msg("m1", 1), msg("m2", 2)))

        // First walk: one full page succeeds, the next request fails, and a newer frame is
        // buffered meanwhile. Nothing may merge — merging would advance the high-water mark past
        // the unfetched gap and skip those messages forever.
        val fullPage = (1..50).map { msg("g%03d".format(it), 100L + it) }
        val tail = (51..60).map { msg("g%03d".format(it), 100L + it) } + msg("z999", 999)
        val failures = AtomicInteger(0)
        backend.after = { cursor ->
            when {
                cursor == "m2" -> fullPage
                cursor == "g050" && failures.incrementAndGet() == 1 ->
                    throw DashXException(DashXError.NetworkError("mid-walk blip"))
                cursor == "g050" -> tail
                else -> emptyList()
            }
        }
        backend.handles[0].onEstablished(true)
        backend.handles[0].onFrame(frame("z999", 999)) // buffered while the walk runs

        awaitUntil(what = "first walk failed") { failures.get() == 1 }
        Thread.sleep(100)
        assertEquals("nothing merged from the incomplete walk", listOf("m1", "m2"), readyIds(lease))

        awaitUntil(what = "retried walk completes") { readyIds(lease)?.size == 63 }
        assertEquals("no message skipped or duplicated", 63, readyIds(lease)!!.distinct().size)
        assertEquals(
            "the retry restarts from the STABLE cursor, not the partial walk's tail",
            listOf("m2", "g050", "m2", "g050"),
            backend.fetchAfterCursors
        )
    }

    @Test
    fun transientGraphQLReconcileFailure_retries_andLiveFramesResume() {
        val backend = FakeBackend()
        val (_, lease) = openReady(backend, listOf(msg("m1", 1), msg("m2", 2)))

        // A transport failure surfaces as a code-less GraphQLError; the socket stays healthy, so
        // no reconnect re-runs the walk — the session must, or buffered frames never appear.
        val failures = AtomicInteger(0)
        backend.after = { cursor ->
            when {
                cursor == "m2" && failures.incrementAndGet() == 1 ->
                    throw DashXException(DashXError.GraphQLError("connection reset"))
                cursor == "m2" -> listOf(msg("m3", 3), msg("m4", 4))
                else -> emptyList()
            }
        }
        backend.handles[0].onEstablished(true)
        awaitUntil(what = "first walk failed") { failures.get() == 1 }
        Thread.sleep(100)
        assertEquals("the snapshot stays on screen", listOf("m1", "m2"), readyIds(lease))

        awaitUntil(what = "retried walk from the unchanged cursor") {
            readyIds(lease) == listOf("m1", "m2", "m3", "m4")
        }
        backend.handles[0].onFrame(frame("m5", 5))
        awaitUntil(what = "live frames flow again") {
            readyIds(lease) == listOf("m1", "m2", "m3", "m4", "m5")
        }
        assertEquals(listOf("m2", "m2"), backend.fetchAfterCursors)
    }

    @Test
    fun subscribeError_beforeAnySnapshot_surfacesError_lateAckRecovers() {
        val backend = FakeBackend()
        backend.count = 1
        backend.pages = mapOf(1 to listOf(msg("m1", 1)))
        val session = ConversationSession(key, backend)
        val lease = session.newLease()!!

        backend.handles[0].onSubscribeError(DashXError.SubscriptionFailed())
        awaitUntil(what = "Error state") {
            (lease.state.value as? ConversationState.Error)?.cause is DashXError.SubscriptionFailed
        }

        backend.handles[0].onEstablished(false)
        awaitUntil(what = "late ack recovers") { readyIds(lease) == listOf("m1") }
    }

    @Test
    fun subscribeError_afterReady_keepsTheSnapshot() {
        val backend = FakeBackend()
        val (_, lease) = openReady(backend, listOf(msg("m1", 1)))

        backend.handles[0].onSubscribeError(DashXError.SubscriptionFailed())
        Thread.sleep(150)
        assertEquals(listOf("m1"), readyIds(lease))
    }

    private fun history(size: Int) = (1..size).map { msg("m%03d".format(it), it.toLong()) }

    /** Server pages, oldest first: page 1 holds the oldest fifty rows, the last page the newest. */
    private fun pagesOf(history: List<ChatMessage>): Map<Int, List<ChatMessage>> =
        history.chunked(50).withIndex().associate { (index, rows) -> index + 1 to rows }

    private fun hasOlderMessages(lease: DashXConversationLease): Boolean =
        (lease.state.value as ConversationState.Ready).hasOlderMessages

    @Test
    fun ready_shortTailPage_alsoLoadsThePageBefore() {
        val backend = FakeBackend()
        backend.count = 51
        backend.pages = pagesOf(history(51))
        val session = ConversationSession(key, backend)
        val lease = session.newLease()!!
        backend.handles[0].onEstablished(false)
        awaitUntil(what = "both pages Ready") { readyIds(lease) == history(51).map { it.id } }
        assertEquals(false, hasOlderMessages(lease))

        // Nothing left to page: another request is a no-op, not a fetch.
        lease.loadPreviousPage()
        Thread.sleep(200)
        assertEquals(listOf(2, 1), backend.fetchPageCalls)
        session.endSession()
    }

    @Test
    fun ready_reportsOlderHistory_untilTheFirstPageIsFetched() {
        val backend = FakeBackend()
        backend.count = 101
        backend.pages = pagesOf(history(101))
        val session = ConversationSession(key, backend)
        val lease = session.newLease()!!
        backend.handles[0].onEstablished(false)
        awaitUntil(what = "tail and the page before Ready") { readyIds(lease) == history(101).takeLast(51).map { it.id } }
        assertTrue("fifty rows behind the first screen", hasOlderMessages(lease))

        lease.loadPreviousPage()
        awaitUntil(what = "first page prepended") { readyIds(lease)?.size == 101 }
        assertEquals(false, hasOlderMessages(lease))

        lease.loadPreviousPage()
        Thread.sleep(200)
        assertEquals(listOf(3, 2, 1), backend.fetchPageCalls)
        session.endSession()
    }

    @Test
    fun loadPreviousPage_completionReportsSuccess_andIgnoredCallsIndependently() {
        com.dashx.android.DashX.setCallbackDispatcher(kotlinx.coroutines.Dispatchers.Unconfined)
        val backend = FakeBackend()
        backend.count = 100
        backend.pages = pagesOf(history(100))
        val session = ConversationSession(key, backend)
        val lease = session.newLease()!!
        backend.handles[0].onEstablished(false)
        awaitUntil(what = "newest page Ready") { readyIds(lease)?.size == 50 }

        val gate = CompletableDeferred<Unit>()
        backend.pageGate = gate
        val activeCompleted = AtomicInteger(0)
        val ignoredCompleted = AtomicInteger(0)
        lease.loadPreviousPage(onError = { fail("active request should succeed") },
            onComplete = { activeCompleted.incrementAndGet() })
        awaitUntil(what = "older page in flight") { backend.fetchPageCalls.toList() == listOf(2, 1) }
        lease.loadPreviousPage(onError = { fail("ignored request cannot fail") },
            onComplete = { ignoredCompleted.incrementAndGet() })
        awaitUntil(what = "ignored call completed") { ignoredCompleted.get() == 1 }
        assertEquals(0, activeCompleted.get())

        gate.complete(Unit)
        awaitUntil(what = "active call completed") { activeCompleted.get() == 1 }
        assertEquals(100, readyIds(lease)?.size)
        lease.loadPreviousPage(onError = null, onComplete = { ignoredCompleted.incrementAndGet() })
        awaitUntil(what = "no older history completed") { ignoredCompleted.get() == 2 }
        assertEquals(listOf(2, 1), backend.fetchPageCalls.toList())
        session.endSession()
    }

    @Test
    fun loadPreviousPage_completesEvenWhenTheStateDoesNotChange() {
        com.dashx.android.DashX.setCallbackDispatcher(kotlinx.coroutines.Dispatchers.Unconfined)
        val backend = FakeBackend()
        backend.count = 150
        backend.pages = pagesOf(history(150))
        val session = ConversationSession(key, backend)
        val lease = session.newLease()!!
        backend.handles[0].onEstablished(false)
        awaitUntil(what = "newest page Ready") { readyIds(lease)?.size == 50 }
        val before = lease.state.value
        // Nothing returned for this page; paging remains true and the displayed state is equal.
        backend.pages = backend.pages + (2 to emptyList())
        val completed = AtomicInteger(0)
        lease.loadPreviousPage(onError = { fail("empty page should not fail") },
            onComplete = { completed.incrementAndGet() })
        awaitUntil(what = "unchanged request completed") { completed.get() == 1 }
        assertSame(before, lease.state.value)
        assertEquals(listOf(3, 2), backend.fetchPageCalls.toList())
        session.endSession()
    }

    @Test
    fun loadPreviousPage_reportsErrorBeforeCompletion_evenIfTheErrorHandlerThrows() {
        com.dashx.android.DashX.setCallbackDispatcher(kotlinx.coroutines.Dispatchers.Unconfined)
        val backend = FakeBackend()
        backend.count = 100
        backend.pages = pagesOf(history(100))
        val session = ConversationSession(key, backend)
        val lease = session.newLease()!!
        backend.handles[0].onEstablished(false)
        awaitUntil(what = "newest page Ready") { readyIds(lease)?.size == 50 }

        backend.pageFailure = DashXError.NetworkError("offline")
        val events = CopyOnWriteArrayList<String>()
        lease.loadPreviousPage(onError = { error ->
            assertTrue(error is DashXError.NetworkError)
            events.add("error")
            throw IllegalStateException("host callback threw")
        }, onComplete = { events.add("complete") })
        awaitUntil(what = "failure completed") { events.size == 2 }
        assertEquals(listOf("error", "complete"), events.toList())
        assertEquals(50, readyIds(lease)?.size)
        session.endSession()
    }

    @Test
    fun loadPreviousPage_completesWhenCancelled_andWhenCalledAfterSessionEnd() {
        com.dashx.android.DashX.setCallbackDispatcher(kotlinx.coroutines.Dispatchers.Unconfined)
        val backend = FakeBackend()
        backend.count = 100
        backend.pages = pagesOf(history(100))
        val session = ConversationSession(key, backend)
        val lease = session.newLease()!!
        backend.handles[0].onEstablished(false)
        awaitUntil(what = "newest page Ready") { readyIds(lease)?.size == 50 }

        backend.pageGate = CompletableDeferred()
        val completed = AtomicInteger(0)
        val errors = AtomicInteger(0)
        lease.loadPreviousPage(onError = { errors.incrementAndGet() },
            onComplete = { completed.incrementAndGet() })
        awaitUntil(what = "older page in flight") { backend.fetchPageCalls.toList() == listOf(2, 1) }
        session.endSession()
        awaitUntil(what = "cancelled request completed") { completed.get() == 1 }
        lease.loadPreviousPage(onError = { errors.incrementAndGet() },
            onComplete = { completed.incrementAndGet() })
        awaitUntil(what = "already ended request completed") { completed.get() == 2 }
        lease.close()
        lease.loadPreviousPage(onError = { errors.incrementAndGet() },
            onComplete = { completed.incrementAndGet() })
        awaitUntil(what = "closed request completed") { completed.get() == 3 }
        assertEquals(0, errors.get())
        assertEquals(listOf(2, 1), backend.fetchPageCalls.toList())
    }

    @Test
    fun loadPreviousPage_runsOneFetchAtATime() {
        val backend = FakeBackend()
        backend.count = 150
        backend.pages = pagesOf(history(150))
        val session = ConversationSession(key, backend)
        val lease = session.newLease()!!
        backend.handles[0].onEstablished(false)
        awaitUntil(what = "newest page Ready") { readyIds(lease)?.size == 50 }

        val gate = CompletableDeferred<Unit>()
        backend.pageGate = gate
        lease.loadPreviousPage()
        lease.loadPreviousPage()
        awaitUntil(what = "older page in flight") { backend.fetchPageCalls.toList() == listOf(3, 2) }
        Thread.sleep(150)
        assertEquals("a request while one is in flight is a no-op", listOf(3, 2), backend.fetchPageCalls.toList())

        gate.complete(Unit)
        awaitUntil(what = "page 2 prepended") { readyIds(lease)?.size == 100 }
        lease.loadPreviousPage()
        awaitUntil(what = "page 1 prepended") { readyIds(lease)?.size == 150 }
        assertEquals(listOf(3, 2, 1), backend.fetchPageCalls.toList())
        assertEquals(false, hasOlderMessages(lease))
        session.endSession()
    }

    @Test
    fun loadPreviousPage_fetchedAgainstAReplacedSnapshot_isDropped() {
        val backend = FakeBackend()
        backend.count = 150
        backend.pages = pagesOf(history(150))
        val session = ConversationSession(key, backend)
        val lease = session.newLease()!!
        backend.handles[0].onEstablished(false)
        awaitUntil(what = "newest page Ready") { readyIds(lease)?.size == 50 }

        val gate = CompletableDeferred<Unit>()
        backend.pageGate = gate
        backend.gatedPages = setOf(2)
        val completed = AtomicInteger(0)
        lease.loadPreviousPage(onError = { fail("discarded request should not fail") },
            onComplete = { completed.incrementAndGet() })
        awaitUntil(what = "older page in flight") { backend.fetchPageCalls.toList() == listOf(3, 2) }

        // Messages were deleted meanwhile: the reconnect's cursor is rejected and the rebuilt
        // snapshot is a single page, so page 2 of the old numbering no longer exists.
        val remaining = history(150).takeLast(40)
        backend.after = {
            throw DashXException(DashXError.GraphQLError(
                "`after_message_id` is not a visible message of this conversation.",
                DashXError.GraphQLError.UNPROCESSABLE_ENTITY
            ))
        }
        backend.count = remaining.size
        backend.pages = pagesOf(remaining)
        backend.handles[0].onEstablished(true)
        awaitUntil(what = "rebuilt Ready") { readyIds(lease) == remaining.map { it.id } }
        assertEquals(false, hasOlderMessages(lease))

        gate.complete(Unit)
        awaitUntil(what = "discarded request completed") { completed.get() == 1 }
        assertEquals(remaining.map { it.id }, readyIds(lease))
        assertEquals("the stale page must not reopen paging", false, hasOlderMessages(lease))
        session.endSession()
    }

    @Test
    fun ready_singlePageConversation_hasNoOlderHistory() {
        val backend = FakeBackend()
        val (_, lease) = openReady(backend, listOf(msg("m1", 1)))
        assertEquals(false, (lease.state.value as ConversationState.Ready).hasOlderMessages)
    }

    @Test
    fun loadPreviousPage_neverMovesTheReconnectCursorBackward() {
        val backend = FakeBackend()
        backend.count = 100
        backend.pages = pagesOf(history(100))

        val session = ConversationSession(key, backend)
        val lease = session.newLease()!!
        backend.handles[0].onEstablished(false)
        awaitUntil(what = "newest page Ready") { readyIds(lease)?.size == 50 }

        lease.loadPreviousPage()
        awaitUntil(what = "older page prepended") { readyIds(lease)?.size == 100 }

        backend.after = { emptyList() }
        backend.handles[0].onEstablished(true)
        awaitUntil(what = "cursor fetch") { backend.fetchAfterCursors.size == 1 }
        assertEquals("the mark is the newest message, not the last-fetched page's tail", "m100", backend.fetchAfterCursors[0])
    }

    @Test
    fun outOfOrderFrame_doesNotAdvanceTheCursor_reconnectRecoversTheLostSibling() {
        val backend = FakeBackend()
        val (_, lease) = openReady(backend, listOf(msg("m1", 1)))

        // m2 and m3 commit server-side, but m3's frame overtakes m2's (frames can arrive out of
        // order) and m2's is lost with the connection. m3 is displayed,
        // yet the server has only confirmed history through m1.
        backend.handles[0].onFrame(frame("m3", 3))
        awaitUntil(what = "m3 displayed") { readyIds(lease) == listOf("m1", "m3") }

        backend.after = { cursor -> if (cursor == "m1") listOf(msg("m2", 2), msg("m3", 3)) else emptyList() }
        backend.handles[0].onEstablished(true)

        awaitUntil(what = "lost sibling recovered") { readyIds(lease) == listOf("m1", "m2", "m3") }
        assertEquals(
            "the reconnect walk must start at the server-confirmed cursor, not the frame — " +
                "afterMessageId=m3 could never return m2",
            listOf("m1"),
            backend.fetchAfterCursors
        )

        // The walk's last fetched row is now server-confirmed and becomes the cursor.
        backend.handles[0].onEstablished(true)
        awaitUntil(what = "second cursor fetch") { backend.fetchAfterCursors.size == 2 }
        assertEquals("m3", backend.fetchAfterCursors[1])
    }

    @Test
    fun bufferedFrameDuringSnapshot_doesNotAdvanceTheCursor() {
        val backend = FakeBackend()
        backend.count = 1
        backend.pages = mapOf(1 to listOf(msg("m1", 1)))
        val gate = CompletableDeferred<Unit>()
        backend.pageGate = gate

        val session = ConversationSession(key, backend)
        val lease = session.newLease()!!
        backend.handles[0].onEstablished(false)
        awaitUntil(what = "fetch started") { backend.fetchPageCalls.size == 1 }

        // Same overtake, one layer deeper: the frame lands while the snapshot is still fetching,
        // so it merges from the buffer — the cursor must still come from the fetched page only.
        backend.handles[0].onFrame(frame("m3", 3))
        gate.complete(Unit)
        awaitUntil(what = "snapshot + buffered frame Ready") { readyIds(lease) == listOf("m1", "m3") }

        backend.after = { cursor -> if (cursor == "m1") listOf(msg("m2", 2), msg("m3", 3)) else emptyList() }
        backend.handles[0].onEstablished(true)

        awaitUntil(what = "gap healed") { readyIds(lease) == listOf("m1", "m2", "m3") }
        assertEquals(listOf("m1"), backend.fetchAfterCursors)
    }

    @Test
    fun stateListener_replaysCurrentStateOnAdd_andDiesWithItsLease() {
        com.dashx.android.DashX.setCallbackDispatcher(kotlinx.coroutines.Dispatchers.Unconfined)
        val backend = FakeBackend()
        val (session, lease1) = openReady(backend, listOf(msg("m1", 1)))

        // A second screen opens the already-loaded conversation: its listener must render NOW.
        val lease2 = session.newLease()!!
        val seen2 = CopyOnWriteArrayList<ConversationState>()
        lease2.addStateListener { seen2.add(it) }
        awaitUntil(what = "replayed current state") {
            seen2.any { it is ConversationState.Ready && it.messages.map { m -> m.id } == listOf("m1") }
        }

        val seen1 = CopyOnWriteArrayList<ConversationState>()
        lease1.addStateListener { seen1.add(it) }
        lease2.close()

        backend.handles[0].onFrame(frame("m2", 2))
        awaitUntil(what = "open lease notified") {
            seen1.any { it is ConversationState.Ready && it.messages.map { m -> m.id } == listOf("m1", "m2") }
        }
        assertTrue(
            "a closed lease's listener must not keep receiving states",
            seen2.none { it is ConversationState.Ready && it.messages.size == 2 }
        )
    }

    @Test
    fun readMark_neverAdvancesToAnUnconfirmedFrame_reconcilesFirst() {
        val backend = FakeBackend()
        val (_, lease) = openReady(backend, listOf(msg("m1", 1)))

        lease.setVisible(true)
        awaitUntil(what = "confirmed newest marked") { backend.markReadIds == listOf("m1") }

        // m3's frame overtakes lost m2. m3 is displayed but unconfirmed: it must trigger a
        // reconcile (stalled at the gate), and must NOT be marked read — marking it would mark
        // the unseen m2 read server-side and kill its push.
        val gate = CompletableDeferred<Unit>()
        backend.afterGate = gate
        backend.after = { cursor -> if (cursor == "m1") listOf(msg("m2", 2), msg("m3", 3)) else emptyList() }
        backend.handles[0].onFrame(frame("m3", 3))

        awaitUntil(what = "reconcile started from the confirmed cursor") {
            backend.fetchAfterCursors == listOf("m1")
        }
        awaitUntil(what = "m3 displayed") { readyIds(lease) == listOf("m1", "m3") }
        Thread.sleep(600) // > MARK_DEBOUNCE_MS: any premature mark of m3 would have fired by now
        assertEquals(listOf("m1"), backend.markReadIds)

        gate.complete(Unit)
        awaitUntil(what = "gap healed") { readyIds(lease) == listOf("m1", "m2", "m3") }
        awaitUntil(what = "confirmed tail marked") { backend.markReadIds == listOf("m1", "m3") }
    }

    // ---- streamed replies ----

    private val delta = DashXRealtimeChatStream.Kind.DELTA
    private val end = DashXRealtimeChatStream.Kind.END

    private fun stream(
        turn: Long,
        run: Long = 1,
        seq: Int,
        kind: DashXRealtimeChatStream.Kind = delta,
        text: String? = null,
        responseId: String? = "resp-1",
        persisted: Boolean? = null
    ) = DashXRealtimeMessage.InAppChatStream(
        DashXRealtimeChatStream(
            conversationId = "c1", turnSeq = turn, run = run, seq = seq, kind = kind,
            responseId = if (kind == delta) responseId else null, text = text, persisted = persisted
        )
    )

    private fun streamingReply(lease: DashXConversationLease): ChatStreamingReply? =
        (lease.state.value as? ConversationState.Ready)?.streamingReply

    private fun deliver(backend: FakeBackend, vararg frames: DashXRealtimeMessage) {
        frames.forEach { backend.handles[0].onFrame(it) }
    }

    @Test
    fun streamedReply_growsThenGivesWayToTheStoredReply() {
        val backend = FakeBackend()
        val (session, lease) = openReady(backend, listOf(msg("m1", 1)))

        deliver(backend, stream(2, seq = 0, text = "Hel"), stream(2, seq = 1, text = "lo"))
        awaitUntil(what = "streamed text") {
            streamingReply(lease) == ChatStreamingReply(turnSeq = 2, text = "Hello", isComplete = false)
        }

        deliver(backend, stream(2, seq = 2, kind = end, persisted = true))
        awaitUntil(what = "stream complete") { streamingReply(lease)?.isComplete == true }

        deliver(backend, frame("r2", 2))
        awaitUntil(what = "stored reply replaces the stream") { readyIds(lease) == listOf("m1", "r2") }
        assertNull(streamingReply(lease))
        session.endSession()
    }

    @Test
    fun storedReplyArrivingFirst_suppressesTheTurnsLateFrames() {
        val backend = FakeBackend()
        val (session, lease) = openReady(backend, listOf(msg("m1", 1)))

        deliver(backend, frame("r2", 2))
        awaitUntil(what = "stored reply") { readyIds(lease) == listOf("m1", "r2") }
        deliver(backend, stream(2, seq = 0, text = "late"), stream(2, seq = 1, kind = end, persisted = true))
        Thread.sleep(150)
        assertNull("a turn already answered must not show a stream", streamingReply(lease))
        session.endSession()
    }

    @Test
    fun visitorMessageOfTheSameTurn_doesNotEndTheStream() {
        val backend = FakeBackend()
        val (session, lease) = openReady(backend, listOf(msg("m1", 1)))
        backend.sendResult = { msg("v2", 2).copy(externalUid = "in_app_chat:abc", aiRole = "user") }
        lease.sendMessage(JsonObject(emptyMap()), {}, {})
        awaitUntil(what = "visitor row") { readyIds(lease) == listOf("m1", "v2") }

        deliver(backend, stream(2, seq = 0, text = "Answer"))
        awaitUntil(what = "stream for the visitor's turn") { streamingReply(lease)?.text == "Answer" }
        session.endSession()
    }

    @Test
    fun laterTurn_endsTheOvertakenStreamAndIgnoresItsLateFrames() {
        val backend = FakeBackend()
        val (session, lease) = openReady(backend, listOf(msg("m1", 1)))

        deliver(backend, stream(2, seq = 0, text = "stale"))
        awaitUntil(what = "stream") { streamingReply(lease)?.text == "stale" }
        deliver(backend, followUpFrame, stream(2, seq = 1, text = " answer"))
        awaitUntil(what = "stream ended by the later turn") {
            readyIds(lease) == listOf("m1", "v3") && streamingReply(lease) == null
        }
        Thread.sleep(150)
        assertNull(streamingReply(lease))

        deliver(backend, stream(3, seq = 0, text = "fresh"))
        awaitUntil(what = "stream for the later turn") { streamingReply(lease)?.text == "fresh" }
        session.endSession()
    }

    private val followUpRow = msg("v3", 3).copy(externalUid = "in_app_chat:abc", aiRole = "user")
    private val followUpFrame = DashXRealtimeMessage.InAppChatMessage(
        DashXRealtimeChatMessage(
            id = "v3", externalUid = "in_app_chat:abc", conversationId = "c1",
            aiRole = "user", turnSeq = 3
        )
    )

    @Test
    fun finishedRunOvertakenByALaterTurn_stillFetchesItsLostStoredReply() {
        val backend = FakeBackend()
        val (session, lease) = openReady(
            backend, listOf(msg("m1", 1)), ReplyStreamTimeouts(idleMs = 5_000, storedReplyGraceMs = 300)
        )
        backend.after = { cursor -> if (cursor == "m1") listOf(msg("r2", 2), followUpRow) else emptyList() }

        // r2's own frame is lost; the lease is not visible, so read marking reconciles nothing.
        deliver(backend, stream(2, seq = 0, text = "Done"), stream(2, seq = 1, kind = end, persisted = true))
        awaitUntil(what = "finished preview") { streamingReply(lease)?.isComplete == true }
        deliver(backend, followUpFrame, stream(3, seq = 0, text = "next"))
        awaitUntil(what = "later turn streaming") { streamingReply(lease)?.text == "next" }

        awaitUntil(what = "stored reply fetched") { readyIds(lease) == listOf("m1", "r2", "v3") }
        assertEquals(listOf("m1"), backend.fetchAfterCursors.toList())
        assertEquals("next", streamingReply(lease)?.text)
        session.endSession()
    }

    @Test
    fun endArrivingAfterALaterTurn_stillFetchesItsLostStoredReply() {
        val backend = FakeBackend()
        val (session, lease) = openReady(
            backend, listOf(msg("m1", 1)), ReplyStreamTimeouts(idleMs = 5_000, storedReplyGraceMs = 300)
        )
        backend.after = { cursor -> if (cursor == "m1") listOf(msg("r2", 2), followUpRow) else emptyList() }

        deliver(backend, stream(2, seq = 0, text = "Done"), followUpFrame)
        awaitUntil(what = "preview ended by the later turn") {
            readyIds(lease) == listOf("m1", "v3") && streamingReply(lease) == null
        }
        deliver(backend, stream(2, seq = 1, kind = end, persisted = true))

        awaitUntil(what = "stored reply fetched") { readyIds(lease) == listOf("m1", "r2", "v3") }
        assertNull(streamingReply(lease))
        session.endSession()
    }

    @Test
    fun unfinishedRunOvertakenByALaterTurn_stillChecksHistoryWhenItGoesQuiet() {
        val backend = FakeBackend()
        val (session, lease) = openReady(
            backend, listOf(msg("m1", 1)), ReplyStreamTimeouts(idleMs = 500, storedReplyGraceMs = 30_000)
        )
        backend.after = { cursor -> if (cursor == "m1") listOf(msg("r2", 2), followUpRow) else emptyList() }

        // A lagging socket drops turn 2's END and its stored frame; the lease is not visible.
        deliver(backend, stream(2, seq = 0, text = "Done"), followUpFrame)
        awaitUntil(what = "preview ended by the later turn") {
            readyIds(lease) == listOf("m1", "v3") && streamingReply(lease) == null
        }
        deliver(
            backend,
            stream(3, seq = 0, text = "next"),
            stream(3, seq = 1, kind = end, persisted = true)
        )

        awaitUntil(what = "stored reply fetched") { readyIds(lease) == listOf("m1", "r2", "v3") }
        assertEquals(listOf("m1"), backend.fetchAfterCursors.toList())
        assertEquals(ChatStreamingReply(turnSeq = 3, text = "next", isComplete = true), streamingReply(lease))
        session.endSession()
    }

    @Test
    fun endWithoutAStoredReplyAfterALaterTurn_cancelsTheIdleCheck() {
        val backend = FakeBackend()
        val (session, lease) = openReady(
            backend, listOf(msg("m1", 1)), ReplyStreamTimeouts(idleMs = 500, storedReplyGraceMs = 30_000)
        )

        deliver(backend, stream(2, seq = 0, text = "Done"), followUpFrame)
        awaitUntil(what = "preview ended by the later turn") {
            readyIds(lease) == listOf("m1", "v3") && streamingReply(lease) == null
        }
        // The server drops turn 2's reply once turn 3 is in, after turn 3 has started streaming.
        deliver(
            backend,
            stream(3, seq = 0, text = "next"),
            stream(3, seq = 1, kind = end, persisted = true),
            stream(2, seq = 1, kind = end, persisted = false)
        )
        awaitUntil(what = "later turn finished") { streamingReply(lease)?.isComplete == true }
        Thread.sleep(800)
        assertTrue("an END without a stored reply still fetched", backend.fetchAfterCursors.isEmpty())
        session.endSession()
    }

    @Test
    fun storedReplyArrivingWithinTheGracePeriod_needsNoFetch() {
        val backend = FakeBackend()
        val (session, lease) = openReady(
            backend, listOf(msg("m1", 1)), ReplyStreamTimeouts(idleMs = 5_000, storedReplyGraceMs = 200)
        )

        deliver(backend, stream(2, seq = 0, text = "Done"), stream(2, seq = 1, kind = end, persisted = true))
        deliver(backend, frame("r2", 2))
        awaitUntil(what = "stored reply") { readyIds(lease) == listOf("m1", "r2") }
        Thread.sleep(400)
        assertTrue("a delivered reply was fetched again", backend.fetchAfterCursors.isEmpty())
        session.endSession()
    }

    @Test
    fun liveReplyDuringATimeoutFetch_showsWithoutWaitingForIt() {
        val backend = FakeBackend()
        val (session, lease) = openReady(
            backend, listOf(msg("m1", 1)), ReplyStreamTimeouts(idleMs = 200, storedReplyGraceMs = 30_000)
        )
        lease.setVisible(true)
        val gate = CompletableDeferred<Unit>()
        backend.afterGate = gate
        backend.after = { cursor -> if (cursor == "m1") listOf(msg("r2", 2)) else emptyList() }

        deliver(backend, stream(2, seq = 0, text = "Checking"))
        awaitUntil(what = "timeout fetch in flight") { backend.fetchAfterCursors.toList() == listOf("m1") }
        deliver(backend, frame("r2", 2))
        awaitUntil(what = "live reply shown during the fetch") { readyIds(lease) == listOf("m1", "r2") }
        assertNull(streamingReply(lease))
        Thread.sleep(600)
        assertTrue("marked an unconfirmed message read", "r2" !in backend.markReadIds)

        gate.complete(Unit)
        awaitUntil(what = "confirmed reply marked read") { "r2" in backend.markReadIds }
        assertEquals(listOf("m1", "r2"), readyIds(lease))
        session.endSession()
    }

    @Test
    fun reconnectDuringATimeoutFetch_holdsLiveMessagesUntilAFetchAfterItSucceeds() {
        val backend = FakeBackend()
        val (session, lease) = openReady(
            backend, listOf(msg("m1", 1)), ReplyStreamTimeouts(idleMs = 200, storedReplyGraceMs = 30_000)
        )
        val beforeDrop = CompletableDeferred<Unit>()
        backend.afterGate = beforeDrop

        deliver(backend, stream(2, seq = 0, text = "Checking"))
        awaitUntil(what = "timeout fetch in flight") { backend.fetchAfterCursors.toList() == listOf("m1") }
        // The socket drops, missing m2, and reconnects; m3 arrives on the new connection.
        backend.handles[0].onEstablished(true)
        deliver(backend, frame("m3", 3))
        Thread.sleep(150)
        val afterReconnect = CompletableDeferred<Unit>()
        backend.afterGate = afterReconnect
        beforeDrop.complete(Unit)

        awaitUntil(what = "refetch in flight") { backend.fetchAfterCursors.size == 2 }
        backend.after = { cursor -> if (cursor == "m1") listOf(msg("m2", 2), msg("m3", 3)) else emptyList() }
        Thread.sleep(150)
        assertEquals("a live message showed past the gap", listOf("m1"), readyIds(lease))

        afterReconnect.complete(Unit)
        awaitUntil(what = "gap filled") { readyIds(lease) == listOf("m1", "m2", "m3") }
        Thread.sleep(150)
        assertEquals("the repeat is the rerun", listOf("m1", "m1"), backend.fetchAfterCursors.toList())
        session.endSession()
    }

    @Test
    fun liveMessageDuringAReconnectSync_waitsForItEvenAfterAStreamTimeout() {
        val backend = FakeBackend()
        val (session, lease) = openReady(
            backend, listOf(msg("m1", 1)), ReplyStreamTimeouts(idleMs = 200, storedReplyGraceMs = 30_000)
        )
        val gate = CompletableDeferred<Unit>()
        backend.afterGate = gate
        backend.after = { cursor -> if (cursor == "m1") listOf(msg("m2", 2), msg("r3", 3)) else emptyList() }

        // m2 was sent while the socket was down.
        backend.handles[0].onEstablished(true)
        awaitUntil(what = "reconnect fetch in flight") { backend.fetchAfterCursors.toList() == listOf("m1") }
        deliver(backend, stream(3, seq = 0, text = "Checking"))
        awaitUntil(what = "preview") { streamingReply(lease)?.text == "Checking" }
        awaitUntil(what = "quiet preview hidden") { streamingReply(lease) == null }
        deliver(backend, frame("r3", 3))
        Thread.sleep(300)
        assertEquals("a live message showed past the gap", listOf("m1"), readyIds(lease))

        gate.complete(Unit)
        awaitUntil(what = "gap filled") { readyIds(lease) == listOf("m1", "m2", "r3") }
        session.endSession()
    }

    @Test
    fun endWithoutAStoredReply_clearsTheStreamAndIgnoresItsLateFrames() {
        val backend = FakeBackend()
        val (session, lease) = openReady(backend, listOf(msg("m1", 1)))

        deliver(backend, stream(2, seq = 0, text = "partial"))
        awaitUntil(what = "stream") { streamingReply(lease)?.text == "partial" }
        deliver(backend, stream(2, seq = 1, kind = end, persisted = false), stream(2, seq = 2, text = "late"))
        awaitUntil(what = "stream cleared") { streamingReply(lease) == null }
        Thread.sleep(150)
        assertNull(streamingReply(lease))
        session.endSession()
    }

    @Test
    fun retriedRun_replacesTheAbandonedOneWhoseLateFramesAreIgnored() {
        val backend = FakeBackend()
        val (session, lease) = openReady(backend, listOf(msg("m1", 1)))

        deliver(backend, stream(2, run = 4, seq = 0, text = "abandoned"))
        awaitUntil(what = "first run") { streamingReply(lease)?.text == "abandoned" }
        deliver(backend, stream(2, run = 5, seq = 0, text = "retry"), stream(2, run = 4, seq = 1, text = " late"))
        awaitUntil(what = "retry shown") { streamingReply(lease)?.text == "retry" }
        Thread.sleep(150)
        assertEquals("retry", streamingReply(lease)?.text)
        session.endSession()
    }

    @Test
    fun onlyTheLastModelResponseIsShown_andAMissingFrameHidesWhatFollows() {
        val backend = FakeBackend()
        val (session, lease) = openReady(backend, listOf(msg("m1", 1)))

        deliver(
            backend,
            stream(2, seq = 0, text = "Let me check.", responseId = "before-tool"),
            stream(2, seq = 1, text = "It is", responseId = "answer"),
            stream(2, seq = 3, text = " sunny", responseId = "answer")
        )
        awaitUntil(what = "answer text") { streamingReply(lease)?.text == "It is" }
        deliver(backend, stream(2, seq = 2, text = " warm and", responseId = "answer"))
        awaitUntil(what = "gap filled") { streamingReply(lease)?.text == "It is warm and sunny" }
        session.endSession()
    }

    @Test
    fun reconnect_dropsAnUnfinishedStreamButKeepsAFinishedOne() {
        val backend = FakeBackend()
        val (session, lease) = openReady(backend, listOf(msg("m1", 1)))

        deliver(backend, stream(2, seq = 0, text = "cut off"))
        awaitUntil(what = "stream") { streamingReply(lease)?.text == "cut off" }
        backend.handles[0].onEstablished(true)
        awaitUntil(what = "unfinished stream dropped") { streamingReply(lease) == null }

        deliver(backend, stream(3, seq = 0, text = "done"), stream(3, seq = 1, kind = end, persisted = true))
        awaitUntil(what = "finished stream") { streamingReply(lease)?.isComplete == true }
        backend.handles[0].onEstablished(true)
        awaitUntil(what = "reconnect reconciled") { backend.fetchAfterCursors.size == 2 }
        Thread.sleep(150)
        assertEquals("a finished stream waits for its stored reply", "done", streamingReply(lease)?.text)
        session.endSession()
    }

    @Test
    fun streamFrame_neverReplacesAConversationError() {
        val backend = FakeBackend()
        val (session, lease) = openReady(backend, listOf(msg("m1", 1)))

        backend.after = { throw DashXException(DashXError.GraphQLError("no access", DashXError.GraphQLError.FORBIDDEN)) }
        backend.handles[0].onEstablished(true)
        awaitUntil(what = "error state") { lease.state.value is ConversationState.Error }

        deliver(backend, stream(2, seq = 0, text = "hello"), stream(2, seq = 1, kind = end, persisted = true))
        Thread.sleep(150)
        assertTrue("a stream frame restored a stale list", lease.state.value is ConversationState.Error)
        session.endSession()
    }

    @Test
    fun reconnect_clearsAnUnfinishedPreviewBeforeTheReconcileFinishes() {
        val backend = FakeBackend()
        val (session, lease) = openReady(backend, listOf(msg("m1", 1)))
        deliver(backend, stream(2, seq = 0, text = "cut off"))
        awaitUntil(what = "stream") { streamingReply(lease)?.text == "cut off" }

        val gate = CompletableDeferred<Unit>()
        backend.afterGate = gate
        backend.handles[0].onEstablished(true)
        awaitUntil(what = "reconcile stalled") { backend.fetchAfterCursors.size == 1 }
        awaitUntil(what = "preview cleared while the reconcile is stalled") {
            readyIds(lease) == listOf("m1") && streamingReply(lease) == null
        }
        gate.complete(Unit)
        session.endSession()
    }

    @Test
    fun quietPreview_isHiddenThenShownAgainWhenItsRunResumes() {
        val backend = FakeBackend()
        val (session, lease) = openReady(
            backend, listOf(msg("m1", 1)), ReplyStreamTimeouts(idleMs = 200, storedReplyGraceMs = 5_000)
        )

        deliver(backend, stream(2, seq = 0, text = "Checking", responseId = "before-tool"))
        awaitUntil(what = "stream") { streamingReply(lease)?.text == "Checking" }
        awaitUntil(what = "quiet preview hidden") { readyIds(lease) == listOf("m1") && streamingReply(lease) == null }
        awaitUntil(what = "history reconciled") { backend.fetchAfterCursors.toList() == listOf("m1") }

        deliver(backend, stream(2, seq = 1, text = "Sunny", responseId = "answer"))
        awaitUntil(what = "resumed run shown") { streamingReply(lease)?.text == "Sunny" }
        session.endSession()
    }

    @Test
    fun finishedPreview_whoseStoredReplyFrameIsLost_givesWayToTheFetchedReply() {
        val backend = FakeBackend()
        val (session, lease) = openReady(
            backend, listOf(msg("m1", 1)), ReplyStreamTimeouts(idleMs = 5_000, storedReplyGraceMs = 200)
        )
        backend.after = { cursor -> if (cursor == "m1") listOf(msg("r2", 2)) else emptyList() }

        deliver(backend, stream(2, seq = 0, text = "Done"), stream(2, seq = 1, kind = end, persisted = true))
        awaitUntil(what = "finished preview") { streamingReply(lease)?.isComplete == true }
        assertTrue("reconciled before the grace period", backend.fetchAfterCursors.isEmpty())

        awaitUntil(what = "fetched reply replaces the preview") {
            readyIds(lease) == listOf("m1", "r2") && streamingReply(lease) == null
        }
        deliver(backend, stream(2, seq = 2, text = " late"))
        Thread.sleep(150)
        assertNull("a dropped run came back", streamingReply(lease))
        session.endSession()
    }

    @Test
    fun timeoutDuringTheFirstLoad_reconcilesOnceItCompletes() {
        val backend = FakeBackend()
        backend.count = 1
        backend.pages = mapOf(1 to listOf(msg("m1", 1)))
        val gate = CompletableDeferred<Unit>()
        backend.pageGate = gate
        val session = ConversationSession(
            key, backend, ReplyStreamTimeouts(idleMs = 5_000, storedReplyGraceMs = 200)
        )
        val lease = session.newLease()!!
        backend.handles[0].onEstablished(false)
        awaitUntil(what = "first load in flight") { backend.fetchPageCalls.toList() == listOf(1) }

        // The stored reply's frame is lost; the in-flight page predates the reply.
        deliver(backend, stream(2, seq = 0, text = "Done"), stream(2, seq = 1, kind = end, persisted = true))
        Thread.sleep(400)
        backend.after = { cursor -> if (cursor == "m1") listOf(msg("r2", 2)) else emptyList() }
        gate.complete(Unit)

        awaitUntil(what = "reply reconciled after the first load") { readyIds(lease) == listOf("m1", "r2") }
        assertEquals(listOf("m1"), backend.fetchAfterCursors.toList())
        assertNull(streamingReply(lease))
        session.endSession()
    }

    @Test
    fun endAfterALostDelta_neverPresentsTruncatedTextAsComplete() {
        val backend = FakeBackend()
        val (session, lease) = openReady(
            backend, listOf(msg("m1", 1)), ReplyStreamTimeouts(idleMs = 5_000, storedReplyGraceMs = 300)
        )
        backend.after = { cursor -> if (cursor == "m1") listOf(msg("r2", 2)) else emptyList() }

        deliver(backend, stream(2, seq = 0, text = "Let me check.", responseId = "before-tool"))
        awaitUntil(what = "pre-tool text") { streamingReply(lease)?.text == "Let me check." }
        // seq 1, the answer, is lost.
        deliver(backend, stream(2, seq = 2, kind = end, persisted = true))
        awaitUntil(what = "truncated preview hidden") { readyIds(lease) == listOf("m1") && streamingReply(lease) == null }

        awaitUntil(what = "stored reply fetched") { readyIds(lease) == listOf("m1", "r2") }
        assertNull(streamingReply(lease))
        session.endSession()
    }

    @Test
    fun endAwaitingALateDelta_showsTheWholeReplyOnceItArrives() {
        val backend = FakeBackend()
        val (session, lease) = openReady(backend, listOf(msg("m1", 1)))

        deliver(backend, stream(2, seq = 0, text = "It is"), stream(2, seq = 2, kind = end, persisted = true))
        awaitUntil(what = "hidden while a delta is missing") { readyIds(lease) == listOf("m1") && streamingReply(lease) == null }
        deliver(backend, stream(2, seq = 1, text = " sunny"))
        awaitUntil(what = "whole reply") {
            streamingReply(lease) == ChatStreamingReply(turnSeq = 2, text = "It is sunny", isComplete = true)
        }
        session.endSession()
    }

    @Test
    fun supersededRun_staysIgnoredAfterAReconnectClearsThePreview() {
        val backend = FakeBackend()
        val (session, lease) = openReady(backend, listOf(msg("m1", 1)))

        deliver(backend, stream(2, run = 4, seq = 0, text = "abandoned"), stream(2, run = 5, seq = 0, text = "retry"))
        awaitUntil(what = "retry shown") { streamingReply(lease)?.text == "retry" }
        backend.handles[0].onEstablished(true)
        awaitUntil(what = "preview cleared") { streamingReply(lease) == null }

        deliver(backend, stream(2, run = 4, seq = 0, text = "abandoned"))
        Thread.sleep(150)
        assertNull("the superseded run came back after the reconnect", streamingReply(lease))
        session.endSession()
    }

    @Test
    fun streamFramesBeforeTheFirstLoad_appearWithIt() {
        val backend = FakeBackend()
        backend.count = 1
        backend.pages = mapOf(1 to listOf(msg("m1", 1)))
        val session = ConversationSession(key, backend)
        val lease = session.newLease()!!

        deliver(backend, stream(2, seq = 0, text = "early"))
        Thread.sleep(100)
        assertTrue("a stream must not publish before the history", lease.state.value is ConversationState.Loading)
        backend.handles[0].onEstablished(false)
        awaitUntil(what = "ready with the stream") { streamingReply(lease)?.text == "early" }
        assertEquals(listOf("m1"), readyIds(lease))
        session.endSession()
    }
}
