package com.dashx.android

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.pm.PackageInfoCompat
import com.apollographql.apollo.ApolloClient
import com.apollographql.apollo.api.ApolloResponse
import com.apollographql.apollo.api.Optional
import com.apollographql.apollo.api.Query
import com.apollographql.apollo.api.Mutation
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
            val tokenEpoch: Long = 0
        )

        internal val account = AtomicReference(AccountSnapshot(null, null, null, 0L))

        internal val isIdentified get() = account.get().uid != null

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
                    }
                    override fun onStop(owner: LifecycleOwner) {
                        lifecycleForeground = false
                        pushRuntime.setForeground(false)
                        realtimeRuntime?.onBackground()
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

        // Set at [unsubscribe] entry; checked by [refreshSubscriptionDeviceInfo]
        // so a [getAdvertisingInfo] completion landing mid-[reset] can't
        // resurrect the contact under the rotated identity.
        private val isUnsubscribeInFlight = AtomicBoolean(false)

        // Bumped at [unsubscribe] entry and in [shutdown]. Every unsubscribe
        // captures the post-increment value and only clears [isUnsubscribeInFlight]
        // when it still matches — so a stale [Job.invokeOnCompletion] from a
        // cancelled-by-shutdown unsubscribe can't disturb a new session's flag.
        private val unsubscribeFlightId = AtomicInteger(0)

        // Bumped at [unsubscribe] / [shutdown] entry. Each subscribe mutation
        // captures the value at start; on response, a mismatch means a
        // concurrent unsubscribe ran through and the cache markers must NOT
        // be written — even if [isUnsubscribeInFlight] has already cleared.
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
            this.baseURI = baseURI
            this.publicKey = publicKey
            this.targetEnvironment = targetEnvironment
            this.context = context
            callbackDispatcher?.let { this.callbackDispatcher = it }

            // Identity + Apollo client MUST be ready before SystemContext —
            // a cached Play Services result lets [getAdvertisingInfo] fire
            // [refreshSubscriptionDeviceInfo] synchronously, which would
            // otherwise issue an unauthenticated mutation.
            loadFromStorage()
            campaignSession.attach(CampaignSession.preferences(context))
            createGraphqlClient()
            SystemContext.configure(context)
            configureEventQueue(context)

            // Set before the flush below, or the replayed track()/trackMessage() calls would see an
            // unconfigured SDK and drop themselves.
            configured = true

            // Replay notification tracking captured before configure() ran. See [PendingNotificationTracker].
            PendingNotificationTracker.flush(context)

            registerLifecycleObserver()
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

        private fun configureEventQueue(context: Context) {
            val eventQueue = EventQueue.shared()
            eventQueue.configure(context)
            eventQueue.setTrackFunctions { event, dataJson, queuedUid, queuedAnonymousUid, enqueuedAt, campaign ->
                try {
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
                } catch (_: Throwable) {
                    false
                }
            }
            eventQueue.flush()
        }

        private fun loadFromStorage() {
            val ctx = context ?: run {
                DashXLog.e(tag, "loadFromStorage: context is null, configure() must be called first")
                return
            }
            val dashXSharedPreferences = getDashXSharedPreferences(ctx)
            // An unreadable value counts as missing: an unreadable uid leaves the user anonymous until
            // the next identify, rather than failing configure() on every launch.
            val uid = dashXSharedPreferences.getStringOrNull(SHARED_PREFERENCES_KEY_ACCOUNT_UID)
            var anonymousUid =
                dashXSharedPreferences.getStringOrNull(SHARED_PREFERENCES_KEY_ACCOUNT_ANONYMOUS_UID)
            val token = dashXSharedPreferences.getStringOrNull(SHARED_PREFERENCES_KEY_IDENTITY_TOKEN)

            val regenerated = anonymousUid.isNullOrEmpty()
            if (regenerated) anonymousUid = generateAccountAnonymousUid()
            account.updateAndGet { it.copy(uid = uid, anonymousUid = anonymousUid, identityToken = token) }
            if (regenerated) saveToStorage()
        }

        private fun saveToStorage() {
            val ctx = context ?: run {
                DashXLog.e(tag, "saveToStorage: context is null, configure() must be called first")
                return
            }
            val snapshot = account.get()
            getDashXSharedPreferences(ctx).edit().apply {
                putString(SHARED_PREFERENCES_KEY_ACCOUNT_UID, snapshot.uid)
                putString(SHARED_PREFERENCES_KEY_ACCOUNT_ANONYMOUS_UID, snapshot.anonymousUid)
                putString(SHARED_PREFERENCES_KEY_IDENTITY_TOKEN, snapshot.identityToken)
            }.apply()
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
                // [awaitInFlightSubscribesIdle] to a known worst-case wall
                // clock on flaky networks. Apollo's defaults aren't documented.
                .httpEngine(DefaultHttpEngine(15_000L, 30_000L))
                .addCustomScalarAdapter(JSON.type, JsonObjectScalarAdapter)
                // Read per request: the client is never rebuilt on identity change.
                .addHttpInterceptor(object : HttpInterceptor {
                    override suspend fun intercept(
                        request: HttpRequest,
                        chain: HttpInterceptorChain
                    ): HttpResponse {
                        val token = account.get().identityToken
                        return chain.proceed(
                            if (token == null) request
                            else request.newBuilder().addHeader("X-Identity-Token", token).build()
                        )
                    }
                })
                .addInterceptor(AuthRetryInterceptor())
                .apply {
                    publicKey?.let { addHttpHeader("X-Public-Key", it) }
                    targetEnvironment?.let { addHttpHeader("X-Target-Environment", it) }
                }
                .build()
        }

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
            onFinally: (() -> Unit)? = null,
            onSuccess: (ApolloResponse<D>) -> Unit
        ): Job {
            val job = coroutineScope.launch {
                val response: ApolloResponse<D>
                try {
                    response = apolloClient.mutation(mutation).execute()
                } catch (t: Throwable) {
                    // Mapped to NetworkError, cancellation would be lost on the cancelled job.
                    if (t is CancellationException) throw t
                    // Non-cancellation failures surface as onError. Under
                    // shutdown's cancellation, withContext propagates
                    // CancellationException out and the documented "no
                    // callbacks after cancel" contract holds; [onFinally]
                    // still runs via [Job.invokeOnCompletion].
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
            // [onFinally] runs on every termination (including cancellation),
            // giving subscribe-state callers a deterministic cleanup hook.
            // Public callers without [onFinally] preserve the "no callbacks
            // after shutdown" contract. Wrapped in try/catch per the
            // [Job.invokeOnCompletion] no-throw contract.
            onFinally?.let { hook ->
                job.invokeOnCompletion {
                    try {
                        hook()
                    } catch (e: Throwable) {
                        DashXLog.e(tag, "onFinally hook threw: ${e.message}")
                    }
                }
            }
            return job
        }

        internal fun <D : Query.Data> executeQuery(
            query: Query<D>,
            onError: ((DashXError) -> Unit)? = null,
            onFinally: (() -> Unit)? = null,
            onSuccess: (ApolloResponse<D>) -> Unit
        ): Job {
            val job = coroutineScope.launch {
                val response: ApolloResponse<D>
                try {
                    response = apolloClient.query(query).execute()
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
            onFinally?.let { hook ->
                job.invokeOnCompletion {
                    try {
                        hook()
                    } catch (e: Throwable) {
                        DashXLog.e(tag, "onFinally hook threw: ${e.message}")
                    }
                }
            }
            return job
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
                return coroutineScope.launch(callbackDispatcher) { onError?.invoke(DashXError.NetworkError("identify() requires a non-null options map")) }
            }

            val snapshot = account.get()
            val uid = if (options.containsKey(UserAttributes.UID)) {
                options[UserAttributes.UID]
            } else {
                snapshot.uid
            }

            val anonymousUid = if (options.containsKey(UserAttributes.ANONYMOUS_UID)) {
                options[UserAttributes.ANONYMOUS_UID]
            } else {
                snapshot.anonymousUid
            }

            val mutation = IdentifyAccountMutation(
                input = IdentifyAccountInput(
                    uid = Optional.Present(uid),
                    anonymousUid = Optional.Present(anonymousUid),
                    email = options[UserAttributes.EMAIL]?.let { Optional.Present(it) } ?: Optional.Absent,
                    phone = options[UserAttributes.PHONE]?.let { Optional.Present(it) } ?: Optional.Absent,
                    name = options[UserAttributes.NAME]?.let { Optional.Present(it) } ?: Optional.Absent,
                    firstName = options[UserAttributes.FIRST_NAME]?.let { Optional.Present(it) } ?: Optional.Absent,
                    lastName = options[UserAttributes.LAST_NAME]?.let { Optional.Present(it) } ?: Optional.Absent
                )
            )

            return executeMutation(mutation, onError) { result ->
                DashXLog.d(tag, result.data?.identifyAccount?.toString())
                onSuccess?.invoke()
            }
        }

        /**
         * Transitions:
         *  - no current identity → T0: waiting subscriptions are preserved and connect now
         *  - same uid, same token → no-op
         *  - same uid, null token while one is held → no-op: the held token is kept (use [reset] to clear)
         *  - same uid, new token → T1: sessions preserved, socket recycled
         *  - different uid (incl. → null) → T2: previous identity's chat work is terminated
         */
        fun setIdentity(uid: String?, token: String?) {
            val current = account.get()
            if (current.uid == uid && current.identityToken == token) return // no-op, even with a provider
            if (current.uid != null && current.uid == uid && token == null && current.identityToken != null) {
                DashXLog.d(tag, "setIdentity: keeping the held identity token for the current uid")
                return
            }

            val isActivation = current.uid == null && current.identityToken == null && uid != null
            val isRefresh = current.uid != null && current.uid == uid

            if (isActivation || isRefresh) {
                // T0 / T1: the session generation is unchanged — there is no prior authenticated
                // work to invalidate (T0) or it must survive (T1).
                account.updateAndGet {
                    it.copy(uid = uid, identityToken = token, tokenEpoch = it.tokenEpoch + 1)
                }
                // Supersede any in-flight provider load: awaiting retries get this token, and the
                // load's own result is stale under the new epoch.
                tokenLoadInFlight.getAndSet(null)?.complete(token)
            } else {
                endIdentitySession() // T2
                account.updateAndGet {
                    it.copy(
                        uid = uid,
                        identityToken = token,
                        sessionGeneration = it.sessionGeneration + 1,
                        tokenEpoch = it.tokenEpoch + 1
                    )
                }
            }

            saveToStorage()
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
            if (boundProvider != null || rejected == null) return false
            val before = account.getAndUpdate {
                if (it.identityToken != rejected) it else it.copy(identityToken = null, tokenEpoch = it.tokenEpoch + 1)
            }
            if (before.identityToken != rejected) return false
            DashXLog.i(tag, "Identity token expired with no provider bound; continuing unauthenticated")
            saveToStorage()
            realtimeRuntime?.onIdentityChanged()
            return true
        }

        /**
         * Registers a token provider for [uid]. Distinct from [setIdentity]: an overload taking a
         * nullable second parameter would be ambiguous from Java.
         */
        fun setIdentityTokenProvider(uid: String, provider: DashXTokenProvider) {
            val current = account.get()
            when {
                current.uid == null && current.identityToken == null -> { // T0
                    boundProvider = BoundProvider(uid, provider)
                    account.updateAndGet { it.copy(uid = uid, identityToken = null) }
                    saveToStorage()
                    publishDirect(ConnectionState.Connecting)
                    requestTokenLoad(forceRefresh = false)
                }
                current.uid == uid -> { // attach/replace for the current uid — not a transition
                    boundProvider = BoundProvider(uid, provider)
                    // Invalidate the predecessor's in-flight load.
                    tokenLoadInFlight.getAndSet(null)?.complete(null)
                    val authFailed = connectionState.value is ConnectionState.AuthenticationFailed
                    if (current.identityToken == null || authFailed) {
                        // A cached token under AuthenticationFailed IS the rejected token.
                        publishDirect(ConnectionState.Connecting)
                        requestTokenLoad(forceRefresh = authFailed && current.identityToken != null)
                    }
                }
                else -> { // T2 — switch
                    endIdentitySession()
                    boundProvider = BoundProvider(uid, provider)
                    account.updateAndGet {
                        it.copy(uid = uid, identityToken = null, sessionGeneration = it.sessionGeneration + 1)
                    }
                    saveToStorage()
                    publishDirect(ConnectionState.Connecting)
                    requestTokenLoad(forceRefresh = false)
                }
            }
        }

        /**
         * T2's teardown: cancel the previous identity's chat work and close its sessions. Persisted
         * identity and the push subscription are NOT touched — that is [reset].
         */
        private fun endIdentitySession() {
            boundProvider = null
            tokenLoadInFlight.getAndSet(null)?.complete(null)
            chatSessionJob.cancel()
            chatSessionJob = SupervisorJob()
            com.dashx.android.chat.ChatCoordinator.closeAllSessions()
            pushRuntime.clearVisible()
        }

        /**
         * Single-flight provider load. A result is stale — and discarded — if the session
         * generation or token epoch moved, or the provider was replaced, since the request. Only
         * the provider's first callback is accepted; a provider that never calls back times out to
         * [ConnectionState.AuthenticationFailed].
         *
         * The returned deferred completes AFTER the token is installed in the snapshot (or with
         * null on failure/staleness), so an awaiting retry never re-sends the rejected token.
         */
        private fun startOrJoinTokenLoad(forceRefresh: Boolean): CompletableDeferred<String?>? {
            val bound = boundProvider ?: return null
            while (true) {
                tokenLoadInFlight.get()?.let { return it } // join the in-flight load
                val fresh = CompletableDeferred<String?>()
                if (tokenLoadInFlight.compareAndSet(null, fresh)) {
                    launchTokenLoad(bound, forceRefresh, fresh)
                    return fresh
                }
            }
        }

        private fun launchTokenLoad(
            bound: BoundProvider,
            forceRefresh: Boolean,
            result: CompletableDeferred<String?>
        ) {
            val requestSnapshot = account.get()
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
                    snapshot.sessionGeneration == requestSnapshot.sessionGeneration &&
                        snapshot.tokenEpoch == requestSnapshot.tokenEpoch

                // Validate and install atomically: a switch between a separate check and the write
                // would install this token under the new account's uid.
                var installed = false
                if (token != null && boundProvider === bound) {
                    account.updateAndGet { current ->
                        installed = matchesRequest(current)
                        if (installed) current.copy(identityToken = token) else current // T1: generation unchanged
                    }
                }
                val stale = !installed && (boundProvider !== bound || !matchesRequest(account.get()))

                // Release the single-flight slot BEFORE completing the deferred. A waiter resumed
                // by the completion may request another load at once; if the slot still held this
                // finished deferred, that request would join it and take the stale result instead
                // of reaching the provider. The completion handler below remains the safety net
                // for the cancellation paths that never get here.
                tokenLoadInFlight.compareAndSet(result, null)

                if (installed) {
                    saveToStorage()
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

        private fun requestTokenLoad(forceRefresh: Boolean) {
            startOrJoinTokenLoad(forceRefresh)
        }

        /**
         * GraphQL retry hook: refresh the token and report whether a NEW token is installed. Joins
         * any in-flight load rather than stacking a second provider call.
         */
        internal suspend fun awaitTokenRefresh(): Boolean {
            val deferred = startOrJoinTokenLoad(forceRefresh = true) ?: return false
            return deferred.await() != null
        }

        /** Direct publish for states DashX itself owns (no runtime yet, or auth failures). */
        private fun publishDirect(state: ConnectionState) {
            if (mutableConnectionState.value == state) return
            mutableConnectionState.value = state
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

            endIdentitySession()

            // One step with the identity change, so no event pairs the old campaign with the new identity.
            synchronized(liveTrackLock) {
                campaignSession.end()
                account.updateAndGet {
                    it.copy(
                        uid = null,
                        identityToken = null,
                        anonymousUid = generateAccountAnonymousUid(),
                        sessionGeneration = it.sessionGeneration + 1
                    )
                }
            }

            saveToStorage()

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
            // Flip first so a concurrent notification treats the SDK as unconfigured until configure() reruns.
            configured = false

            chatSessionJob.cancel()
            chatSessionJob = SupervisorJob()
            com.dashx.android.chat.ChatCoordinator.closeAllSessions()
            pushRuntime.reset()
            unregisterLifecycleObserver()

            // Detach: the runtime closes its own socket, channel, and scope as its last act, so an
            // immediate configure() builds a fresh runtime this teardown cannot touch.
            realtimeRuntime?.endSession()
            realtimeRuntime = null
            publishDirect(ConnectionState.Idle)

            // Mark in-flight subscribes stale before cancelling — late
            // responses landing in the new session would otherwise resurrect
            // cache markers the consumer is tearing down.
            subscribeGeneration.incrementAndGet()

            coroutineJob.cancel()
            EventQueue.shared().stop()
            coroutineJob = SupervisorJob()
            coroutineScope = CoroutineScope(Dispatchers.IO + coroutineJob)

            // Bump [unsubscribeFlightId] BEFORE clearing the flag so any
            // stale Job.invokeOnCompletion from this session can't clear
            // the new session's [isUnsubscribeInFlight].
            unsubscribeFlightId.incrementAndGet()

            // Reset latches the new session would otherwise inherit if a
            // Firebase callback never fires (teardown mid-flight, app killed).
            isSubscriptionDeviceInfoRefreshInFlight.set(false)
            isUnsubscribeInFlight.set(false)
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
                    onError(DashXError.NetworkError("URN must be of form: {resource}/{recordId}"))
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
                    onError(DashXError.NetworkError("URN must be of form: {resource}/{recordId}"))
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
            val uid = account.get().uid ?: run {
                coroutineScope.launch(callbackDispatcher) { onError(DashXError.NotIdentified()) }
                return
            }
            val query = FetchStoredPreferencesQuery(input = FetchStoredPreferencesInput(uid))

            executeQuery(query, onError) { result ->
                result.data?.fetchStoredPreferences?.let(onSuccess)
            }
        }

        fun saveStoredPreferences(
            preferenceData: JsonObject,
            onSuccess: (result: SaveStoredPreferencesMutation.SaveStoredPreferences) -> Unit,
            onError: (error: DashXError) -> Unit
        ) {
            val uid = account.get().uid ?: run {
                coroutineScope.launch(callbackDispatcher) { onError(DashXError.NotIdentified()) }
                return
            }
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

        fun uploadAsset(
            file: File,
            resource: String,
            attribute: String,
            onSuccess: (result: com.dashx.android.data.Asset) -> Unit,
            onError: (error: DashXError) -> Unit
        ) {
            val ctx = context ?: run {
                coroutineScope.launch(callbackDispatcher) { onError(DashXError.NotConfigured()) }
                return
            }
            val name = file.name
            val size = file.length().toInt()
            val uri = Uri.fromFile(file)
            val mimeType = ctx.contentResolver.getType(uri) ?: run {
                coroutineScope.launch(callbackDispatcher) {
                    onError(DashXError.AssetError("Could not determine MIME type for file"))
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
                val response = apolloClient.mutation(mutation).execute()
                val hasErrors = withContext(callbackDispatcher) {
                    hasApolloErrors(response.errors, response.exception, onError)
                }
                if (hasErrors) return@launch
                val prepareAssetResponse = response.data?.prepareAsset?.`data`?.let {
                    json.decodeFromJsonElement<PrepareAssetResponse>(it)
                }
                if (prepareAssetResponse?.upload != null) {
                    writeFileToUrl(
                        file,
                        prepareAssetResponse.upload.url,
                        response.data?.prepareAsset?.id?.toString() ?: "",
                        onSuccess,
                        onError
                    )
                }
            }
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
                        setRequestProperty(
                            FileConstants.CONTENT_TYPE,
                            getFileContentType(context, file)
                        )
                        setRequestProperty("x-goog-meta-origin-id", id)
                    }

                    FileInputStream(file).use { fileInputStream ->
                        connection.outputStream.use { outputStream ->
                            fileInputStream.copyTo(outputStream)
                        }
                    }

                    if (connection.responseCode == HttpURLConnection.HTTP_OK) {
                        asset(
                            id,
                            onSuccess = { r -> coroutineScope.launch(callbackDispatcher) { onSuccess(r) } },
                            onError = { e -> coroutineScope.launch(callbackDispatcher) { onError(e) } }
                        )
                    } else {
                        withContext(callbackDispatcher) {
                            onError(DashXError.AssetError("Upload failed with HTTP ${connection.responseCode}"))
                        }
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
            val dispatchedOnError: (DashXError) -> Unit = { e ->
                coroutineScope.launch(callbackDispatcher) { onError(e) }
            }
            if (hasApolloErrors(response.errors, response.exception, dispatchedOnError)) return

            val responseAsset = response.data?.asset
            if (responseAsset?.uploadStatus != AssetUploadStatus.UPLOADED && pollCounter.get() <= maxPollRetries) {
                delay(pollIntervalMs)
                pollCounter.incrementAndGet()
                asset(id, onSuccess, dispatchedOnError)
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

                withContext(callbackDispatcher) { onSuccess(decodedAsset) }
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

        /** Held while an event takes its account, time and campaign, and while reset() changes them. */
        private val liveTrackLock = Any()

        private class LiveSnapshot(val account: AccountSnapshot, val occurredAt: Long, val campaign: DashXCampaign?)

        /**
         * Takes an event's account, time and campaign as one step, so a concurrent reset() or link
         * can't give it one's identity and the other's campaign. A [campaignSnapshot] is used as is;
         * otherwise the event is session activity and [landing] replaces the session's campaign.
         */
        private fun liveSnapshot(
            occurredAt: Long? = null,
            campaignSnapshot: CampaignSnapshot? = null,
            landing: DashXCampaign? = null
        ): LiveSnapshot = synchronized(liveTrackLock) {
            val now = occurredAt ?: System.currentTimeMillis()
            val campaign = if (campaignSnapshot != null) campaignSnapshot.campaign else campaignSession.touch(now, landing)
            LiveSnapshot(account.get(), now, campaign)
        }

        internal fun trackJob(
            event: String,
            data: HashMap<String, String>? = hashMapOf(),
            onSuccess: (() -> Unit)? = null,
            onError: ((DashXError) -> Unit)? = null,
            occurredAt: Long? = null,
            // The campaign taken when the event happened; otherwise this call is the event.
            campaignSnapshot: CampaignSnapshot? = null,
            // The campaign in the event's link, which replaces the session's when this call is the event.
            landing: DashXCampaign? = null
        ): Job {
            if (!isConfigured()) {
                DashXLog.e(tag, "track() called before configure(); dropping event '$event'")
                // Signal onError or the trackAsync() suspend wrapper hangs forever awaiting a callback.
                return coroutineScope.launch(callbackDispatcher) { onError?.invoke(DashXError.NotConfigured()) }
            }
            // Captured on the caller's thread so a setIdentity() or reset() right after track()
            // does not change whose event this is, and the event keeps the time track() was called.
            val properties = data?.toMap()
            val live = liveSnapshot(occurredAt, campaignSnapshot, landing)
            val snapshot = live.account
            val eventAt = live.occurredAt
            val campaign = live.campaign

            return coroutineScope.launch {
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
                            accountUid = snapshot.uid?.let { Optional.Present(it) } ?: Optional.Absent,
                            accountAnonymousUid = snapshot.anonymousUid?.let { Optional.Present(it) } ?: Optional.Absent,
                            data = jsonData?.let { Optional.Present(it) } ?: Optional.Absent,
                            timestamp = Optional.Present(trackTimestamp(eventAt)),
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

                executeMutation(mutation, onError = { error ->
                    val dataJsonStr = jsonData?.toString()
                    coroutineScope.launch {
                        EventQueue.shared().enqueueWithCampaign(event, dataJsonStr, snapshot.uid, snapshot.anonymousUid, eventAt, campaign)
                    }
                    onError?.invoke(error)
                }) { result ->
                    DashXLog.d(tag, result.data?.trackEvent?.toString())
                    onSuccess?.invoke()
                }.join()
            }
        }

        internal fun trackEventBlocking(event: String, data: HashMap<String, String>?, timeoutMs: Long = 3000) {
            if (!isConfigured()) {
                DashXLog.e(tag, "trackEventBlocking() called before configure(); dropping event '$event'")
                return
            }

            val jsonData =
                data?.toMap()?.let { Json.parseToJsonElement(JSONObject(it).toString()).jsonObject }

            val fetchedContext = SystemContext.getInstance().fetchSystemContext()
            // Read after the fetch, so a slow fetch can't make this event older than one tracked meanwhile.
            val live = liveSnapshot()
            val now = live.occurredAt
            val systemContext = SystemContextMapper.toSystemContextInputWithCampaign(fetchedContext, live.campaign)

            val snapshot = live.account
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

            try {
                runBlocking {
                    withTimeout(timeoutMs) {
                        apolloClient.mutation(mutation).execute()
                    }
                }
            } catch (e: Exception) {
                DashXLog.e(tag, "Failed to track event synchronously: ${e.message}")
            }
        }

        /**
         * Tracks "Application Opened". A cold start (`fromBackground = false`) instead tracks
         * "Application Installed" or "Application Updated" when the build differs from the last
         * launch.
         */
        fun trackAppStarted(fromBackground: Boolean = false) {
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
            coroutineScope.launch {
                val launch = try {
                    val packageInfo = getPackageInfo(context)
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
                trackJob(launch.name, launch.data, occurredAt = startedAt, campaignSnapshot = campaign)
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
         * Tracks when configured, else persists for replay after [configure]. [context] is passed in
         * because the `context` field is null before configure() at these (Activity/Service/Receiver)
         * call sites.
         */
        internal fun trackMessageOrPersist(context: Context, id: String, status: TrackMessageStatus) {
            if (isConfigured()) {
                trackMessage(id, status)
            } else {
                DashXLog.d(tag, "DashX not configured; deferring trackMessage($status) for '$id'")
                PendingNotificationTracker.enqueueMessage(context, id, status)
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
            if (isConfigured()) {
                trackJob(EVENT_NOTIFICATION_NAVIGATED, data, landing = landing)
            } else {
                val now = System.currentTimeMillis()
                DashXLog.d(tag, "DashX not configured; deferring notification-navigation event")
                // The event keeps the campaign of the tap, as the web SDK's events keep theirs.
                campaignSession.attach(CampaignSession.preferences(context))
                val campaign = campaignSession.touch(now, landing = landing)
                PendingNotificationTracker.enqueueEvent(context, EVENT_NOTIFICATION_NAVIGATED, data, campaign)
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
            trackJob(EVENT_DEEP_LINK_OPENED, data, landing = landing)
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
                campaignSession.attach(CampaignSession.preferences(context))
                val campaign = campaignSession.touch(
                    System.currentTimeMillis(),
                    landing = CampaignSession.campaignFromUrl(uri.toString())
                )
                PendingNotificationTracker.enqueueEvent(context, EVENT_DEEP_LINK_OPENED, data, campaign)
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

        private fun isFirebaseAvailable(): Boolean = try {
            Class.forName("com.google.firebase.messaging.FirebaseMessaging")
            true
        } catch (_: ClassNotFoundException) {
            false
        }

        fun subscribe() {
            if (!isFirebaseAvailable()) {
                DashXLog.e(tag, "Firebase is not available. Add firebase-messaging to your dependencies.")
                return
            }

            FirebaseMessaging.getInstance().token.addOnCompleteListener(OnCompleteListener { task ->
                if (!task.isSuccessful) {
                    DashXLog.e(
                        tag, "FirebaseMessaging.getInstance().getToken() failed: $task.exception"
                    )
                    return@OnCompleteListener
                }

                val newToken = task.result

                if (newToken == null) {
                    DashXLog.e(tag, "Didn't receive any token from Firebase.")
                    return@OnCompleteListener
                }

                subscribe(newToken)
            })
        }

        /**
         * Subscribe this device for push notifications using an already-known FCM token.
         * Useful when integrating with an app's own [FirebaseMessagingService.onNewToken].
         */
        fun subscribe(token: String) {
            DashXLog.d(tag, "Subscribing with token.")

            val ctx = context ?: run {
                DashXLog.e(tag, "subscribe: context is null, configure() must be called first")
                return
            }

            val sharedPrefs = getDashXSharedPreferences(ctx)
            val savedToken = sharedPrefs.getStringOrNull(SHARED_PREFERENCES_KEY_DEVICE_TOKEN)
            val savedLibraryVersion =
                sharedPrefs.getStringOrNull(SHARED_PREFERENCES_KEY_SUBSCRIBED_LIBRARY_VERSION)

            // Cache-hit gate. Skip only when both token AND library version
            // match — otherwise an SDK upgrade never refreshes the contact's
            // device_uid / library metadata. Ad-info is gated separately so
            // the async [getAdvertisingInfo] doesn't block the core path.
            if (savedToken == token && savedLibraryVersion == BuildConfig.VERSION_NAME) {
                DashXLog.d(tag, "Already subscribed: $savedToken")
                return
            }

            runSubscribeMutation(ctx, token)
        }

        /**
         * Increments the in-flight count and, on 0→1, allocates the deferred
         * [unsubscribe] awaits. Returns the [subscribeGeneration] snapshot
         * the response handler compares against to detect intervening
         * unsubscribes.
         */
        private fun beginSubscribeMutation(): Int {
            synchronized(subscribeStateLock) {
                if (inFlightSubscribeCount.getAndIncrement() == 0) {
                    inFlightSubscribesIdle = CompletableDeferred()
                }
            }
            return subscribeGeneration.get()
        }

        /**
         * Decrements the in-flight count. On 1→0, completes the deferred
         * [awaitInFlightSubscribesIdle] is waiting on. MUST run on every
         * exit path of [runSubscribeMutation] or unsubscribe hangs.
         */
        private fun endSubscribeMutation() {
            synchronized(subscribeStateLock) {
                if (inFlightSubscribeCount.decrementAndGet() == 0) {
                    inFlightSubscribesIdle?.complete(Unit)
                    inFlightSubscribesIdle = null
                }
            }
        }

        /**
         * Suspends until every in-flight subscribe (normal or backfill,
         * started before this call) completes. Bounded by the Apollo HTTP
         * timeouts in [createApolloClient] (~45s worst case).
         *
         * A coroutine-side timeout would re-open the race this exists to
         * close: a subscribe response landing after unsubscribe cleared
         * [isUnsubscribeInFlight] could then write the token back AND the
         * backend could see subscribe-after-unsubscribe.
         */
        private suspend fun awaitInFlightSubscribesIdle() {
            val deferred = synchronized(subscribeStateLock) { inFlightSubscribesIdle }
            deferred?.await()
        }

        /**
         * Backfills `device_advertising_uid` + `is_device_ad_tracking_enabled`
         * onto the existing contact row. Called by [getAdvertisingInfo] once
         * the async fetch resolves. No-op when there's no saved token, the
         * version marker is current, or another backfill is in flight
         * (in which case the pending latch re-fires it on release).
         */
        internal fun refreshSubscriptionDeviceInfo() {
            if (isUnsubscribeInFlight.get()) return
            val ctx = context ?: return
            val sharedPrefs = getDashXSharedPreferences(ctx)
            val savedToken = sharedPrefs.getStringOrNull(SHARED_PREFERENCES_KEY_DEVICE_TOKEN) ?: return
            val syncedAdInfoVersion =
                sharedPrefs.getStringOrNull(SHARED_PREFERENCES_KEY_SUBSCRIBED_AD_INFO_VERSION)
            if (syncedAdInfoVersion == BuildConfig.VERSION_NAME) {
                return
            }
            if (!isSubscriptionDeviceInfoRefreshInFlight.compareAndSet(false, true)) {
                subscriptionDeviceInfoRefreshPending.set(true)
                return
            }
            DashXLog.d(tag, "Backfilling advertising info for existing subscription.")
            runSubscribeMutation(ctx, savedToken, isAdInfoRefresh = true)
        }

        private fun runSubscribeMutation(
            ctx: Context,
            token: String,
            isAdInfoRefresh: Boolean = false
        ) {
            // Increment-before-flag-read order: guarantees any unsubscribe
            // that observes !isUnsubscribeInFlight also observes count >= 1,
            // so [awaitInFlightSubscribesIdle] can't miss this mutation.
            val gen = beginSubscribeMutation()

            // Idempotent cleanup — guards against double-decrementing the
            // in-flight count when both onFinally and a synchronous catch
            // path try to release.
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
                        context?.let { c ->
                            getDashXSharedPreferences(c).edit()
                                .remove(SHARED_PREFERENCES_KEY_SUBSCRIBED_AD_INFO_VERSION)
                                .apply()
                        }
                        refreshSubscriptionDeviceInfo()
                    }
                }
            }

            // Closes the window where a backfill passed the caller's gate
            // but hadn't hit the wire yet. The early-return runs before any
            // Job is launched, so onFinally can't fire — explicit cleanup
            // is the only path here.
            if (isUnsubscribeInFlight.get()) {
                DashXLog.d(tag, "Skipping subscribe mutation: unsubscribe is in flight.")
                releaseMutation()
                return
            }

            // Catches synchronous throws from anywhere in mutation construction
            // before the Job is launched — otherwise the in-flight count would
            // stay incremented and the next unsubscribe would hang.
            try {
                // One snapshot for the uid/anonymousUid pair, so a concurrent identity swap cannot
                // pair a new uid with an old anonymous uid inside a single mutation.
                val subscribeSnapshot = account.get()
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
                        accountUid = subscribeSnapshot.uid?.let { Optional.Present(it) } ?: Optional.Absent,
                        accountAnonymousUid = subscribeSnapshot.anonymousUid?.let { Optional.Present(it) } ?: Optional.Absent,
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

                executeMutation(
                    mutation,
                    onError = { error ->
                        DashXLog.e(tag, "Failed to subscribe: ${error.message}")
                    },
                    onFinally = ::releaseMutation
                ) { result ->
                    // Gate on generation rather than [isUnsubscribeInFlight]
                    // so a response landing AFTER unsubscribe has fully
                    // returned is still recognized as stale.
                    if (subscribeGeneration.get() != gen) {
                        DashXLog.d(tag, "Subscribe response stale; skipping local cache write.")
                        DashXLog.d(tag, result.data?.subscribeContact?.toString())
                        return@executeMutation
                    }
                    context?.let { c ->
                        getDashXSharedPreferences(c).edit().apply {
                            putString(SHARED_PREFERENCES_KEY_DEVICE_TOKEN, token)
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
                    }
                    DashXLog.d(tag, result.data?.subscribeContact?.toString())
                }
            } catch (t: Throwable) {
                // No Job was launched, so onFinally won't fire — release
                // explicitly. [releaseMutation] is idempotent.
                DashXLog.e(tag, "Subscribe pre-dispatch failed: ${t.message}")
                releaseMutation()
            }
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
                        it(DashXError.NotConfigured("Firebase is not available. Add firebase-messaging to your dependencies."))
                    }
                }
                return
            }

            val ctx = context ?: run {
                DashXLog.e(tag, "unsubscribe: context is null, configure() must be called first")
                onError?.let {
                    coroutineScope.launch(callbackDispatcher) { it(DashXError.NotConfigured()) }
                }
                return
            }

            val savedToken =
                getDashXSharedPreferences(ctx).getStringOrNull(SHARED_PREFERENCES_KEY_DEVICE_TOKEN)

            if (savedToken == null) {
                // Legitimate "nothing to unsubscribe" — same semantics as the
                // backend's "no matching contact" path. Surface as
                // success(false), not an error.
                DashXLog.d(tag, "unsubscribe() called without subscribing first")
                onSuccess?.let {
                    coroutineScope.launch(callbackDispatcher) { it(false) }
                }
                return
            }

            // Snapshot the flightId BEFORE setting the in-flight flag so
            // every cleanup path can gate its clear on the generation still
            // matching — protects the new session's flag from a stale
            // cancelled-Job onFinally after [shutdown].
            val flightId = unsubscribeFlightId.incrementAndGet()
            isUnsubscribeInFlight.set(true)
            fun clearUnsubscribeIfCurrent() {
                if (unsubscribeFlightId.get() == flightId) {
                    isUnsubscribeInFlight.set(false)
                }
            }
            // Bumped here too so an in-flight subscribe response landing
            // after [isUnsubscribeInFlight] clears still recognizes itself
            // as stale and skips the cache write.
            subscribeGeneration.incrementAndGet()
            // Clear local cache eagerly so a [getAdvertisingInfo] completion
            // landing during the async Firebase deleteToken roundtrip can't
            // see a stale saved token.
            getDashXSharedPreferences(ctx).edit().apply {
                remove(SHARED_PREFERENCES_KEY_DEVICE_TOKEN)
                remove(SHARED_PREFERENCES_KEY_SUBSCRIBED_LIBRARY_VERSION)
                remove(SHARED_PREFERENCES_KEY_SUBSCRIBED_AD_INFO_VERSION)
            }.apply()

            val outgoing = account.get()
            val uid = outgoing.uid
            val anonymousUid = outgoing.anonymousUid

            // Sends the unsubscribe mutation after waiting for in-flight
            // subscribes to drain — required so the backend sees
            // subscribe → unsubscribe in order.
            //
            // `reportResult` is false on the Firebase-failure path where
            // we still attempt backend cleanup but the consumer's onError
            // has already been called.
            fun sendBackendUnsubscribe(reportResult: Boolean) {
                // Three paths race to clear the flag; CAS lets exactly one
                // win:
                //   1. catch below — body threw before handoff
                //   2. outer invokeOnCompletion — Job cancelled before body
                //      ran (scope cancelled between .launch and dispatch)
                //   3. handedOff = true — executeMutation's onFinally now
                //      owns the clear
                val handedOff = AtomicBoolean(false)
                val job = coroutineScope.launch {
                    try {
                        awaitInFlightSubscribesIdle()
                        val mutation = UnsubscribeContactMutation(
                            input = UnsubscribeContactInput(
                                accountUid = uid?.let { Optional.Present(it) } ?: Optional.Absent,
                                accountAnonymousUid = anonymousUid?.let { Optional.Present(it) } ?: Optional.Absent,
                                value = savedToken
                            )
                        )
                        executeMutation(
                            mutation,
                            onError = { error ->
                                if (reportResult) onError?.invoke(error)
                            },
                            onFinally = { clearUnsubscribeIfCurrent() }
                        ) { result ->
                            val success = result.data?.unsubscribeContact?.success ?: false
                            DashXLog.d(tag, "Unsubscribed $savedToken (success=$success).")
                            if (reportResult) onSuccess?.invoke(success)
                        }
                        // executeMutation registered its onFinally — that now
                        // owns the clear.
                        handedOff.set(true)
                    } catch (t: Throwable) {
                        // Cancelled in awaitInFlightSubscribesIdle, or a
                        // synchronous throw from executeMutation's launch.
                        if (handedOff.compareAndSet(false, true)) {
                            clearUnsubscribeIfCurrent()
                        }
                        throw t
                    }
                }
                // Catches the case where the body never executed at all
                // (scope cancelled before dispatch) — what a body-internal
                // try/finally cannot.
                job.invokeOnCompletion {
                    if (handedOff.compareAndSet(false, true)) {
                        clearUnsubscribeIfCurrent()
                    }
                }
            }

            FirebaseMessaging.getInstance().deleteToken()
                .addOnCompleteListener(OnCompleteListener { task ->
                    if (!task.isSuccessful) {
                        val message = task.exception?.message ?: "unknown error"
                        DashXLog.e(
                            tag,
                            "FirebaseMessaging.getInstance().deleteToken() failed: $message"
                        )
                        // Best-effort backend cleanup: local cache is already
                        // cleared, so without this the backend would linger
                        // Subscribed with no retry handle.
                        sendBackendUnsubscribe(reportResult = false)
                        onError?.let {
                            coroutineScope.launch(callbackDispatcher) {
                                it(DashXError.NetworkError("Firebase deleteToken failed: $message"))
                            }
                        }
                        return@OnCompleteListener
                    }
                    sendBackendUnsubscribe(reportResult = true)
                })
        }

        internal fun applicationContext(): Context? = context

        internal fun launchCallback(block: suspend () -> Unit): Job =
            callbackScope.launch(callbackDispatcher) { block() }

        /** Final say on whether a DashX notification is displayed; defaults to display. */
        fun setNotificationDisplayDecider(decider: com.dashx.android.push.DashXNotificationDisplayDecider?) {
            com.dashx.android.push.DashXPush.displayDecider = decider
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
