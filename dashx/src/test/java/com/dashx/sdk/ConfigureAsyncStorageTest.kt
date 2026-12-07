package com.dashx.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import com.apollographql.apollo.api.ApolloResponse
import com.apollographql.apollo.api.http.HttpMethod
import com.apollographql.apollo.api.http.HttpRequest
import com.apollographql.apollo.exception.ApolloNetworkException
import com.dashx.android.chat.ChatCoordinator
import com.dashx.android.chat.ChatSessionKey
import com.dashx.android.chat.ConversationState
import com.dashx.android.chat.DashXSubscriptionEnd
import com.dashx.android.chat.ConversationStateListener
import com.dashx.android.chat.summarizeInAppChatUnread
import com.dashx.android.chat.summarizeInAppChatUnreadJob
import com.dashx.android.graphql.generated.type.TrackMessageStatus
import com.dashx.android.graphql.generated.SubscribeContactMutation
import com.dashx.android.graphql.generated.SummarizeInAppChatUnreadQuery
import com.dashx.android.graphql.generated.UnsubscribeContactMutation
import com.dashx.android.push.DashXPush
import com.dashx.android.realtime.ConnectionState
import com.dashx.android.utils.PermissionUtils
import com.dashx.android.utils.SHARED_PREFERENCES_KEY_ACCOUNT_ANONYMOUS_UID
import com.dashx.android.utils.SHARED_PREFERENCES_KEY_ACCOUNT_UID
import com.dashx.android.utils.SHARED_PREFERENCES_KEY_DEVICE_TOKEN
import com.dashx.android.utils.SHARED_PREFERENCES_KEY_SUBSCRIBED_ACCOUNT_UID
import com.dashx.android.utils.SHARED_PREFERENCES_KEY_SUBSCRIBED_AD_INFO_VERSION
import com.dashx.android.utils.SHARED_PREFERENCES_KEY_SUBSCRIBED_LIBRARY_VERSION
import com.dashx.android.utils.SHARED_PREFERENCES_KEY_IDENTITY_TOKEN
import com.dashx.android.utils.SystemContextConstants.ADVERTISING_ID
import com.dashx.android.utils.SystemContextConstants.ADVERTISING_INFO_FETCHED
import com.dashx.android.utils.SystemContextConstants.AD_TRACKING_ENABLED
import com.dashx.android.utils.dashXSharedPreferencesOpenedPrimaryStore
import com.dashx.android.utils.getStringOrNull
import com.dashx.android.utils.hydrateAdvertisingInfoCache
import com.dashx.android.utils.migrateLegacyPrefs
import com.dashx.android.utils.resetDashXSharedPreferencesForTesting
import com.dashx.android.utils.sharedPreferencesOpener
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

private const val PERMISSION_PREFS = "com.dashx.android.permissions"
private const val PERMISSIONS_MIGRATED = "_migrated_from_encrypted_prefs"
private const val CAMPAIGN_PREFS = "com.dashx.android.campaign_session"
private const val EVENT_QUEUE_PREFS = "com.dashx.android.event_queue"
private const val LOGOUT_MARKER_PREFS = "com.dashx.android.pending_logout"
private const val PENDING_NOTIFICATION_PREFS = "com.dashx.android.pending_notification_tracking"

/** A context whose preference files are in memory; the JVM's stubbed Android returns nothing else. */
private class InMemoryContext : ContextWrapper(null) {
    val files = ConcurrentHashMap<String, InMemorySharedPreferences>()

    /** A file named here is not handed out until its latch opens, as a slow disk would hold it. */
    val fileGates = ConcurrentHashMap<String, CountDownLatch>()

    fun file(name: String): InMemorySharedPreferences = files.getOrPut(name) { InMemorySharedPreferences() }

    override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
        fileGates[name!!]?.await()
        return file(name)
    }
    override fun getApplicationContext(): Context = this
}

/** Pending notification entries kept apart from the context's file, which configure()'s own flush reads. */
private class InMemoryPendingStore : PendingNotificationTracker.PendingStore {
    @Volatile private var entries: List<PendingNotificationTracker.Entry> = emptyList()

    override fun read(): List<PendingNotificationTracker.Entry> = entries

    override fun write(entries: List<PendingNotificationTracker.Entry>) {
        this.entries = entries
    }
}

/** Holds every callback until [runAll], as a busy main thread does. */
private class QueuedDispatcher : CoroutineDispatcher() {
    private val tasks = ConcurrentLinkedQueue<Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        tasks.add(block)
    }

    fun runAll() {
        while (true) (tasks.poll() ?: return).run()
    }
}

/** Accepts one request and never answers it; [disconnected] opens when the client gives the connection up. */
private class UnansweringServer : AutoCloseable {
    private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    val connected = CountDownLatch(1)
    val disconnected = CountDownLatch(1)
    val url: String get() = "http://127.0.0.1:${server.localPort}/graphql"

    init {
        thread(isDaemon = true) {
            try {
                server.accept().use { socket ->
                    connected.countDown()
                    val buffer = ByteArray(1024)
                    try {
                        while (socket.getInputStream().read(buffer) != -1) Unit
                    } catch (_: IOException) {
                    }
                    disconnected.countDown()
                }
            } catch (_: IOException) {
            }
        }
    }

    override fun close() = server.close()
}

/**
 * configure() with the encrypted preferences held back, as a slow Android Keystore holds them: what
 * the SDK does before they open, and what it settles on once they have.
 */
class ConfigureAsyncStorageTest {

    private lateinit var context: InMemoryContext
    private lateinit var identityPrefs: InMemorySharedPreferences
    private lateinit var storageGate: CountDownLatch
    private val openerThread = AtomicReference<Thread?>(null)

    @Before
    fun isolate() {
        DashX.setCallbackDispatcher(Dispatchers.Unconfined)
        DashX.shutdown()
        resetDashXSharedPreferencesForTesting()
        // A real switch and logout, so a provider or token load left by another test is dropped.
        DashX.setIdentity("isolation", "isolation-token")
        DashX.setIdentity(null, null)
        drainStorageLane()
        LogoutMarker.resetForTesting()
        DashX.account.updateAndGet { it.copy(anonymousUid = null) }
        // Otherwise a session another test touched would be saved over the one a test stores.
        DashX.campaignSession.end()

        context = InMemoryContext()
        identityPrefs = InMemorySharedPreferences()
        storageGate = CountDownLatch(1)
        openerThread.set(null)
        // An advertising-info refresh an earlier test started is not stopped by shutdown(), and
        // may open the preferences at any moment: they are reset and this test's opener installed
        // in one step, so it cannot cache the earlier test's file in between.
        resetDashXSharedPreferencesForTesting {
            openerThread.set(Thread.currentThread())
            storageGate.await()
            identityPrefs
        }
    }

    @After
    fun cleanup() {
        DashX.setCallbackDispatcher(Dispatchers.Unconfined)
        DashX.resetPushSubscriptionCallsForTesting()
        PendingNotificationTracker.resetSeamsForTesting()
        context.fileGates.values.forEach { it.countDown() }
        storageGate.countDown()
        DashX.shutdown()
        DashX.setIdentity("isolation", "isolation-token")
        DashX.setIdentity(null, null)
        drainStorageLane()
        resetDashXSharedPreferencesForTesting()
        // shutdown() stopped the shared queue; the next test class gets a fresh one.
        EventQueue.resetForTesting()
    }

    private fun configure(baseURI: String = "http://127.0.0.1:9/graphql") {
        DashX.configure(context, "public-key", baseURI = baseURI, callbackDispatcher = Dispatchers.Unconfined)
    }

    private val subscribes = CopyOnWriteArrayList<SubscribeContactMutation>()
    private val unsubscribes = CopyOnWriteArrayList<UnsubscribeContactMutation>()

    /** Firebase and a backend that accept everything, recording what the SDK sends. */
    private fun acceptPushSubscriptions(
        deleteFirebaseToken: suspend () -> String? = { null },
        beforeSubscribeIsAnswered: suspend () -> Unit = {},
        beforeUnsubscribeIsAnswered: suspend () -> Unit = {},
        /** Tokens the backend finds a subscribed contact for; for any other it answers `success: false`. */
        knownTokens: Set<String> = emptySet(),
        /** The token Firebase hands out when asked. */
        firebaseToken: () -> String? = { null },
        /** Replaces how Firebase answers a token request, as when it answers late. */
        onFirebaseTokenRequested: ((onToken: (String) -> Unit) -> Unit)? = null
    ) {
        DashX.pushSubscriptionCalls = DashX.Companion.PushSubscriptionCalls(
            isFirebaseAvailable = { true },
            deleteFirebaseToken = deleteFirebaseToken,
            requestFirebaseToken = { onResult ->
                if (onFirebaseTokenRequested != null) {
                    onFirebaseTokenRequested { onResult(it) }
                } else {
                    onResult(firebaseToken())
                }
            },
            subscribe = { mutation ->
                subscribes.add(mutation)
                beforeSubscribeIsAnswered()
                ApolloResponse.Builder(mutation, UUID.randomUUID()).build()
            },
            unsubscribe = { mutation ->
                unsubscribes.add(mutation)
                beforeUnsubscribeIsAnswered()
                val found = mutation.input.value in knownTokens
                ApolloResponse.Builder(mutation, UUID.randomUUID())
                    .data(UnsubscribeContactMutation.Data(UnsubscribeContactMutation.UnsubscribeContact(success = found)))
                    .build()
            }
        )
    }

    /**
     * A subscription already in step with this SDK version. Without the two markers the SDK sends
     * the token again once the advertising info arrives, and that subscribe would be in flight,
     * at a moment the test does not choose, during the unsubscribes under test.
     */
    private fun storeDeviceToken(token: String) {
        identityPrefs.values[SHARED_PREFERENCES_KEY_DEVICE_TOKEN] = token
        identityPrefs.values[SHARED_PREFERENCES_KEY_SUBSCRIBED_LIBRARY_VERSION] = BuildConfig.VERSION_NAME
        identityPrefs.values[SHARED_PREFERENCES_KEY_SUBSCRIBED_AD_INFO_VERSION] = BuildConfig.VERSION_NAME
    }

    /** Keeps the storage lane busy, so what a test calls next is all queued before any of it runs. */
    private fun holdStorageLane(): CountDownLatch {
        val held = CountDownLatch(1)
        DashX.storageScope.launch { held.await() }
        return held
    }

    // A recorded token is sent once more when the advertising info arrives after it, so the tests
    // below look at which tokens were subscribed, not at how many requests carried them.

    /** Waits out a subscribe that would have been sent, for a test that expects none. */
    private fun settleSubscribes() {
        drainStorageLane()
        Thread.sleep(150)
    }

    private fun store(uid: String?, anonymousUid: String?, token: String?) {
        uid?.let { identityPrefs.values[SHARED_PREFERENCES_KEY_ACCOUNT_UID] = it }
        anonymousUid?.let { identityPrefs.values[SHARED_PREFERENCES_KEY_ACCOUNT_ANONYMOUS_UID] = it }
        token?.let { identityPrefs.values[SHARED_PREFERENCES_KEY_IDENTITY_TOKEN] = it }
    }

    private fun storedUid() = identityPrefs.values[SHARED_PREFERENCES_KEY_ACCOUNT_UID]
    private fun storedAnonymousUid() = identityPrefs.values[SHARED_PREFERENCES_KEY_ACCOUNT_ANONYMOUS_UID]
    private fun storedToken() = identityPrefs.values[SHARED_PREFERENCES_KEY_IDENTITY_TOKEN]

    private fun drainStorageLane() = runBlocking {
        withTimeout(5000) { withContext(DashX.storageDispatcher) {} }
    }

    /** Lets the preferences open and waits until the load and every save queued behind it are done. */
    private fun releaseStorage() {
        storageGate.countDown()
        runBlocking { withTimeout(5000) { DashX.awaitStorageReady() } }
        drainStorageLane()
    }

