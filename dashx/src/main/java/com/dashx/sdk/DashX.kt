package com.dashx.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import android.net.Uri
import android.os.Build
import android.os.UserManager
import android.provider.Settings
import androidx.core.content.pm.PackageInfoCompat
import com.apollographql.apollo.ApolloCall
import com.apollographql.apollo.ApolloClient
import com.apollographql.apollo.api.ApolloResponse
import com.apollographql.apollo.api.Optional
import com.apollographql.apollo.api.Query
import com.apollographql.apollo.api.Mutation
import com.apollographql.apollo.api.Operation
import com.apollographql.apollo.exception.ApolloNetworkException
import com.apollographql.apollo.network.http.DefaultHttpEngine
import com.dashx.android.graphql.generated.AssetQuery
import com.dashx.android.graphql.generated.FetchRecordQuery
import com.dashx.android.graphql.generated.FetchStoredPreferencesQuery
import com.dashx.android.graphql.generated.IdentifyAccountMutation
import com.dashx.android.graphql.generated.PrepareAssetMutation
import com.dashx.android.graphql.generated.SaveStoredPreferencesMutation
import com.dashx.android.graphql.generated.SearchRecordsQuery
import com.dashx.android.graphql.generated.SubscribeContactMutation
import com.dashx.android.graphql.generated.TrackEventMutation
import com.dashx.android.graphql.generated.TrackMessageMutation
import com.dashx.android.graphql.generated.UnsubscribeContactMutation
import com.dashx.android.graphql.generated.type.AssetUploadStatus
import com.dashx.android.graphql.generated.type.ContactKind
import com.dashx.android.graphql.generated.type.FetchRecordInput
import com.dashx.android.graphql.generated.type.FetchStoredPreferencesInput
import com.dashx.android.graphql.generated.type.IdentifyAccountInput
import com.dashx.android.graphql.generated.type.PrepareAssetInput
import com.dashx.android.graphql.generated.type.SaveStoredPreferencesInput
import com.dashx.android.graphql.generated.type.SearchRecordsInput
import com.dashx.android.graphql.generated.type.SubscribeContactInput
import com.dashx.android.utils.SystemContextMapper
import com.dashx.android.graphql.generated.type.TrackEventInput
import com.dashx.android.graphql.generated.type.TrackMessageInput
import com.dashx.android.graphql.generated.type.TrackMessageStatus
import com.dashx.android.graphql.generated.type.JSON
import com.dashx.android.graphql.generated.type.UnsubscribeContactInput
import com.dashx.android.data.PrepareAssetResponse
import com.dashx.android.utils.*
import com.dashx.android.realtime.ConnectionState
import com.dashx.android.realtime.ConnectionStateListener
import com.dashx.android.realtime.RealtimeRuntime
import com.dashx.android.push.Api36LiveNotificationHelper
import com.dashx.android.push.DashXLiveNotificationDismissPolicy
import com.dashx.android.push.DashXLiveNotificationHandler
import com.dashx.android.push.DashXLiveNotificationOptions
import com.dashx.android.push.LiveNotificationManager
import com.dashx.android.push.PushRuntimeState
import com.apollographql.apollo.api.http.HttpRequest
import com.apollographql.apollo.api.http.HttpResponse
import com.apollographql.apollo.network.http.HttpInterceptor
import com.apollographql.apollo.network.http.HttpInterceptorChain
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.atomic.AtomicReference
import com.google.android.gms.tasks.OnCompleteListener
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.*
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class DashX {
    companion object {
        private var baseURI: String? = null
        private var publicKey: String? = null
        private var targetEnvironment: String? = null

        /**
         * The one source of account state. Published atomically so no reader can pair a new uid
         * with an old token; consumers needing several values take ONE [account] get() and read
         * from it, never two property reads.
         */
        internal data class AccountSnapshot(
            val uid: String?,
            val anonymousUid: String?,
            val identityToken: String?,
            val sessionGeneration: Long,
            /** Bumped by every explicit token write (setIdentity): a provider load requested under
             * an older epoch is stale and must not overwrite the newer explicit token. */
            val tokenEpoch: Long = 0,
            /** Bumped by every configure() that starts a storage load and by every shutdown(): a
             * load started under an older value is stale and must not publish. */
            val configureGeneration: Long = 0L,
            /** Bumped by every explicit identity change, so the storage load can tell an identity
             * the host set while it was loading from one nobody touched. */
            val identityRevision: Long = 0L,
            /** Bumped when [reset] replaces the anonymous uid. */
            val anonymousUidRevision: Long = 0L,
            /** Where configure()'s load of the stored identity stands for this account. */
            val storage: StorageState = StorageState.RESOLVED,
            /** Bumped by a logout made while storage was loading. That logout leaves
             * [sessionGeneration] alone, as the stored account may be anonymous; when it turns out
             * to be signed in, work called before the logout is told apart by this. */
            val unresolvedLogoutRevision: Long = 0L
        ) {
            /** False from configure() until the stored identity has been loaded. */
            val storageResolved: Boolean get() = storage == StorageState.RESOLVED

            /** Whether the stored token may still be restored by the load in flight. */
            val storageTokenEligible: Boolean
                get() = storage == StorageState.LOADING_UNTOUCHED || storage == StorageState.LOADING_PENDING_TOKEN

            /** Whether the load restores the stored token when it belongs to the uid the host named. */
            val tokenPendingFromStorage: Boolean get() = storage == StorageState.LOADING_PENDING_TOKEN
        }

        internal enum class StorageState {
            /** The stored identity has been loaded, or the SDK is not configured. */
            RESOLVED,

            /** Loading, and the host has set no identity: the stored one is published, token included. */
            LOADING_UNTOUCHED,

            /** Loading, and the host named a uid without a token: the load restores the stored
             * token when it belongs to that uid, as configure() used to before it. */
            LOADING_PENDING_TOKEN,

            /** Loading, after a reset(), a logout, an explicit token or an identity switch: none
             * of them can be followed by the stored token coming back. */
            LOADING_OVERRIDDEN;

            /** As it stands once the stored token may no longer be restored. */
            fun overridden(): StorageState = if (this == RESOLVED) RESOLVED else LOADING_OVERRIDDEN
        }

        /** What the storage load read, for work that was started before it finished. */
        internal data class LoadedStorage(
            val uid: String?,
            val anonymousUid: String?,
            /** Whether a token was stored; the token itself is not kept past the load. */
            val hadIdentityToken: Boolean
        )

        /** One configure()'s storage load: [ready] completes once the stored identity is published. */
        internal class StorageSession(
            val configureGeneration: Long,
            val initIdentityRevision: Long,
            val initAnonymousUidRevision: Long,
            val ready: CompletableDeferred<LoadedStorage>,
            /** Completes once this configure()'s background EventQueue file attachment has finished. */
            val eventQueueAttached: CompletableDeferred<Unit> = CompletableDeferred(Unit)
        )

        private val COMPLETED_SESSION = StorageSession(
            configureGeneration = 0L,
            initIdentityRevision = 0L,
            initAnonymousUidRevision = 0L,
            ready = CompletableDeferred(LoadedStorage(null, null, hadIdentityToken = false))
        )

        internal val account = AtomicReference(AccountSnapshot(null, null, null, 0L))

        /**
         * Serializes every write to [account], [boundProvider] and [configured]. Held only for
         * in-memory work: no storage access, no host callback and no lease state change happens
         * under it, so a host that reacts to a callback by changing the identity cannot be
         * overwritten by the change that called it. Taken before a conversation session's lock,
         * never after.
         */
        private val identityLock = Any()

        /** Completed until configure() runs, so nothing waits for storage on an unconfigured SDK. */
        @Volatile private var storageSession: StorageSession = COMPLETED_SESSION

        /**
         * One lane for the encrypted preferences. Opening them goes through the Android Keystore,
         * which can stall for seconds, so the load, every identity save and the push subscription's
         * reads and writes queue here rather than on the caller's thread.
         */
        @OptIn(ExperimentalCoroutinesApi::class)
        internal val storageDispatcher = Dispatchers.IO.limitedParallelism(1)

        /** Never cancelled: a save queued before [shutdown] still lands before the next configure() loads. */
        internal val storageScope = CoroutineScope(SupervisorJob() + storageDispatcher)

        internal fun currentStorageSession(): StorageSession = storageSession

        internal fun isStorageReady(): Boolean = storageSession.ready.isCompleted

        internal suspend fun awaitStorageReady(): LoadedStorage = storageSession.ready.await()

        /**
         * The account this configure() found stored, once it has loaded; null before that and when
         * unconfigured. Notification events recorded before configure() are replayed for it,
         * whichever replay gets to them and whoever has signed in since.
         */
        @OptIn(ExperimentalCoroutinesApi::class)
        internal fun startupReplayIdentity(): Pair<String?, String?>? {
            val session = storageSession
            if (session === COMPLETED_SESSION || !session.ready.isCompleted || session.ready.isCancelled) return null
            val loaded = session.ready.getCompleted()
            return loaded.uid to loaded.anonymousUid
        }

        internal fun launchAfterStorageReady(
            session: StorageSession = storageSession,
            block: suspend (LoadedStorage) -> Unit
        ): Job = coroutineScope.launch {
            block(session.ready.await())
        }

        /**
         * Whether the signed-in user the load found stored is no longer the one [call] was made
         * for: the host has logged out since, even if the same user is back, or, for a call made
         * before the host set an identity, has signed in as someone else. With no user stored
         * there is nobody to have left; signing in from an anonymous account is not a change of owner.
         */
        internal fun storedUserLeft(
            session: StorageSession,
            call: AccountSnapshot,
            now: AccountSnapshot,
            storedUid: String?
        ): Boolean {
            if (storedUid == null) return false
            val loggedOut = now.unresolvedLogoutRevision != call.unresolvedLogoutRevision
            val replaced = call.identityRevision == session.initIdentityRevision &&
                now.identityRevision != session.initIdentityRevision &&
                now.uid != storedUid
            return loggedOut || replaced
        }

        /** What an operation is called under: the storage session, whether it had loaded, and the account. */
        internal data class CallContext(
            val session: StorageSession,
            val wasReady: Boolean,
            val snapshot: AccountSnapshot
        )

        /**
         * Taken in one step under [identityLock], which configure() and shutdown() replace the
         * session and its account under, so a call never pairs one session with another's account.
         * Not for callers that hold a conversation session's lock, which is taken after this one.
         */
        internal fun captureCall(): CallContext = synchronized(identityLock) {
            val session = storageSession
            CallContext(session, session.ready.isCompleted, account.get())
        }

        /**
         * The identity an operation was called under. One called while storage was loading, before
         * the host set an identity, belongs to the stored identity the load then found.
         */
        internal fun resolveCallIdentity(
            session: StorageSession,
            callSnapshot: AccountSnapshot,
            loaded: LoadedStorage
        ): Pair<String?, String?> {
            val uid = if (callSnapshot.identityRevision != session.initIdentityRevision) {
                callSnapshot.uid
            } else {
                loaded.uid
            }
            val anonymousUid = if (callSnapshot.anonymousUidRevision != session.initAnonymousUidRevision) {
                callSnapshot.anonymousUid
            } else {
                callSnapshot.anonymousUid ?: loaded.anonymousUid
            }
            return uid to anonymousUid
        }

        /** Identity token provider, bound to the uid it was registered for. */
        private data class BoundProvider(val uid: String, val provider: DashXTokenProvider)
        @Volatile private var boundProvider: BoundProvider? = null
        /** Single-flight guard for provider loads; completes with the token or null. */
        private val tokenLoadInFlight = AtomicReference<CompletableDeferred<String?>?>(null)

        /** Parent of managed conversation-session work; cancelled on identity switch/reset/shutdown.
         * Raw chat operations are NOT children — they run on the global scope with their callbacks
         * session-generation-gated instead (see `sessionBound` in ChatOperations), so a request
         * begun under one identity can never deliver its data under the next. */
        internal var chatSessionJob = SupervisorJob()
            private set

        // ---- realtime runtime (per configure(); detached, self-tearing-down on shutdown) ----
        private var realtimeBaseURI: String? = null
        @Volatile internal var realtimeRuntime: RealtimeRuntime? = null
            private set

        internal val pushRuntime = PushRuntimeState()

        private val mutableConnectionState = MutableStateFlow<ConnectionState>(ConnectionState.Idle)
        val connectionState: StateFlow<ConnectionState> get() = mutableConnectionState
        private val connectionStateListeners = CopyOnWriteArrayList<ConnectionStateListener>()

        fun addConnectionStateListener(listener: ConnectionStateListener) {
            connectionStateListeners.add(listener)
        }

        fun removeConnectionStateListener(listener: ConnectionStateListener) {
            connectionStateListeners.remove(listener)
        }

        private fun publishConnectionState(runtime: RealtimeRuntime, state: ConnectionState) {
            if (realtimeRuntime !== runtime) return // a detached runtime's late writes are ignored
            mutableConnectionState.value = state
            connectionStateListeners.forEach { l ->
                callbackScope.launch(callbackDispatcher) {
                    runCatching { l.onConnectionStateChanged(state) }
                }
            }
        }

        /** Lazily created: no chat subscribers → no runtime, no socket. */
        internal fun requireRealtimeRuntime(): RealtimeRuntime {
            realtimeRuntime?.let { return it }
            synchronized(this) {
                realtimeRuntime?.let { return it }
                lateinit var created: RealtimeRuntime
                created = RealtimeRuntime(
                    urlProvider = { realtimeUrl() },
                    onAnyFrame = { frame -> com.dashx.android.chat.ChatCoordinator.onGlobalFrame(frame) },
                    onAuthRejected = { onRealtimeAuthRejected() },
                    publishState = { state -> publishConnectionState(created, state) },
                    initialForeground = lifecycleForeground
                )
                realtimeRuntime = created
                return created
            }
        }

        private fun realtimeUrl(): String? {
            val key = publicKey ?: return null
            // Chat is owner-scoped: without an identity token the socket would connect anonymously
            // and the visitor's channels never deliver — so no identity means no connection.
            val snapshot = account.get()
            // Until the stored identity is loaded, a lease may still belong to a user the load is
            // about to replace; no socket connects before those leases are closed.
            if (!snapshot.storageResolved) return null
            val token = snapshot.identityToken ?: return null
            val base = realtimeBaseURI ?: DEFAULT_REALTIME_BASE_URI
            val params = mutableListOf("publicKey=" + Uri.encode(key))
            targetEnvironment?.let { params.add("targetEnvironment=" + Uri.encode(it)) }
            params.add("identityToken=" + Uri.encode(token))
            return base + "?" + params.joinToString("&")
        }

        private const val DEFAULT_REALTIME_BASE_URI = "wss://realtime.dashx.com"

        // ---- process lifecycle (registered once per configure, main-thread-bound) ----
        @Volatile private var lifecycleForeground = false
        private var lifecycleObserver: DefaultLifecycleObserver? = null

        private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

        private fun registerLifecycleObserver() {
            mainHandler.post {
                if (lifecycleObserver != null) return@post // idempotent across configure() calls
                val owner = ProcessLifecycleOwner.get()
                lifecycleForeground = owner.lifecycle.currentState
                    .isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
                pushRuntime.setForeground(lifecycleForeground)
                val observer = object : DefaultLifecycleObserver {
                    override fun onStart(owner: LifecycleOwner) {
                        lifecycleForeground = true
                        pushRuntime.setForeground(true)
                        realtimeRuntime?.onForeground()
                        com.dashx.android.chat.ChatCoordinator.onAppForegrounded()
                        applicationContext()?.let { LiveNotificationManager.onForeground(it) }
                    }
                    override fun onStop(owner: LifecycleOwner) {
                        lifecycleForeground = false
                        pushRuntime.setForeground(false)
                        realtimeRuntime?.onBackground()
                        applicationContext()?.let { LiveNotificationManager.onBackground(it) }
                    }
                }
                lifecycleObserver = observer
                owner.lifecycle.addObserver(observer)
            }
        }

        private fun unregisterLifecycleObserver() {
            mainHandler.post {
                lifecycleObserver?.let { ProcessLifecycleOwner.get().lifecycle.removeObserver(it) }
                lifecycleObserver = null
            }
        }

        @Volatile private var context: Context? = null

        // Not `context != null`: context is set mid-init() and never cleared on shutdown(). Flips
        // true only after init() finishes and false at shutdown() start, so isConfigured() can't
        // report a half-initialized or torn-down SDK as ready.
        @Volatile private var configured = false

        /**
         * [CoroutineDispatcher] on which [onSuccess] and [onError] callbacks are invoked.
         * Defaults to [Dispatchers.Main.immediate] so UI updates are safe from callbacks.
         * Set via [configure] or [setCallbackDispatcher].
         */
        @Volatile private var callbackDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate

        /**
         * Host-facing callback dispatch. Deliberately OUTSIDE [coroutineScope]: [shutdown] cancels
         * in-flight SDK work, but callbacks already promised at that point — terminated leases,
         * terminal states, connection-state listeners — must still deliver, not silently vanish
         * with the cancelled scope.
         */
        private val callbackScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        private val pollCounter = AtomicInteger(1)

        // Single-slot guard for [refreshSubscriptionDeviceInfo]. The version
        // marker only dedupes AFTER a backfill completes; this flag dedupes
        // backfills whose fetches resolve mid-flight.
        private val isSubscriptionDeviceInfoRefreshInFlight = AtomicBoolean(false)

        // Latched when the CAS above fails. The in-flight backfill consumes
        // this on release and re-runs — without it, an ad-id / consent change
        // landing mid-backfill is lost when the version marker is committed.
        private val subscriptionDeviceInfoRefreshPending = AtomicBoolean(false)

        // The unsubscribes in flight, by flight id, guarded by [subscribeStateLock].
        // [hasActiveUnsubscribe] is checked by [refreshSubscriptionDeviceInfo] so a
        // [getAdvertisingInfo] completion landing mid-[reset] can't resurrect the
        // contact under the rotated identity. Each unsubscribe releases only its
        // own id, so one that finds nothing to do can't clear the guard of an
        // earlier one still deleting the Firebase token, and a stale completion
        // from a cancelled-by-shutdown unsubscribe can't disturb a new session's.
        private val activeUnsubscribeFlights = HashSet<Int>()
        @Volatile private var hasActiveUnsubscribe = false

        // Tokens the backend subscribed for a subscribe that an unsubscribe had
        // already overtaken, so they were never recorded in the preferences.
        // Guarded by [subscribeStateLock]; the unsubscribe waiting on that
        // subscribe takes them from here.
        private val staleSubscribedTokens = LinkedHashSet<SubscribedToken>()

        // Push cleanups still running: the Firebase token deletion and, unless
        // [shutdown] cancels it, the backend unsubscribe after it. Guarded by
        // [subscribeStateLock]. Not cleared by [shutdown], which does not stop
        // those deletions either; [subscribe] waits for them before asking
        // Firebase for a token, so it is not dropped by the unsubscribe guard.
        private val pendingTokenDeletions = HashSet<CompletableDeferred<Unit>>()

        private val unsubscribeFlightId = AtomicInteger(0)

        // Bumped at [unsubscribe] / [shutdown] entry. Each subscribe captures
        // the value when it is called; a mismatch later means an unsubscribe
        // ran through since, and the subscribe is dropped or its cache markers
        // are NOT written — even if [hasActiveUnsubscribe] has already cleared.
        private val subscribeGeneration = AtomicInteger(0)

        // Tracks in-flight subscribe mutations (normal + backfill). On 0→1
        // [inFlightSubscribesIdle] gets a fresh deferred; on 1→0 it completes.
        // [unsubscribe] awaits this before sending its mutation so the backend
        // sees subscribe → unsubscribe in order. Reads/writes of the deferred
        // reference are guarded by [subscribeStateLock].
        private val inFlightSubscribeCount = AtomicInteger(0)
        @Volatile private var inFlightSubscribesIdle: CompletableDeferred<Unit>? = null
        private val subscribeStateLock = Any()
        private var coroutineJob = SupervisorJob()
        private var coroutineScope = CoroutineScope(Dispatchers.IO + coroutineJob)
        private val tag = DashX::class.java.simpleName
        private val json = Json { ignoreUnknownKeys = true }

        private val notificationListeners = CopyOnWriteArrayList<DashXNotificationListener>()

        fun registerNotificationListener(listener: DashXNotificationListener) {
            if (!notificationListeners.contains(listener)) {
                notificationListeners.add(listener)
            }
        }

        fun unregisterNotificationListener(listener: DashXNotificationListener) {
            notificationListeners.remove(listener)
        }

        internal fun dispatchNotificationReceived(payload: DashXPayload) {
            for (listener in notificationListeners) {
                // Host code runs on the FCM thread; one throwing listener must not kill the process.
                runCatching { listener.onNotificationReceived(payload) }
                    .onFailure { DashXLog.e(tag, "onNotificationReceived threw: ${it.message}") }
            }
        }

        internal fun dispatchNotificationClicked(
            payload: DashXPayload,
            action: NavigationAction?,
            actionIdentifier: String? = null
        ): Boolean {
            var suppressDefault = false
            for (listener in notificationListeners) {
                // Runs from NotificationReceiver; a listener that throws counts as not handling the
                // click, so the default handling still opens the notification.
                runCatching { listener.onNotificationClicked(payload, action, actionIdentifier) }
                    .onSuccess { if (it) suppressDefault = true }
                    .onFailure { DashXLog.e(tag, "onNotificationClicked threw: ${it.message}") }
            }
            return suppressDefault
        }

        internal fun dispatchNotificationDismissed(payload: DashXPayload) {
            for (listener in notificationListeners) {
                // Runs from a BroadcastReceiver, where a throw kills the process.
                runCatching { listener.onNotificationDismissed(payload) }
                    .onFailure { DashXLog.e(tag, "onNotificationDismissed threw: ${it.message}") }
            }
        }

        internal fun dispatchLiveNotificationDismissed(notificationKey: String, liveNotificationId: String?) {
            for (listener in notificationListeners) {
                runCatching { listener.onLiveNotificationDismissed(notificationKey, liveNotificationId) }
                    .onFailure { DashXLog.e(tag, "onLiveNotificationDismissed threw: ${it.message}") }
            }
        }

        /** Configurable timeout for image downloads in notifications (ms). */
        var imageDownloadTimeoutMs: Int = 5000

        internal val campaignSession = CampaignSession()

        /** Configurable interval between asset upload status polls (ms). */
        var pollIntervalMs: Long = 3000

        /** Maximum number of asset upload polls before giving up. */
        var maxPollRetries: Int = 10

        fun configure(
            context: Context,
            publicKey: String,
            baseURI: String? = null,
            targetEnvironment: String? = null,
            callbackDispatcher: CoroutineDispatcher? = null
        ) {
            init(context, publicKey, baseURI, targetEnvironment, callbackDispatcher)
        }

        /** Overrides the realtime WebSocket base URI (e.g. staging). Kept out of [configure] to
         * preserve its pre-1.4 JVM signature. */
        fun setRealtimeBaseUri(baseUri: String?) {
            realtimeBaseURI = baseUri
        }

        /**
         * Sets the dispatcher used for success/error callbacks. Useful for tests or when
         * you prefer callbacks on a specific thread (e.g. a single-thread executor).
         */
        fun setCallbackDispatcher(dispatcher: CoroutineDispatcher) {
            callbackDispatcher = dispatcher
        }

        private fun init(
            context: Context,
            publicKey: String,
            baseURI: String? = null,
            targetEnvironment: String? = null,
            callbackDispatcher: CoroutineDispatcher? = null
        ) {
            val appContext = context.applicationContext ?: context
            if (!isUserUnlocked(appContext)) {
                DashXLog.e(tag, "configure() called before the first unlock; deferred until the device is unlocked")
                deferConfigureUntilUnlocked(appContext) {
                    init(appContext, publicKey, baseURI, targetEnvironment, callbackDispatcher)
                }
                return
            }
            // This call, not the unlock broadcast, may be the first to run after the unlock.
            takeDeferredConfigure()
            this.baseURI = baseURI
            this.publicKey = publicKey
            this.targetEnvironment = targetEnvironment
            this.context = appContext
            callbackDispatcher?.let { this.callbackDispatcher = it }

            // A small plain file, not the Keystore-backed one, so it stays on this thread and every
            // campaign call keeps its order.
            // Unavailable before the first unlock in a direct-boot-aware host: the campaign then
            // lives in memory until the next configure().
            runCatching { campaignSession.attach(CampaignSession.preferences(appContext)) }
                .onFailure { DashXLog.e(tag, "Failed to attach the campaign session: ${it.message}") }
            SystemContext.setContext(appContext)
            createGraphqlClient()
            installEventQueueReplay()

            val alreadyConfigured: Boolean
            val alreadyResolved: Boolean
            val session: StorageSession
            synchronized(identityLock) {
                val current = account.get()
                alreadyConfigured = configured
                alreadyResolved = storageSession.ready.isCompleted
                if (!alreadyConfigured) {
                    // Held back until the queue's file is attached, so an event queued meanwhile
                    // is sent after the saved ones, not before them.
                    EventQueue.shared().deferFlushUntilConfigured()
                    // While configure() was held back for the unlock the account was already
                    // loading, so an identity the host set, a logout or a reset() made meanwhile
                    // followed the rules of a load in flight. This load carries on from there,
                    // measured from the account as it stood when it was held back, and what
                    // could not be saved then is saved now.
                    // Taken here, under the lock the session is created under, by whichever
                    // configure() creates it: the unlock broadcast's or one the host calls.
                    val heldBack = heldBackAt?.takeIf { !current.storageResolved }
                    heldBackAt = null
                    val changedWhileHeldBack = heldBack != null &&
                        (current.identityRevision != heldBack.identityRevision ||
                            current.anonymousUidRevision != heldBack.anonymousUidRevision)
                    val startSnapshot = current.copy(
                        configureGeneration = current.configureGeneration + 1,
                        storage = if (heldBack != null) current.storage else StorageState.LOADING_UNTOUCHED
                    )
                    account.set(startSnapshot)
                    val newSession = StorageSession(
                        configureGeneration = startSnapshot.configureGeneration,
                        initIdentityRevision = (heldBack ?: startSnapshot).identityRevision,
                        initAnonymousUidRevision = (heldBack ?: startSnapshot).anonymousUidRevision,
                        ready = CompletableDeferred(),
                        eventQueueAttached = CompletableDeferred()
                    )
                    storageSession = newSession
                    session = newSession
                    // Queued under the lock, which every identity change takes before it queues
                    // its save: no save can reach the storage lane ahead of this load.
                    val sessionScope = coroutineScope
                    storageScope.launch { loadFromStorage(appContext, startSnapshot, newSession, sessionScope) }
                    if (changedWhileHeldBack) saveToStorage(startSnapshot)
                    // Set here, not after the load: a push or a notification tap arriving while
                    // the Keystore is slow must find a configured SDK. And set last: whoever
                    // sees the SDK configured also sees the session it has to wait on.
                    configured = true
                } else {
                    session = storageSession
                }
            }

            if (!alreadyConfigured) {
                // The queue's own plain file needs no Keystore: attached once here, independently
                // of the storage load, so events queued while Keystore stalls are saved right away.
                attachEventQueue(appContext, session)
            }

            registerLifecycleObserver()

            if (alreadyConfigured) {
                // A repeated configure() keeps the load it already has: starting another would drop
                // what the host set meanwhile, and waking realtime would bounce a live socket.
                // While that load is still running there is nothing to do: it flushes as it ends.
                if (alreadyResolved) {
                    coroutineScope.launch {
                        val loaded = session.ready.await()
                        session.eventQueueAttached.await()
                        getAdvertisingInfo(appContext)
                        runCatching { EventQueue.shared().configure(appContext) }
                            .onFailure { DashXLog.e(tag, "Failed to configure event queue: ${it.message}") }
                        EventQueue.shared().flush()
                        flushPendingNotifications(appContext, loaded)
                    }
                }
            }
        }

        /** What the load read; when storage could not be read, the account the load began with. */
        private class StoredIdentity(
            /** Null when storage could not be read. */
            val prefs: SharedPreferences?,
            val uid: String?,
            val anonymousUid: String?,
            val token: String?
        )

        private fun readStoredIdentity(
            appContext: Context,
            startSnapshot: AccountSnapshot,
            sessionScope: CoroutineScope
        ): StoredIdentity =
            try {
                // Before the Keystore, so a logout made while it stalls finds the marker's file open.
                val earlierLogout = runCatching { LogoutMarker.readEarlier(appContext) }
                    .onFailure { DashXLog.e(tag, "Failed to read the logout marker: ${it.message}") }
                    .getOrNull()
                val prefs = getDashXSharedPreferences(appContext)
                val openedEncrypted = dashXSharedPreferencesOpenedPrimaryStore
                // Each on its own: a failure here must not keep the identity or the event queue from starting.
                runCatching { hydrateAdvertisingInfoCache(prefs) }
                    .onFailure { DashXLog.e(tag, "Failed to hydrate advertising cache: ${it.message}") }
                runCatching {
                    PermissionUtils.migratePermissionFlagsFrom(
                        appContext,
                        prefs,
                        canMarkMigrated = dashXSharedPreferencesOpenedPrimaryStore
                    )
                }.onFailure { DashXLog.e(tag, "Failed to migrate permission flags: ${it.message}") }

                // An unreadable value counts as missing: an unreadable uid leaves the user anonymous until
                // the next identify, rather than failing configure() on every launch.
                // A logout an earlier process marked stands, whether or not it reached this file.
                val storedUid = if (earlierLogout == null) prefs.getStringOrNull(SHARED_PREFERENCES_KEY_ACCOUNT_UID) else null
                val storedAnon = earlierLogout?.anonymousUid
                    ?: prefs.getStringOrNull(SHARED_PREFERENCES_KEY_ACCOUNT_ANONYMOUS_UID)
                val storedToken = if (earlierLogout == null) prefs.getStringOrNull(SHARED_PREFERENCES_KEY_IDENTITY_TOKEN) else null
                if (earlierLogout != null) {
                    runCatching { saveEarlierLogout(appContext, prefs, earlierLogout, storedAnon, openedEncrypted) }
                        .onFailure { DashXLog.e(tag, "Failed to save the earlier logout: ${it.message}") }
                        .getOrNull()
                        ?.let { resumePushCleanup(it, sessionScope) }
                }
                StoredIdentity(prefs, storedUid, storedAnon, storedToken)
            } catch (t: Throwable) {
                DashXLog.e(tag, "Failed to load persisted state: ${t.message}")
                // Storage could not be read: the SDK still runs. Work called before the host set an
                // identity belongs to the account the load began with, not to one the host has
                // signed in or reset to since, and a provider registered meanwhile is still asked.
                StoredIdentity(null, startSnapshot.uid, startSnapshot.anonymousUid, startSnapshot.identityToken)
            }

        /**
         * Whether credential-protected storage is available. It is not before the first unlock,
         * when a direct-boot-aware component, such as Firebase's for a push, has started the
         * process: every preference file the SDK keeps is out of reach until then.
         */
        internal var isUserUnlocked: (Context) -> Boolean = { ctx ->
            runCatching { ctx.getSystemService(UserManager::class.java)?.isUserUnlocked }.getOrNull() ?: true
        }

        private val unlockLock = Any()
        private var configureAfterUnlock: (() -> Unit)? = null
        private var unlockReceiver: BroadcastReceiver? = null
        private var unlockReceiverContext: Context? = null

        /**
         * The account when configure() was first held back for the unlock; an identity set since
         * then is kept. Guarded by [identityLock], and consumed by the configure() that creates
         * the storage session.
         */
        private var heldBackAt: AccountSnapshot? = null

        /**
         * Holds configure() back until the first unlock. Configured now, the SDK would load an empty
         * identity and keep it for the life of the process, leaving a signed-in user anonymous
         * after the unlock. Until then the SDK is unconfigured, as before configure().
         */
        private fun deferConfigureUntilUnlocked(appContext: Context, configure: () -> Unit) {
            synchronized(identityLock) {
                if (heldBackAt == null) {
                    // Loading from here on, though nothing can be read yet: an identity change made
                    // before the unlock is then judged against what is stored, not against the
                    // empty account in memory.
                    val current = account.get()
                    heldBackAt =
                        if (!current.storageResolved) current
                        else current.copy(storage = StorageState.LOADING_UNTOUCHED).also { account.set(it) }
                }
            }
            synchronized(unlockLock) {
                configureAfterUnlock = configure
                if (unlockReceiver == null) {
                    val receiver = object : BroadcastReceiver() {
                        override fun onReceive(context: Context?, intent: Intent?) = resumeDeferredConfigure()
                    }
                    runCatching {
                        val filter = IntentFilter(Intent.ACTION_USER_UNLOCKED)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                        } else {
                            appContext.registerReceiver(receiver, filter)
                        }
                        unlockReceiver = receiver
                        unlockReceiverContext = appContext
                    }.onFailure { DashXLog.e(tag, "Failed to wait for the unlock: ${it.message}") }
                }
            }
            // Unlocked between the check and the registration: the broadcast has gone by.
            if (isUserUnlocked(appContext)) resumeDeferredConfigure()
        }

        /** Takes the configure() held back, and stops waiting for the unlock. */
        private fun takeDeferredConfigure(): (() -> Unit)? = synchronized(unlockLock) {
            unlockReceiver?.let { receiver ->
                runCatching { unlockReceiverContext?.unregisterReceiver(receiver) }
            }
            unlockReceiver = null
            unlockReceiverContext = null
            configureAfterUnlock.also { configureAfterUnlock = null }
        }

        internal fun resumeDeferredConfigure() {
            val configure = takeDeferredConfigure() ?: return
            try {
                configure()
            } catch (t: Throwable) {
                DashXLog.e(tag, "Failed to configure after the unlock: ${t.message ?: t::class.java.simpleName}")
            }
        }

        /**
         * Loads the stored identity on the storage lane and publishes it, unless the host set one
         * while it was loading. Operations called meanwhile wait on [StorageSession.ready].
         */
        private fun loadFromStorage(
            appContext: Context,
            startSnapshot: AccountSnapshot,
            session: StorageSession,
            /** The scope of the configure() this load belongs to, which its shutdown() cancels. */
            sessionScope: CoroutineScope
        ) {
            val stored = readStoredIdentity(appContext, startSnapshot, sessionScope)
            val storedUid = stored.uid
            val storedToken = stored.token
            // Decided before the merge, so an event tracked before a reset() during the load
            // keeps the anonymous uid it was tracked under, not the one reset() rotated to.
            val initialAnonymousUid = stored.anonymousUid?.takeIf { it.isNotEmpty() }
                ?: startSnapshot.anonymousUid?.takeIf { it.isNotEmpty() }
                ?: generateAccountAnonymousUid()
            val loaded = LoadedStorage(
                uid = storedUid,
                anonymousUid = initialAnonymousUid,
                hadIdentityToken = storedToken != null
            )
            var publishedForThisSession = false
            var shouldWakeRealtime = false
            var restoredTokenForDeferredProvider = false
            var deferredProviderTarget: TokenLoadTarget? = null
            try {
                var needPersistInitialAnon = false
                var pendingTerminations: List<() -> Unit> = emptyList()

                synchronized(identityLock) {
                    val current = account.get()
                    if (current.configureGeneration != session.configureGeneration) return@synchronized
                    val keepIdentity = current.identityRevision != session.initIdentityRevision
                    val keepAnon = current.anonymousUidRevision != session.initAnonymousUidRevision

                    val restoredSameUserToken =
                        keepIdentity &&
                            current.tokenPendingFromStorage &&
                            current.uid != null &&
                            current.uid == storedUid &&
                            current.identityToken == null &&
                            storedToken != null

                    val nextUid = if (keepIdentity) current.uid else storedUid
                    val nextToken = when {
                        restoredSameUserToken -> storedToken
                        keepIdentity -> current.identityToken
                        else -> storedToken
                    }
                    val nextAnon = if (keepAnon) {
                        current.anonymousUid
                    } else {
                        if (stored.anonymousUid.isNullOrEmpty()) needPersistInitialAnon = true
                        initialAnonymousUid
                    }
                    // A provider registered during this load waited for the stored token. One kept
                    // from before a shutdown() was never asked either when that load was cut short.
                    val deferredProviderCheck =
                        nextToken == null &&
                            (!keepIdentity || (current.tokenPendingFromStorage && !restoredSameUserToken))

                    // Before the account is published as resolved, so realtimeUrl() cannot hand out
                    // the new user's URL while a lease opened for the stored user is still
                    // subscribed. A lease opened from here on already sees the changed identity.
                    if (storedUserLeft(session, startSnapshot, current, storedUid)) {
                        pendingTerminations = com.dashx.android.chat.ChatCoordinator.detachUnresolvedLeases()
                        // A sign-out during the load skipped the teardown, which could not yet tell
                        // whether a user was signed in: their Live Notifications are still in the tray.
                        // Only reset() moves the anonymous uid, and it removed them itself; sweeping
                        // again could take a card the next user has started since.
                        if (current.anonymousUidRevision == startSnapshot.anonymousUidRevision) {
                            pendingTerminations = pendingTerminations +
                                { applicationContext()?.let { LiveNotificationManager.endAll(it) } }
                        }
                    }

                    val updated = current.copy(
                        uid = nextUid,
                        anonymousUid = nextAnon,
                        identityToken = nextToken,
                        storage = StorageState.RESOLVED
                    )
                    account.set(updated)
                    publishedForThisSession = true
                    shouldWakeRealtime = updated.identityToken != null

                    val providerAtResolve = boundProvider
                    val providerOwnsAccount = providerAtResolve != null && providerAtResolve.uid == updated.uid
                    if (deferredProviderCheck && updated.identityToken == null && providerOwnsAccount) {
                        deferredProviderTarget = TokenLoadTarget(
                            providerAtResolve!!,
                            updated.sessionGeneration,
                            updated.tokenEpoch
                        )
                    }
                    restoredTokenForDeferredProvider = restoredSameUserToken && providerOwnsAccount
                }

                pendingTerminations.forEach { it() }

                if (publishedForThisSession) {
                    val prefs = stored.prefs
                    if (needPersistInitialAnon && prefs != null) {
                        runCatching {
                            if (prefs.getStringOrNull(SHARED_PREFERENCES_KEY_ACCOUNT_ANONYMOUS_UID).isNullOrEmpty()) {
                                prefs.edit()
                                    .putString(SHARED_PREFERENCES_KEY_ACCOUNT_ANONYMOUS_UID, initialAnonymousUid)
                                    .apply()
                            }
                        }.onFailure { DashXLog.e(tag, "Failed to save the anonymous uid: ${it.message}") }
                    }

                    if (account.get().configureGeneration == session.configureGeneration) {
                        runCatching { SystemContext.detectLibraryInfo() }
                            .onFailure { DashXLog.e(tag, "Failed to detect library info: ${it.message}") }
                    }
                }
            } catch (t: Throwable) {
                DashXLog.e(tag, "Failed to publish the stored identity: ${t.message}")
                // Whatever failed, the account does not stay unresolved: realtime and the chat
                // leases wait on it.
                synchronized(identityLock) {
                    val current = account.get()
                    if (current.configureGeneration == session.configureGeneration) {
                        if (!current.storageResolved) {
                            account.set(
                                current.copy(
                                    anonymousUid = current.anonymousUid?.takeIf { it.isNotEmpty() } ?: initialAnonymousUid,
                                    storage = StorageState.RESOLVED
                                )
                            )
                        }
                        publishedForThisSession = true
                        shouldWakeRealtime = account.get().identityToken != null
                    }
                }
            } finally {
                session.ready.complete(loaded)
            }

            if (!publishedForThisSession || account.get().configureGeneration != session.configureGeneration) {
                return
            }

            val deferred = deferredProviderTarget
            if (deferred != null) {
                val now = account.get()
                if (now.configureGeneration == session.configureGeneration &&
                    tokenLoadStillWanted(deferred, forceRefresh = false)
                ) {
                    publishDirectIf(ConnectionState.Connecting) { tokenLoadStillWanted(deferred, forceRefresh = false) }
                    startOrJoinTokenLoad(forceRefresh = false, target = deferred)
                }
            } else if (shouldWakeRealtime) {
                realtimeRuntime?.onIdentityChanged() ?: run {
                    com.dashx.android.chat.ChatCoordinator.onIdentityAvailable()
                    // The provider published Connecting when it was registered; its token came from storage instead.
                    if (restoredTokenForDeferredProvider) {
                        publishDirectIf(ConnectionState.Idle) {
                            val now = account.get()
                            now.storageResolved && now.identityToken != null && realtimeRuntime == null
                        }
                    }
                }
            }

            // On the SDK's scope, which shutdown() cancels, and off the storage lane.
            coroutineScope.launch {
                if (account.get().configureGeneration != session.configureGeneration) return@launch
                getAdvertisingInfo(appContext)
                // Recorded before configure(), so for the stored account, whoever has signed in since.
                flushPendingNotifications(appContext, loaded)
                session.eventQueueAttached.await()
                EventQueue.shared().flush()
            }
        }

        /**
         * A replayed event keeps the identity it was queued with, a null account uid included: an event
         * tracked signed out must not be credited to whoever signs in before it is sent. Only an event
         * queued before identities were stored, with neither id, takes the current identity.
         */
        internal fun replayIdentity(
            queuedUid: String?,
            queuedAnonymousUid: String?,
            current: AccountSnapshot
        ): Pair<String?, String?> =
            if (queuedUid == null && queuedAnonymousUid == null) current.uid to current.anonymousUid
            else queuedUid to queuedAnonymousUid

        /**
         * Installs the SDK's replay of queued events. In memory only, so configure() does it before
         * it returns: a host that then sets or clears [EventQueue.trackFunction] has the last word.
         */
        private fun installEventQueueReplay() {
            EventQueue.shared().setTrackFunctions { event, dataJson, queuedUid, queuedAnonymousUid, enqueuedAt, campaign ->
                try {
                    awaitStorageReady()
                    val snapshot = account.get()
                    val jsonData = dataJson?.let {
                        Json.parseToJsonElement(it).jsonObject
                    }
                    // A replayed event keeps the campaign it was tracked with.
                    val systemContext = SystemContextMapper.toSystemContextInputWithCampaign(
                        SystemContext.getInstance().fetchSystemContext(),
                        campaign
                    )
                    val (accountUid, accountAnonymousUid) = replayIdentity(queuedUid, queuedAnonymousUid, snapshot)
                    val mutation = TrackEventMutation(
                        input = TrackEventInput(
                            event = event,
                            accountUid = accountUid?.let { Optional.Present(it) } ?: Optional.Absent,
                            accountAnonymousUid = accountAnonymousUid?.let { Optional.Present(it) } ?: Optional.Absent,
                            data = jsonData?.let { Optional.Present(it) } ?: Optional.Absent,
                            timestamp = Optional.Present(trackTimestamp(enqueuedAt)),
                            systemContext = Optional.Present(systemContext)
                        )
                    )
                    val response = apolloClient.mutation(mutation).execute()
                    response.errors.isNullOrEmpty() && response.exception == null
                } catch (t: Throwable) {
                    // A shutdown() is not a failed attempt: it must not cost the event a retry.
                    if (t is CancellationException) throw t
                    false
                }
            }
        }

        /** Attaches the queue's plain file once per configure(), off the caller's thread. */
        private fun attachEventQueue(context: Context, session: StorageSession) {
            val job = coroutineScope.launch {
                try {
                    EventQueue.shared().configure(context)
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    DashXLog.e(tag, "Failed to configure event queue: ${t.message}")
                }
            }
            // On every completion, a cancellation before the coroutine started included.
            job.invokeOnCompletion { session.eventQueueAttached.complete(Unit) }
        }

        /**
         * Saves [snapshot] on the storage lane, so the caller never waits for the Keystore. Called
         * under [identityLock], right after [snapshot] is published, as configure() queues its load
         * under that lock too: submission under [identityLock] onto the single-lane [storageDispatcher]
         * runs every save in the exact order of the changes, after this configure()'s load and before
         * the load of any configure() after a shutdown(). It runs no host code under the lock, and
         * no I/O but a logout's marker, in a plain file.
         */
        private fun saveToStorage(snapshot: AccountSnapshot, clearSubscription: Boolean = false) {
            val ctx = context ?: run {
                DashXLog.e(tag, "saveToStorage: context is null, configure() must be called first")
                return
            }
            val markedAt = if (snapshot.uid == null && snapshot.identityToken == null) {
                LogoutMarker.mark(ctx, snapshot.anonymousUid, clearSubscription)
            } else {
                LogoutMarker.generation()
            }
            storageScope.launch {
                try {
                    val prefs = getDashXSharedPreferences(ctx)
                    val anonymousUid = snapshot.anonymousUid
                        ?: prefs.getStringOrNull(SHARED_PREFERENCES_KEY_ACCOUNT_ANONYMOUS_UID)
                        ?: account.get().anonymousUid
                    // A uid named without a token while storage was loading keeps the token stored for it.
                    val identityToken = if (snapshot.tokenPendingFromStorage) {
                        val storedUid = prefs.getStringOrNull(SHARED_PREFERENCES_KEY_ACCOUNT_UID)
                        if (snapshot.uid != null && storedUid == snapshot.uid) {
                            prefs.getStringOrNull(SHARED_PREFERENCES_KEY_IDENTITY_TOKEN)
                        } else {
                            null
                        }
                    } else {
                        snapshot.identityToken
                    }
                    val edit = prefs.edit().apply {
                        putString(SHARED_PREFERENCES_KEY_ACCOUNT_UID, snapshot.uid)
                        putString(SHARED_PREFERENCES_KEY_ACCOUNT_ANONYMOUS_UID, anonymousUid)
                        putString(SHARED_PREFERENCES_KEY_IDENTITY_TOKEN, identityToken)
                    }
                    // While a logout is marked, it is settled only once a save made after it is on disk.
                    if (!LogoutMarker.isOnDisk()) {
                        edit.apply()
                    } else if (edit.commit()) {
                        LogoutMarker.settle(ctx, markedAt, dashXSharedPreferencesOpenedPrimaryStore, snapshot.uid != null)
                    }
                } catch (t: Throwable) {
                    DashXLog.e(tag, "saveToStorage failed: ${t.message}")
                }
            }
        }

        /**
         * Writes an earlier process's logout to the store that is open, then settles the marker for
         * it. After a reset() the recorded push subscription goes too: left in place, the next
         * account's subscribe() would find its token already recorded and send nothing. Returns
         * that subscription, for [resumePushCleanup], once it is cleared on disk.
         */
        private fun saveEarlierLogout(
            ctx: Context,
            prefs: SharedPreferences,
            logout: LogoutMarker.Earlier,
            anonymousUid: String?,
            encrypted: Boolean
        ): SubscribedToken? {
            val subscription = if (!logout.clearSubscription) null else {
                prefs.getStringOrNull(SHARED_PREFERENCES_KEY_DEVICE_TOKEN)?.let {
                    SubscribedToken(
                        it,
                        // The account it was subscribed for, which a switch made without a
                        // subscribe() leaves behind; not recorded by versions before this one.
                        prefs.subscribedAccountUid(orElse = prefs.getStringOrNull(SHARED_PREFERENCES_KEY_ACCOUNT_UID)),
                        prefs.getStringOrNull(SHARED_PREFERENCES_KEY_ACCOUNT_ANONYMOUS_UID)
                    )
                }
            }
            val committed = prefs.edit().apply {
                remove(SHARED_PREFERENCES_KEY_ACCOUNT_UID)
                remove(SHARED_PREFERENCES_KEY_IDENTITY_TOKEN)
                anonymousUid?.let { putString(SHARED_PREFERENCES_KEY_ACCOUNT_ANONYMOUS_UID, it) }
                if (logout.clearSubscription) removeRecordedSubscription()
            }.commit()
            if (!committed) return null
            LogoutMarker.settle(ctx, savedAt = 0L, encrypted = encrypted, signedIn = false)
            return subscription
        }

        /**
         * The account uid the saved token was subscribed for, null for an anonymous account, which
         * is recorded as an empty value; [orElse] when none is recorded, as by earlier versions.
         */
        private fun SharedPreferences.subscribedAccountUid(orElse: String?): String? {
            val recorded = getStringOrNull(SHARED_PREFERENCES_KEY_SUBSCRIBED_ACCOUNT_UID) ?: return orElse
            return recorded.ifEmpty { null }
        }

        private fun SharedPreferences.Editor.removeRecordedSubscription() {
            remove(SHARED_PREFERENCES_KEY_DEVICE_TOKEN)
            remove(SHARED_PREFERENCES_KEY_SUBSCRIBED_ACCOUNT_UID)
            remove(SHARED_PREFERENCES_KEY_SUBSCRIBED_LIBRARY_VERSION)
            remove(SHARED_PREFERENCES_KEY_SUBSCRIBED_AD_INFO_VERSION)
        }

        /**
         * Finishes, best effort, the unsubscribe an earlier process's reset() did not get to:
         * deletes the Firebase token and unsubscribes the old one for the account it was subscribed
         * for, so a device left logged out stops receiving that account's notifications. A
         * subscribe() without a token waits for it, as it waits for an unsubscribe in this process.
         */
        private fun resumePushCleanup(subscription: SubscribedToken, sessionScope: CoroutineScope) {
            if (!isFirebaseAvailable()) return
            val done = CompletableDeferred<Unit>()
            synchronized(subscribeStateLock) { pendingTokenDeletions.add(done) }
            val firebaseDeletion = startFirebaseTokenDeletion()
            // As an unsubscribe in this process: the deletion outlives a shutdown(), the backend
            // request is cancelled by it.
            storageScope.launch(Dispatchers.IO) {
                try {
                    firebaseDeletion.await()?.let {
                        DashXLog.e(tag, "FirebaseMessaging.getInstance().deleteToken() failed: $it")
                    }
                    if (!sessionScope.isActive) return@launch
                    sessionScope.launch(Dispatchers.IO) {
                        try {
                            pushSubscriptionCalls.unsubscribe(
                                UnsubscribeContactMutation(
                                    input = UnsubscribeContactInput(
                                        accountUid = subscription.accountUid?.let { Optional.Present(it) } ?: Optional.Absent,
                                        accountAnonymousUid = subscription.accountAnonymousUid
                                            ?.let { Optional.Present(it) } ?: Optional.Absent,
                                        value = subscription.token
                                    )
                                )
                            )
                        } catch (t: Throwable) {
                            if (t is CancellationException) throw t
                            DashXLog.e(tag, "Failed to finish an earlier unsubscribe: ${t.message ?: t::class.java.simpleName}")
                        }
                    }.join()
                } finally {
                    finishPendingTokenDeletion(done)
                }
            }
        }

        /** Built once per init(); the HTTP interceptor reads the identity token per request. */
        @Volatile private var apolloClient = createApolloClient()

        private fun createGraphqlClient() {
            apolloClient = createApolloClient()
        }

        private fun createApolloClient(): ApolloClient {
            return ApolloClient.Builder()
                .serverUrl(baseURI ?: "https://api.dashx.com/graphql")
                // Explicit timeouts (15s connect + 30s read, sequential) bound
                // [unsubscribe]'s wait on in-flight subscribes to a known worst-case wall
                // clock on flaky networks. Apollo's defaults aren't documented.
                .httpEngine(DefaultHttpEngine(15_000L, 30_000L))
                .addCustomScalarAdapter(JSON.type, JsonObjectScalarAdapter)
                // Read per request: the client is never rebuilt on identity change.
                .addHttpInterceptor(object : HttpInterceptor {
                    override suspend fun intercept(
                        request: HttpRequest,
                        chain: HttpInterceptorChain
                    ): HttpResponse {
                        // AuthRetryInterceptor has already waited; this keeps the token read behind the load on its own.
                        awaitStorageReady()
                        return chain.proceed(authorize(request, account.get()))
                    }
                })
                .addInterceptor(AuthRetryInterceptor())
                .apply {
                    publicKey?.let { addHttpHeader("X-Public-Key", it) }
                    targetEnvironment?.let { addHttpHeader("X-Target-Environment", it) }
                }
                .build()
        }

        /** Carries, from a call to the HTTP interceptor, the identity session a request was made under. Never sent. */
        internal const val SESSION_GENERATION_HEADER = "X-DashX-Session-Generation"

        /**
         * Adds the identity token to [request], from the one [snapshot] it is also checked against:
         * a request bound to an identity session is refused once that session has ended, as the token
         * held now is the next user's. Runs on every attempt, a retry included.
         */
        internal fun authorize(request: HttpRequest, snapshot: AccountSnapshot): HttpRequest {
            val boundTo = request.headers.firstOrNull { it.name == SESSION_GENERATION_HEADER }
            if (boundTo != null && boundTo.value.toLongOrNull() != snapshot.sessionGeneration) {
                throw ApolloNetworkException("The identity session this request was made under has ended")
            }
            val token = snapshot.identityToken
            if (boundTo == null && token == null) return request
            return request.newBuilder()
                .headers(request.headers.filterNot { it.name == SESSION_GENERATION_HEADER })
                .apply { if (token != null) addHeader("X-Identity-Token", token) }
                .build()
        }

        private fun <D : Operation.Data> ApolloCall<D>.boundToSession(generation: Long?): ApolloCall<D> =
            if (generation == null) this else addHttpHeader(SESSION_GENERATION_HEADER, generation.toString())

        /** Host callbacks run on the callback dispatcher under a scope with no handler; a throw must not kill the process. */
        private inline fun hostCallback(block: () -> Unit) {
            try {
                block()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                DashXLog.e(tag, "Host callback threw: ${t.message ?: t::class.java.simpleName}")
            }
        }

        private fun hasApolloErrors(
            errors: List<*>?,
            exception: Throwable?,
            onError: ((DashXError) -> Unit)? = null
        ): Boolean {
            exception?.let {
                val error = DashXError.GraphQLError(it.message ?: "")
                DashXLog.e(tag, it.message ?: "")
                onError?.invoke(error)
                return true
            }
            if (!errors.isNullOrEmpty()) {
                val errorsString = errors.toString()
                if (errorsString.isNotEmpty()) {
                    // One code for the whole response, or none: callers branch on it (a rejected
                    // chat cursor is UNPROCESSABLE_ENTITY; UNAUTHORIZED is a token problem).
                    val code = errors
                        .mapNotNull { (it as? com.apollographql.apollo.api.Error)?.extensions?.get("code") as? String }
                        .distinct()
                        .singleOrNull()
                    val error = DashXError.GraphQLError(errorsString, code)
                    DashXLog.e(tag, errorsString)
                    onError?.invoke(error)
                }
                return true
            }
            return false
        }

        internal fun <D : Mutation.Data> executeMutation(
            mutation: Mutation<D>,
            onError: ((DashXError) -> Unit)? = null,
            /** The identity session the request must still be in when it is sent; see [authorize]. */
            expectedSessionGeneration: Long? = null,
            onSuccess: (ApolloResponse<D>) -> Unit
        ): Job =
            coroutineScope.launch {
                val response: ApolloResponse<D>
                try {
                    response = apolloClient.mutation(mutation).boundToSession(expectedSessionGeneration).execute()
                } catch (t: Throwable) {
                    // Mapped to NetworkError, cancellation would be lost on the cancelled job.
                    if (t is CancellationException) throw t
                    // Non-cancellation failures surface as onError. Under
                    // shutdown's cancellation, withContext propagates
                    // CancellationException out and the documented "no
                    // callbacks after cancel" contract holds.
                    val errorMsg = "Mutation execute failed: ${t.message ?: t::class.java.simpleName}"
                    DashXLog.e(tag, errorMsg)
                    withContext(callbackDispatcher) {
                        hostCallback { onError?.invoke(DashXError.NetworkError(errorMsg)) }
                    }
                    return@launch
                }
                withContext(callbackDispatcher) {
                    hostCallback {
                        if (!hasApolloErrors(response.errors, response.exception, onError)) {
                            onSuccess(response)
                        }
                    }
                }
            }

        internal fun <D : Query.Data> executeQuery(
            query: Query<D>,
            onError: ((DashXError) -> Unit)? = null,
            /** The identity session the request must still be in when it is sent; see [authorize]. */
            expectedSessionGeneration: Long? = null,
            onSuccess: (ApolloResponse<D>) -> Unit
        ): Job =
            coroutineScope.launch {
                val response: ApolloResponse<D>
                try {
                    response = apolloClient.query(query).boundToSession(expectedSessionGeneration).execute()
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    // See [executeMutation]'s catch.
                    val errorMsg = "Query execute failed: ${t.message ?: t::class.java.simpleName}"
                    DashXLog.e(tag, errorMsg)
                    withContext(callbackDispatcher) {
                        hostCallback { onError?.invoke(DashXError.NetworkError(errorMsg)) }
                    }
                    return@launch
                }
                withContext(callbackDispatcher) {
                    hostCallback {
                        if (!hasApolloErrors(response.errors, response.exception, onError)) {
                            onSuccess(response)
                        }
                    }
                }
            }

        /**
         * Bridges an internal Job-returning operation to a suspend caller with a single guard over
         * every completion path: success, error, caller cancellation, session-job cancellation, and
         * a synchronous throw from [start]. Caller cancellation claims the guard BEFORE cancelling,
         * then cancels unconditionally so the network job can never leak.
         */
        internal suspend fun <T> awaitOperation(
            start: (onSuccess: (T) -> Unit, onError: (DashXError) -> Unit) -> Job
        ): T = suspendCancellableCoroutine { cont ->
            val claimed = AtomicBoolean(false)

            // Resuming a cancelled cancellable continuation is a documented no-op, so the guard
            // (exactly one attempt) plus plain resume covers the resume/cancel race without
            // internal coroutine APIs.
            fun succeed(value: T) {
                if (!claimed.compareAndSet(false, true)) return
                cont.resumeWith(Result.success(value))
            }

            fun fail(error: Throwable) {
                if (!claimed.compareAndSet(false, true)) return
                cont.resumeWith(Result.failure(error))
            }

            val job = try {
                start({ succeed(it) }, { fail(DashXException(it)) })
            } catch (t: Throwable) {
                fail(t)
                return@suspendCancellableCoroutine
            }

            // Runs regardless of cancellation, so the continuation always terminates.
            job.invokeOnCompletion { cause ->
                if (cause != null) fail(DashXException(DashXError.SessionEnded()))
            }

            cont.invokeOnCancellation {
                claimed.set(true)
                job.cancel()
            }
        }

        private fun generateAccountAnonymousUid(): String {
            return UUID.randomUUID().toString()
        }

        fun identify(
            options: HashMap<String, String>? = null,
            onSuccess: (() -> Unit)? = null,
            onError: ((DashXError) -> Unit)? = null
        ) {
            identifyJob(options, onSuccess, onError)
        }

        internal fun identifyJob(
            options: HashMap<String, String>? = null,
            onSuccess: (() -> Unit)? = null,
            onError: ((DashXError) -> Unit)? = null
        ): Job {
            if (options == null) {
                DashXLog.e(tag, "Cannot be called with null, pass options: object")
                // A validation failure still yields a Job the suspend wrapper can observe.
                return coroutineScope.launch(callbackDispatcher) {
                    hostCallback { onError?.invoke(DashXError.NetworkError("identify() requires a non-null options map")) }
                }
            }

            // Copied on the caller's thread: when storage is still loading the request is built later.
            val attributes = HashMap(options)
            val (session, wasReady, snapshot) = captureCall()

            fun send(accountUid: String?, accountAnonymousUid: String?): Job {
                val uid = if (attributes.containsKey(UserAttributes.UID)) {
                    attributes[UserAttributes.UID]
                } else {
                    accountUid
                }

                val anonymousUid = if (attributes.containsKey(UserAttributes.ANONYMOUS_UID)) {
                    attributes[UserAttributes.ANONYMOUS_UID]
                } else {
                    accountAnonymousUid
                }

                val mutation = IdentifyAccountMutation(
                    input = IdentifyAccountInput(
                        uid = Optional.Present(uid),
                        anonymousUid = Optional.Present(anonymousUid),
                        email = attributes[UserAttributes.EMAIL]?.let { Optional.Present(it) } ?: Optional.Absent,
                        phone = attributes[UserAttributes.PHONE]?.let { Optional.Present(it) } ?: Optional.Absent,
                        name = attributes[UserAttributes.NAME]?.let { Optional.Present(it) } ?: Optional.Absent,
                        firstName = attributes[UserAttributes.FIRST_NAME]?.let { Optional.Present(it) } ?: Optional.Absent,
                        lastName = attributes[UserAttributes.LAST_NAME]?.let { Optional.Present(it) } ?: Optional.Absent
                    )
                )

                return executeMutation(mutation, onError) { result ->
                    DashXLog.d(tag, result.data?.identifyAccount?.toString())
                    onSuccess?.invoke()
                }
            }

            if (wasReady) return send(snapshot.uid, snapshot.anonymousUid)

            return coroutineScope.launch {
                val (uid, anonymousUid) = resolveCallIdentity(session, snapshot, session.ready.await())
                joinCancelling(send(uid, anonymousUid))
            }
        }

        /**
         * Waits for [job], a request started from inside a coroutine that stands in for it, and
         * cancels it when the waiting coroutine is cancelled: the caller holds only the outer Job,
         * and cancelling that must still stop the request.
         */
        internal suspend fun joinCancelling(job: Job) {
            try {
                job.join()
            } catch (t: CancellationException) {
                job.cancel()
                throw t
            }
        }

        /**
         * Transitions:
         *  - no current identity → T0: waiting subscriptions are preserved and connect now
         *  - same uid, same token → no-op
         *  - same uid, null token while one is held → no-op: the held token is kept (use [reset] to clear)
         *  - same uid, new token → T1: sessions preserved, socket recycled
         *  - different uid (incl. → null) → T2: previous identity's chat work is terminated
         *
         * While configure() is still loading the stored identity, the account in memory is empty,
         * so the same rules are applied to what the load may find: a uid named without a token
         * keeps the token stored for it, and a logout is carried out rather than taken for a no-op.
         */
        fun setIdentity(uid: String?, token: String?) {
            var pendingTerminations: List<() -> Unit> = emptyList()
            var supersededLoad: CompletableDeferred<String?>? = null
            val keepsSession: Boolean
            synchronized(identityLock) {
                val current = account.get()
                // Not while storage is loading and the host has set nothing yet: the empty account
                // in memory says nothing about what is stored.
                if (current.storage != StorageState.LOADING_UNTOUCHED &&
                    current.uid == uid && current.identityToken == token
                ) {
                    return
                }
                if (current.uid != null && current.uid == uid && token == null &&
                    (current.identityToken != null || current.tokenPendingFromStorage)
                ) {
                    DashXLog.d(tag, "setIdentity: keeping the held identity token for the current uid")
                    return
                }

                val awaitsStoredToken = !current.storageResolved && current.storageTokenEligible &&
                    current.uid == null && uid != null && token == null
                // The stored account may be signed in or anonymous. Its token and provider are
                // cleared either way; the session generation and the open leases are left alone,
                // so on an anonymous account the call stays the no-op it has always been.
                val isUnresolvedLogout = !current.storageResolved && current.uid == null &&
                    current.identityToken == null && uid == null && token == null
                val isActivation = current.uid == null && current.identityToken == null && uid != null
                val isRefresh = current.uid != null && current.uid == uid
                keepsSession = isActivation || isRefresh
                val isSwitch = !keepsSession && !isUnresolvedLogout

                pendingTerminations = when {
                    keepsSession -> emptyList()
                    // Leases stay: on an anonymous account they are waiting for a sign-in, as they
                    // always have. If a user turns out to be stored, the load ends them.
                    isUnresolvedLogout -> listOf(unbindProviderState())
                    else -> endIdentitySessionState()
                }

                val next = current.copy(
                    uid = uid,
                    identityToken = token,
                    sessionGeneration = current.sessionGeneration + if (isSwitch) 1 else 0,
                    tokenEpoch = current.tokenEpoch + 1,
                    identityRevision = current.identityRevision + 1,
                    storage = if (awaitsStoredToken) StorageState.LOADING_PENDING_TOKEN else current.storage.overridden(),
                    unresolvedLogoutRevision = current.unresolvedLogoutRevision + if (isUnresolvedLogout) 1 else 0
                )
                account.set(next)
                // Queued with the change, so a concurrent shutdown() and configure(), or a host
                // answering a termination with them, loads this identity and not the one before it.
                saveToStorage(next)
                // T0 / T1 supersede any in-flight provider load: its own result is stale under the
                // new epoch, and awaiting retries get this token, once it is published.
                if (keepsSession) supersededLoad = tokenLoadInFlight.getAndSet(null)
            }

            pendingTerminations.forEach { it() }
            applicationContext()?.let { LiveNotificationManager.syncHolds(it) }
            if (keepsSession) supersededLoad?.complete(token)
            realtimeRuntime?.onIdentityChanged() ?: run {
                // T0 with waiting leases and no runtime yet: the coordinator connects on demand.
                com.dashx.android.chat.ChatCoordinator.onIdentityAvailable()
                publishDirect(ConnectionState.Idle) // nothing else clears a stale AuthenticationFailed
            }
        }

        /** Whether an identity token is currently held; chat operations require one. */
        val hasIdentityToken: Boolean get() = account.get().identityToken != null

        /**
         * Drops the held identity token when no provider can refresh it, so requests fall back to the
         * public key. Returns false when a provider is bound (the retry path refreshes instead) or the
         * held token is no longer [rejected] — a newer token must never be cleared by an old rejection.
         */
        internal fun dropUnrefreshableIdentityToken(rejected: String?): Boolean {
            if (rejected == null) return false
            synchronized(identityLock) {
                val current = account.get()
                if (boundProvider != null || current.identityToken != rejected) return false
                val updated = current.copy(
                    identityToken = null,
                    tokenEpoch = current.tokenEpoch + 1,
                    identityRevision = current.identityRevision + 1,
                    storage = current.storage.overridden()
                )
                account.set(updated)
                saveToStorage(updated)
            }
            DashXLog.i(tag, "Identity token expired with no provider bound; continuing unauthenticated")
            realtimeRuntime?.onIdentityChanged()
            return true
        }

        /**
         * Registers a token provider for [uid]. Distinct from [setIdentity]: an overload taking a
         * nullable second parameter would be ambiguous from Java.
         *
         * Registered while configure() is still loading the stored identity, the provider is not
         * asked yet: a token stored for [uid] is used as it is, and the provider is asked only when
         * the load finds none.
         */
        fun setIdentityTokenProvider(uid: String, provider: DashXTokenProvider) {
            val newBound = BoundProvider(uid, provider)
            var pendingTerminations: List<() -> Unit> = emptyList()
            var replacedLoad: CompletableDeferred<String?>? = null
            var toSave: AccountSnapshot? = null
            var awaitsStoredToken = false
            var loadTarget: TokenLoadTarget? = null
            var forceRefresh = false
            synchronized(identityLock) {
                val current = account.get()
                val authFailed = connectionState.value is ConnectionState.AuthenticationFailed
                val isActivation = current.uid == null && current.identityToken == null
                val isSameUid = current.uid == uid
                when {
                    !current.storageResolved && current.storageTokenEligible &&
                        (current.uid == null || (isSameUid && current.tokenPendingFromStorage)) -> {
                        boundProvider = newBound
                        val next = current.copy(
                            uid = uid,
                            identityToken = null,
                            identityRevision = current.identityRevision + 1,
                            storage = StorageState.LOADING_PENDING_TOKEN
                        )
                        account.set(next)
                        toSave = next
                        awaitsStoredToken = true
                    }
                    // Attach or replace for a uid that holds a usable token — not a transition.
                    isSameUid && current.identityToken != null && !authFailed -> {
                        boundProvider = newBound
                    }
                    else -> {
                        val isSwitch = !isActivation && !isSameUid
                        if (isSwitch) pendingTerminations = endIdentitySessionState()
                        boundProvider = newBound
                        val next = current.copy(
                            uid = uid,
                            // A cached token under AuthenticationFailed IS the rejected token; it
                            // stays until the forced refresh replaces it.
                            identityToken = if (isSameUid) current.identityToken else null,
                            sessionGeneration = current.sessionGeneration + if (isSwitch) 1 else 0,
                            identityRevision = current.identityRevision + 1,
                            storage = current.storage.overridden()
                        )
                        account.set(next)
                        if (!isSameUid) toSave = next
                        forceRefresh = isSameUid && authFailed && current.identityToken != null
                        loadTarget = TokenLoadTarget(newBound, next.sessionGeneration, next.tokenEpoch)
                    }
                }
                toSave?.let { saveToStorage(it) }
                // Invalidate the predecessor's in-flight load.
                replacedLoad = tokenLoadInFlight.getAndSet(null)
            }

            pendingTerminations.forEach { it() }
            replacedLoad?.complete(null)
            applicationContext()?.let { LiveNotificationManager.syncHolds(it) }
            if (awaitsStoredToken) {
                // Not once the load has finished: it has published where the stored token left things.
                publishDirectIf(ConnectionState.Connecting) {
                    val now = account.get()
                    !now.storageResolved && now.tokenPendingFromStorage && boundProvider === newBound
                }
            }

            val target = loadTarget ?: return
            // Checked again: a termination callback above may have set an identity of its own.
            if (tokenLoadStillWanted(target, forceRefresh)) {
                // Checked once more as it is published: an explicit token set in between has
                // published its own state, and the load, now stale, would never replace this one.
                publishDirectIf(ConnectionState.Connecting) { tokenLoadStillWanted(target, forceRefresh) }
                startOrJoinTokenLoad(forceRefresh, target)
            }
        }

        /** Whether [target] is still the provider and identity session to load a token for. */
        private fun tokenLoadStillWanted(target: TokenLoadTarget, forceRefresh: Boolean): Boolean {
            val now = account.get()
            return boundProvider === target.provider &&
                now.sessionGeneration == target.sessionGeneration &&
                now.tokenEpoch == target.tokenEpoch &&
                (now.identityToken == null || forceRefresh)
        }

        /**
         * T2's teardown: cancel the previous identity's chat work and close its sessions. Persisted
         * identity and the push subscription are NOT touched — that is [reset].
         *
         * Called under [identityLock], so it only changes state; what it returns tells the hosts and
         * waiters, and is run after the lock is released and the new account is published.
         */
        /** [signingOut] for an explicit reset, whose user a stored identity still loading may hide. */
        private fun endIdentitySessionState(signingOut: Boolean = false): List<() -> Unit> {
            val outgoing = account.get()
            val unbound = unbindProviderState()
            chatSessionJob.cancel()
            chatSessionJob = SupervisorJob()
            val terminations = com.dashx.android.chat.ChatCoordinator.detachAllSessions()
            pushRuntime.clearVisible()
            // The next person to use the device must not see the outgoing user's Live Notifications; an
            // anonymous user's stay theirs once they sign in.
            val endLiveNotifications: () -> Unit = if (signingOut || outgoing.uid != null || outgoing.identityToken != null) {
                { applicationContext()?.let { LiveNotificationManager.endAll(it) } }
            } else {
                {}
            }
            return listOf(unbound, endLiveNotifications) + terminations
        }

        /** Drops the provider and its load in flight; what it returns tells the load's waiters. */
        private fun unbindProviderState(): () -> Unit {
            boundProvider = null
            val abandonedLoad = tokenLoadInFlight.getAndSet(null)
            return { abandonedLoad?.complete(null) }
        }

        /** The provider and identity session a token load is for; a result for any other is stale. */
        private data class TokenLoadTarget(
            val provider: BoundProvider,
            val sessionGeneration: Long,
            val tokenEpoch: Long
        )

        /**
         * Single-flight provider load. A result is stale — and discarded — if the session
         * generation or token epoch moved, or the provider was replaced, since the request. Only
         * the provider's first callback is accepted; a provider that never calls back times out to
         * [ConnectionState.AuthenticationFailed].
         *
         * The returned deferred completes AFTER the token is installed in the snapshot (or with
         * null on failure/staleness), so an awaiting retry never re-sends the rejected token.
         *
         * [target] is given by a caller that decided to load at an earlier moment, so the result
         * is checked against that moment rather than against whatever is current when the load starts.
         */
        private fun startOrJoinTokenLoad(
            forceRefresh: Boolean,
            target: TokenLoadTarget? = null
        ): CompletableDeferred<String?>? {
            // Checked and claimed under the lock a provider is replaced under, which also clears
            // the slot: a target whose provider has been replaced since cannot take the slot and
            // leave the new provider's load joining it, never asked for its own token.
            val request: TokenLoadTarget
            val fresh: CompletableDeferred<String?>
            synchronized(identityLock) {
                val bound = boundProvider ?: return null
                val current = account.get()
                request = target ?: TokenLoadTarget(bound, current.sessionGeneration, current.tokenEpoch)
                if (request.provider !== bound ||
                    request.sessionGeneration != current.sessionGeneration ||
                    request.tokenEpoch != current.tokenEpoch
                ) {
                    return null
                }
                tokenLoadInFlight.get()?.let { return it } // join the in-flight load
                fresh = CompletableDeferred()
                tokenLoadInFlight.set(fresh)
            }
            launchTokenLoad(request, forceRefresh, fresh)
            return fresh
        }

        private fun launchTokenLoad(
            request: TokenLoadTarget,
            forceRefresh: Boolean,
            result: CompletableDeferred<String?>
        ) {
            val bound = request.provider
            val accepted = AtomicBoolean(false)

            val job = coroutineScope.launch {
                var failureCause: Throwable? = null
                val token = try {
                    withTimeout(TOKEN_LOAD_TIMEOUT_MS) {
                        val raw = CompletableDeferred<String?>()
                        bound.provider.loadToken(forceRefresh, object : DashXTokenCallback {
                            override fun onToken(token: String) {
                                if (accepted.compareAndSet(false, true)) raw.complete(token)
                            }
                            override fun onUnavailable(cause: Throwable?) {
                                if (accepted.compareAndSet(false, true)) {
                                    failureCause = cause
                                    raw.complete(null)
                                }
                            }
                        })
                        raw.await()
                    }
                } catch (t: TimeoutCancellationException) {
                    accepted.set(true)
                    failureCause = t
                    null
                } catch (t: CancellationException) {
                    throw t // scope teardown; the completion handler below still cleans up
                } catch (t: Throwable) { // a provider that throws instead of calling back
                    accepted.set(true)
                    failureCause = t
                    DashXLog.e(tag, "Token provider threw: ${t.message}")
                    null
                }

                fun matchesRequest(snapshot: AccountSnapshot) =
                    snapshot.sessionGeneration == request.sessionGeneration &&
                        snapshot.tokenEpoch == request.tokenEpoch

                // Validate and install atomically: a switch between a separate check and the write
                // would install this token under the new account's uid.
                var installed: AccountSnapshot? = null
                if (token != null) {
                    synchronized(identityLock) {
                        val current = account.get()
                        if (boundProvider === bound && matchesRequest(current)) {
                            // T1: generation unchanged
                            installed = current.copy(
                                identityToken = token,
                                identityRevision = current.identityRevision + 1,
                                storage = current.storage.overridden()
                            ).also {
                                account.set(it)
                                saveToStorage(it)
                            }
                        }
                    }
                }
                val installedSnapshot = installed
                val stale = installedSnapshot == null && (boundProvider !== bound || !matchesRequest(account.get()))

                // Release the single-flight slot BEFORE completing the deferred. A waiter resumed
                // by the completion may request another load at once; if the slot still held this
                // finished deferred, that request would join it and take the stale result instead
                // of reaching the provider. The completion handler below remains the safety net
                // for the cancellation paths that never get here.
                tokenLoadInFlight.compareAndSet(result, null)

                if (installedSnapshot != null) {
                    realtimeRuntime?.onIdentityChanged(fromAuthRefresh = true) ?: run {
                        com.dashx.android.chat.ChatCoordinator.onIdentityAvailable()
                        publishDirect(ConnectionState.Idle) // nothing else clears a stale AuthenticationFailed
                    }
                    result.complete(token)
                } else {
                    if (!stale) publishAuthFailed(failureCause)
                    result.complete(null)
                }
            }

            // Runs on EVERY completion — normal, provider throw, scope cancellation, even a scope
            // already dead when launch was called — so the single-flight slot can never leak.
            job.invokeOnCompletion {
                tokenLoadInFlight.compareAndSet(result, null)
                result.complete(null) // no-op unless an earlier path failed to complete
            }
        }

        /**
         * GraphQL retry hook: refresh the token and report whether a NEW token is installed. Joins
         * any in-flight load rather than stacking a second provider call.
         */
        internal suspend fun awaitTokenRefresh(): Boolean {
            val deferred = startOrJoinTokenLoad(forceRefresh = true) ?: return false
            return deferred.await() != null
        }

        /** Orders the direct publishes below among themselves. Never taken under [identityLock]. */
        private val directStateLock = Any()

        /** Direct publish for states DashX itself owns (no runtime yet, or auth failures). */
        private fun publishDirect(state: ConnectionState) = publishDirectIf(state) { true }

        /**
         * As [publishDirect], when [stillApplies] holds. The check and the publish are one step, so
         * a state decided on earlier cannot be published over the one that has replaced it since.
         */
        private inline fun publishDirectIf(state: ConnectionState, stillApplies: () -> Boolean) {
            synchronized(directStateLock) {
                if (!stillApplies() || mutableConnectionState.value == state) return
                mutableConnectionState.value = state
            }
            connectionStateListeners.forEach { l ->
                callbackScope.launch(callbackDispatcher) {
                    runCatching { l.onConnectionStateChanged(state) }
                }
            }
        }

        private fun publishAuthFailed(cause: Throwable?) {
            publishDirect(ConnectionState.AuthenticationFailed(cause))
        }

        /** Era stamp for the GraphQL auth retry: never resend an old-era request with a new-era token. */
        internal fun currentSessionGeneration(): Long = account.get().sessionGeneration

        /** A terminal 4401 close: ask the bound provider for a fresh token, once. Returns whether one
         * was installed. */
        private suspend fun onRealtimeAuthRejected(): Boolean {
            val bound = boundProvider
            if (bound == null || bound.uid != account.get().uid) {
                publishAuthFailed(null)
                return false
            }
            return awaitTokenRefresh()
        }

        private const val TOKEN_LOAD_TIMEOUT_MS = 30_000L

        fun reset() {
            // Bump here so a first-time subscribe in flight (no saved token
            // yet) can't write DEVICE_TOKEN / version markers under the
            // rotated identity. [unsubscribe] only bumps on the round-trip
            // path; it early-returns when no token is saved — which IS the
            // first-subscribe race.
            subscribeGeneration.incrementAndGet()
            subscriptionDeviceInfoRefreshPending.set(false)

            // T3: push unsubscribe FIRST — it captures the outgoing identity itself and
            // authorizes on the public key, so clearing the snapshot next cannot break it.
            unsubscribe()

            campaignSession.end()

            val pendingTerminations: List<() -> Unit>
            synchronized(identityLock) {
                pendingTerminations = endIdentitySessionState(signingOut = true)
                val current = account.get()
                val updated = current.copy(
                    uid = null,
                    identityToken = null,
                    anonymousUid = generateAccountAnonymousUid(),
                    sessionGeneration = current.sessionGeneration + 1,
                    identityRevision = current.identityRevision + 1,
                    anonymousUidRevision = current.anonymousUidRevision + 1,
                    storage = current.storage.overridden()
                )
                account.set(updated)
                saveToStorage(updated, clearSubscription = true)
            }

            pendingTerminations.forEach { it() }

            // The SDK stays configured: lifecycle observer registered, EventQueue running.
            realtimeRuntime?.onIdentityChanged()
            publishDirect(ConnectionState.Idle) // listeners hear the transition too, runtime or not
        }

        /**
         * Cancels all in-flight SDK operations and releases resources; identity, persisted token,
         * anonymous uid, and the push subscription are all preserved — logout is [reset].
         * After calling this, [configure] must be called again before using the SDK.
         */
        fun shutdown() {
            takeDeferredConfigure()
            val pendingTerminations: List<() -> Unit>
            val endedStorageSession: StorageSession
            val cancelledTokenLoad: CompletableDeferred<String?>?
            synchronized(identityLock) {
                // Flip first so a concurrent notification treats the SDK as unconfigured until configure() reruns.
                configured = false
                heldBackAt = null
                // A storage load still running belongs to the session ending here: the bumped
                // generation keeps it from publishing, and nothing is left waiting on it.
                val current = account.get()
                account.set(
                    current.copy(
                        configureGeneration = current.configureGeneration + 1,
                        storage = StorageState.RESOLVED
                    )
                )
                endedStorageSession = storageSession
                storageSession = COMPLETED_SESSION

                chatSessionJob.cancel()
                chatSessionJob = SupervisorJob()
                pendingTerminations = com.dashx.android.chat.ChatCoordinator.detachAllSessions()
                // The provider is kept, its load is not: left in the slot until its cancelled job
                // completes, the next configure() would join it and never ask the provider.
                cancelledTokenLoad = tokenLoadInFlight.getAndSet(null)
            }
            pendingTerminations.forEach { it() }
            cancelledTokenLoad?.complete(null)

            // Mark in-flight subscribes stale before cancelling — late
            // responses landing in the new session would otherwise resurrect
            // cache markers the consumer is tearing down.
            subscribeGeneration.incrementAndGet()

            // Work still waiting for the storage load is cancelled with the rest, not woken: woken,
            // it would report or send for an identity that was never loaded.
            coroutineJob.cancel()
            endedStorageSession.ready.cancel(CancellationException("DashX was shut down"))
            endedStorageSession.eventQueueAttached.complete(Unit)
            pushRuntime.reset()
            unregisterLifecycleObserver()

            // Detach: the runtime closes its own socket, channel, and scope as its last act, so an
            // immediate configure() builds a fresh runtime this teardown cannot touch.
            realtimeRuntime?.endSession()
            realtimeRuntime = null
            publishDirect(ConnectionState.Idle)

            EventQueue.shared().stop()
            coroutineJob = SupervisorJob()
            coroutineScope = CoroutineScope(Dispatchers.IO + coroutineJob)

            // Reset latches the new session would otherwise inherit if a
            // Firebase callback never fires (teardown mid-flight, app killed).
            isSubscriptionDeviceInfoRefreshInFlight.set(false)
            synchronized(subscribeStateLock) {
                activeUnsubscribeFlights.clear()
                hasActiveUnsubscribe = false
                staleSubscribedTokens.clear()
            }
            subscriptionDeviceInfoRefreshPending.set(false)

            // NOT zeroing [inFlightSubscribeCount] / [inFlightSubscribesIdle]:
            // cancellation propagates to in-flight Jobs whose
            // invokeOnCompletion handlers drain the counter naturally.
            // Manually zeroing would push it negative when those handlers
            // fire, breaking the 0→1 deferred-allocation invariant in
            // [beginSubscribeMutation] for the new session.
        }

        fun fetchRecord(
            urn: String,
            preview: Boolean? = null,
            language: String? = null,
            fields: List<JsonObject>? = null,
            include: List<JsonObject>? = null,
            exclude: List<JsonObject>? = null,
            onSuccess: (result: JsonObject) -> Unit,
            onError: (error: DashXError) -> Unit
        ) {
            val urnArray = urn.split('/')
            if (urnArray.size < 2 || urnArray[0].isEmpty() || urnArray[1].isEmpty()) {
                coroutineScope.launch(callbackDispatcher) {
                    hostCallback { onError(DashXError.NetworkError("URN must be of form: {resource}/{recordId}")) }
                }
                return
            }
            val resource = urnArray[0]
            val recordId = urnArray[1]
            fetchRecordFromParts(resource, recordId, preview, language, fields, include, exclude, onSuccess, onError)
        }

        internal fun fetchRecordJob(
            urn: String,
            preview: Boolean? = null,
            language: String? = null,
            fields: List<JsonObject>? = null,
            include: List<JsonObject>? = null,
            exclude: List<JsonObject>? = null,
            onSuccess: (result: JsonObject) -> Unit,
            onError: (error: DashXError) -> Unit
        ): Job {
            val urnArray = urn.split('/')
            if (urnArray.size < 2 || urnArray[0].isEmpty() || urnArray[1].isEmpty()) {
                return coroutineScope.launch(callbackDispatcher) {
                    hostCallback { onError(DashXError.NetworkError("URN must be of form: {resource}/{recordId}")) }
                }
            }
            return fetchRecordFromParts(urnArray[0], urnArray[1], preview, language, fields, include, exclude, onSuccess, onError)
        }

        private fun fetchRecordFromParts(
            resource: String,
            recordId: String,
            preview: Boolean?,
            language: String?,
            fields: List<JsonObject>?,
            include: List<JsonObject>?,
            exclude: List<JsonObject>?,
            onSuccess: (result: JsonObject) -> Unit,
            onError: (error: DashXError) -> Unit
        ): Job {

            val query = FetchRecordQuery(
                input = FetchRecordInput(
                    recordId = recordId,
                    resource = Optional.Present(resource),
                    preview = preview?.let { Optional.Present(it) } ?: Optional.Absent,
                    language = language?.let { Optional.Present(it) } ?: Optional.Absent,
                    fields = fields?.let { Optional.Present(it) } ?: Optional.Absent,
                    include = include?.let { Optional.Present(it) } ?: Optional.Absent,
                    exclude = exclude?.let { Optional.Present(it) } ?: Optional.Absent
                )
            )

            return executeQuery(query, onError) { result ->
                result.data?.fetchRecord?.let(onSuccess)
            }
        }

        fun searchRecords(
            resource: String,
            filter: JsonObject? = null,
            order: List<JsonObject>? = null,
            limit: Int? = null,
            preview: Boolean? = null,
            language: String? = null,
            fields: List<JsonObject>? = null,
            include: List<JsonObject>? = null,
            exclude: List<JsonObject>? = null,
            onSuccess: (result: List<JsonObject>) -> Unit,
            onError: (error: DashXError) -> Unit
        ) {
            searchRecordsJob(resource, filter, order, limit, preview, language, fields, include, exclude, onSuccess, onError)
        }

        internal fun searchRecordsJob(
            resource: String,
            filter: JsonObject? = null,
            order: List<JsonObject>? = null,
            limit: Int? = null,
            preview: Boolean? = null,
            language: String? = null,
            fields: List<JsonObject>? = null,
            include: List<JsonObject>? = null,
            exclude: List<JsonObject>? = null,
            onSuccess: (result: List<JsonObject>) -> Unit,
            onError: (error: DashXError) -> Unit
        ): Job {
            val query = SearchRecordsQuery(
                input = SearchRecordsInput(
                    resource = resource,
                    filter = filter?.let { Optional.Present(it) } ?: Optional.Absent,
                    order = order?.let { Optional.Present(it) } ?: Optional.Absent,
                    limit = limit?.let { Optional.Present(it) } ?: Optional.Absent,
                    preview = preview?.let { Optional.Present(it) } ?: Optional.Absent,
                    language = language?.let { Optional.Present(it) } ?: Optional.Absent,
                    fields = fields?.let { Optional.Present(it) } ?: Optional.Absent,
                    include = include?.let { Optional.Present(it) } ?: Optional.Absent,
                    exclude = exclude?.let { Optional.Present(it) } ?: Optional.Absent
                )
            )

            return executeQuery(query, onError) { result ->
                val records = result.data?.searchRecords ?: listOf()
                onSuccess(records)
            }
        }

        fun fetchStoredPreferences(
            onSuccess: (result: FetchStoredPreferencesQuery.FetchStoredPreferences) -> Unit,
            onError: (error: DashXError) -> Unit
        ) {
            withAccountUid(onError) { uid ->
                val query = FetchStoredPreferencesQuery(input = FetchStoredPreferencesInput(uid))

                executeQuery(query, onError) { result ->
                    result.data?.fetchStoredPreferences?.let(onSuccess)
                }
            }
        }

        /**
         * Runs [block] with the account uid the call was made under, or reports
         * [DashXError.NotIdentified]. A call made while storage is loading waits for the load, as
         * the stored uid is not known before.
         */
        private fun withAccountUid(onError: (DashXError) -> Unit, block: (String) -> Unit) {
            val (session, wasReady, snapshot) = captureCall()
            if (wasReady) {
                val uid = snapshot.uid ?: run {
                    coroutineScope.launch(callbackDispatcher) { hostCallback { onError(DashXError.NotIdentified()) } }
                    return
                }
                block(uid)
                return
            }
            coroutineScope.launch {
                val (uid, _) = resolveCallIdentity(session, snapshot, session.ready.await())
                if (uid == null) {
                    withContext(callbackDispatcher) { hostCallback { onError(DashXError.NotIdentified()) } }
                } else {
                    block(uid)
                }
            }
        }

        fun saveStoredPreferences(
            preferenceData: JsonObject,
            onSuccess: (result: SaveStoredPreferencesMutation.SaveStoredPreferences) -> Unit,
            onError: (error: DashXError) -> Unit
        ) {
            withAccountUid(onError) { uid ->
                val mutation = SaveStoredPreferencesMutation(
                    input = SaveStoredPreferencesInput(
                        accountUid = uid,
                        preferenceData = Json.parseToJsonElement(preferenceData.toString()).jsonObject
                    )
                )

                executeMutation(mutation, onError) { result ->
                    result.data?.saveStoredPreferences?.let(onSuccess)
                }
            }
        }

        fun uploadAsset(
            file: File,
            resource: String,
            attribute: String,
            onSuccess: (result: com.dashx.android.data.Asset) -> Unit,
            onError: (error: DashXError) -> Unit
        ) {
            val ctx = context ?: run {
                coroutineScope.launch(callbackDispatcher) { hostCallback { onError(DashXError.NotConfigured()) } }
                return
            }
            val name = file.name
            val size = file.length().toInt()
            val mimeType = mimeTypeOf(ctx, file) ?: run {
                coroutineScope.launch(callbackDispatcher) {
                    hostCallback { onError(DashXError.AssetError("Could not determine MIME type for file")) }
                }
                return
            }

            val mutation = PrepareAssetMutation(
                input = PrepareAssetInput(
                    resource = Optional.Present(resource),
                    attribute = Optional.Present(attribute),
                    name = name,
                    size = size,
                    mimeType = mimeType
                )
            )

            coroutineScope.launch {
                try {
                    val response = apolloClient.mutation(mutation).execute()
                    var failure: DashXError? = null
                    if (hasApolloErrors(response.errors, response.exception) { failure = it }) {
                        val error = failure ?: DashXError.AssetError("Failed to prepare the asset upload")
                        deliverToHost { onError(error) }
                        return@launch
                    }
                    val prepareAssetResponse = response.data?.prepareAsset?.`data`?.let {
                        json.decodeFromJsonElement<PrepareAssetResponse>(it)
                    }
                    if (prepareAssetResponse?.upload != null) {
                        writeFileToUrl(
                            file,
                            mimeType,
                            prepareAssetResponse.upload.url,
                            response.data?.prepareAsset?.id?.toString() ?: "",
                            onSuccess,
                            onError
                        )
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    // The request, the upload and the decoding of what the server answers can all
                    // throw, on a scope with no handler: reported, never left to crash the host.
                    val message = "Asset upload failed: ${t.message ?: t::class.java.simpleName}"
                    DashXLog.e(tag, message)
                    deliverToHost { onError(DashXError.AssetError(message)) }
                }
            }
        }

        /** Runs host code on the callback dispatcher; a throw from it is logged, not propagated. */
        private suspend fun deliverToHost(block: () -> Unit) {
            withContext(callbackDispatcher) { hostCallback(block) }
        }

        fun fetchAsset(
            assetId: String,
            onSuccess: (result: com.dashx.android.data.Asset) -> Unit,
            onError: (error: DashXError) -> Unit
        ) {
            val query = AssetQuery(id = assetId)

            executeQuery(query, onError) { response ->
                val responseAsset = response.data?.asset
                val responseJsonObject = JSONObject().apply {
                    put("id", responseAsset?.id?.toString())
                    put("resourceId", responseAsset?.resourceId?.toString())
                    put("attributeId", responseAsset?.attributeId?.toString())
                    put("uploadStatus", responseAsset?.uploadStatus?.rawValue)
                    put(DATA, responseAsset?.`data`?.let { JSONObject(it.toString()) })
                }

                val decodedAsset = json.decodeFromString<com.dashx.android.data.Asset>(
                    responseJsonObject.toString()
                )

                val assetData = decodedAsset.data.asset
                if (assetData != null && assetData.url.isEmpty() && assetData.playbackIds.isNotEmpty()) {
                    assetData.url = generateMuxVideoUrl(assetData.playbackIds[0].id)
                }

                onSuccess(decodedAsset)
            }
        }

        private suspend fun writeFileToUrl(
            file: File,
            /** The type the upload was prepared with: the stored object is served back under it. */
            mimeType: String,
            url: String,
            id: String,
            onSuccess: (result: com.dashx.android.data.Asset) -> Unit,
            onError: (error: DashXError) -> Unit
        ) {
            withContext(Dispatchers.IO) {
                val connection = URL(url).openConnection() as HttpURLConnection
                try {
                    connection.apply {
                        doOutput = true
                        requestMethod = RequestType.PUT
                        setRequestProperty(FileConstants.CONTENT_TYPE, mimeType)
                        setRequestProperty("x-goog-meta-origin-id", id)
                    }

                    FileInputStream(file).use { fileInputStream ->
                        connection.outputStream.use { outputStream ->
                            fileInputStream.copyTo(outputStream)
                        }
                    }

                    if (connection.responseCode == HttpURLConnection.HTTP_OK) {
                        asset(id, onSuccess, onError)
                    } else {
                        val error = DashXError.AssetError("Upload failed with HTTP ${connection.responseCode}")
                        deliverToHost { onError(error) }
                    }
                } finally {
                    connection.disconnect()
                }
            }
        }

        private suspend fun asset(
            id: String,
            onSuccess: (result: com.dashx.android.data.Asset) -> Unit,
            onError: (error: DashXError) -> Unit
        ) {
            val query = AssetQuery(id = id)
            val response = apolloClient.query(query).execute()
            var failure: DashXError? = null
            if (hasApolloErrors(response.errors, response.exception) { failure = it }) {
                val error = failure ?: DashXError.AssetError("Failed to read the uploaded asset")
                deliverToHost { onError(error) }
                return
            }

            val responseAsset = response.data?.asset
            if (responseAsset?.uploadStatus != AssetUploadStatus.UPLOADED && pollCounter.get() <= maxPollRetries) {
                delay(pollIntervalMs)
                pollCounter.incrementAndGet()
                asset(id, onSuccess, onError)
            } else {
                pollCounter.set(1)
                val responseJsonObject = JSONObject().apply {
                    put("id", responseAsset?.id?.toString())
                    put("resourceId", responseAsset?.resourceId?.toString())
                    put("attributeId", responseAsset?.attributeId?.toString())
                    put("uploadStatus", responseAsset?.uploadStatus?.rawValue)
                    put(DATA, responseAsset?.`data`?.let { JSONObject(it.toString()) })
                }

                val decodedAsset = json.decodeFromString<com.dashx.android.data.Asset>(
                    responseJsonObject.toString()
                )

                val uploadAsset = decodedAsset.data.asset
                if (uploadAsset != null && uploadAsset.url.isEmpty() && uploadAsset.playbackIds.isNotEmpty()) {
                    uploadAsset.url = generateMuxVideoUrl(uploadAsset.playbackIds[0].id)
                }

                deliverToHost { onSuccess(decodedAsset) }
            }
        }

        fun track(
            event: String,
            data: HashMap<String, String>? = hashMapOf(),
            onSuccess: (() -> Unit)? = null,
            onError: ((DashXError) -> Unit)? = null
        ) {
            trackJob(event, data, onSuccess, onError)
        }

        internal fun trackJob(
            event: String,
            data: HashMap<String, String>? = hashMapOf(),
            onSuccess: (() -> Unit)? = null,
            onError: ((DashXError) -> Unit)? = null,
            occurredAt: Long = System.currentTimeMillis(),
            // The campaign taken when the event happened; otherwise this call is the event.
            campaignSnapshot: CampaignSnapshot? = null,
            // The account the event belongs to when the caller resolved it, as for one recorded
            // before configure(); otherwise the caller's.
            identityOverride: Pair<String?, String?>? = null
        ): Job {
            if (!isConfigured()) {
                DashXLog.e(tag, "track() called before configure(); dropping event '$event'")
                // Signal onError or the trackAsync() suspend wrapper hangs forever awaiting a callback.
                return coroutineScope.launch(callbackDispatcher) { hostCallback { onError?.invoke(DashXError.NotConfigured()) } }
            }
            // Captured on the caller's thread so a setIdentity() or reset() right after track()
            // does not change whose event this is, and the event keeps the time track() was called.
            // While storage is still loading, that is the stored identity, known once it has loaded.
            val (session, wasReady, snapshot) = captureCall()
            val properties = data?.toMap()
            val campaign = if (campaignSnapshot != null) campaignSnapshot.campaign else campaignSession.touch(occurredAt)

            return coroutineScope.launch {
                val (accountUid, accountAnonymousUid) = identityOverride
                    ?: if (wasReady) snapshot.uid to snapshot.anonymousUid
                    else resolveCallIdentity(session, snapshot, session.ready.await())
                val jsonData = try {
                    properties?.let { Json.parseToJsonElement(JSONObject(it).toString()).jsonObject }
                } catch (t: Throwable) {
                    null.also { DashXLog.e(tag, "Dropping unserializable data for track event '$event': ${t.message}") }
                }
                val mutation = try {
                    val systemContext = SystemContextMapper.toSystemContextInputWithCampaign(
                        SystemContext.getInstance().fetchSystemContext(),
                        campaign
                    )
                    TrackEventMutation(
                        input = TrackEventInput(
                            event = event,
                            accountUid = accountUid?.let { Optional.Present(it) } ?: Optional.Absent,
                            accountAnonymousUid = accountAnonymousUid?.let { Optional.Present(it) } ?: Optional.Absent,
                            data = jsonData?.let { Optional.Present(it) } ?: Optional.Absent,
                            timestamp = Optional.Present(trackTimestamp(occurredAt)),
                            systemContext = Optional.Present(systemContext)
                        )
                    )
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    val errorMsg = "Failed to build track event '$event': ${t.message ?: t::class.java.simpleName}"
                    DashXLog.e(tag, errorMsg)
                    withContext(callbackDispatcher) {
                        hostCallback { onError?.invoke(DashXError.NetworkError(errorMsg)) }
                    }
                    return@launch
                }

                joinCancelling(executeMutation(mutation, onError = { error ->
                    val dataJsonStr = jsonData?.toString()
                    coroutineScope.launch {
                        EventQueue.shared().enqueueWithCampaign(event, dataJsonStr, accountUid, accountAnonymousUid, occurredAt, campaign)
                    }
                    onError?.invoke(error)
                }) { result ->
                    DashXLog.d(tag, result.data?.trackEvent?.toString())
                    onSuccess?.invoke()
                })
            }
        }

        internal fun trackEventBlocking(event: String, data: HashMap<String, String>?, timeoutMs: Long = 3000) {
            if (!isConfigured()) {
                DashXLog.e(tag, "trackEventBlocking() called before configure(); dropping event '$event'")
                return
            }

            try {
                val jsonData =
                    data?.toMap()?.let { Json.parseToJsonElement(JSONObject(it).toString()).jsonObject }

                // Everything that can wait on storage is inside the timeout: this runs in the
                // uncaught-exception handler, and a slow Keystore must not hold a crashing process.
                runBlocking(Dispatchers.IO) {
                    withTimeout(timeoutMs) {
                        awaitStorageReady()

                        val fetchedContext = SystemContext.getInstance().fetchSystemContext()
                        // Read after the fetch, so a slow fetch can't make this event older than one tracked meanwhile.
                        val now = System.currentTimeMillis()
                        val systemContext = SystemContextMapper.toSystemContextInputWithCampaign(fetchedContext, campaignSession.touch(now))

                        val snapshot = account.get()
                        val mutation = TrackEventMutation(
                            input = TrackEventInput(
                                event = event,
                                accountUid = snapshot.uid?.let { Optional.Present(it) } ?: Optional.Absent,
                                accountAnonymousUid = snapshot.anonymousUid?.let { Optional.Present(it) } ?: Optional.Absent,
                                data = jsonData?.let { Optional.Present(it) } ?: Optional.Absent,
                                timestamp = Optional.Present(trackTimestamp(now)),
                                systemContext = Optional.Present(systemContext)
                            )
                        )

                        apolloClient.mutation(mutation).execute()
                    }
                }
            } catch (t: Throwable) {
                // Errors too: this runs while the process is crashing, and must not replace that crash.
                DashXLog.e(tag, "Failed to track event synchronously: ${t.message}")
            }
        }

        /**
         * Tracks "Application Opened". A cold start (`fromBackground = false`) instead tracks
         * "Application Installed" or "Application Updated" when the build differs from the last
         * launch.
         */
        fun trackAppStarted(fromBackground: Boolean = false) {
            trackAppStarted(fromBackground, ::getPackageInfo) { launch, occurredAt, campaign, identity ->
                trackJob(launch.name, launch.data, occurredAt = occurredAt, campaignSnapshot = campaign, identityOverride = identity)
            }
        }

        internal fun trackAppStarted(
            fromBackground: Boolean,
            packageInfoProvider: (Context) -> PackageInfo,
            onLaunch: (AppLaunchEvent, Long, CampaignSnapshot, Pair<String?, String?>) -> Unit
        ) {
            val context = context
            if (context == null || !isConfigured()) {
                // Leaves the stored build untouched so the install/update is reported next launch.
                DashXLog.e(tag, "trackAppStarted() called before configure(); dropping event")
                return
            }

            // Taken before the background work so the launch event is not timestamped after the first screen.
            val startedAt = System.currentTimeMillis()
            // Taken now too, as the web SDK takes an event's campaign when the event is tracked.
            val campaign = CampaignSnapshot(campaignSession.touch(startedAt))
            // And the account, as track() takes it: one signed in during the load does not own this launch.
            val (session, wasReady, callSnapshot) = captureCall()
            coroutineScope.launch {
                // The stored build is read once the storage lane has opened the preferences,
                // rather than by opening them from here alongside it.
                val loaded = session.ready.await()
                val identity = if (wasReady) callSnapshot.uid to callSnapshot.anonymousUid
                    else resolveCallIdentity(session, callSnapshot, loaded)
                val launch = try {
                    val packageInfo = packageInfoProvider(context)
                    val currentBuild = PackageInfoCompat.getLongVersionCode(packageInfo)
                    val preferences = getDashXSharedPreferences(context)
                    val previousBuild = preferences.getLongOrDefault(SHARED_PREFERENCES_KEY_BUILD, Long.MIN_VALUE)
                        .takeIf { it != Long.MIN_VALUE }
                    val previousVersion = preferences.getStringOrNull(SHARED_PREFERENCES_KEY_VERSION)

                    if (!fromBackground) {
                        preferences.edit()
                            .putLong(SHARED_PREFERENCES_KEY_BUILD, currentBuild)
                            .putString(SHARED_PREFERENCES_KEY_VERSION, packageInfo.versionName)
                            .apply()
                    }
                    appLaunchEvent(packageInfo.versionName, currentBuild, previousBuild, previousVersion, fromBackground)
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    DashXLog.e(tag, "Failed to build the app launch event: ${t.message}")
                    return@launch
                }
                onLaunch(launch, startedAt, campaign, identity)
            }
        }

        /** Tracks "Application Backgrounded"; [elapsedTime] is the foreground time in milliseconds. */
        fun trackAppSession(elapsedTime: Double) {
            track(INTERNAL_EVENT_APP_BACKGROUNDED, appBackgroundedData(elapsedTime))
        }

        fun trackAppCrashed(exception: Throwable?) {
            val message = exception?.message
            val eventProperties = hashMapOf("exception" to (message ?: ""))
            trackEventBlocking(INTERNAL_EVENT_APP_CRASHED, eventProperties)
        }

        /**
         * Attributes this session's events to a campaign, as the web SDK does with a landing page's
         * utm_* parameters. From the next event on, the campaign replaces any earlier one and is sent
         * as the event context's `campaign` until that event's session ends: 30 minutes without an
         * event, 24 hours after it started, or [reset]. Does nothing when every value is empty.
         */
        fun setCampaign(
            source: String? = null,
            medium: String? = null,
            name: String? = null,
            term: String? = null,
            content: String? = null
        ) {
            val campaign = DashXCampaign(
                name = name ?: "",
                source = source ?: "",
                medium = medium ?: "",
                term = term ?: "",
                content = content ?: ""
            )
            if (!campaign.isEmpty()) campaignSession.set(campaign, System.currentTimeMillis())
        }

        /** Stops attributing events to the campaign set by [setCampaign] or [setCampaignFromUrl]. */
        fun clearCampaign() {
            campaignSession.clear()
        }

        /**
         * Sets the campaign from [url]'s utm_source, utm_medium, utm_campaign, utm_term and
         * utm_content query parameters, as [setCampaign] does. Returns false, keeping the current
         * campaign, when the URL has none of them. [processDeepLink] takes up a link's campaign itself.
         */
        fun setCampaignFromUrl(url: String): Boolean {
            val campaign = CampaignSession.campaignFromUrl(url) ?: return false
            campaignSession.set(campaign, System.currentTimeMillis())
            return true
        }

        /** Tracks "$screen" with `$screen_name` = [screenName] plus [properties]. */
        fun screen(screenName: String, properties: HashMap<String, String>?) {
            track(INTERNAL_EVENT_APP_SCREEN_VIEWED, screenEventData(screenName, properties))
        }

        fun trackMessage(
            id: String,
            status: TrackMessageStatus,
            onSuccess: (() -> Unit)? = null,
            onError: ((DashXError) -> Unit)? = null
        ) {
            trackMessageInternal(
                id,
                status,
                DateTimeFormatter.ISO_INSTANT.format(Instant.now()),
                onSuccess,
                onError
            )
        }

        /** Preserves the original [timestamp] (e.g. the tap time) for calls replayed after [configure]. */
        internal fun trackMessage(id: String, status: TrackMessageStatus, timestamp: String) {
            trackMessageInternal(id, status, timestamp, null, null)
        }

        internal fun trackMessageInternal(
            id: String,
            status: TrackMessageStatus,
            timestamp: String,
            onSuccess: (() -> Unit)?,
            onError: ((DashXError) -> Unit)?
        ): Job {
            val mutation = TrackMessageMutation(
                input = TrackMessageInput(
                    id = id,
                    status = status,
                    timestamp = timestamp
                )
            )

            return executeMutation(mutation, onError) { result ->
                DashXLog.d(tag, result.data?.trackMessage?.toString())
                onSuccess?.invoke()
            }
        }

        internal fun isConfigured(): Boolean = configured

        /**
         * Runs on a service, receiver or activity thread, where a throw crashes the host: the
         * preference files are unavailable before the first unlock in a direct-boot-aware host.
         */
        private inline fun persistForReplay(block: () -> Unit) {
            try {
                block()
            } catch (t: Throwable) {
                DashXLog.e(tag, "Failed to persist for replay: ${t.message ?: t::class.java.simpleName}")
            }
        }

        private fun flushPendingNotifications(appContext: Context, loaded: LoadedStorage) {
            runCatching {
                PendingNotificationTracker.flush(appContext, replayIdentity = loaded.uid to loaded.anonymousUid)
            }.onFailure { DashXLog.e(tag, "Failed to replay pending notification tracking: ${it.message}") }
        }

        /**
         * Tracks when configured, else persists for replay after [configure]. [context] is passed in
         * because the `context` field is null before configure() at these (Activity/Service/Receiver)
         * call sites.
         *
         * Persisted too while configure() is still loading the stored identity: the request would
         * only wait in memory for the Keystore, and a process started in the background for a
         * push may not live that long.
         */
        internal fun trackMessageOrPersist(context: Context, id: String, status: TrackMessageStatus) {
            if (isConfigured() && isStorageReady()) {
                trackMessage(id, status)
            } else {
                DashXLog.d(tag, "DashX not ready; deferring trackMessage($status) for '$id'")
                persistForReplay { PendingNotificationTracker.enqueueMessage(context, id, status) }
            }
        }

        /** Tracks `Push Notification Tapped` when configured, else persists it. See [trackMessageOrPersist]. */
        internal fun trackNotificationNavigationOrPersist(
            context: Context,
            action: NavigationAction?,
            notificationId: String?,
            fallbackUrl: String? = null
        ) {
            val data = notificationNavigationData(action, notificationId)
            // The tap carries its link's campaign, also when onNotificationClicked handles the link itself.
            val landing = when (action) {
                is NavigationAction.DeepLink -> CampaignSession.campaignFromUrl(action.url)
                is NavigationAction.RichLanding -> CampaignSession.campaignFromUrl(action.url)
                null -> fallbackUrl?.let { CampaignSession.campaignFromUrl(it) }
                else -> null
            }
            val now = System.currentTimeMillis()
            if (isConfigured()) {
                val campaign = campaignSession.touch(now, landing = landing)
                trackJob(EVENT_NOTIFICATION_NAVIGATED, data, occurredAt = now, campaignSnapshot = CampaignSnapshot(campaign))
            } else {
                DashXLog.d(tag, "DashX not configured; deferring notification-navigation event")
                // The event keeps the campaign of the tap, as the web SDK's events keep theirs.
                // Each on its own: without its file the campaign is still taken up in memory.
                persistForReplay { campaignSession.attach(CampaignSession.preferences(context)) }
                val campaign = campaignSession.touch(now, landing = landing)
                persistForReplay {
                    PendingNotificationTracker.enqueueEvent(context, EVENT_NOTIFICATION_NAVIGATED, data, campaign)
                }
            }
        }

        /** Builds the `Push Notification Tapped` event data; stamps tap time into `timestamp` so it
         *  survives a deferred replay. */
        private fun notificationNavigationData(
            action: NavigationAction?,
            notificationId: String?
        ): HashMap<String, String> {
            val data = hashMapOf(
                "timestamp" to DateTimeFormatter.ISO_INSTANT.format(Instant.now())
            )
            if (notificationId != null) {
                data["notification_id"] = notificationId
            }
            when (action) {
                is NavigationAction.DeepLink -> {
                    data["type"] = "deep_link"
                    data["url"] = action.url
                }
                is NavigationAction.Screen -> {
                    data["type"] = "screen"
                    data["screen_name"] = action.name
                    action.data?.let { data["screen_data"] = JSONObject(it).toString() }
                }
                is NavigationAction.RichLanding -> {
                    data["type"] = "rich_landing"
                    data["url"] = action.url
                }
                is NavigationAction.ClickAction -> {
                    data["type"] = "click_action"
                    data["click_action"] = action.action
                }
                null -> {
                    data["type"] = "default"
                }
            }
            return data
        }

        /**
         * Opens [url] in an in-app Custom Tabs browser (rich landing). Convenience wrapper around
         * [DashXBrowser.openRichLanding] for host apps that want to present a URL in-app outside
         * the notification flow.
         */
        fun openRichLanding(context: Context, url: String) {
            DashXBrowser.openRichLanding(context, url)
        }

        /**
         * Records a `Deep Link Opened` analytics event. Call when a deep link is opened (for example from a
         * push notification tap or an App Link); notification taps are tracked automatically by the SDK when
         * the default handling opens a URL. A link with utm_* parameters also sets the campaign, as
         * [setCampaignFromUrl] does.
         */
        fun processDeepLink(uri: Uri, source: String? = null) {
            trackDeepLink(uri, deepLinkData(uri, source))
        }

        /**
         * Tracks `Deep Link Opened` with the link's campaign. Recording the event and taking up the
         * link's campaign are one step, as in the web SDK, so a concurrent link can't swap campaigns.
         */
        private fun trackDeepLink(uri: Uri, data: HashMap<String, String>) {
            val landing = CampaignSession.campaignFromUrl(uri.toString())
            if (!isConfigured()) {
                // track() drops the event, so it is no session activity; the link's campaign waits for the next event.
                landing?.let { campaignSession.set(it, System.currentTimeMillis()) }
                trackJob(EVENT_DEEP_LINK_OPENED, data)
                return
            }
            val now = System.currentTimeMillis()
            val campaign = campaignSession.touch(now, landing = landing)
            trackJob(EVENT_DEEP_LINK_OPENED, data, occurredAt = now, campaignSnapshot = CampaignSnapshot(campaign))
        }

        /** Tracks `Deep Link Opened` when configured, else persists it. See [trackMessageOrPersist]. */
        internal fun processDeepLinkOrPersist(context: Context, uri: Uri, source: String?) {
            val data = deepLinkData(uri, source)
            if (isConfigured()) {
                trackDeepLink(uri, data)
            } else {
                DashXLog.d(tag, "DashX not configured; deferring deep-link event")
                // Saved now, so the campaign outlives a process that ends before configure(), and
                // kept with the event, as the web SDK's events keep the campaign they were tracked with.
                persistForReplay { campaignSession.attach(CampaignSession.preferences(context)) }
                val campaign = campaignSession.touch(
                    System.currentTimeMillis(),
                    landing = CampaignSession.campaignFromUrl(uri.toString())
                )
                persistForReplay {
                    PendingNotificationTracker.enqueueEvent(context, EVENT_DEEP_LINK_OPENED, data, campaign)
                }
            }
        }

        private fun deepLinkData(uri: Uri, source: String?): HashMap<String, String> {
            val data = hashMapOf(
                "url" to uri.toString(),
                "timestamp" to DateTimeFormatter.ISO_INSTANT.format(Instant.now())
            )
            if (source != null) {
                data["source"] = source
            }
            return data
        }

        private fun isFirebaseAvailable(): Boolean = pushSubscriptionCalls.isFirebaseAvailable()

        /**
         * What the push subscription calls outside the SDK: Firebase and the two mutations. Seamed so
         * the ordering of subscribes and unsubscribes is testable without Firebase or a server.
         */
        internal class PushSubscriptionCalls(
            val isFirebaseAvailable: () -> Boolean,
            /** Deletes the Firebase token; returns the failure's message, or null when it was deleted. */
            val deleteFirebaseToken: suspend () -> String?,
            /** Asks Firebase for the device's token and hands it to the callback, or null on failure. */
            val requestFirebaseToken: (onResult: (String?) -> Unit) -> Unit,
            val subscribe: suspend (SubscribeContactMutation) -> ApolloResponse<SubscribeContactMutation.Data>,
            val unsubscribe: suspend (UnsubscribeContactMutation) -> ApolloResponse<UnsubscribeContactMutation.Data>
        )

        private fun defaultPushSubscriptionCalls() = PushSubscriptionCalls(
            isFirebaseAvailable = {
                try {
                    // Looked up without initializing it: a broken Firebase setup must not throw
                    // into subscribe(), unsubscribe() or reset().
                    Class.forName("com.google.firebase.messaging.FirebaseMessaging", false, DashX::class.java.classLoader)
                    true
                } catch (_: Throwable) {
                    false
                }
            },
            deleteFirebaseToken = { deleteFirebaseToken() },
            requestFirebaseToken = { onResult ->
                try {
                    FirebaseMessaging.getInstance().token.addOnCompleteListener(OnCompleteListener { task ->
                        if (!task.isSuccessful) {
                            DashXLog.e(
                                tag, "FirebaseMessaging.getInstance().getToken() failed: ${task.exception}"
                            )
                            onResult(null)
                            return@OnCompleteListener
                        }

                        val newToken = task.result

                        if (newToken == null) {
                            DashXLog.e(tag, "Didn't receive any token from Firebase.")
                            onResult(null)
                            return@OnCompleteListener
                        }

                        onResult(newToken)
                    })
                } catch (t: Throwable) {
                    // Firebase Messaging may be on the classpath while the default FirebaseApp is
                    // uninitialized in this process; handle synchronously so both immediate and
                    // deferred subscribe() paths fail safely instead of crashing an SDK coroutine.
                    DashXLog.e(
                        tag,
                        "FirebaseMessaging.getInstance().getToken() failed: ${t.message ?: t::class.java.simpleName}"
                    )
                    onResult(null)
                }
            },
            subscribe = { apolloClient.mutation(it).execute() },
            unsubscribe = { apolloClient.mutation(it).execute() }
        )

        @Volatile internal var pushSubscriptionCalls = defaultPushSubscriptionCalls()

        internal fun resetPushSubscriptionCallsForTesting() {
            pushSubscriptionCalls = defaultPushSubscriptionCalls()
            synchronized(subscribeStateLock) {
                pendingTokenDeletions.forEach { it.complete(Unit) }
                pendingTokenDeletions.clear()
            }
        }

        fun subscribe() {
            if (!isFirebaseAvailable()) {
                DashXLog.e(tag, "Firebase is not available. Add firebase-messaging to your dependencies.")
                return
            }
            if (context == null) {
                DashXLog.e(tag, "subscribe: context is null, configure() must be called first")
                return
            }

            // Taken now, not when Firebase answers: an unsubscribe, reset() or account switch
            // made while the token is fetched drops this subscribe instead of being undone by it.
            val (session, wasReady, callSnapshot) = captureCall()
            val callGen = subscribeGeneration.get()
            fun requestTokenAndSubscribe() {
                try {
                    pushSubscriptionCalls.requestFirebaseToken { token ->
                        if (token != null) {
                            subscribeInternal(token, session, wasReady, callSnapshot, callGen)
                        }
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    DashXLog.e(tag, "Failed to request Firebase token: ${t.message ?: t::class.java.simpleName}")
                }
            }

            val pendingDeletions = synchronized(subscribeStateLock) { pendingTokenDeletions.toList() }
            if (pendingDeletions.isEmpty() && wasReady) {
                requestTokenAndSubscribe()
                return
            }

            // An unsubscribe has yet to delete this device's token, as after reset() while the
            // storage lane is busy, or the load may find one an earlier process's reset() left
            // undone: asked now, Firebase would hand back the token about to be deleted, and the
            // subscribe would register a dead one.
            coroutineScope.launch {
                if (!wasReady) session.ready.await()
                val allPending = synchronized(subscribeStateLock) {
                    (pendingDeletions + pendingTokenDeletions).distinct()
                }
                allPending.forEach { it.await() }
                if (subscribeGeneration.get() != callGen) return@launch
                requestTokenAndSubscribe()
            }
        }

        /**
         * Subscribe this device for push notifications using an already-known FCM token.
         * Useful when integrating with an app's own [FirebaseMessagingService.onNewToken].
         */
        fun subscribe(token: String) {
            DashXLog.d(tag, "Subscribing with token.")

            if (context == null) {
                DashXLog.e(tag, "subscribe: context is null, configure() must be called first")
                return
            }

            val (session, wasReady, callSnapshot) = captureCall()
            subscribeInternal(token, session, wasReady, callSnapshot, subscribeGeneration.get())
        }

        /** A rotated FCM token: re-subscribes an identified account, as [subscribe] does. */
        internal fun onNewPushToken(token: String) {
            val (session, wasReady, callSnapshot) = captureCall()
            val callGen = subscribeGeneration.get()
            if (wasReady) {
                if (callSnapshot.uid != null) subscribeInternal(token, session, true, callSnapshot, callGen)
                return
            }
            // Whether the account is identified is known only once storage has loaded.
            coroutineScope.launch {
                val (uid, _) = resolveCallIdentity(session, callSnapshot, session.ready.await())
                if (uid != null && subscribeGeneration.get() == callGen && !hasActiveUnsubscribe) {
                    subscribeInternal(token, session, false, callSnapshot, callGen)
                }
            }
        }

        /**
         * The subscribe behind [subscribe] and [onNewPushToken], for the identity and
         * [subscribeGeneration] captured when it was called. Its preference reads run on the
         * storage lane, after the load and after any unsubscribe called before it.
         */
        private fun subscribeInternal(
            token: String,
            session: StorageSession,
            wasReady: Boolean,
            callSnapshot: AccountSnapshot,
            callGen: Int
        ) {
            val ctx = context ?: return
            coroutineScope.launch(storageDispatcher) {
                try {
                    val loaded = if (wasReady) null else session.ready.await()
                    val (uid, anonymousUid) =
                        if (loaded == null) callSnapshot.uid to callSnapshot.anonymousUid
                        else resolveCallIdentity(session, callSnapshot, loaded)

                    if (subscribeGeneration.get() != callGen || hasActiveUnsubscribe) return@launch

                    // The device's owner changed since the call: a switch or reset, or, during the
                    // load, an identity other than the stored one this call was made under, or a
                    // logout of the stored user, even if they have signed in again since. Signing
                    // in from an anonymous account is not a change of owner.
                    val now = account.get()
                    val switchedOwner =
                        now.sessionGeneration != callSnapshot.sessionGeneration ||
                            (loaded != null && storedUserLeft(session, callSnapshot, now, loaded.uid))
                    if (switchedOwner) return@launch

                    val sharedPrefs = getDashXSharedPreferences(ctx)
                    val savedToken = sharedPrefs.getStringOrNull(SHARED_PREFERENCES_KEY_DEVICE_TOKEN)
                    val savedLibraryVersion =
                        sharedPrefs.getStringOrNull(SHARED_PREFERENCES_KEY_SUBSCRIBED_LIBRARY_VERSION)

                    val savedAccountUid = sharedPrefs.subscribedAccountUid(orElse = null)

                    // Cache-hit gate. Skip only when both token AND library version
                    // match — otherwise an SDK upgrade never refreshes the contact's
                    // device_uid / library metadata. Ad-info is gated separately so
                    // the async [getAdvertisingInfo] doesn't block the core path.
                    // And only for the account it was subscribed for: after a switch made
                    // without reset(), the same token is still recorded for the account before.
                    if (savedToken == token &&
                        savedLibraryVersion == BuildConfig.VERSION_NAME &&
                        savedAccountUid == uid
                    ) {
                        DashXLog.d(tag, "Already subscribed: $savedToken")
                        return@launch
                    }

                    runSubscribeMutation(
                        ctx,
                        token,
                        expectedGeneration = callGen,
                        accountUid = uid,
                        accountAnonymousUid = anonymousUid
                    )
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    DashXLog.e(tag, "Subscribe failed before dispatch: ${t.message}")
                }
            }
        }

        /**
         * Increments the in-flight count and, on 0→1, allocates the deferred
         * [unsubscribe] awaits.
         */
        private fun beginSubscribeMutation() {
            synchronized(subscribeStateLock) {
                if (inFlightSubscribeCount.getAndIncrement() == 0) {
                    inFlightSubscribesIdle = CompletableDeferred()
                }
            }
        }

        /**
         * Decrements the in-flight count. On 1→0, completes the deferred
         * [unsubscribe] is waiting on. MUST run on every exit path of
         * [runSubscribeMutation] or unsubscribe hangs.
         */
        private fun endSubscribeMutation() {
            synchronized(subscribeStateLock) {
                if (inFlightSubscribeCount.decrementAndGet() == 0) {
                    inFlightSubscribesIdle?.complete(Unit)
                    inFlightSubscribesIdle = null
                }
            }
        }

        private fun releaseActiveUnsubscribeGuard(flightId: Int) = synchronized(subscribeStateLock) {
            activeUnsubscribeFlights.remove(flightId)
            hasActiveUnsubscribe = activeUnsubscribeFlights.isNotEmpty()
        }

        private fun finishPendingTokenDeletion(done: CompletableDeferred<Unit>) {
            synchronized(subscribeStateLock) { pendingTokenDeletions.remove(done) }
            done.complete(Unit)
        }

        /**
         * A push token the backend holds for this device, with the account it was subscribed for:
         * an unsubscribe that takes it from another one in flight sends it for that account, not its own.
         */
        private data class SubscribedToken(val token: String, val accountUid: String?, val accountAnonymousUid: String?)

        private fun takeStaleSubscribedTokens(): List<SubscribedToken> = synchronized(subscribeStateLock) {
            staleSubscribedTokens.toList().also { staleSubscribedTokens.clear() }
        }

        /**
         * Backfills `device_advertising_uid` + `is_device_ad_tracking_enabled`
         * onto the existing contact row. Called by [getAdvertisingInfo] once
         * the async fetch resolves. No-op when there's no saved token, the
         * version marker is current, or another backfill is in flight
         * (in which case the pending latch re-fires it on release).
         */
        internal fun refreshSubscriptionDeviceInfo() {
            if (hasActiveUnsubscribe) return
            val ctx = context ?: return
            coroutineScope.launch(storageDispatcher) {
                try {
                    awaitStorageReady()
                    if (hasActiveUnsubscribe) return@launch
                    // Before the saved token is read, so the token can never be newer than the
                    // generation it is sent under.
                    val callGen = subscribeGeneration.get()
                    val sharedPrefs = getDashXSharedPreferences(ctx)
                    val savedToken = sharedPrefs.getStringOrNull(SHARED_PREFERENCES_KEY_DEVICE_TOKEN) ?: return@launch
                    val syncedAdInfoVersion =
                        sharedPrefs.getStringOrNull(SHARED_PREFERENCES_KEY_SUBSCRIBED_AD_INFO_VERSION)
                    if (syncedAdInfoVersion == BuildConfig.VERSION_NAME) return@launch
                    // Only for the account the token was subscribed for: sent for another, the
                    // backfill would subscribe an account that never asked to be. Before the
                    // in-flight flag, so a skipped refresh cannot hold up the next one.
                    val current = account.get()
                    val subscribedFor =
                        sharedPrefs.getStringOrNull(SHARED_PREFERENCES_KEY_SUBSCRIBED_ACCOUNT_UID) ?: return@launch
                    if (subscribedFor.ifEmpty { null } != current.uid) return@launch
                    if (!isSubscriptionDeviceInfoRefreshInFlight.compareAndSet(false, true)) {
                        subscriptionDeviceInfoRefreshPending.set(true)
                        return@launch
                    }
                    DashXLog.d(tag, "Backfilling advertising info for existing subscription.")
                    runSubscribeMutation(
                        ctx,
                        savedToken,
                        isAdInfoRefresh = true,
                        expectedGeneration = callGen,
                        accountUid = current.uid,
                        accountAnonymousUid = current.anonymousUid
                    )
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    DashXLog.e(tag, "Advertising info backfill failed before dispatch: ${t.message}")
                }
            }
        }

        /**
         * Sends the subscribe for [accountUid] / [accountAnonymousUid], the identity its caller
         * resolved, and on success records the token in the preferences. Called on the storage lane.
         * A [subscribeGeneration] other than [expectedGeneration] means an unsubscribe ran through
         * since the caller's snapshot: nothing is sent, or, after the response, nothing is recorded.
         */
        private fun runSubscribeMutation(
            ctx: Context,
            token: String,
            isAdInfoRefresh: Boolean = false,
            expectedGeneration: Int,
            accountUid: String?,
            accountAnonymousUid: String?
        ) {
            // Increment-before-flag-read order: guarantees any unsubscribe
            // that observes no in-flight subscribe was not raced by this one,
            // so its wait on [inFlightSubscribesIdle] can't miss this mutation.
            beginSubscribeMutation()

            // Idempotent cleanup — guards against double-decrementing the
            // in-flight count when both the completion handler and a
            // synchronous catch path try to release.
            val released = AtomicBoolean(false)
            fun releaseMutation() {
                if (!released.compareAndSet(false, true)) return
                endSubscribeMutation()
                if (isAdInfoRefresh) {
                    isSubscriptionDeviceInfoRefreshInFlight.set(false)
                    // Re-fire if an ad-info change latched a pending request
                    // during our round-trip. Invalidate the version marker
                    // first so the re-run doesn't short-circuit on the
                    // (now-stale) version the success branch just wrote.
                    if (subscriptionDeviceInfoRefreshPending.compareAndSet(true, false)) {
                        coroutineScope.launch(storageDispatcher) {
                            runCatching {
                                context?.let { c ->
                                    getDashXSharedPreferences(c).edit()
                                        .remove(SHARED_PREFERENCES_KEY_SUBSCRIBED_AD_INFO_VERSION)
                                        .apply()
                                }
                            }.onFailure { DashXLog.e(tag, "Failed to reset the advertising info marker: ${it.message}") }
                            refreshSubscriptionDeviceInfo()
                        }
                    }
                }
            }

            // Closes the window where a subscribe passed its caller's gate
            // but hadn't hit the wire yet. The early-return runs before any
            // Job is launched, so no completion handler can fire — explicit
            // cleanup is the only path here.
            if (subscribeGeneration.get() != expectedGeneration || hasActiveUnsubscribe) {
                DashXLog.d(tag, "Skipping subscribe mutation: unsubscribe is in flight.")
                releaseMutation()
                return
            }

            // Catches synchronous throws from anywhere in mutation construction
            // before the Job is launched — otherwise the in-flight count would
            // stay incremented and the next unsubscribe would hang.
            try {
                val name = Settings.Global.getString(
                    ctx.contentResolver, Settings.Global.DEVICE_NAME
                ) ?: runCatching {
                    // "bluetooth_name" is a hidden/unsupported secure setting.
                    // Reading it throws SecurityException on API 31+ for apps
                    // targeting >31, so degrade to null rather than aborting
                    // (or crashing) subscribe over optional device-name metadata.
                    Settings.Secure.getString(ctx.contentResolver, "bluetooth_name")
                }.getOrNull()

                val packageInfo = runCatching { getPackageInfo(ctx) }.getOrNull()
                val appName = packageInfo?.applicationInfo?.loadLabel(ctx.packageManager)?.toString()
                val appVersion = packageInfo?.versionName
                val metadata = buildJsonObject {
                    put("app", buildJsonObject {
                        put("identifier", ctx.packageName)
                        appName?.let { put("name", it) }
                        appVersion?.let { put("version", it) }
                    })
                    put("library", buildJsonObject {
                        put("name", BuildConfig.LIBRARY_NAME)
                        put("version", BuildConfig.VERSION_NAME)
                    })
                }

                val mutation = SubscribeContactMutation(
                    input = SubscribeContactInput(
                        accountUid = accountUid?.let { Optional.Present(it) } ?: Optional.Absent,
                        accountAnonymousUid = accountAnonymousUid?.let { Optional.Present(it) } ?: Optional.Absent,
                        name = name?.let { Optional.Present(it) } ?: Optional.Absent,
                        kind = ContactKind.ANDROID,
                        value = token,
                        userAgent = getAppUserAgent().takeIf { it.isNotEmpty() }
                            ?.let { Optional.Present(it) } ?: Optional.Absent,
                        osName = Optional.Present("Android"),
                        osVersion = Optional.Present(Build.VERSION.RELEASE),
                        deviceManufacturer = Optional.Present(Build.MANUFACTURER),
                        deviceModel = Optional.Present(Build.MODEL),
                        deviceUid = getDeviceId(ctx).takeIf { it.isNotEmpty() }
                            ?.let { Optional.Present(it) } ?: Optional.Absent,
                        deviceAdvertisingUid = getStoredAdvertisingId(ctx).takeIf { it.isNotEmpty() }
                            ?.let { Optional.Present(it) } ?: Optional.Absent,
                        isDeviceAdTrackingEnabled = Optional.Present(isAdTrackingEnabled(ctx)),
                        metadata = Optional.Present(metadata)
                    )
                )

                // No host callback follows, so the response is handled here rather than on the
                // callback dispatcher, and the preference write goes to the storage lane.
                val job = coroutineScope.launch(Dispatchers.IO) {
                    val response = try {
                        pushSubscriptionCalls.subscribe(mutation)
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        DashXLog.e(tag, "Failed to subscribe: ${t.message ?: t::class.java.simpleName}")
                        return@launch
                    }
                    val failed = hasApolloErrors(response.errors, response.exception) { error ->
                        DashXLog.e(tag, "Failed to subscribe: ${error.message}")
                    }
                    if (failed) return@launch

                    // Written before the in-flight count is released, so an unsubscribe waiting
                    // on this subscribe finds the token it has to clear.
                    withContext(storageDispatcher) {
                        // Before the gate below: reset() moves that generation before it marks
                        // its logout, so a mark this misses is one the gate has already seen.
                        val markedAt = LogoutMarker.generation()
                        // Gate on generation rather than [hasActiveUnsubscribe]
                        // so a response landing AFTER unsubscribe has fully
                        // returned is still recognized as stale.
                        if (subscribeGeneration.get() != expectedGeneration) {
                            DashXLog.d(tag, "Subscribe response stale; skipping local cache write.")
                            // The backend has subscribed the token all the same. The unsubscribe
                            // that overtook this subscribe is waiting on it and unsubscribes it.
                            synchronized(subscribeStateLock) {
                                if (hasActiveUnsubscribe) {
                                    staleSubscribedTokens.add(SubscribedToken(token, accountUid, accountAnonymousUid))
                                }
                            }
                            return@withContext
                        }
                        runCatching {
                            context?.let { c ->
                                getDashXSharedPreferences(c).edit().apply {
                                    putString(SHARED_PREFERENCES_KEY_DEVICE_TOKEN, token)
                                    putString(SHARED_PREFERENCES_KEY_SUBSCRIBED_ACCOUNT_UID, accountUid ?: "")
                                    putString(
                                        SHARED_PREFERENCES_KEY_SUBSCRIBED_LIBRARY_VERSION,
                                        BuildConfig.VERSION_NAME
                                    )
                                    // Hold off the ad-info marker until the async
                                    // fetch resolves — otherwise the next refresh
                                    // would short-circuit on a version match for
                                    // empty ad-info.
                                    if (hasAdvertisingInfoBeenFetched(c)) {
                                        putString(
                                            SHARED_PREFERENCES_KEY_SUBSCRIBED_AD_INFO_VERSION,
                                            BuildConfig.VERSION_NAME
                                        )
                                    }
                                }.apply()
                                // Not for a backfill, which records again the token already there.
                                if (!isAdInfoRefresh) LogoutMarker.subscriptionRecorded(c, markedAt)
                            }
                        }.onFailure { DashXLog.e(tag, "Failed to record the subscription: ${it.message}") }
                    }
                    DashXLog.d(tag, response.data?.subscribeContact?.toString())
                }
                job.invokeOnCompletion { releaseMutation() }
            } catch (t: Throwable) {
                // No Job was launched, so no completion handler fires — release
                // explicitly. [releaseMutation] is idempotent.
                DashXLog.e(tag, "Subscribe pre-dispatch failed: ${t.message}")
                releaseMutation()
            }
        }

        /** The saved device token, with the account record kept beside it: absent, empty for anonymous, or a uid. */
        private class SavedSubscription(val token: String, private val recordedAccountUid: String?) {
            /** The account uid it was subscribed for; the caller's when none was recorded. */
            fun accountUid(callerUid: String?): String? =
                if (recordedAccountUid == null) callerUid else recordedAccountUid.ifEmpty { null }
        }

        /** Reads the saved device token and, when there is one, clears it and its version markers. */
        private fun takeSavedDeviceToken(ctx: Context): SavedSubscription? {
            val sharedPrefs = getDashXSharedPreferences(ctx)
            val savedToken = sharedPrefs.getStringOrNull(SHARED_PREFERENCES_KEY_DEVICE_TOKEN) ?: return null
            val recordedAccountUid = sharedPrefs.getStringOrNull(SHARED_PREFERENCES_KEY_SUBSCRIBED_ACCOUNT_UID)
            sharedPrefs.edit().apply { removeRecordedSubscription() }.apply()
            return SavedSubscription(savedToken, recordedAccountUid)
        }

        /**
         * Starts deleting the Firebase token under the storage scope so shutdown() does not stop
         * it, and at once: undispatched, the deletion is requested before this returns, then
         * completes off the storage lane. Returns the failure's message, or null on success.
         */
        private fun startFirebaseTokenDeletion(): Deferred<String?> =
            storageScope.async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                try {
                    pushSubscriptionCalls.deleteFirebaseToken()
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    t.message ?: t::class.java.simpleName
                }
            }

        /** Deletes the Firebase token; returns the failure's message, or null when it was deleted. */
        private suspend fun deleteFirebaseToken(): String? {
            val failure = CompletableDeferred<String?>()
            try {
                FirebaseMessaging.getInstance().deleteToken()
                    .addOnCompleteListener(OnCompleteListener { task ->
                        failure.complete(
                            if (task.isSuccessful) null else task.exception?.message ?: "unknown error"
                        )
                    })
            } catch (e: Exception) {
                failure.complete(e.message ?: "unknown error")
            }
            return failure.await()
        }

        /**
         * Unsubscribe the current device's FCM token from DashX push.
         *
         * The optional [onSuccess] callback receives a [Boolean] indicating
         * whether the backend found and updated a matching subscribed
         * contact:
         *  - `true` — contact was found and unsubscribed.
         *  - `false` — non-error outcome meaning "no matching contact
         *    found"; typically the anonymous UID rotated since subscribe,
         *    the FCM token is stale, or the contact was already
         *    unsubscribed. From the end-user's perspective the device ends
         *    up unsubscribed in both cases; the boolean is useful for
         *    diagnostics and analytics.
         *
         * The optional [onError] callback fires for SDK-state problems
         * (Firebase dependency missing, `configure()` not yet called) and
         * transport failures (Firebase token-delete failure, GraphQL or
         * network errors). These are distinct from `success: false` so
         * callers can branch on the kind of outcome — and so [onSuccess]'s
         * boolean stays a clean signal for legitimate non-error outcomes
         * only. Both callbacks are nullable; pass either, both, or neither.
         */
        fun unsubscribe(
            onSuccess: ((Boolean) -> Unit)? = null,
            onError: ((DashXError) -> Unit)? = null,
        ) {
            if (!isFirebaseAvailable()) {
                DashXLog.e(tag, "Firebase is not available. Add firebase-messaging to your dependencies.")
                onError?.let {
                    coroutineScope.launch(callbackDispatcher) {
                        hostCallback {
                            it(DashXError.NotConfigured("Firebase is not available. Add firebase-messaging to your dependencies."))
                        }
                    }
                }
                return
            }

            val ctx = context ?: run {
                DashXLog.e(tag, "unsubscribe: context is null, configure() must be called first")
                onError?.let {
                    coroutineScope.launch(callbackDispatcher) { hostCallback { it(DashXError.NotConfigured()) } }
                }
                return
            }

            val (session, wasReady, callSnapshot) = captureCall()
            val flightId = unsubscribeFlightId.incrementAndGet()
            val deletionDone = CompletableDeferred<Unit>()
            // One step under the lock: a subscribe is either already counted in the deferred
            // captured here, or finds the guard set and the generation moved.
            val inFlightSubscribes = synchronized(subscribeStateLock) {
                activeUnsubscribeFlights.add(flightId)
                hasActiveUnsubscribe = true
                // Bumped so an in-flight subscribe response landing after the guard
                // clears still recognizes itself as stale and skips the cache write.
                subscribeGeneration.incrementAndGet()
                pendingTokenDeletions.add(deletionDone)
                inFlightSubscribesIdle
            }
            val callScope = coroutineScope

            // One operation owns the entire unsubscribe. Local cleanup (clearing the saved token
            // and deleting the Firebase token) runs on storageScope so shutdown() does not cut it
            // short; backend mutations and host callbacks run on callScope so shutdown() cancels them.
            storageScope.launch {
                try {
                    // Phase 1 (on storageDispatcher, ahead of any subscribe called after this):
                    val saved = try {
                        takeSavedDeviceToken(ctx)
                    } catch (t: Throwable) {
                        val message = "Failed to clear the recorded push subscription: ${t.message ?: t::class.java.simpleName}"
                        DashXLog.e(tag, message)
                        releaseActiveUnsubscribeGuard(flightId)
                        finishPendingTokenDeletion(deletionDone)
                        callScope.launch(callbackDispatcher) { hostCallback { onError?.invoke(DashXError.NetworkError(message)) } }
                        return@launch
                    }

                    val savedToken = saved?.token
                    if (savedToken == null && inFlightSubscribes == null) {
                        // Released here, still on the lane, so a subscribe queued right behind this goes through.
                        releaseActiveUnsubscribeGuard(flightId)
                        finishPendingTokenDeletion(deletionDone)
                        reportNothingToUnsubscribe(callScope, onSuccess)
                        return@launch
                    }

                    // Start Firebase deletion promptly while on the lane when a token is already known.
                    val initialDeletion = savedToken?.let { startFirebaseTokenDeletion() }

                    // Phase 2 (off storageDispatcher; local cleanup still survives shutdown()):
                    withContext(Dispatchers.IO) {
                        val staleTokens = LinkedHashSet<SubscribedToken>()
                        var inFlightDrained = false
                        suspend fun drainInFlightSubscribes() {
                            if (inFlightDrained) return
                            inFlightDrained = true
                            inFlightSubscribes?.await()
                            // A subscribe this call overtook records nothing: its token is among these.
                            staleTokens.addAll(takeStaleSubscribedTokens())
                        }

                        val firebaseDeletion = initialDeletion ?: run {
                            inFlightSubscribes?.await()
                            // After a shutdown() what is recorded from here on is the next session's.
                            if (!callScope.isActive) return@withContext
                            drainInFlightSubscribes()
                            if (staleTokens.isEmpty()) {
                                releaseActiveUnsubscribeGuard(flightId)
                                finishPendingTokenDeletion(deletionDone)
                                reportNothingToUnsubscribe(callScope, onSuccess)
                                return@withContext
                            }
                            startFirebaseTokenDeletion()
                        }

                        val firebaseFailure = firebaseDeletion.await()

                        // Phase 3 (backend cleanup & terminal callback — cancelled by shutdown()):
                        if (!callScope.isActive) return@withContext
                        callScope.launch(Dispatchers.IO) {
                            val (uid, anonymousUid) =
                                if (wasReady) callSnapshot.uid to callSnapshot.anonymousUid
                                else resolveCallIdentity(session, callSnapshot, session.ready.await())

                            if (firebaseFailure != null) {
                                DashXLog.e(tag, "FirebaseMessaging.getInstance().deleteToken() failed: $firebaseFailure")
                                withContext(callbackDispatcher) {
                                    hostCallback {
                                        onError?.invoke(DashXError.NetworkError("Firebase deleteToken failed: $firebaseFailure"))
                                    }
                                }
                            }
                            // After a Firebase failure the backend is still cleaned up, best effort:
                            // the local cache is already cleared, so without this it would linger
                            // Subscribed with no retry handle. The consumer has had its onError,
                            // with the guard still held, as the unsubscribe is not over.
                            val reportResult = firebaseFailure == null

                            // Subscribes started before this call drain first — required so the
                            // backend sees subscribe → unsubscribe in order.
                            drainInFlightSubscribes()

                            val tokens = LinkedHashSet<SubscribedToken>()
                            // For the account it was subscribed for: a switch made without a
                            // subscribe() leaves the token recorded for the account before.
                            saved?.let { tokens.add(SubscribedToken(it.token, it.accountUid(uid), anonymousUid)) }
                            tokens.addAll(staleTokens)

                            var anyUnsubscribed = false
                            var failed = false
                            var firstError: DashXError? = null
                            for ((token, tokenUid, tokenAnonymousUid) in tokens) {
                                val mutation = UnsubscribeContactMutation(
                                    input = UnsubscribeContactInput(
                                        accountUid = tokenUid?.let { Optional.Present(it) } ?: Optional.Absent,
                                        accountAnonymousUid = tokenAnonymousUid?.let { Optional.Present(it) } ?: Optional.Absent,
                                        value = token
                                    )
                                )
                                val response = try {
                                    pushSubscriptionCalls.unsubscribe(mutation)
                                } catch (t: Throwable) {
                                    if (t is CancellationException) throw t
                                    val errorMsg = "Mutation execute failed: ${t.message ?: t::class.java.simpleName}"
                                    DashXLog.e(tag, errorMsg)
                                    failed = true
                                    if (firstError == null) firstError = DashXError.NetworkError(errorMsg)
                                    continue
                                }
                                val rejected = hasApolloErrors(response.errors, response.exception) { error ->
                                    if (firstError == null) firstError = error
                                }
                                if (rejected) {
                                    failed = true
                                } else {
                                    val success = response.data?.unsubscribeContact?.success ?: false
                                    DashXLog.d(tag, "Unsubscribed $token (success=$success).")
                                    if (success) anyUnsubscribed = true
                                }
                            }

                            // Released before the host hears of it, so a subscribe from the callback goes through.
                            releaseActiveUnsubscribeGuard(flightId)
                            finishPendingTokenDeletion(deletionDone)
                            if (reportResult) {
                                val error = firstError
                                withContext(callbackDispatcher) {
                                    hostCallback {
                                        if (!failed) onSuccess?.invoke(anyUnsubscribed)
                                        else if (error != null) onError?.invoke(error)
                                    }
                                }
                            }
                        }.join()
                    }
                } finally {
                    releaseActiveUnsubscribeGuard(flightId)
                    finishPendingTokenDeletion(deletionDone)
                }
            }
        }

        /**
         * Legitimate "nothing to unsubscribe" — same semantics as the backend's "no matching
         * contact" path. Surfaced as success(false), not an error.
         */
        private fun reportNothingToUnsubscribe(callScope: CoroutineScope, onSuccess: ((Boolean) -> Unit)?) {
            DashXLog.d(tag, "unsubscribe() called without subscribing first")
            // On the scope of the call, so nothing is reported once shutdown() has ended it.
            onSuccess?.let {
                callScope.launch(callbackDispatcher) { hostCallback { it(false) } }
            }
        }

        internal fun applicationContext(): Context? = context

        internal fun launchCallback(block: suspend () -> Unit): Job =
            callbackScope.launch(callbackDispatcher) { block() }

        /** Final say on whether a DashX notification is displayed; defaults to display. */
        fun setNotificationDisplayDecider(decider: com.dashx.android.push.DashXNotificationDisplayDecider?) {
            com.dashx.android.push.DashXPush.displayDecider = decider
        }

        // ---- Live Notifications ----

        /**
         * Whether Android 16 may promote this app's Live Notifications to the status bar and lock screen.
         * False before Android 16, before [configure], and once the user turns promotion off.
         */
        fun canPostPromotedNotifications(): Boolean {
            val context = context ?: return false
            return Build.VERSION.SDK_INT >= 36 && Api36LiveNotificationHelper.canPostPromotedNotifications(context)
        }

        /**
         * Opens the system screen where the user allows Live Notifications to be promoted, or this app's
         * notification settings where there is none.
         */
        fun openPromotedNotificationSettings(context: Context) {
            val newTask = if (context is android.app.Activity) 0 else Intent.FLAG_ACTIVITY_NEW_TASK
            fun open(action: String) = context.startActivity(
                Intent(action).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName).addFlags(newTask)
            )
            if (Build.VERSION.SDK_INT >= 36 &&
                runCatching { open(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS) }.isSuccess
            ) {
                return
            }
            runCatching { open(Settings.ACTION_APP_NOTIFICATION_SETTINGS) }
                .onFailure { DashXLog.e(tag, "Cannot open notification settings: ${it.message}") }
        }

        /** Renders the Live Notifications of [notificationType] with [handler] instead of the SDK's notification. */
        fun registerLiveNotificationHandler(notificationType: String, handler: DashXLiveNotificationHandler) {
            LiveNotificationManager.registerHandler(notificationType, handler)
        }

        fun unregisterLiveNotificationHandler(notificationType: String) {
            LiveNotificationManager.unregisterHandler(notificationType)
        }

        /**
         * Shows a Live Notification the app starts itself, and records it in DashX for the identified user
         * so the server can update and end it on this device. Runs for 8 hours unless ended. Shows
         * nothing while the user's dismissal holds [notificationKey] on this device.
         */
        @JvmOverloads
        fun startLiveNotification(
            notificationKey: String,
            notificationType: String,
            state: JsonObject,
            attributes: JsonObject? = null,
            options: DashXLiveNotificationOptions = DashXLiveNotificationOptions.DEFAULT
        ) {
            val context = context ?: return DashXLog.e(tag, "configure() must be called before startLiveNotification()")
            options.invalidReason?.let { return DashXLog.e(tag, "startLiveNotification(): $it") }
            LiveNotificationManager.start(context, notificationKey, notificationType, state, attributes, options)
        }

        /**
         * Whether the user dismissed [notificationKey] on this device: a dismissal holds the key, or
         * the user dismissed its latest run, which has not ended since. False before [configure].
         */
        fun isLiveNotificationDismissed(notificationKey: String): Boolean {
            val context = context ?: return false
            return LiveNotificationManager.isDismissed(context, notificationKey)
        }

        /** Shows a new [state] for a Live Notification on this device only; DashX is not told. */
        fun updateLiveNotification(notificationKey: String, state: JsonObject) {
            val context = context ?: return DashXLog.e(tag, "configure() must be called before updateLiveNotification()")
            LiveNotificationManager.update(context, notificationKey, state)
        }

        /** Ends a Live Notification on this device only, showing [state] when given; DashX is not told. */
        @JvmOverloads
        fun endLiveNotification(
            notificationKey: String,
            state: JsonObject? = null,
            dismissPolicy: DashXLiveNotificationDismissPolicy = DashXLiveNotificationDismissPolicy.DEFAULT
        ) {
            val context = context ?: return DashXLog.e(tag, "configure() must be called before endLiveNotification()")
            LiveNotificationManager.end(context, notificationKey, state, dismissPolicy)
        }

        /** Manually flush the offline event queue. */
        fun flushEventQueue() {
            EventQueue.shared().flush()
        }

        fun getBaseUri(): String? {
            return baseURI
        }

        fun getPublicKey(): String? {
            return publicKey
        }

        fun getTargetEnvironment(): String? {
            return targetEnvironment
        }

        fun getIdentityToken(): String? {
            return account.get().identityToken
        }

        // ---- Suspend wrappers ----

        suspend fun identifyAsync(options: HashMap<String, String>? = null): Unit =
            awaitOperation { ok, err -> identifyJob(options, onSuccess = { ok(Unit) }, onError = err) }

        suspend fun trackAsync(event: String, data: HashMap<String, String>? = hashMapOf()): Unit =
            awaitOperation { ok, err -> trackJob(event, data, onSuccess = { ok(Unit) }, onError = err) }

        suspend fun trackMessageAsync(id: String, status: TrackMessageStatus): Unit =
            awaitOperation { ok, err ->
                trackMessageInternal(
                    id, status, DateTimeFormatter.ISO_INSTANT.format(Instant.now()),
                    onSuccess = { ok(Unit) }, onError = err
                )
            }

        suspend fun fetchRecordAsync(
            urn: String,
            preview: Boolean? = null,
            language: String? = null,
            fields: List<JsonObject>? = null,
            include: List<JsonObject>? = null,
            exclude: List<JsonObject>? = null
        ): JsonObject = awaitOperation { ok, err ->
            fetchRecordJob(urn, preview, language, fields, include, exclude, onSuccess = ok, onError = err)
        }

        suspend fun searchRecordsAsync(
            resource: String,
            filter: JsonObject? = null,
            order: List<JsonObject>? = null,
            limit: Int? = null,
            preview: Boolean? = null,
            language: String? = null,
            fields: List<JsonObject>? = null,
            include: List<JsonObject>? = null,
            exclude: List<JsonObject>? = null
        ): List<JsonObject> = awaitOperation { ok, err ->
            searchRecordsJob(resource, filter, order, limit, preview, language, fields, include, exclude, onSuccess = ok, onError = err)
        }
    }
}