    private fun awaitUntil(what: String, timeoutMs: Long = 5000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(10)
        }
        fail("Timed out waiting for: $what")
    }

    private fun provider(token: String?, calls: AtomicInteger) = DashXTokenProvider { _, callback ->
        calls.incrementAndGet()
        if (token != null) callback.onToken(token) else callback.onUnavailable(null)
    }

    // ---- configure() ----

    @Test
    fun configure_returnsWhileThePreferencesAreStillOpening() {
        store("u1", "anon-1", "tok-1")

        configure()

        assertTrue(DashX.isConfigured())
        assertFalse("storage is still opening", DashX.isStorageReady())
        assertNull("the stored token is not known yet", DashX.getIdentityToken())

        releaseStorage()

        assertNotEquals("the preferences open off the caller's thread", Thread.currentThread(), openerThread.get())
        val account = DashX.account.get()
        assertEquals("u1", account.uid)
        assertEquals("anon-1", account.anonymousUid)
        assertEquals("tok-1", account.identityToken)
        assertTrue(account.storageResolved)
    }

    @Test
    fun entryPoints_returnWhileThePreferencesAreStillOpening() {
        store("A", "anon-A", "tokenA")
        configure()

        val startedAt = System.currentTimeMillis()
        DashX.setIdentity("A", null)
        DashX.setIdentityTokenProvider("A", provider("fresh", AtomicInteger()))
        DashX.subscribe("fcm-token")
        DashX.unsubscribe()
        DashX.trackAppStarted()
        DashX.fetchStoredPreferences(onSuccess = {}, onError = {})
        DashX.setCampaign(source = "newsletter")
        DashX.reset()
        val elapsed = System.currentTimeMillis() - startedAt

        assertFalse("none of them waited for storage", DashX.isStorageReady())
        assertTrue("took ${elapsed}ms", elapsed < 2000)
    }

    @Test
    fun aMissingAnonymousUid_isGeneratedAndSaved() {
        configure()
        releaseStorage()

        val anonymousUid = DashX.account.get().anonymousUid
        assertFalse(anonymousUid.isNullOrEmpty())
        assertEquals(anonymousUid, storedAnonymousUid())
    }

    @Test
    fun whenThePreferencesCannotBeOpened_theSdkRunsAnonymousAndStillAsksTheProvider() {
        sharedPreferencesOpener = {
            storageGate.await()
            throw IllegalStateException("keystore unavailable")
        }
        val calls = AtomicInteger()
        configure()
        DashX.setIdentityTokenProvider("A", provider("fresh", calls))

        storageGate.countDown()
        runBlocking { withTimeout(5000) { DashX.awaitStorageReady() } }

        assertFalse(DashX.account.get().anonymousUid.isNullOrEmpty())
        awaitUntil("the provider's token") { DashX.getIdentityToken() == "fresh" }
        assertEquals(1, calls.get())
    }

    @Test
    fun whenThePreferencesCannotBeOpened_earlierCallsKeepTheAccountTheyWereMadeUnder() {
        sharedPreferencesOpener = {
            storageGate.await()
            throw IllegalStateException("keystore unavailable")
        }
        configure()
        val session = DashX.currentStorageSession()
        val beforeSignIn = DashX.account.get()

        DashX.setIdentity("B", "tokB")
        val beforeReset = DashX.account.get()
        DashX.reset()
        val loaded = runBlocking {
            storageGate.countDown()
            withTimeout(5000) { session.ready.await() }
        }

        val (uid, anonymousUid) = DashX.resolveCallIdentity(session, beforeSignIn, loaded)
        assertNull("not the user who signed in afterwards", uid)
        assertFalse(anonymousUid.isNullOrEmpty())
        assertNotEquals("not the anonymous uid reset() rotated to", DashX.account.get().anonymousUid, anonymousUid)
        assertEquals("B" to anonymousUid, DashX.resolveCallIdentity(session, beforeReset, loaded))
    }

    @Test
    fun aSecondConfigure_keepsAResolvedSession() {
        store("u1", "anon-1", "tok-1")
        configure()
        releaseStorage()

        configure()

        assertTrue(DashX.isStorageReady())
        assertTrue(DashX.account.get().storageResolved)
        assertEquals("tok-1", DashX.getIdentityToken())
    }

    @Test
    fun aSecondConfigure_duringTheLoad_keepsTheProviderRegisteredMeanwhile() {
        val calls = AtomicInteger()
        configure()
        DashX.setIdentityTokenProvider("A", provider("fresh", calls))

        configure()
        releaseStorage()

        awaitUntil("the provider's token") { DashX.getIdentityToken() == "fresh" }
        assertEquals(1, calls.get())
    }

    // ---- setIdentity() while storage is loading ----

    @Test
    fun namingTheStoredUidWithoutAToken_keepsItsStoredToken() {
        store("A", "anon-A", "tokenA")
        configure()

        DashX.setIdentity("A", null)
        releaseStorage()

        assertEquals("tokenA", DashX.getIdentityToken())
        assertEquals("A", storedUid())
        assertEquals("tokenA", storedToken())
    }

    @Test
    fun namingAnotherUidWithoutAToken_dropsTheStoredToken() {
        store("A", "anon-A", "tokenA")
        configure()

        DashX.setIdentity("B", null)
        releaseStorage()

        assertEquals("B", DashX.account.get().uid)
        assertNull(DashX.getIdentityToken())
        assertEquals("B", storedUid())
        assertNull(storedToken())
        assertEquals("anon-A", storedAnonymousUid())
    }

    @Test
    fun anExplicitTokenAfterNamingTheUid_isTheOneSaved() {
        store("A", "anon-A", "tokenA")
        configure()

        DashX.setIdentity("A", null)
        DashX.setIdentity("A", "newTok")
        releaseStorage()

        assertEquals("newTok", DashX.getIdentityToken())
        assertEquals("newTok", storedToken())
    }

    @Test
    fun switchingUidDuringTheLoad_doesNotRestoreTheSecondUidsStoredToken() {
        store("B", "anon-B", "tokB")
        configure()

        DashX.setIdentity("A", null)
        DashX.setIdentity("B", null)
        releaseStorage()

        assertEquals("B", DashX.account.get().uid)
        assertNull(DashX.getIdentityToken())
    }

    @Test
    fun aLogoutDuringTheLoad_clearsTheStoredIdentity() {
        store("A", "anon-A", "tokenA")
        configure()

        DashX.setIdentity(null, null)
        releaseStorage()

        assertNull(DashX.account.get().uid)
        assertNull(DashX.getIdentityToken())
        assertNull(storedUid())
        assertNull(storedToken())
    }

    @Test
    fun aLogoutDuringTheLoad_leavesTheSessionGenerationAlone() {
        configure()
        val generation = DashX.currentSessionGeneration()

        DashX.setIdentity(null, null)
        releaseStorage()

        assertEquals(generation, DashX.currentSessionGeneration())
    }

    @Test
    fun resetDuringTheLoad_isNotUndoneByNamingTheStoredUid() {
        store("A", "anon-A", "tokenA")
        configure()

        DashX.reset()
        DashX.setIdentity("A", null)
        releaseStorage()

        assertNull(DashX.getIdentityToken())
        assertNull(storedToken())
        assertNotEquals("anon-A", DashX.account.get().anonymousUid)
        assertEquals(DashX.account.get().anonymousUid, storedAnonymousUid())
    }

    @Test
    fun anIdentitySetDuringTheLoad_keepsTheStoredAnonymousUid() {
        store("old", "anon-old", "old-tok")
        configure()

        DashX.setIdentity("new", "new-tok")
        releaseStorage()

        val account = DashX.account.get()
        assertEquals("new", account.uid)
        assertEquals("anon-old", account.anonymousUid)
        assertEquals("new-tok", account.identityToken)
        assertEquals("new", storedUid())
        assertEquals("anon-old", storedAnonymousUid())
        assertEquals("new-tok", storedToken())
    }

    // ---- setIdentityTokenProvider() while storage is loading ----

    @Test
    fun aProviderForTheStoredUid_usesTheStoredTokenWithoutBeingAsked() {
        store("A", "anon-A", "tokenA")
        val calls = AtomicInteger()
        configure()

        DashX.setIdentityTokenProvider("A", provider(null, calls))
        assertEquals(ConnectionState.Connecting, DashX.connectionState.value)
        releaseStorage()

        assertEquals("tokenA", DashX.getIdentityToken())
        assertEquals("tokenA", storedToken())
        assertEquals(0, calls.get())
        assertEquals(ConnectionState.Idle, DashX.connectionState.value)
    }

    @Test
    fun aProviderForAnotherUid_isAskedOnceStorageHasLoaded() {
        store("B", "anon-B", "tokB")
        val calls = AtomicInteger()
        configure()

        DashX.setIdentityTokenProvider("A", provider("fresh", calls))
        assertEquals("not asked while storage is loading", 0, calls.get())
        releaseStorage()

        awaitUntil("the provider's token") { DashX.getIdentityToken() == "fresh" }
        assertEquals(1, calls.get())
        assertEquals("A", DashX.account.get().uid)
    }

    @Test
    fun aProviderAfterAnExplicitToken_isNotAsked() {
        val calls = AtomicInteger()
        configure()

        DashX.setIdentity("A", "explicit")
        DashX.setIdentityTokenProvider("A", provider("fresh", calls))
        releaseStorage()

        assertEquals("explicit", DashX.getIdentityToken())
        assertEquals(0, calls.get())
    }

    // ---- shutdown() and configure() around a load ----

    @Test
    fun aLoadFromBeforeShutdown_doesNotPublish() {
        store("A", "anon-A", "tokenA")
        configure()

        DashX.shutdown()
        storageGate.countDown()
        drainStorageLane()

        assertNull(DashX.account.get().uid)
        assertNull(DashX.getIdentityToken())
    }

    @Test
    fun anIdentitySetBeforeShutdown_isWhatTheNextConfigureLoads() {
        store("A", "anon-A", "tokenA")
        configure()

        DashX.setIdentity("B", "tokB")
        DashX.shutdown()
        configure()
        releaseStorage()

        val account = DashX.account.get()
        assertEquals("B", account.uid)
        assertEquals("tokB", account.identityToken)
        assertEquals("anon-A", account.anonymousUid)
        assertEquals("B", storedUid())
        assertEquals("tokB", storedToken())
    }

    // ---- the identity an operation was called under ----

    @Test
    fun aCallBeforeAnyIdentityWasSet_belongsToTheStoredIdentity() {
        store("A", "anon-A", "tokenA")
        configure()
        val session = DashX.currentStorageSession()
        val callSnapshot = DashX.account.get()

        DashX.setIdentity("B", "tokB")
        val loaded = runBlocking {
            storageGate.countDown()
            withTimeout(5000) { session.ready.await() }
        }

        assertEquals("A" to "anon-A", DashX.resolveCallIdentity(session, callSnapshot, loaded))
    }

    @Test
    fun aCallAfterAnIdentityWasSet_belongsToThatIdentity() {
        store("A", "anon-A", "tokenA")
        configure()
        val session = DashX.currentStorageSession()

        DashX.setIdentity("B", "tokB")
        val callSnapshot = DashX.account.get()
        val loaded = runBlocking {
            storageGate.countDown()
            withTimeout(5000) { session.ready.await() }
        }

        assertEquals("B" to "anon-A", DashX.resolveCallIdentity(session, callSnapshot, loaded))
    }

    @Test
    fun aCallBeforeReset_keepsTheAnonymousUidFromBeforeIt() {
        configure()
        val session = DashX.currentStorageSession()
        val callSnapshot = DashX.account.get()

        DashX.reset()
        val loaded = runBlocking {
            storageGate.countDown()
            withTimeout(5000) { session.ready.await() }
        }

        val (uid, anonymousUid) = DashX.resolveCallIdentity(session, callSnapshot, loaded)
        assertNull(uid)
        assertFalse(anonymousUid.isNullOrEmpty())
        assertNotEquals(DashX.account.get().anonymousUid, anonymousUid)
    }

    @Test
    fun aLaunchTrackedDuringTheLoad_belongsToTheStoredAccount_notTheOneSignedInSince() {
        store("A", "anon-A", "tokenA")
        val trackedFor = CopyOnWriteArrayList<Pair<String?, String?>>()
        configure()

        DashX.trackAppStarted(
            fromBackground = false,
            packageInfoProvider = { PackageInfo().apply { versionName = "1.0.0" } }
        ) { _, _, _, identity -> trackedFor.add(identity) }
        DashX.setIdentity("B", "tokB")
        releaseStorage()

        awaitUntil("the launch event") { trackedFor.isNotEmpty() }
        assertEquals(listOf<Pair<String?, String?>>("A" to "anon-A"), trackedFor.toList())
    }

    @Test
    fun storedPreferences_requestedDuringTheLoad_reportNotIdentifiedOnceNothingIsFound() {
        val error = AtomicReference<DashXError?>(null)
        configure()

        DashX.fetchStoredPreferences(onSuccess = {}, onError = { error.set(it) })
        assertNull("waits for storage", error.get())
        releaseStorage()

        awaitUntil("the error") { error.get() != null }
        assertTrue(error.get() is DashXError.NotIdentified)
    }

    // ---- the campaign session ----

    @Test
    fun theStoredCampaign_isAttachedBeforeConfigureReturns() {
        val now = System.currentTimeMillis()
        context.file(CAMPAIGN_PREFS).values.apply {
            put("com.dashx.android.default.session.started_at", now - 1000)
            put("com.dashx.android.default.session.last_activity_at", now - 1000)
            put("com.dashx.android.default.session.campaign_source", "newsletter")
        }

        configure()

        assertFalse(DashX.isStorageReady())
        assertEquals("newsletter", DashX.campaignSession.touch(now)?.source)
    }

    // ---- raw chat operations ----

    @Test
    fun aChatOperation_calledForTheStoredUser_doesNotRunAsTheUserSignedInSince() {
        store("A", "anon-A", "tokenA")
        val error = AtomicReference<DashXError?>(null)
        configure()

        DashX.summarizeInAppChatUnread("identity", onSuccess = {}, onError = { error.set(it) })
        DashX.setIdentity("B", "tokB")
        assertNull("waits for storage", error.get())
        releaseStorage()

        awaitUntil("the error") { error.get() != null }
        assertTrue(error.get() is DashXError.SessionEnded)
    }

    @Test
    fun aChatOperation_calledBeforeAnyone_isNotIdentifiedEvenIfSomeoneSignsInSince() {
        val error = AtomicReference<DashXError?>(null)
        configure()

        DashX.summarizeInAppChatUnread("identity", onSuccess = {}, onError = { error.set(it) })
        DashX.setIdentity("B", "tokB")
        releaseStorage()

        awaitUntil("the error") { error.get() != null }
        assertTrue(error.get() is DashXError.NotIdentified)
    }

    @Test
    fun aChatOperation_calledDuringTheLoad_runsWithTheStoredToken() {
        store("A", "anon-A", "tokenA")
        val error = AtomicReference<DashXError?>(null)
        configure()

        DashX.summarizeInAppChatUnread("identity", onSuccess = {}, onError = { error.set(it) })
        releaseStorage()

        // No server is listening: the request itself fails, which shows it was started.
        awaitUntil("the request's failure", timeoutMs = 20_000) { error.get() != null }
        assertFalse(error.get() is DashXError.NotIdentified)
        assertFalse(error.get() is DashXError.SessionEnded)
    }

    @Test
    fun aChatOperation_calledAfterALogoutDuringTheLoad_isNotIdentified_andNeverRunsAsWhoeverSignsInNext() {
        store("A", "anon-A", "tokenA")
        val errors = CopyOnWriteArrayList<DashXError>()
        configure()

        DashX.setIdentity(null, null)
        DashX.summarizeInAppChatUnread("identity", onSuccess = {}, onError = { errors.add(it) })
        assertTrue("answered without waiting for storage", errors.singleOrNull() is DashXError.NotIdentified)
        DashX.setIdentity("B", "tokB")
        releaseStorage()

        Thread.sleep(150)
        assertEquals(1, errors.size)
    }

    @Test
    fun aChatOperation_calledBeforeALogoutDuringTheLoad_endsEvenIfTheSameUserSignsInAgain() {
        store("A", "anon-A", "tokenA")
        val error = AtomicReference<DashXError?>(null)
        configure()

        DashX.summarizeInAppChatUnread("identity", onSuccess = {}, onError = { error.set(it) })
        DashX.setIdentity(null, null)
        DashX.setIdentity("A", "newTok")
        releaseStorage()

        awaitUntil("the error") { error.get() != null }
        assertTrue(error.get() is DashXError.SessionEnded)
    }

    // ---- conversation leases ----

    @Test
    fun aLeaseOpenedForTheStoredUser_endsWhenAnotherUserHasSignedIn_whileTheirLeaseStays() {
        store("A", "anon-A", "tokenA")
        val key = ChatSessionKey("identity", "conversation")
        val ended = AtomicReference<DashXSubscriptionEnd?>(null)
        configure()

        val storedUsersLease = ChatCoordinator.open(key)
        storedUsersLease.setOnTerminated { ended.set(it) }
        DashX.setIdentity("B", "tokB")
        val newUsersLease = ChatCoordinator.open(key)
        releaseStorage()

        val state = storedUsersLease.state.value
        assertTrue(state is ConversationState.Error && state.cause is DashXError.SessionEnded)
        assertEquals(DashXSubscriptionEnd.SessionEnded, ended.get())
        assertFalse(newUsersLease.state.value is ConversationState.Error)
    }

    @Test
    fun leasesOpenedForTheStoredUser_stayWhenThatUserIsNamed() {
        store("A", "anon-A", "tokenA")
        val key = ChatSessionKey("identity", "conversation")
        configure()

        val before = ChatCoordinator.open(key)
        DashX.setIdentity("A", null)
        val after = ChatCoordinator.open(key)
        releaseStorage()

        assertFalse(before.state.value is ConversationState.Error)
        assertFalse(after.state.value is ConversationState.Error)
    }

    @Test
    fun aWaitingLease_onAnAnonymousAccount_survivesALogoutDuringTheLoad() {
        val ended = AtomicReference<DashXSubscriptionEnd?>(null)
        configure()

        val lease = ChatCoordinator.open(ChatSessionKey("identity", "conversation"))
        lease.setOnTerminated { ended.set(it) }
        DashX.setIdentity(null, null)
        releaseStorage()

        assertFalse(lease.state.value is ConversationState.Error)
        assertNull(ended.get())
    }

    @Test
    fun aLeaseOpenedForTheStoredUser_endsAfterALogoutDuringTheLoad_evenIfThatUserSignsInAgain() {
        store("A", "anon-A", "tokenA")
        val key = ChatSessionKey("identity", "conversation")
        configure()

        val beforeLogout = ChatCoordinator.open(key)
        DashX.setIdentity(null, null)
        assertFalse("ends once the stored account is known", beforeLogout.state.value is ConversationState.Error)
        DashX.setIdentity("A", "newTok")
        val afterSignIn = ChatCoordinator.open(key)
        releaseStorage()

        val state = beforeLogout.state.value
        assertTrue(state is ConversationState.Error && state.cause is DashXError.SessionEnded)
        assertFalse(afterSignIn.state.value is ConversationState.Error)
    }

    // ---- permission flags ----

    @Test
    fun permissionFlags_areCopiedToTheirOwnFile_withoutTheSdksOwnKeys() {
        val encrypted = InMemorySharedPreferences(
            mutableMapOf(
                "android.permission.POST_NOTIFICATIONS" to true,
                "com.example.permission.CUSTOM" to true,
                "com.dashx.android.default.some_flag" to true,
                AD_TRACKING_ENABLED to true,
                ADVERTISING_INFO_FETCHED to true
            )
        )

        PermissionUtils.migratePermissionFlagsFrom(context, encrypted, canMarkMigrated = true)

        val flags = context.file(PERMISSION_PREFS).values
        assertEquals(true, flags["android.permission.POST_NOTIFICATIONS"])
        assertEquals(true, flags["com.example.permission.CUSTOM"])
        assertEquals(true, flags[PERMISSIONS_MIGRATED])
        assertEquals(3, flags.size)
    }

    @Test
    fun permissionFlags_areCopiedAgain_whenTheEncryptedFileCouldNotBeOpened() {
        PermissionUtils.migratePermissionFlagsFrom(context, InMemorySharedPreferences(), canMarkMigrated = false)
        assertNull(context.file(PERMISSION_PREFS).values[PERMISSIONS_MIGRATED])

        val encrypted = InMemorySharedPreferences(mutableMapOf("android.permission.CAMERA" to true))
        PermissionUtils.migratePermissionFlagsFrom(context, encrypted, canMarkMigrated = true)

        val flags = context.file(PERMISSION_PREFS).values
        assertEquals(true, flags["android.permission.CAMERA"])
        assertEquals(true, flags[PERMISSIONS_MIGRATED])
    }

    @Test
    fun permissionFlags_stayPending_whenTheEncryptedFileCannotBeRead() {
        val unreadable = object : SharedPreferences by InMemorySharedPreferences() {
            override fun getAll(): MutableMap<String, *> = throw SecurityException("Could not decrypt value")
        }

        PermissionUtils.migratePermissionFlagsFrom(context, unreadable, canMarkMigrated = true)

        assertNull(context.file(PERMISSION_PREFS).values[PERMISSIONS_MIGRATED])
    }

    @Test
    fun permissionFlags_areMigratedByConfigure() {
        identityPrefs.values["android.permission.POST_NOTIFICATIONS"] = true
        configure()
        releaseStorage()

        val flags = context.file(PERMISSION_PREFS).values
        assertEquals(true, flags["android.permission.POST_NOTIFICATIONS"])
        assertEquals(true, flags[PERMISSIONS_MIGRATED])
    }

    // ---- advertising info ----

    @Test
    fun aLateReadOfTheStoredAdvertisingInfo_doesNotReplaceWhatIsAlreadyCached() {
        val optedOut = InMemorySharedPreferences(
            mutableMapOf(ADVERTISING_ID to "", AD_TRACKING_ENABLED to false, ADVERTISING_INFO_FETCHED to true)
        )
        val olderRead = InMemorySharedPreferences(
            mutableMapOf(ADVERTISING_ID to "ad-id", AD_TRACKING_ENABLED to true, ADVERTISING_INFO_FETCHED to true)
        )

        hydrateAdvertisingInfoCache(optedOut)
        val cached = hydrateAdvertisingInfoCache(olderRead)

        assertFalse(cached.adTrackingEnabled)
        assertEquals("", cached.advertisingId)
    }

    // ---- subscribe, unsubscribe and token rotation ----

    @Test
    fun aSubscribeFromAnAnonymousAccount_isStillSent_whenTheUserThenSignsIn() {
        acceptPushSubscriptions()
        configure()
        releaseStorage()
        val lane = holdStorageLane()

        DashX.subscribe("fcm-token")
        DashX.setIdentity("A", "tokA")
        lane.countDown()

        awaitUntil("the subscribe") { subscribes.isNotEmpty() }
        assertEquals("fcm-token", subscribes[0].input.value)
        assertNull("sent for the account it was called under", subscribes[0].input.accountUid.getOrNull())
        awaitUntil("the recorded token") { identityPrefs.values[SHARED_PREFERENCES_KEY_DEVICE_TOKEN] == "fcm-token" }
    }

    @Test
    fun aSubscribeDuringTheLoad_onAnAnonymousAccount_survivesSignInAndLogout() {
        acceptPushSubscriptions()
        configure()

        DashX.subscribe("first")
        DashX.setIdentity(null, null)
        DashX.subscribe("second")
        DashX.setIdentity("A", "tokA")
        releaseStorage()

        awaitUntil("both subscribes") { subscribes.map { it.input.value }.toSet() == setOf("first", "second") }
    }

    @Test
    fun aSubscribeDuringTheLoad_forTheStoredUser_isDroppedWhenThatUserIsLoggedOut() {
        store("A", "anon-A", "tokenA")
        acceptPushSubscriptions()
        configure()

        DashX.subscribe("fcm-token")
        DashX.setIdentity(null, null)
        releaseStorage()

        settleSubscribes()
        assertEquals(0, subscribes.size)
    }

    @Test
    fun aSubscribeDuringTheLoad_afterAnotherUserSignedIn_isSentForThatUser() {
        store("A", "anon-A", "tokenA")
        acceptPushSubscriptions()
        configure()

        DashX.subscribe("for-the-stored-user")
        DashX.setIdentity("B", "tokB")
        DashX.subscribe("for-b")
        releaseStorage()

        awaitUntil("the subscribe") { subscribes.isNotEmpty() }
        settleSubscribes()
        assertEquals(listOf("for-b"), subscribes.map { it.input.value }.distinct())
        assertEquals("B", subscribes[0].input.accountUid.getOrNull())
    }

    @Test
    fun aSubscribe_calledBeforeALogoutDuringTheLoad_isDropped_andOneAfterSigningInAgainIsSent() {
        store("A", "anon-A", "tokenA")
        acceptPushSubscriptions()
        configure()

        DashX.subscribe("before-logout")
        DashX.setIdentity(null, null)
        DashX.setIdentity("A", "newTok")
        DashX.subscribe("after-sign-in")
        releaseStorage()

        awaitUntil("the subscribe") { subscribes.isNotEmpty() }
        settleSubscribes()
        assertEquals(listOf("after-sign-in"), subscribes.map { it.input.value }.distinct())
    }

    @Test
    fun aSubscribe_isDroppedWhenTheAccountIsSwitchedOrResetBeforeItRuns() {
        store("A", "anon-A", "tokenA")
        acceptPushSubscriptions()
        configure()
        releaseStorage()

        var lane = holdStorageLane()
        DashX.subscribe("before-switch")
        DashX.setIdentity("B", "tokB")
        lane.countDown()
        settleSubscribes()

        lane = holdStorageLane()
        DashX.subscribe("before-reset")
        DashX.reset()
        lane.countDown()
        settleSubscribes()

        assertEquals(0, subscribes.size)
    }

    @Test
    fun aRotatedTokenDuringTheLoad_isNotSubscribedAfterAnUnsubscribe() {
        store("A", "anon-A", "tokenA")
        acceptPushSubscriptions()
        configure()

        DashXPush.onNewToken("rotated")
        DashX.unsubscribe()
        releaseStorage()

        settleSubscribes()
        assertEquals(0, subscribes.size)
    }

    @Test
    fun aRotatedTokenDuringTheLoad_isSubscribedForTheStoredUser() {
        store("A", "anon-A", "tokenA")
        acceptPushSubscriptions()
        configure()

        DashXPush.onNewToken("rotated")
        releaseStorage()

        awaitUntil("the subscribe") { subscribes.isNotEmpty() }
        assertEquals("A", subscribes[0].input.accountUid.getOrNull())
    }

    @Test
    fun anUnsubscribeWithNothingToDo_doesNotHoldBackTheSubscribeCalledRightAfterIt() {
        acceptPushSubscriptions()
        val unsubscribed = AtomicReference<Boolean?>(null)
        configure()
        releaseStorage()

        DashX.unsubscribe(onSuccess = { unsubscribed.set(it) })
        DashX.subscribe("fcm-token")

        awaitUntil("the subscribe") { subscribes.isNotEmpty() }
        assertEquals(false, unsubscribed.get())
        assertEquals(0, unsubscribes.size)
    }

    @Test
    fun aSubscribeFromTheUnsubscribeCallback_isSent() {
        storeDeviceToken("old")
        acceptPushSubscriptions()
        configure()
        releaseStorage()

        DashX.unsubscribe(onSuccess = { DashX.subscribe("new") })

        awaitUntil("the subscribe") { subscribes.isNotEmpty() }
        assertEquals("new", subscribes[0].input.value)
        assertEquals(listOf("old"), unsubscribes.map { it.input.value })
    }

    @Test
    fun aSubscribeCalledDuringAnUnsubscribe_asksFirebaseOnceTheBackendIsCleanedUp_notOnceTheHostHasHeard() {
        storeDeviceToken("old")
        val unsubscribeSent = CountDownLatch(1)
        val unsubscribeAnswered = CompletableDeferred<Unit>()
        val tokenRequests = AtomicInteger(0)
        acceptPushSubscriptions(
            beforeUnsubscribeIsAnswered = {
                unsubscribeSent.countDown()
                unsubscribeAnswered.await()
            },
            onFirebaseTokenRequested = { onToken ->
                tokenRequests.incrementAndGet()
                onToken("new")
            }
        )
        val callbacks = QueuedDispatcher()
        val unsubscribed = AtomicBoolean(false)
        configure()
        releaseStorage()
        DashX.setCallbackDispatcher(callbacks)

        DashX.unsubscribe(onSuccess = { unsubscribed.set(true) })
        assertTrue(unsubscribeSent.await(5, TimeUnit.SECONDS))
        DashX.subscribe()
        settleSubscribes()
        assertEquals("not while the old token is still being unsubscribed", 0, tokenRequests.get())

        unsubscribeAnswered.complete(Unit)
        awaitUntil("the subscribe") { subscribes.any { it.input.value == "new" } }
        assertEquals(1, tokenRequests.get())
        assertFalse("the terminal callback is still queued", unsubscribed.get())

        awaitUntil("the terminal callback") {
            callbacks.runAll()
            unsubscribed.get()
        }
    }

    @Test
    fun anUnsubscribeStillDeletingItsToken_keepsSubscribesOut_evenAfterASecondOneFoundNothingToDo() {
        storeDeviceToken("old")
        val deleting = CountDownLatch(1)
        val deleted = CompletableDeferred<Unit>()
        acceptPushSubscriptions(deleteFirebaseToken = {
            deleting.countDown()
            deleted.await()
            null
        })
        val firstFinished = AtomicBoolean(false)
        val second = AtomicReference<Boolean?>(null)
        configure()
        releaseStorage()

        DashX.unsubscribe(onSuccess = { firstFinished.set(true) })
        assertTrue(deleting.await(5, TimeUnit.SECONDS))
        assertNull("cleared before the token is deleted", identityPrefs.values[SHARED_PREFERENCES_KEY_DEVICE_TOKEN])
        DashX.unsubscribe(onSuccess = { second.set(it) })
        awaitUntil("the second unsubscribe") { second.get() == false }

        DashX.subscribe("while-deleting")
        settleSubscribes()
        assertEquals(0, subscribes.size)

        deleted.complete(Unit)
        awaitUntil("the first unsubscribe") { firstFinished.get() }
        assertEquals(listOf("old"), unsubscribes.map { it.input.value })
        DashX.subscribe("afterwards")
        awaitUntil("the subscribe") { subscribes.isNotEmpty() }
        assertEquals("afterwards", subscribes[0].input.value)
    }

    @Test
    fun aFirstSubscribeAnsweredDuringAnUnsubscribe_isUnsubscribed() {
        val sent = CountDownLatch(1)
        val answered = CompletableDeferred<Unit>()
        acceptPushSubscriptions(beforeSubscribeIsAnswered = {
            sent.countDown()
            answered.await()
        })
        configure()
        releaseStorage()

        DashX.subscribe("first")
        assertTrue(sent.await(5, TimeUnit.SECONDS))
        DashX.unsubscribe()
        answered.complete(Unit)

        awaitUntil("the unsubscribe") { unsubscribes.isNotEmpty() }
        assertEquals(listOf("first"), unsubscribes.map { it.input.value })
        drainStorageLane()
        assertNull("not recorded as subscribed", identityPrefs.values[SHARED_PREFERENCES_KEY_DEVICE_TOKEN])
    }

    @Test
    fun aTokenAcceptedDuringAnUnsubscribe_isUnsubscribedForTheAccountItWasSubscribedFor() {
        store("A", "anon-A", "tokenA")
        val sent = CountDownLatch(1)
        val answered = CompletableDeferred<Unit>()
        acceptPushSubscriptions(beforeSubscribeIsAnswered = {
            sent.countDown()
            answered.await()
        })
        configure()
        releaseStorage()

        DashX.subscribe("first")
        assertTrue(sent.await(5, TimeUnit.SECONDS))
        DashX.setIdentity("B", "tokB")
        DashX.unsubscribe()
        answered.complete(Unit)

        awaitUntil("the unsubscribe") { unsubscribes.isNotEmpty() }
        assertEquals(
            listOf(Triple("first", "A", "anon-A")),
            unsubscribes.map { Triple(it.input.value, it.input.accountUid.getOrNull(), it.input.accountAnonymousUid.getOrNull()) }
        )
    }

    @Test
    fun aRotatedTokenAcceptedDuringAnUnsubscribe_isUnsubscribedAlongWithTheRecordedOne() {
        storeDeviceToken("old")
        val sent = CountDownLatch(1)
        val answered = CompletableDeferred<Unit>()
        acceptPushSubscriptions(
            beforeSubscribeIsAnswered = {
                sent.countDown()
                answered.await()
            },
            knownTokens = setOf("rotated")
        )
        val unsubscribed = AtomicReference<Boolean?>(null)
        configure()
        releaseStorage()

        DashX.subscribe("rotated")
        assertTrue(sent.await(5, TimeUnit.SECONDS))
        DashX.unsubscribe(onSuccess = { unsubscribed.set(it) })
        answered.complete(Unit)

        awaitUntil("the result") { unsubscribed.get() != null }
        assertEquals(listOf("old", "rotated"), unsubscribes.map { it.input.value })
        assertEquals("one of the two was found", true, unsubscribed.get())
    }

    @Test
    fun everyFirstSubscribeAcceptedDuringAnUnsubscribe_isUnsubscribed() {
        val sent = CountDownLatch(2)
        val answered = CompletableDeferred<Unit>()
        acceptPushSubscriptions(beforeSubscribeIsAnswered = {
            sent.countDown()
            answered.await()
        })
        val unsubscribed = AtomicReference<Boolean?>(null)
        configure()
        releaseStorage()

        DashX.subscribe("first")
        DashX.subscribe("second")
        assertTrue(sent.await(5, TimeUnit.SECONDS))
        DashX.unsubscribe(onSuccess = { unsubscribed.set(it) })
        answered.complete(Unit)

        awaitUntil("the result") { unsubscribed.get() != null }
        assertEquals(setOf("first", "second"), unsubscribes.map { it.input.value }.toSet())
        assertEquals(2, unsubscribes.size)
        assertEquals(false, unsubscribed.get())
    }

    @Test
    fun resetThenShutdown_whileTheLaneIsBusy_stillClearsTheSubscriptionForTheNextAccount() {
        storeDeviceToken("old")
        val deletions = AtomicInteger()
        acceptPushSubscriptions(deleteFirebaseToken = {
            deletions.incrementAndGet()
            null
        })
        configure()
        releaseStorage()

        val lane = holdStorageLane()
        DashX.reset()
        DashX.shutdown()
        lane.countDown()
        drainStorageLane()

        assertNull(identityPrefs.values[SHARED_PREFERENCES_KEY_DEVICE_TOKEN])
        assertEquals("the Firebase token's deletion was started", 1, deletions.get())

        configure()
        releaseStorage()
        DashX.subscribe("old")
        awaitUntil("the next account's subscribe") { subscribes.any { it.input.value == "old" } }
    }

    @Test
    fun subscribeAfterResetShutdownAndConfigure_asksFirebaseForATokenOnlyOnceTheOldOneIsDeleted() {
        storeDeviceToken("old")
        val firebaseToken = AtomicReference("old")
        acceptPushSubscriptions(
            deleteFirebaseToken = {
                firebaseToken.set("new")
                null
            },
            firebaseToken = { firebaseToken.get() }
        )
        configure()
        releaseStorage()

        val lane = holdStorageLane()
        DashX.reset()
        DashX.shutdown()
        configure()
        DashX.subscribe()
        lane.countDown()
        releaseStorage()

        awaitUntil("the subscribe") { subscribes.isNotEmpty() }
        settleSubscribes()
        assertEquals(listOf("new"), subscribes.map { it.input.value }.distinct())
    }

    @Test
    fun subscribeAfterShutdown_waitsForTheTokenDeletionOfASubscribeAcceptedDuringTheUnsubscribe() {
        val firebaseToken = AtomicReference("old")
        val sent = CountDownLatch(1)
        val answered = CompletableDeferred<Unit>()
        val deleting = CountDownLatch(1)
        val deleted = CompletableDeferred<Unit>()
        acceptPushSubscriptions(
            beforeSubscribeIsAnswered = {
                sent.countDown()
                answered.await()
            },
            deleteFirebaseToken = {
                deleting.countDown()
                deleted.await()
                firebaseToken.set("new")
                null
            },
            firebaseToken = { firebaseToken.get() }
        )
        configure()
        releaseStorage()

        DashX.subscribe("old")
        assertTrue(sent.await(5, TimeUnit.SECONDS))
        DashX.unsubscribe()
        answered.complete(Unit)
        assertTrue("the accepted token is being deleted", deleting.await(5, TimeUnit.SECONDS))
        DashX.shutdown()
        configure()
        releaseStorage()
        val before = subscribes.size

        DashX.subscribe()
        settleSubscribes()
        assertEquals("nothing is asked for while the token is deleted", before, subscribes.size)
        deleted.complete(Unit)

        awaitUntil("the subscribe") { subscribes.size > before }
        settleSubscribes()
        assertEquals(listOf("new"), subscribes.drop(before).map { it.input.value }.distinct())
    }

    /** Signed in as A, with Firebase holding back its answers to token requests until a test releases them. */
    private fun signedInWithLateFirebaseAnswers(): CopyOnWriteArrayList<(String) -> Unit> {
        store("A", "anon-A", "tokenA")
        val pendingAnswers = CopyOnWriteArrayList<(String) -> Unit>()
        acceptPushSubscriptions(onFirebaseTokenRequested = { pendingAnswers.add(it) })
        configure()
        releaseStorage()
        return pendingAnswers
    }

    @Test
    fun aTokenFirebaseHandsOverLate_isSubscribed_whenNothingChangedMeanwhile() {
        val pendingAnswers = signedInWithLateFirebaseAnswers()

        DashX.subscribe()
        awaitUntil("the request") { pendingAnswers.size == 1 }
        pendingAnswers.single()("late")

        awaitUntil("the subscribe") { subscribes.isNotEmpty() }
        assertEquals("late", subscribes[0].input.value)
        assertEquals("A", subscribes[0].input.accountUid.getOrNull())
    }

    @Test
    fun aTokenFirebaseHandsOverLate_isNotSubscribed_afterAnUnsubscribeMadeMeanwhile() {
        val pendingAnswers = signedInWithLateFirebaseAnswers()
        val unsubscribed = AtomicReference<Boolean?>(null)

        DashX.subscribe()
        awaitUntil("the request") { pendingAnswers.size == 1 }
        DashX.unsubscribe(onSuccess = { unsubscribed.set(it) })
        awaitUntil("the unsubscribe") { unsubscribed.get() == false }
        assertEquals("the account the subscribe was made for is still current", "A", DashX.account.get().uid)
        pendingAnswers.single()("late")

        settleSubscribes()
        assertEquals(0, subscribes.size)
    }

    @Test
    fun aTokenFirebaseHandsOverLate_isNotSubscribed_afterAnAccountSwitchMadeMeanwhile() {
        val pendingAnswers = signedInWithLateFirebaseAnswers()

        DashX.subscribe()
        awaitUntil("the request") { pendingAnswers.size == 1 }
        DashX.setIdentity("B", "tokB")
        pendingAnswers.single()("late")

        settleSubscribes()
        assertEquals(0, subscribes.size)
    }

    @Test
    fun subscribeWithNoDeletionPending_asksFirebaseAtOnce() {
        acceptPushSubscriptions(firebaseToken = { "current" })
        configure()
        releaseStorage()

        DashX.subscribe()

        awaitUntil("the subscribe") { subscribes.isNotEmpty() }
        assertEquals("current", subscribes[0].input.value)
    }

    @Test
    fun aSynchronousFirebaseTokenError_isHandledOnBothImmediateAndDeferredSubscribe() {
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, t -> uncaught.add(t) }
        try {
            val attempts = AtomicInteger(0)
            acceptPushSubscriptions(onFirebaseTokenRequested = {
                attempts.incrementAndGet()
                throw IllegalStateException("Default FirebaseApp is not initialized")
            })
            configure()

            // Deferred path: storage is still loading, so requestFirebaseToken runs inside an SDK coroutine.
            DashX.subscribe()
            releaseStorage()
            awaitUntil("the deferred Firebase request") { attempts.get() == 1 }
            settleSubscribes()

            // Immediate path: storage is ready, so requestFirebaseToken runs on the caller's thread.
            DashX.subscribe()
            assertEquals(2, attempts.get())
            assertTrue("no uncaught coroutine exception: $uncaught", uncaught.isEmpty())
            assertTrue(subscribes.isEmpty())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        }
    }

    @Test
    fun anUnsubscribeCutShortByShutdown_reportsNothing() {
        acceptPushSubscriptions()
        val reported = AtomicReference<Any?>(null)
        configure()
        releaseStorage()

        val lane = holdStorageLane()
        DashX.unsubscribe(onSuccess = { reported.set(it) }, onError = { reported.set(it) })
        DashX.shutdown()
        lane.countDown()
        drainStorageLane()

        Thread.sleep(150)
        assertNull(reported.get())
    }

    // ---- host callbacks that change the identity or the SDK ----

    @Test
    fun anIdentityIsSaved_beforeItsTerminationCallbackReconfiguresTheSdk() {
        store("A", "anon-A", "tokenA")
        configure()
        releaseStorage()
        ChatCoordinator.open(ChatSessionKey("identity", "conversation")).setOnTerminated {
            DashX.shutdown()
            configure()
        }

        DashX.setIdentity("B", "tokB")
        runBlocking { withTimeout(5000) { DashX.awaitStorageReady() } }
        drainStorageLane()

        assertEquals("B", DashX.account.get().uid)
        assertEquals("tokB", DashX.getIdentityToken())
        assertEquals("B", storedUid())
        assertEquals("tokB", storedToken())
    }

    @Test
    fun anIdentitySetFromATerminationCallback_isNotOverwrittenByTheLoadThatCalledIt() {
        store("A", "anon-A", "tokenA")
        configure()
        ChatCoordinator.open(ChatSessionKey("identity", "conversation")).setOnTerminated {
            DashX.setIdentity("C", "tokC")
        }

        DashX.setIdentity("B", "tokB")
        releaseStorage()

        assertEquals("C", DashX.account.get().uid)
        assertEquals("tokC", DashX.getIdentityToken())
        assertEquals("C", storedUid())
        assertEquals("tokC", storedToken())
    }

    @Test
    fun aListenerReplayDeliveredLate_onAnEndedLease_showsTheEndNotTheSessionsState() {
        store("A", "anon-A", "tokenA")
        val callbacks = QueuedDispatcher()
        val delivered = CopyOnWriteArrayList<ConversationState>()
        val key = ChatSessionKey("identity", "conversation")
        configure()
        DashX.setCallbackDispatcher(callbacks)

        val storedUsersLease = ChatCoordinator.open(key)
        storedUsersLease.addStateListener(ConversationStateListener { delivered.add(it) })
        DashX.setIdentity("B", "tokB")
        val newUsersLease = ChatCoordinator.open(key)
        releaseStorage()
        callbacks.runAll()

        assertFalse("the session lives on for the new user", newUsersLease.state.value is ConversationState.Error)
        assertTrue(delivered.isNotEmpty())
        delivered.forEach { state ->
            assertTrue("got $state", state is ConversationState.Error && state.cause is DashXError.SessionEnded)
        }
    }

    @Test
    fun aSendThroughALeaseOpenedForTheStoredUser_afterAnotherUserSignedIn_endsWithoutReachingTheServer() {
        store("A", "anon-A", "tokenA")
        UnansweringServer().use { server ->
            val error = AtomicReference<DashXError?>(null)
            configure(baseURI = server.url)
            val storedUsersLease = ChatCoordinator.open(ChatSessionKey("identity", "conversation"))
            DashX.setIdentity("B", "tokB")

            storedUsersLease.sendMessage(JsonObject(emptyMap()), onSuccess = {}, onError = { error.set(it) })
            releaseStorage()

            awaitUntil("the refusal") { error.get() != null }
            assertTrue("got ${error.get()}", error.get() is DashXError.SessionEnded)
            assertFalse("nothing was sent", server.connected.await(300, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun aSendMadeBeforeSignIn_duringTheLoad_isNotDeliveredAsTheUserWhoSignsInLater() {
        UnansweringServer().use { server ->
            val error = AtomicReference<DashXError?>(null)
            configure(baseURI = server.url)
            val lease = ChatCoordinator.open(ChatSessionKey("identity", "conversation"))

            lease.sendMessage(JsonObject(emptyMap()), onSuccess = {}, onError = { error.set(it) })
            DashX.setIdentity("B", "tokB")
            releaseStorage()

            awaitUntil("the refusal") { error.get() != null }
            assertTrue("got ${error.get()}", error.get() is DashXError.NotIdentified)
            assertFalse("nothing was sent", server.connected.await(300, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun aSendThroughALeaseTheLoadEnded_reportsItsEnd_evenWhenTheNewAccountHasNoToken() {
        store("A", "anon-A", "tokenA")
        val error = AtomicReference<DashXError?>(null)
        configure()
        val storedUsersLease = ChatCoordinator.open(ChatSessionKey("identity", "conversation"))
        DashX.setIdentity("B", null)

        storedUsersLease.sendMessage(JsonObject(emptyMap()), onSuccess = {}, onError = { error.set(it) })
        releaseStorage()

        awaitUntil("the refusal") { error.get() != null }
        assertTrue("got ${error.get()}", error.get() is DashXError.SessionEnded)
    }

    // ---- a request bound to an identity session ----

    private fun requestWith(vararg headers: Pair<String, String>): HttpRequest =
        HttpRequest.Builder(HttpMethod.Post, "http://127.0.0.1/graphql")
            .apply { headers.forEach { (name, value) -> addHeader(name, value) } }
            .build()

    private fun accountOf(uid: String, token: String?, sessionGeneration: Long) =
        DashX.Companion.AccountSnapshot(uid, "anon", token, sessionGeneration)

    @Test
    fun aRequestBoundToAnEndedSession_isRefusedBeforeItCanCarryTheNextUsersToken() {
        val request = requestWith("X-Public-Key" to "public-key", DashX.SESSION_GENERATION_HEADER to "3")

        try {
            DashX.authorize(request, accountOf("B", "tokB", sessionGeneration = 4))
            fail("the request was let through")
        } catch (_: ApolloNetworkException) {
        }
    }

    @Test
    fun aRequestBoundToTheCurrentSession_isSentWithItsToken_andWithoutTheBinding() {
        val request = requestWith("X-Public-Key" to "public-key", DashX.SESSION_GENERATION_HEADER to "3")

        val sent = DashX.authorize(request, accountOf("A", "tokA", sessionGeneration = 3))

        assertEquals(
            mapOf("X-Public-Key" to "public-key", "X-Identity-Token" to "tokA"),
            sent.headers.associate { it.name to it.value }
        )
    }

    @Test
    fun anUnboundRequest_isSentWithTheTokenHeldNow() {
        val request = requestWith("X-Public-Key" to "public-key")

        val sent = DashX.authorize(request, accountOf("A", "tokA", sessionGeneration = 3))
        val anonymous = DashX.authorize(request, accountOf("A", null, sessionGeneration = 3))

        assertEquals("tokA", sent.headers.single { it.name == "X-Identity-Token" }.value)
        assertEquals(listOf("X-Public-Key"), anonymous.headers.map { it.name })
    }

    @Test
    fun aRequestMadeUnderAnEndedSession_neverReachesTheServer() {
        store("A", "anon-A", "tokenA")
        UnansweringServer().use { server ->
            val error = AtomicReference<DashXError?>(null)
            configure(baseURI = server.url)
            releaseStorage()

            DashX.executeQuery(
                SummarizeInAppChatUnreadQuery(identityId = "identity"),
                onError = { error.set(it) },
                expectedSessionGeneration = DashX.currentSessionGeneration() - 1
            ) {}

            awaitUntil("the refusal") { error.get() != null }
            assertFalse("nothing was sent", server.connected.await(300, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun aProviderRegisteredDuringALoadThatShutdownCutShort_isAskedByTheNextConfigure() {
        val calls = AtomicInteger(0)
        configure()
        DashX.setIdentityTokenProvider("A", provider("tokA", calls))
        DashX.shutdown()
        releaseStorage()
        assertEquals("not asked while the stored token was awaited", 0, calls.get())

        configure()

        awaitUntil("the provider's token") { DashX.getIdentityToken() == "tokA" }
        assertEquals("A", DashX.account.get().uid)
        assertEquals(1, calls.get())
    }

    @Test
    fun aHostCallbackThatThrows_onAnEarlyExit_doesNotReachTheUncaughtExceptionHandler() {
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, t -> uncaught.add(t) }
        val called = AtomicInteger(0)
        val throwing: (DashXError) -> Unit = {
            called.incrementAndGet()
            throw IllegalStateException("thrown by the host")
        }
        try {
            DashX.track("before configure", onError = throwing)
            DashX.identify(null, onError = throwing)
            DashX.fetchRecord("malformed", onSuccess = {}, onError = throwing)
            DashX.fetchStoredPreferences(onSuccess = {}, onError = throwing)

            awaitUntil("the callbacks") { called.get() == 4 }
            Thread.sleep(150)
            assertTrue("uncaught: $uncaught", uncaught.isEmpty())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    /** Runs [block] and fails if anything reaches the default uncaught-exception handler meanwhile. */
    private fun expectingNoUncaughtException(block: () -> Unit) {
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, t -> uncaught.add(t) }
        try {
            block()
            Thread.sleep(150)
            assertTrue("uncaught: $uncaught", uncaught.isEmpty())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    @Test
    fun configureBeforeTheFirstUnlock_isHeldBack_andLoadsTheStoredIdentityOnceUnlocked() {
        store("A", "anon-A", "tokenA")
        val unlocked = AtomicBoolean(false)
        val previous = DashX.isUserUnlocked
        DashX.isUserUnlocked = { unlocked.get() }
        try {
            configure()
            assertFalse("not configured on an empty identity", DashX.isConfigured())

            unlocked.set(true)
            DashX.resumeDeferredConfigure()
            releaseStorage()

            assertTrue(DashX.isConfigured())
            assertEquals("A", DashX.account.get().uid)
            assertEquals("tokenA", DashX.getIdentityToken())
        } finally {
            DashX.isUserUnlocked = previous
        }
    }

    @Test
    fun anIdentitySetBeforeTheFirstUnlock_isKeptAndSaved_notReplacedByTheStoredAccount() {
        store("A", "anon-A", "tokenA")
        val unlocked = AtomicBoolean(false)
        val previous = DashX.isUserUnlocked
        DashX.isUserUnlocked = { unlocked.get() }
        try {
            configure()
            DashX.setIdentity("B", "tokB")

            unlocked.set(true)
            DashX.resumeDeferredConfigure()
            releaseStorage()
            drainStorageLane()

            assertEquals("B", DashX.account.get().uid)
            assertEquals("tokB", DashX.getIdentityToken())
            assertEquals("B", storedUid())
            assertEquals("tokB", storedToken())
        } finally {
            DashX.isUserUnlocked = previous
        }
    }

    @Test
    fun aResetBeforeTheFirstUnlock_isKeptAndSaved_notUndoneByTheStoredAccount() {
        store("A", "anon-A", "tokenA")
        val unlocked = AtomicBoolean(false)
        val previous = DashX.isUserUnlocked
        DashX.isUserUnlocked = { unlocked.get() }
        try {
            configure()
            DashX.reset()
            val rotatedAnonymousUid = DashX.account.get().anonymousUid

            unlocked.set(true)
            DashX.resumeDeferredConfigure()
            releaseStorage()
            drainStorageLane()

            assertNull(DashX.account.get().uid)
            assertNull(DashX.getIdentityToken())
            assertEquals(rotatedAnonymousUid, DashX.account.get().anonymousUid)
            assertNull(storedUid())
            assertNull(storedToken())
            assertEquals(rotatedAnonymousUid, storedAnonymousUid())
        } finally {
            DashX.isUserUnlocked = previous
        }
    }

    @Test
    fun aLogoutBeforeTheFirstUnlock_isCarriedOut_thoughTheAccountInMemoryWasAlreadyEmpty() {
        store("A", "anon-A", "tokenA")
        val unlocked = AtomicBoolean(false)
        val previous = DashX.isUserUnlocked
        DashX.isUserUnlocked = { unlocked.get() }
        try {
            configure()
            DashX.setIdentity(null, null)

            unlocked.set(true)
            DashX.resumeDeferredConfigure()
            releaseStorage()
            drainStorageLane()

            assertNull(DashX.account.get().uid)
            assertNull(DashX.getIdentityToken())
            assertNull(storedUid())
            assertNull(storedToken())
        } finally {
            DashX.isUserUnlocked = previous
        }
    }

    @Test
    fun theStoredUserNamedWithoutATokenBeforeTheFirstUnlock_keepsTheStoredToken() {
        store("A", "anon-A", "tokenA")
        val unlocked = AtomicBoolean(false)
        val previous = DashX.isUserUnlocked
        DashX.isUserUnlocked = { unlocked.get() }
        try {
            configure()
            DashX.setIdentity("A", null)

            unlocked.set(true)
            DashX.resumeDeferredConfigure()
            releaseStorage()
            drainStorageLane()

            assertEquals("A", DashX.account.get().uid)
            assertEquals("tokenA", DashX.getIdentityToken())
            assertEquals("tokenA", storedToken())
        } finally {
            DashX.isUserUnlocked = previous
        }
    }

    @Test
    fun aConfigureCalledAfterTheUnlock_beforeTheBroadcast_stillKeepsTheIdentitySetWhileLocked() {
        store("A", "anon-A", "tokenA")
        val unlocked = AtomicBoolean(false)
        val previous = DashX.isUserUnlocked
        DashX.isUserUnlocked = { unlocked.get() }
        try {
            configure()
            DashX.setIdentity("B", "tokB")

            unlocked.set(true)
            configure()
            releaseStorage()
            drainStorageLane()
            DashX.resumeDeferredConfigure()

            assertEquals("B", DashX.account.get().uid)
            assertEquals("tokB", DashX.getIdentityToken())
            assertEquals("B", storedUid())
        } finally {
            DashX.isUserUnlocked = previous
        }
    }

    @Test
    fun aShutdownBeforeTheFirstUnlock_dropsTheConfigureHeldBack() {
        val unlocked = AtomicBoolean(false)
        val previous = DashX.isUserUnlocked
        DashX.isUserUnlocked = { unlocked.get() }
        try {
            configure()
            DashX.shutdown()

            unlocked.set(true)
            DashX.resumeDeferredConfigure()

            assertFalse(DashX.isConfigured())
        } finally {
            DashX.isUserUnlocked = previous
        }
    }

    @Test
    fun aLinkageErrorOpeningThePreferences_keepsTheIdentityInMemory_andCrashesNothing() {
        resetDashXSharedPreferencesForTesting { throw NoClassDefFoundError("a crypto library the host replaced") }
        expectingNoUncaughtException {
            configure()
            awaitUntil("the load") { DashX.isStorageReady() }

            DashX.setIdentity("A", "tokA")
            DashX.track("event")
            drainStorageLane()

            assertEquals("A", DashX.account.get().uid)
            assertEquals("tokA", DashX.getIdentityToken())
        }
    }

    @Test
    fun aPreferenceThatCannotBeReadForAnError_isKept_whereAnUndecryptableOneIsDropped() {
        val stored = InMemorySharedPreferences()
        stored.values["key"] = "value"
        val failing = object : SharedPreferences by stored {
            override fun getString(key: String?, defValue: String?): String? =
                throw NoClassDefFoundError("a crypto library the host replaced")
        }

        assertNull(failing.getStringOrNull("key"))

        assertEquals("says nothing about what is stored", "value", stored.values["key"])
    }

    @Test
    fun theCrashHandler_handsTheCrashOnToTheHandlerBeforeIt() {
        val handedOn = AtomicReference<Throwable?>(null)
        val handler = DashXExceptionHandler { _, t -> handedOn.set(t) }
        // Reporting this crash fails, with an Error, as it reads the message.
        val crash = object : Throwable() {
            override val message: String? get() = throw OutOfMemoryError("while reporting the crash")
        }

        handler.uncaughtException(Thread.currentThread(), crash)

        assertSame(crash, handedOn.get())
    }

    // ---- a logout the process may not outlive ----

    private fun logoutMarker() = context.file(LOGOUT_MARKER_PREFS).values

    @Test
    fun aLogoutDuringTheLoad_isMarkedAtOnce_andTheMarkIsClearedOnceTheLogoutIsSaved() {
        store("A", "anon-A", "tokenA")
        configure()

        DashX.reset()

        assertEquals(true, logoutMarker()["pending"])
        assertEquals(DashX.account.get().anonymousUid, logoutMarker()["anonymous_uid"])
        assertEquals("reset() unsubscribes", true, logoutMarker()["clear_subscription"])
        assertEquals("not saved while the Keystore stalls", "A", storedUid())
        releaseStorage()
        assertNull(storedUid())
        assertNull(storedToken())
        assertTrue("cleared: ${logoutMarker()}", logoutMarker().isEmpty())
    }

    private fun markEarlierLogout(clearSubscription: Boolean = false) {
        logoutMarker()["pending"] = true
        logoutMarker()["anonymous_uid"] = "anon-after-reset"
        if (clearSubscription) logoutMarker()["clear_subscription"] = true
    }

    /** Opens [file] as the plaintext stand-in the SDK falls back to when the Keystore fails. */
    private fun openFallback(file: InMemorySharedPreferences) = resetDashXSharedPreferencesForTesting {
        storageGate.await()
        dashXSharedPreferencesOpenedPrimaryStore = false
        file
    }

    /** Ends this process and starts the next, whose Keystore opens [encrypted]. */
    private fun relaunchWithTheEncryptedFile(encrypted: InMemorySharedPreferences) {
        DashX.shutdown()
        LogoutMarker.resetForTesting()
        resetDashXSharedPreferencesForTesting { encrypted }
        configure()
        releaseStorage()
    }

    @Test
    fun aLogoutAnEarlierProcessMarked_standsWhenItNeverReachedTheEncryptedFile() {
        store("A", "anon-A", "tokenA")
        markEarlierLogout()
        configure()
        releaseStorage()

        val account = DashX.account.get()
        assertNull(account.uid)
        assertNull(account.identityToken)
        assertEquals("anon-after-reset", account.anonymousUid)
        assertNull(storedUid())
        assertNull(storedToken())
        assertEquals("anon-after-reset", storedAnonymousUid())
        assertTrue("cleared: ${logoutMarker()}", logoutMarker().isEmpty())
    }

    @Test
    fun anEarlierLogout_standsInTheFallbackFile_whenItStillHoldsTheAccount() {
        val fallback = InMemorySharedPreferences()
        fallback.values[SHARED_PREFERENCES_KEY_ACCOUNT_UID] = "A"
        fallback.values[SHARED_PREFERENCES_KEY_IDENTITY_TOKEN] = "tokenA"
        markEarlierLogout()
        openFallback(fallback)
        configure()
        releaseStorage()

        assertNull(DashX.account.get().uid)
        assertNull(DashX.account.get().identityToken)
        assertNull(fallback.values[SHARED_PREFERENCES_KEY_ACCOUNT_UID])
        assertNull(fallback.values[SHARED_PREFERENCES_KEY_IDENTITY_TOKEN])
        assertEquals("left for the encrypted file", true, logoutMarker()["pending"])
    }

    @Test
    fun anEarlierLogout_settledInTheFallbackFile_standsOnceTheEncryptedOneOpens() {
        store("A", "anon-A", "tokenA")
        markEarlierLogout()
        openFallback(InMemorySharedPreferences())
        configure()
        releaseStorage()
        assertEquals("left for the encrypted file", true, logoutMarker()["pending"])

        relaunchWithTheEncryptedFile(identityPrefs)

        assertNull(DashX.account.get().uid)
        assertNull(storedUid())
        assertNull(storedToken())
        assertTrue("cleared: ${logoutMarker()}", logoutMarker().isEmpty())
    }

    @Test
    fun aLogoutSavedOnlyInTheFallbackFile_staysMarkedForTheEncryptedOne() {
        store("A", "anon-A", "tokenA")
        openFallback(identityPrefs)
        configure()
        releaseStorage()

        DashX.setIdentity(null, null)
        drainStorageLane()

        assertNull(storedUid())
        assertEquals("left for the encrypted file", true, logoutMarker()["pending"])
    }

    @Test
    fun aSignInSavedInTheFallbackFile_afterAnEarlierLogout_survivesTheEncryptedFileOpeningAgain() {
        store("A", "anon-A", "tokenA")
        markEarlierLogout()
        val fallback = InMemorySharedPreferences()
        openFallback(fallback)
        configure()
        releaseStorage()

        DashX.setIdentity("B", "tokB")
        drainStorageLane()
        assertTrue("settled: ${logoutMarker()}", logoutMarker().isEmpty())

        // As the Keystore's return copies the plaintext file into the encrypted one.
        identityPrefs.values.putAll(fallback.values.filterValues { it != null })
        relaunchWithTheEncryptedFile(identityPrefs)

        assertEquals("B", DashX.account.get().uid)
        assertEquals("tokB", DashX.account.get().identityToken)
    }

    @Test
    fun anAccountSavedInTheFallbackFileWithoutAToken_doesNotKeepTheTokenOfTheAccountBeforeIt() {
        store("A", "anon-A", "tokenA")
        val fallback = InMemorySharedPreferences()
        fallback.values[SHARED_PREFERENCES_KEY_ACCOUNT_UID] = "B"

        migrateLegacyPrefs(fallback, identityPrefs)

        assertEquals("B", storedUid())
        assertNull(storedToken())
        assertTrue(fallback.values.isEmpty())
    }

    @Test
    fun whatTheFallbackFileDoesNotHold_isKeptInTheEncryptedOne() {
        store("A", "anon-A", "tokenA")
        val fallback = InMemorySharedPreferences()
        fallback.values[SHARED_PREFERENCES_KEY_ACCOUNT_ANONYMOUS_UID] = "anon-new"

        migrateLegacyPrefs(fallback, identityPrefs)

        assertEquals("A", storedUid())
        assertEquals("tokenA", storedToken())
        assertEquals("anon-new", storedAnonymousUid())
    }

    @Test
    fun aResetAnEarlierProcessDidNotFinish_clearsTheRecordedSubscription_soTheNextAccountIsSubscribed() {
        store("A", "anon-A", "tokenA")
        storeDeviceToken("old")
        markEarlierLogout(clearSubscription = true)
        acceptPushSubscriptions()
        configure()
        releaseStorage()

        assertNull(identityPrefs.values[SHARED_PREFERENCES_KEY_DEVICE_TOKEN])
        assertNull(identityPrefs.values[SHARED_PREFERENCES_KEY_SUBSCRIBED_LIBRARY_VERSION])
        assertNull(identityPrefs.values[SHARED_PREFERENCES_KEY_SUBSCRIBED_AD_INFO_VERSION])

        DashX.setIdentity("B", "tokB")
        DashX.subscribe("old")

        awaitUntil("the subscribe") { subscribes.isNotEmpty() }
        assertEquals("old", subscribes[0].input.value)
        assertEquals("B", subscribes[0].input.accountUid.getOrNull())
    }

    @Test
    fun aResetAnEarlierProcessDidNotFinish_deletesTheFirebaseToken_andUnsubscribesItForItsAccount() {
        store("A", "anon-A", "tokenA")
        storeDeviceToken("old")
        markEarlierLogout(clearSubscription = true)
        val deleted = AtomicBoolean(false)
        acceptPushSubscriptions(deleteFirebaseToken = { deleted.set(true); null })
        configure()
        releaseStorage()

        awaitUntil("the unsubscribe") { unsubscribes.isNotEmpty() }
        assertTrue("the Firebase token is deleted", deleted.get())
        assertEquals(
            listOf(Triple("old", "A", "anon-A")),
            unsubscribes.map { Triple(it.input.value, it.input.accountUid.getOrNull(), it.input.accountAnonymousUid.getOrNull()) }
        )
    }

    @Test
    fun aResetAnEarlierProcessDidNotFinish_unsubscribesForTheAccountTheTokenWasSubscribedFor() {
        store("B", "anon-B", "tokenB")
        storeDeviceToken("old")
        identityPrefs.values[SHARED_PREFERENCES_KEY_SUBSCRIBED_ACCOUNT_UID] = "A"
        markEarlierLogout(clearSubscription = true)
        acceptPushSubscriptions()
        configure()
        releaseStorage()

        awaitUntil("the unsubscribe") { unsubscribes.isNotEmpty() }
        assertEquals(listOf("old" to "A"), unsubscribes.map { it.input.value to it.input.accountUid.getOrNull() })
        assertNull(identityPrefs.values[SHARED_PREFERENCES_KEY_SUBSCRIBED_ACCOUNT_UID])
    }

    @Test
    fun aShutdownDuringTheRecoveryOfAReset_stillDeletesTheFirebaseToken_butSendsNoUnsubscribe() {
        store("A", "anon-A", "tokenA")
        storeDeviceToken("old")
        markEarlierLogout(clearSubscription = true)
        val deleting = CountDownLatch(1)
        val deleted = CompletableDeferred<Unit>()
        acceptPushSubscriptions(deleteFirebaseToken = {
            deleting.countDown()
            deleted.await()
            null
        })
        configure()
        releaseStorage()
        assertTrue(deleting.await(5, TimeUnit.SECONDS))

        DashX.shutdown()
        deleted.complete(Unit)
        settleSubscribes()

        assertTrue(unsubscribes.isEmpty())
    }

    @Test
    fun aSubscriptionRecordedAfterAResetInTheFallbackFile_isNotClearedOnTheNextLaunch() {
        val fallback = InMemorySharedPreferences()
        fallback.values[SHARED_PREFERENCES_KEY_DEVICE_TOKEN] = "old"
        markEarlierLogout(clearSubscription = true)
        val deletions = AtomicInteger(0)
        acceptPushSubscriptions(deleteFirebaseToken = { deletions.incrementAndGet(); null })
        openFallback(fallback)
        configure()
        releaseStorage()
        awaitUntil("the unsubscribe") { unsubscribes.isNotEmpty() }
        assertEquals("left for the encrypted file", true, logoutMarker()["pending"])
        assertEquals("and its cleanup with it", true, logoutMarker()["clear_subscription"])

        DashX.subscribe("new")
        awaitUntil("the recorded token") { fallback.values[SHARED_PREFERENCES_KEY_DEVICE_TOKEN] == "new" }
        drainStorageLane()
        assertEquals("the cleanup was for the subscription before", false, logoutMarker()["clear_subscription"])

        // The next launch, the Keystore still failing.
        DashX.shutdown()
        LogoutMarker.resetForTesting()
        openFallback(fallback)
        configure()
        drainStorageLane()
        settleSubscribes()

        assertEquals("new", fallback.values[SHARED_PREFERENCES_KEY_DEVICE_TOKEN])
        assertEquals(listOf("old"), unsubscribes.map { it.input.value })
        assertEquals(1, deletions.get())
    }

    @Test
    fun aResetMadeWhileTheKeystoreFails_stillCleansUpTheEncryptedSubscription_onceItOpensAgain() {
        store("A", "anon-A", "tokenA")
        storeDeviceToken("old")
        identityPrefs.values[SHARED_PREFERENCES_KEY_SUBSCRIBED_ACCOUNT_UID] = "A"
        acceptPushSubscriptions()
        openFallback(InMemorySharedPreferences())
        configure()
        releaseStorage()

        DashX.reset()
        drainStorageLane()
        settleSubscribes()
        assertTrue("nothing recorded in the fallback file to unsubscribe", unsubscribes.isEmpty())
        assertEquals(true, logoutMarker()["clear_subscription"])

        relaunchWithTheEncryptedFile(identityPrefs)

        awaitUntil("the unsubscribe") { unsubscribes.isNotEmpty() }
        assertEquals(listOf("old" to "A"), unsubscribes.map { it.input.value to it.input.accountUid.getOrNull() })
        assertNull(identityPrefs.values[SHARED_PREFERENCES_KEY_DEVICE_TOKEN])
        assertNull(storedUid())
        assertTrue("cleared: ${logoutMarker()}", logoutMarker().isEmpty())
    }

    /** A subscription whose advertising info has yet to be sent, recorded for [subscribedFor]; null leaves no record. */
    private fun storeSubscriptionAwaitingBackfill(token: String, subscribedFor: String?) {
        identityPrefs.values[SHARED_PREFERENCES_KEY_DEVICE_TOKEN] = token
        identityPrefs.values[SHARED_PREFERENCES_KEY_SUBSCRIBED_LIBRARY_VERSION] = BuildConfig.VERSION_NAME
        subscribedFor?.let { identityPrefs.values[SHARED_PREFERENCES_KEY_SUBSCRIBED_ACCOUNT_UID] = it }
    }

    @Test
    fun theAdvertisingInfoBackfill_isSentForTheAccountTheTokenWasSubscribedFor() {
        store("A", "anon-A", "tokenA")
        storeSubscriptionAwaitingBackfill("fcm", subscribedFor = "A")
        acceptPushSubscriptions()
        configure()
        releaseStorage()

        DashX.refreshSubscriptionDeviceInfo()

        awaitUntil("the backfill") { subscribes.isNotEmpty() }
        assertEquals("fcm" to "A", subscribes[0].input.value to subscribes[0].input.accountUid.getOrNull())
    }

    @Test
    fun theAdvertisingInfoBackfill_isSentForAnAnonymousAccountRecordedAsSuch() {
        store(null, "anon", null)
        storeSubscriptionAwaitingBackfill("fcm", subscribedFor = "")
        acceptPushSubscriptions()
        configure()
        releaseStorage()

        DashX.refreshSubscriptionDeviceInfo()

        awaitUntil("the backfill") { subscribes.isNotEmpty() }
        assertNull(subscribes[0].input.accountUid.getOrNull())
    }

    @Test
    fun theAdvertisingInfoBackfill_isSkippedForAnAccountTheTokenWasNotSubscribedFor() {
        store("B", "anon-B", "tokenB")
        storeSubscriptionAwaitingBackfill("fcm", subscribedFor = "A")
        acceptPushSubscriptions()
        configure()
        releaseStorage()

        DashX.refreshSubscriptionDeviceInfo()
        settleSubscribes()

        assertTrue("subscribed: ${subscribes.map { it.input.accountUid.getOrNull() }}", subscribes.isEmpty())
        assertEquals("A", identityPrefs.values[SHARED_PREFERENCES_KEY_SUBSCRIBED_ACCOUNT_UID])
    }

    @Test
    fun theAdvertisingInfoBackfill_isSkippedWhenNoAccountIsRecordedForTheToken() {
        // Anonymous, so that a missing record taken for one of an anonymous account would send.
        store(null, "anon", null)
        storeSubscriptionAwaitingBackfill("fcm", subscribedFor = null)
        acceptPushSubscriptions()
        configure()
        releaseStorage()

        DashX.refreshSubscriptionDeviceInfo()
        settleSubscribes()

        assertTrue(subscribes.isEmpty())
    }

    @Test
    fun anUnsubscribeAfterASwitchMadeWithoutASubscribe_isSentForTheAccountTheTokenWasSubscribedFor() {
        acceptPushSubscriptions()
        configure()
        releaseStorage()
        DashX.setIdentity("A", "tokA")
        DashX.subscribe("fcm")
        awaitUntil("the recorded token") { identityPrefs.values[SHARED_PREFERENCES_KEY_DEVICE_TOKEN] == "fcm" }

        DashX.setIdentity("B", "tokB")
        DashX.unsubscribe()

        awaitUntil("the unsubscribe") { unsubscribes.isNotEmpty() }
        assertEquals(listOf("fcm" to "A"), unsubscribes.map { it.input.value to it.input.accountUid.getOrNull() })
    }

    @Test
    fun aSubscribeDuringTheLoad_waitsForTheResetAnEarlierProcessDidNotFinish_andSendsTheNewToken() {
        store("A", "anon-A", "tokenA")
        storeDeviceToken("old")
        markEarlierLogout(clearSubscription = true)
        val deleted = AtomicBoolean(false)
        val unsubscribedFirst = AtomicReference<Boolean?>(null)
        acceptPushSubscriptions(
            deleteFirebaseToken = { deleted.set(true); null },
            firebaseToken = { if (deleted.get()) "new" else "old" },
            beforeSubscribeIsAnswered = { unsubscribedFirst.compareAndSet(null, unsubscribes.isNotEmpty()) }
        )
        configure()

        DashX.subscribe()
        releaseStorage()

        awaitUntil("the subscribe") { subscribes.isNotEmpty() }
        assertEquals(listOf("new"), subscribes.map { it.input.value }.distinct())
        assertEquals("the old token is unsubscribed first", true, unsubscribedFirst.get())
    }

    @Test
    fun aTokenRecordedForOneAccount_isSubscribedAgainForTheAccountSwitchedToWithoutAReset() {
        acceptPushSubscriptions()
        configure()
        releaseStorage()
        DashX.setIdentity("A", "tokA")
        DashX.subscribe("fcm")
        awaitUntil("A's subscribe") { subscribes.any { it.input.accountUid.getOrNull() == "A" } }
        awaitUntil("the recorded token") { identityPrefs.values[SHARED_PREFERENCES_KEY_DEVICE_TOKEN] == "fcm" }

        DashX.setIdentity("B", "tokB")
        DashX.subscribe("fcm")

        awaitUntil("B's subscribe") { subscribes.any { it.input.accountUid.getOrNull() == "B" } }
        assertEquals("fcm", subscribes.last { it.input.accountUid.getOrNull() == "B" }.input.value)
    }

    @Test
    fun aProviderLoadCutShortByShutdown_isNotJoinedByTheNextConfigure() {
        val calls = AtomicInteger(0)
        val provider = DashXTokenProvider { _, callback ->
            // The first load never answers; shutdown() cancels it.
            if (calls.incrementAndGet() > 1) callback.onToken("tokA")
        }
        configure()
        releaseStorage()
        DashX.setIdentityTokenProvider("A", provider)
        awaitUntil("the first load") { calls.get() == 1 }
        drainStorageLane()

        DashX.shutdown()
        configure()

        awaitUntil("the provider's token") { DashX.getIdentityToken() == "tokA" }
        assertEquals(2, calls.get())
    }

    @Test
    fun aLogoutAnEarlierProcessMarked_thatWasNotAReset_keepsTheRecordedSubscription() {
        store("A", "anon-A", "tokenA")
        storeDeviceToken("old")
        markEarlierLogout()
        configure()
        releaseStorage()

        assertNull(storedUid())
        assertEquals("old", identityPrefs.values[SHARED_PREFERENCES_KEY_DEVICE_TOKEN])
    }

    @Test
    fun aLogoutMadeBeforeTheLoadStarts_doesNotDiscardTheResetAnEarlierProcessMarked() {
        store("A", "anon-A", "tokenA")
        storeDeviceToken("old")
        markEarlierLogout(clearSubscription = true)
        val beforeTheLoad = holdStorageLane()
        configure()

        DashX.setIdentity(null, null)
        beforeTheLoad.countDown()
        releaseStorage()
        drainStorageLane()

        assertEquals("the stored account is the logged-out one", null to "anon-after-reset", DashX.startupReplayIdentity())
        assertEquals("anon-after-reset", DashX.account.get().anonymousUid)
        assertNull(storedUid())
        assertNull(storedToken())
        assertEquals("anon-after-reset", storedAnonymousUid())
        assertNull(identityPrefs.values[SHARED_PREFERENCES_KEY_DEVICE_TOKEN])
        assertTrue("cleared: ${logoutMarker()}", logoutMarker().isEmpty())
    }

    @Test
    fun aLogoutMarkedAgain_staysMarked_whileOnlyTheSavesBeforeItHaveLanded() {
        store("A", "anon-A", "tokenA")
        configure()
        releaseStorage()
        val earlierSaves = holdStorageLane()
        DashX.reset()
        DashX.setIdentity("B", "tokB")
        val laterSaveReached = CountDownLatch(1)
        val laterSave = CountDownLatch(1)
        DashX.storageScope.launch {
            laterSaveReached.countDown()
            laterSave.await()
        }
        DashX.setIdentity(null, null)

        // Released however the checks end: a lane left held would stall every test after this one.
        try {
            earlierSaves.countDown()
            assertTrue(laterSaveReached.await(5, TimeUnit.SECONDS))
            assertEquals("B", storedUid())
            assertEquals("the second logout is not on disk yet", true, logoutMarker()["pending"])
        } finally {
            earlierSaves.countDown()
            laterSave.countDown()
        }
        drainStorageLane()
        assertNull(storedUid())
        assertTrue("cleared: ${logoutMarker()}", logoutMarker().isEmpty())
    }

    // ---- the event queue's file ----

    @Test
    fun anEventQueuedDirectly_whileTheKeystoreStalls_isSaved() {
        configure()

        EventQueue.shared().enqueue("direct")

        val queueFile = context.file(EVENT_QUEUE_PREFS).values
        awaitUntil("the saved event") {
            (synchronized(queueFile) { queueFile["queued_events"] } as String?)?.contains("\"direct\"") == true
        }
        assertFalse("the Keystore is still stalled", DashX.isStorageReady())
    }

    @Test
    fun startupFlush_waitsForTheEventQueueFileToAttach_beforeFlushing() {
        val queuePrefs = context.file(EVENT_QUEUE_PREFS)
        val earlier = EventQueue.shared()
        earlier.configure(queuePrefs)
        earlier.stop()
        earlier.enqueue("saved_before_launch")
        EventQueue.resetForTesting()

        val queueGate = CountDownLatch(1)
        context.fileGates[EVENT_QUEUE_PREFS] = queueGate
        val replayed = CopyOnWriteArrayList<String>()
        configure()
        EventQueue.shared().trackFunction = { event, _, _, _, _ ->
            replayed.add(event)
            true
        }

        // Storage resolves before the event-queue file finishes attaching: startup flush must wait.
        releaseStorage()
        assertTrue("not flushed before the queue file attaches", replayed.isEmpty())

        queueGate.countDown()
        awaitUntil("the saved event to flush") { "saved_before_launch" in replayed }
    }

    // ---- notification events recorded before configure() ----

    @Test
    fun eventsRecordedBeforeConfigure_areReplayedForTheStoredAccount_notTheOneSignedInSince() {
        store("A", "anon-A", "tokenA")
        val replayedFor = AtomicReference<Pair<String?, String?>?>(null)
        PendingNotificationTracker.eventReplay = { _, _, _, identity -> replayedFor.set(identity) }
        PendingNotificationTracker.enqueueEvent(context, "Push Notification Tapped", hashMapOf("id" to "n1"))
        configure()

        DashX.setIdentity("B", "tokB")
        releaseStorage()

        awaitUntil("the replay") { replayedFor.get() != null }
        assertEquals("A" to "anon-A", replayedFor.get())
    }

    @Test
    fun aMessageStatusTrackedWhileStorageLoads_isPersisted_andReplayedOnceTheLoadCompletes() {
        val replayed = CopyOnWriteArrayList<Pair<String, TrackMessageStatus>>()
        PendingNotificationTracker.messageReplay = { id, status, _ -> replayed.add(id to status) }
        configure()

        DashX.trackMessageOrPersist(context, "m1", TrackMessageStatus.DELIVERED)

        val saved = context.file(PENDING_NOTIFICATION_PREFS).values
        assertTrue("saved while the Keystore stalls: $saved", saved.values.any { it.toString().contains("m1") })
        assertTrue(replayed.isEmpty())
        releaseStorage()

        awaitUntil("the replay") { replayed.isNotEmpty() }
        assertEquals(listOf("m1" to TrackMessageStatus.DELIVERED), replayed.toList())
    }

    @Test
    fun aTapRecordedWhileStorageLoads_waitsForTheLoad_andIsReplayedForTheStoredAccount() {
        store("A", "anon-A", "tokenA")
        val replayedFor = CopyOnWriteArrayList<Pair<String?, String?>?>()
        PendingNotificationTracker.eventReplay = { _, _, _, identity -> replayedFor.add(identity) }
        configure()

        PendingNotificationTracker.enqueueEvent(context, "Push Notification Tapped", hashMapOf("id" to "n1"))
        assertTrue("not replayed before the stored account is known", replayedFor.isEmpty())
        DashX.setIdentity("B", "tokB")
        releaseStorage()

        awaitUntil("the replay") { replayedFor.isNotEmpty() }
        assertEquals(listOf<Pair<String?, String?>?>("A" to "anon-A"), replayedFor.toList())
    }

    @Test
    fun aTapReplayedRightAfterTheLoad_isStillForTheStoredAccount() {
        store("A", "anon-A", "tokenA")
        val replayedFor = CopyOnWriteArrayList<Pair<String?, String?>?>()
        PendingNotificationTracker.eventReplay = { _, _, _, identity -> replayedFor.add(identity) }
        configure()
        DashX.setIdentity("B", "tokB")
        releaseStorage()

        // Not the context's file: the flush configure() starts after the load could take the entry
        // first and replay it on another thread after the assertion, bypassing the path under test.
        PendingNotificationTracker.enqueueEvent(InMemoryPendingStore(), "Push Notification Tapped", hashMapOf("id" to "n1"))

        assertEquals(listOf<Pair<String?, String?>?>("A" to "anon-A"), replayedFor.toList())
    }

    @Test
    fun aSecondConfigure_justBeforeTheLoadCompletes_stillReplaysForTheStoredAccount() {
        store("A", null, "tokenA")
        val replayedFor = CopyOnWriteArrayList<Pair<String?, String?>?>()
        PendingNotificationTracker.eventReplay = { _, _, _, identity -> replayedFor.add(identity) }
        PendingNotificationTracker.enqueueEvent(context, "Push Notification Tapped", hashMapOf("id" to "n1"))
        // Holds the load after it has published the account (storageResolved = true) and before
        // session.ready completes, on the second read of the missing anonymous uid.
        val afterPublish = CountDownLatch(1)
        val anonReads = AtomicInteger(0)
        val gatedPrefs = object : SharedPreferences by identityPrefs {
            override fun getString(key: String?, defValue: String?): String? {
                if (key == SHARED_PREFERENCES_KEY_ACCOUNT_ANONYMOUS_UID && anonReads.incrementAndGet() == 2) {
                    afterPublish.await()
                }
                return identityPrefs.getString(key, defValue)
            }
        }
        resetDashXSharedPreferencesForTesting {
            storageGate.await()
            gatedPrefs
        }

        try {
            configure()
            storageGate.countDown()
            awaitUntil("the published account") { DashX.account.get().storageResolved }
            assertFalse(DashX.isStorageReady())

            DashX.setIdentity("B", "tokB")
            configure()
        } finally {
            afterPublish.countDown()
        }
        runBlocking { withTimeout(5000) { DashX.awaitStorageReady() } }
        drainStorageLane()

        awaitUntil("the replay") { replayedFor.isNotEmpty() }
        assertEquals("A", replayedFor.first()?.first)
        assertFalse(replayedFor.first()?.second.isNullOrEmpty())
    }

    // ---- the event queue's replay function ----

    @Test
    fun aReplayFunctionTheHostSetsAfterConfigure_isNotReplacedByTheLoad() {
        val hosts: suspend (String, String?, String?, String?, Long) -> Boolean = { _, _, _, _, _ -> true }
        configure()

        EventQueue.shared().trackFunction = hosts
        releaseStorage()

        assertTrue(EventQueue.shared().trackFunction === hosts)
    }

    // ---- shutdown() while operations wait for storage ----

    @Test
    fun shutdownDuringTheLoad_cancelsWaitingOperations_withoutReportingOrSending() {
        store("A", "anon-A", "tokenA")
        acceptPushSubscriptions()
        val chatError = AtomicReference<DashXError?>(null)
        val preferencesError = AtomicReference<DashXError?>(null)
        configure()

        DashX.summarizeInAppChatUnread("identity", onSuccess = {}, onError = { chatError.set(it) })
        DashX.fetchStoredPreferences(onSuccess = {}, onError = { preferencesError.set(it) })
        DashX.subscribe("fcm-token")
        val identify = DashX.identifyJob(hashMapOf("email" to "user@example.com"))
        DashX.shutdown()

        runBlocking { withTimeout(5000) { identify.join() } }
        assertTrue(identify.isCancelled)
        storageGate.countDown()
        settleSubscribes()
        assertNull(chatError.get())
        assertNull(preferencesError.get())
        assertEquals(0, subscribes.size)
    }

    // ---- cancelling an operation that waited for storage ----

    @Test
    fun cancellingAnIdentifyThatWaitedForStorage_cancelsItsRequest() {
        UnansweringServer().use { server ->
            configure(baseURI = server.url)

            val job = DashX.identifyJob(hashMapOf("email" to "user@example.com"))
            releaseStorage()
            assertTrue("the request was sent", server.connected.await(10, TimeUnit.SECONDS))
            job.cancel()

            assertTrue("the request was cancelled", server.disconnected.await(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun cancellingAChatOperationThatWaitedForStorage_cancelsItsRequest() {
        store("A", "anon-A", "tokenA")
        UnansweringServer().use { server ->
            configure(baseURI = server.url)

            val job = DashX.summarizeInAppChatUnreadJob("identity", onSuccess = {}, onError = {})
            releaseStorage()
            assertTrue("the request was sent", server.connected.await(10, TimeUnit.SECONDS))
            job.cancel()

            assertTrue("the request was cancelled", server.disconnected.await(5, TimeUnit.SECONDS))
        }
    }
}
