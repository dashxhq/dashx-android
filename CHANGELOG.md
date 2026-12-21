# Changelog

All notable changes to `dashx-android` are documented in this file. Format loosely follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), versions follow [SemVer](https://semver.org/).

## [1.10.0] — 2026-12-21

### Added

- **Dismissals that hold a notification key.** A Live Notification whose `dismissalScope` is
  `KEY` stays off the device once the user dismisses it: no later run of its key shows there,
  whoever starts it, until the sender ends the key, the hold's `dismissalHoldSeconds` (30 days by
  default) pass, or the user signs out. The SDK checks its holds with DashX when the app comes to
  the foreground and when the identity is set. A start of a held key shows nothing.
- `DashX.startLiveNotification` takes `DashXLiveNotificationOptions`, with `dismissalScope` and
  `dismissalHoldSeconds`, used when DashX creates the run. Existing calls are unchanged.
- `DashX.isLiveNotificationDismissed(notificationKey)`: whether a hold is active for the key on this
  device, or the user dismissed its latest run and that run has not ended since.
- `DashXNotificationListener.onLiveNotificationDismissed(notificationKey, liveNotificationId)`,
  called once for each Live Notification the user dismisses.
- **Live Notifications shown only while the app is away.** A Live Notification with `presence`
  `WHILE_AWAY` is not shown while the app is in the foreground, and any card already showing for
  its key is removed. Once the app goes to the background, its latest revision is shown, unless it
  ended, expired or was dismissed.
- `DashXLiveNotification.dismissalScope`, `dismissalHoldSeconds` and `presence`.

### Fixed

- A running Live Notification the system removes at `expiresAt` is no longer reported to DashX as
  dismissed by the user.

## [1.9.0] — 2026-12-12

### Added

- **Live Notifications.** A Live Notification DashX sends (a `dashx_live_notification` data
  message) is shown as an ongoing progress notification that DashX updates and ends. On Android 16
  it uses `Notification.ProgressStyle` with `shortCriticalText` and asks to be promoted to the
  status bar and lock screen; on Android 8 to 15 it is an ongoing notification with a progress bar.
  A revision that arrives late or twice is dropped, a running one is removed at `expiresAt`, and an
  ended one is removed as its dismiss policy says. A tap opens through `NotificationReceiver`, so
  `onNotificationClicked` receives it with the notification key as its id and `deepLinkUrl` as its
  url. A card the user swipes away is reported to DashX, which stops sending it to the device; a
  swipe made before `configure()` is reported once configured. A dismissal belongs to the run
  swiped (`DashXLiveNotification.liveNotificationId`): it never reaches a later run of the same
  notification key, and a later run shows even when FCM delivers only its update. Signing out or
  switching to another user removes the outgoing user's Live Notifications from the device.
- `DashX.registerLiveNotificationHandler(notificationType, handler)` renders a notification type's
  Live Notifications with the app's own notification, which DashX still times out like its own
  and, unless it has a delete intent, reports the user dismissing.
- `DashX.startLiveNotification`, `updateLiveNotification` and `endLiveNotification` show a Live
  Notification the app runs itself. A start is recorded in DashX for the identified user, so the
  server can update and end it on this device; updates and ends stay on the device.
- `DashX.canPostPromotedNotifications()` and `DashX.openPromotedNotificationSettings(context)`.
- The `POST_PROMOTED_NOTIFICATIONS` permission, which Android 16 needs to promote a Live
  Notification. It is a normal permission; remove it with `tools:node="remove"` to opt out.

### Changed

- `compileSdk` is 36. `minSdk`, `targetSdk`, the Kotlin version and the AndroidX floors are
  unchanged, so apps need no build changes.

### Fixed

- **Events get a location on Wi-Fi.** The SDK sent the device's own interface address as `ipV4`,
  usually a private one on Wi-Fi, which the API kept and could not locate. It now sends
  `ipV4: "NA"` and no `ipV6`, as the web SDK does, so the API uses the IP the request came from,
  over IPv4 or IPv6. `SystemContext.getIpAddress()` reports these values.

## [1.8.1] — 2026-12-08

### Fixed

- **A DashX push without a title and a body is recorded as delivered.** `DashXPush.handleMessage`
  returned for such a push before it tracked the `DELIVERED` status, so a push that reached the
  device but showed nothing was missing from delivery metrics. The status is now tracked as soon as
  the `dashx` payload is parsed, before the decision to show a notification. A payload that cannot
  be parsed is still not tracked: it has no notification id.

## [1.8.0] — 2026-12-02

### Added

- **Recovery of an interrupted logout.** On the next launch, DashX can recover a logout interrupted
  before its identity write completed, so the logged-out account is not loaded again. For an
  interrupted `reset()` it also deletes the Firebase token and unsubscribes it, best effort.

### Changed

- **`DashX.getIdentityToken()` and `DashX.hasIdentityToken` may return `null` / `false` right after
  `DashX.configure()`.** The stored identity is now loaded in the background, so these synchronous
  getters see it only once the load completes, or after an explicit `setIdentity()`. Operations
  that need the stored identity wait automatically.
- **`subscribe()` registers the device for the account that was current when it was called**, not
  the one current when Firebase returns the token. A `reset()`, `unsubscribe()` or account switch
  made in between drops that subscribe; call `subscribe()` again for the new account. Signing in
  from an anonymous account is not a switch: that subscribe is sent for the anonymous account.
- **Calling `configure()` again while configured no longer re-reads the stored identity.** The
  identity in memory is kept; only `shutdown()` followed by `configure()` loads it again.
- **Registering a token provider while the stored identity is loading publishes `Connecting`**,
  then `Idle` when the stored token is used instead of the provider's.

### Fixed

- **`DashX.configure()` now opens encrypted preferences and loads the stored identity off the main
  thread, avoiding startup ANRs caused by a stalled Android Keystore**, including on background
  process starts triggered by push notifications. Loading the offline event queue, replaying
  pending notification tracking and discovering library info providers also moved to the
  background.
- **Calling `subscribe()` immediately after `reset()` or `unsubscribe()` now waits for pending
  cleanup before requesting the current FCM token**, instead of being dropped. This applies to the
  no-argument overload.
- **`setIdentity()`, `setIdentityTokenProvider()`, `reset()`, `subscribe()`, `unsubscribe()`,
  `SystemContext.fetchSystemContext()`, and `PermissionUtils` no longer block the main thread on
  Keystore initialization.** Storage loads and writes run on a serialized background lane,
  permission-rationale flags use dedicated plain `SharedPreferences` (with off-thread upgrade
  migration), and advertising info is served from an in-memory cache.
- **Eliminated duplicate advertising-info fetches at startup** in `SystemContext.configure()`.
- **An account saved without an identity token while the Keystore was unavailable no longer picks
  up the previous account's token** once encrypted storage opens again.
- **Notification delivered, opened and dismissed statuses reported while the stored identity is
  still loading are saved and sent once it has loaded**, rather than held only in memory.
- **`subscribe()` after switching accounts with `setIdentity()` now registers the new account**,
  where the same FCM token recorded for the previous account used to make it a no-op.
- **A token provider registered just as another one's load starts is now asked for its token**,
  instead of the connection staying in `Connecting`.
- **Crash hardening.** A host callback that throws on an early-exit path, an `Error` from a missing
  or conflicting optional dependency (ads identifier, crypto, Custom Tabs, Firebase), a notification
  the system refuses to post, and a `click_action` that cannot be started are now caught and logged
  instead of crashing the host. `DashXExceptionHandler` always hands the original crash on to the
  previous handler.
- **`configure()` before the first unlock**, in an app started by a direct-boot-aware component such
  as a push, no longer crashes: it is held back and runs once the device is unlocked, so the stored
  identity is loaded rather than replaced by an empty one.
- **`kotlinx-serialization-json` is now on your app's compile classpath.** The CMS, preferences and
  chat methods take and return `JsonObject`, which an app could not build or read without declaring
  the library itself.
- **`uploadAsset()` now resolves the file's MIME type from its name.** It asked the content resolver
  about a `file://` URI, which has no type to report, so every upload ended in an error.

## [1.7.0] — 2026-12-01

### Added

- **Campaign attribution.** `setCampaign(source, medium, name, term, content)`, `setCampaignFromUrl(url)` and `clearCampaign()` attribute the session's events to a campaign, sent as the event context's `campaign` as the web SDK does with a landing page's utm_* parameters. The campaign lasts until the session ends (30 minutes without an event, 24 hours after it started, or `reset()`), a new one replaces it, and it is kept across restarts inside the session. `processDeepLink` sets it from a link's utm_* parameters, and a queued event keeps the campaign it was tracked with.

## [1.6.2] — 2026-11-19

### Breaking

- **`DashXConversationLease` has a new required method**, `loadPreviousPage(onError, onComplete)`.
  Code that calls a lease the SDK returned is unaffected. A class of your own that implements the
  interface, such as a test fake, no longer compiles until it adds the method: call `onComplete`
  exactly once per call, after `onError` on failure, and also when the call does nothing.

### Added

- `loadPreviousPage(onError, onComplete)` reports completion for every pagination call:
  successful, failed, ignored (another load in flight, no older history, history not loaded yet,
  lease closed or session ended), discarded after a history rebuild, and cancelled when the
  session ends. `onError` is called before `onComplete`. This lets bridges release per-request
  callbacks even when no conversation state changes.

### Changed

- **`loadPreviousPage` on a closed lease does nothing**, with either overload. It used to fetch
  the page for the shared conversation when another lease kept it open. The existing
  `loadPreviousPage(onError)` signature is unchanged.

## [1.6.1] — 2026-11-19

### Fixed

- **The first load fills the screen.** When the newest page of history was short, only it was
  shown: a conversation of 51 messages opened on a single one. The page before it is now
  fetched too, as dashx-ios does.
- **A closed lease, or one whose session has ended, no longer sends.** `sendMessage` now
  reports `DashXError.SessionEnded` and sends nothing, as dashx-ios does. It used to send
  regardless, and after a user switch the request carried the next user's token, which the
  backend refused with a permission error.
- **Older history loads one page at a time.** A `loadPreviousPage` made while another was in
  flight fetched the same page twice, and the late copy could move paging back and set
  `hasOlderMessages` again. Such a call is now ignored, and a page fetched before the history
  was reloaded is discarded.

## [1.6.0] — 2026-11-18

### Added

- **Streamed agent replies.** For a deployment that streams replies, `ConversationState.Ready`
  gains `streamingReply` (`ChatStreamingReply`: `turnSeq`, `text`, `isComplete`), the agent's
  reply while it is generated, built from `IN_APP_CHAT_STREAM` frames. It is null when no reply
  is being generated. This matches dashx-ios 1.7.1:
  - A retried run replaces the one it superseded, and only the run's last model response is
    shown (earlier ones are text produced before a tool call).
  - Text stops at a missing frame rather than showing a hole, and a finished run missing a
    delta stays hidden rather than show truncated text as the whole reply.
  - The stream gives way to the stored reply once that reaches `messages`, whichever arrives
    first. A run that ends without storing a reply, is cut off by a reconnect, or is overtaken
    by a later turn in `messages`, is dropped.
  - A lost frame cannot strand a preview: an unfinished run quiet for 20 seconds is hidden
    until it streams again, a finished run whose stored reply has not arrived within 5 seconds
    is dropped, and either one reconciles history. Both checks still run after a later turn or
    a newer run has dropped the preview, unless the stored reply has arrived. A run's `END`
    replaces its quiet check, so a run that stored nothing fetches nothing.
  - While such a history check runs on a loaded conversation, live messages keep appearing in
    `messages` instead of waiting for the fetch, so a reply that arrives meanwhile shows at
    once. They are still marked read only once the server confirms them. After a reconnect,
    including one during that fetch, live messages wait until a fetch started after it
    succeeds, so none shows past messages missed while disconnected.
  - A stream never replaces a `Loading` or `Error` state.
- `DashXRealtimeMessage.InAppChatStream` and `DashXRealtimeChatStream`, the decoded frame.

### Changed

- `ConversationState.Ready` has a third constructor parameter, `streamingReply`, defaulting to
  null. Kotlin source that constructs, copies, reads or destructures `Ready` compiles unchanged.
  Java source that constructs or copies it must pass `streamingReply`, and code compiled against
  1.5.x that constructs or copies it must be recompiled.
- A listener is now called on every streamed delta while a reply is generated, with the same
  `messages` list instance when only the stream changed.

## [1.5.3] — 2026-10-30

### Fixed

- **A replayed event keeps the identity it was queued with.** An event that failed to send while
  signed out was retried with the account uid of whoever had signed in by then, crediting their
  account with it. Replay now sends the queued account uid as it was, null included, and only an
  event queued before identities were stored takes the current identity.

## [1.5.2] — 2026-10-30

### Fixed

- **Unreadable encrypted preferences no longer crash the app or disable the SDK.** 1.5.1 covered
  the subscribe path only. The advertising info refresh, which runs at configure and on every
  event in a background coroutine, read the stored advertising ID and ad tracking flag without a
  guard, so a value the encrypted preferences could not decrypt (`SecurityException: Could not
  decrypt value`) reached the default exception handler and crashed the app. Every read of the
  encrypted preferences now treats an unreadable value as missing and removes it, so the next
  write replaces it, and the refresh can no longer throw out of its coroutine. This also covers:
  - `configure()`, which threw on every launch when the stored user ID, anonymous ID or identity
    token was unreadable. The user is now anonymous until the next `identify`.
  - Events, which failed to build while the stored advertising details were unreadable.
  - `Application Installed` and `Application Updated`, which stopped being reported when the
    stored build or version was unreadable.
  - The permission request flow.
- **Large push images no longer risk running out of memory.** `image` and `large_icon` were
  decoded at full resolution, so a small compressed image with large dimensions (8192×8192 is about
  256 MiB of pixels) could throw `OutOfMemoryError`, which the existing error handling did not catch.
  Images are now downsampled to at most about 1024 px on the longer side (256 px for `large_icon`)
  before the pixels are allocated, downloads over 10 MiB are skipped, and a notification whose image
  cannot be loaded still shows its text.
- **A notification listener that throws no longer crashes the app on tap or dismiss.**
  `onNotificationClicked` and `onNotificationDismissed` ran unguarded in the tap and dismiss
  receivers. Each listener is now called on its own, as `onNotificationReceived` already was: a
  failure is logged, the remaining listeners still run, and a click listener that throws leaves the
  default handling on.

## [1.5.1] — 2026-10-30

### Fixed

- **An unreadable stored subscription no longer crashes the app.** When the encrypted
  preferences held a value they could not decrypt (`SecurityException: Could not decrypt value`),
  `subscribe(token)` threw from Firebase's token callback on the main thread or from
  `onNewToken`, where neither the SDK nor the host could catch it. The saved device token and
  subscription markers are now treated as missing when unreadable and removed, so the next
  subscribe sends the token again and rewrites them. `unsubscribe()` treats an unreadable token as
  not subscribed and reports `false`.
- **Events that fail to send are retried during the session.** The offline queue was only flushed
  by `DashX.configure()`, so an event that failed mid-session waited for the next app launch.
  Queuing an event now starts the retry worker when none is running. A running worker keeps its
  backoff, so events tracked during an outage do not each trigger an immediate retry.
- **The offline queue is safe under concurrent use.** Queuing an event while the queue was full and
  being sent could throw `ArrayIndexOutOfBoundsException`, concurrent failed sends could grow the
  queue past its 1,000-event cap, a sent event could remove a different, unsent one, and the saved
  queue could be overwritten by an older copy.
- **Offline delivery resumes after `shutdown()` and `configure()`.** `shutdown()` stopped the
  offline queue for the rest of the process, so after reconfiguring, events that failed to send
  were saved but never retried until the app restarted. `configure()` now restarts the queue, and
  events queued while it was stopped are sent.

## [1.5.0] — 2026-10-28

### Breaking

- **Screen, deep link and notification tap events are renamed.** `Screen Viewed` is now
  `$screen`, with the screen name in `$screen_name` instead of `name`, `dx_deep_link_opened` is
  now `Deep Link Opened` and `dx_notification_navigated` is now `Push Notification Tapped` (data
  unchanged for both). Reports, flows or filters on the old names or the `name` key need updating.
  The `INTERNAL_EVENT_APP_SCREEN_VIEWED`, `EVENT_DEEP_LINK_OPENED` and
  `EVENT_NOTIFICATION_NAVIGATED` constant names are unchanged; only their values are. Lifecycle
  event names and keys are unchanged.

### Added

- **`Application Updated`** now includes `previous_build` and `previous_version`, the build and
  version the app was updated from. The version is recorded from this release on, so the first
  update after upgrading the SDK has no `previous_version`.

### Fixed

- **App lifecycle events are app-level, not per Activity.** `enableActivityLifecycleTracking`
  previously tracked `Application Backgrounded` and `Application Opened` on every Activity
  pause/resume, and a cold start tracked `Application Opened` twice. It now follows the process
  lifecycle (`ProcessLifecycleOwner`): a cold start tracks one event (`Application Installed`,
  `Application Updated` or `Application Opened`), returning to the foreground tracks
  `Application Opened` with `from_background`, and leaving it tracks `Application Backgrounded`.
  Moving between Activities tracks nothing. Lifecycle events are no longer tracked before
  `DashX.configure()`, so an install or update is reported on the next launch instead of lost.
- **`track()`, lifecycle and screen events no longer do work on the calling thread.** Building an
  event read device details and opened the encrypted preferences (an Android Keystore round trip)
  several times per event on the caller's thread, which is the main thread for lifecycle and screen
  events. Events are now built and sent in the background, the encrypted preferences are opened
  once per process, and each Activity's screen name is looked up once. The crash event is still
  sent synchronously so it can finish before the process exits.
- **Events keep the time `track()` was called.** Track events now send it as `timestamp` instead
  of leaving the server to stamp them on arrival, and events queued while offline or after a
  failed send are replayed with that time rather than the time they were sent.
- **Enabling tracking is idempotent and independent.** Calling `enableActivityLifecycleTracking`
  or `enableScreenTracking` more than once no longer duplicates events, and enabling screen
  tracking alone no longer tracks an app open.
- **Automatic screen tracking** now tracks `$screen` when an Activity resumes (so returning
  to an Activity counts as a new view) instead of when it starts. The name is the Activity's own
  `android:label`, falling back to its class name rather than the application label, and the
  SDK's notification-tap Activity is skipped. Fragment and Jetpack Compose navigation are not
  tracked automatically; call `DashX.screen()` for those.
- **`DashX.screen(name, null)`** dropped the screen name. `$screen_name` is now always sent, and the
  caller's properties map is no longer modified.

## [1.4.1] — 2026-09-11

### Added

- **`ConversationState.Ready.hasOlderMessages`** — whether `loadPreviousPage` still has
  history to fetch. A conversation opens on its newest page, so the row count alone could
  not tell a host when to offer "load older".

## [1.4.0] — 2026-09-11

In-app chat. The SDK now manages a realtime WebSocket connection and exposes a
conversation API on top of it. Conversation creation is server-only: the host's
backend creates the conversation and returns the `(conversationId, chatIdentityId)`
pair the SDK consumes.

### Added

- **`DashX.chat(chatIdentityId)`** — `openConversation(conversationId)` returns a
  `DashXConversationLease` with `state: StateFlow<ConversationState>` (`Loading` /
  `Ready(messages)` / `Error`), `sendMessage` (returns the client message id, the
  idempotency key a retry must reuse), `loadPreviousPage`, `setVisible` (drives
  read-marking and push suppression) and `close`. Missed messages are reconciled after
  a reconnect. Also `fetchConversations`, `fetchConversation`, `summarizeConversations`,
  `summarizeUnread` and `resolveConversation`, plus the same operations as raw `DashX`
  extensions for hosts that skip the managed lease.
- **Managed realtime connection** — connects only while a conversation is open, the
  app is foregrounded and an identity token exists; reconnects with backoff. Observe it
  via `DashX.connectionState` or `addConnectionStateListener`; override the endpoint
  with `DashX.setRealtimeBaseUri`.
- **`DashX.setIdentityTokenProvider(uid, DashXTokenProvider)`** — on-demand identity
  token loading, called with `forceRefresh = true` after a rejection. Register it in
  `Application.onCreate()`.
- **Composable push** — `DashXPush.isDashXMessage` / `handleMessage` / `onNewToken`
  for hosts with their own `FirebaseMessagingService`. Chat pushes collapse per
  conversation and are suppressed while that conversation is visible.
  `DashX.setNotificationDisplayDecider` lets a host veto any notification.
- `DashXError.SessionEnded`, `DashXError.SubscriptionFailed`, and
  `DashXError.GraphQLError.code` (the response's `extensions.code`).

### Changed

- The identity token is attached to every GraphQL request at send time, and a request
  rejected as `UNAUTHORIZED` before execution is retried once after a token refresh.
  When no provider can refresh an expired token, the SDK drops it and continues on the
  public key alone, so `identify` / `track` / `subscribe` keep working as in 1.3.x.
- `setIdentity(uid, null)` for the current uid keeps the held token; `reset()` clears it.
  Switching uid, `reset()` and `shutdown()` end open chat sessions (leases receive
  `SessionEnded`) and recycle the realtime connection.
- `DashXFirebaseMessagingService` delegates to `DashXPush`. No behaviour change for
  hosts using the built-in service.

## [1.3.2] — 2026-08-17

### Fixed

Notification taps no longer crash the app when they arrive before `DashX.configure()`
has completed — e.g. a push that cold-starts the app straight into the SDK's
notification receiver, or a host that configures DashX from a coroutine/background
thread so `Application.onCreate()` returns before configuration finishes. Previously
this threw `NullPointerException: Configure SystemContext before accessing it.` from
`track()` during the receiver's `onCreate`.

- **`track()` / `trackEventBlocking()`** now no-op (with a log) when called before
  `configure()` instead of dereferencing an unbuilt `SystemContext`. `track()` also
  signals `onError(DashXError.NotConfigured())`, so the `trackAsync()` suspend wrapper
  fails fast instead of hanging forever.
- **Notification open / delivery / dismissal / navigation / deep-link tracking**
  (`dx_message` OPENED, DELIVERED, DISMISSED, `dx_notification_navigated`,
  `dx_deep_link_opened`) is now **persisted** when the SDK isn't configured yet and
  **replayed with its original timestamps** once `configure()` runs, so no event is
  lost on a cold-start tap. Navigation itself (deep link / rich landing / click action)
  still runs regardless.
- **`isConfigured`** is now backed by a dedicated flag, set only after every subsystem
  is initialized and cleared at the start of `shutdown()`, rather than inferred from a
  non-null context — closing a window where a concurrent notification could observe a
  half-initialized or torn-down SDK as ready.

## [1.3.1] — 2026-06-08

### Fixed

Crash hardening across the notification and system-context paths. Several
platform-API and remote-payload reads could throw and take down the host app
(including from a routine `track()`, which builds `SystemContext`
synchronously without a guard):

- **`subscribe()`** read the hidden `bluetooth_name` secure setting as a
  device-name fallback. On Android 12+ (API 31) that throws
  `SecurityException: Settings key: <bluetooth_name> is only readable to apps
  with targetSdkVersion lower than or equal to: 31`. The read is now wrapped
  and degrades to `null` (optional metadata). This was the reported
  production crash.
- **`SystemContext` network/device-state reads** now degrade to safe defaults
  instead of throwing:
  - `getBluetoothInfo` skipped the permission check entirely on API 31+ and
    called `adapter.isEnabled`, which throws `SecurityException` without
    `BLUETOOTH_CONNECT`; it now gates on `BLUETOOTH_CONNECT` (API 31+) vs
    legacy `BLUETOOTH`, null-checks the (possibly absent) adapter, and catches.
  - `getCarrierInfo` / `getWifiInfo` / `getCellularInfo` / `getLocationCoordinates`
    no longer force-cast system services that are null on devices lacking the
    hardware (non-telephony tablets, Android TV, Wear), and guard reads that
    can throw `SecurityException` / `IllegalArgumentException` (e.g. a missing
    `GPS_PROVIDER`).
  - `getIpHostAddresses` catches the `SocketException` that
    `NetworkInterface.getNetworkInterfaces()` can throw.
  - `getOsName` catches failures from reflecting over `Build.VERSION_CODES`.
- **Notification channel creation** (API 26+) called `Color.parseColor()` on
  the payload's `light_settings.color` without a guard — an invalid value
  threw `IllegalArgumentException` and aborted channel creation before the
  notification posted. Now caught, mirroring the existing pre-O `setLights`
  guard.
- **`DashXActivityLifecycleCallbacks.registerCallbacks`** force-cast the
  caller's `Context` to `Application` (`ClassCastException` when an
  `Activity`/`Service`/wrapped context was passed into lifecycle/screen
  tracking). It now resolves `applicationContext as? Application` and logs +
  no-ops if unavailable, leaving registration to retry on a later enable call.
- **`DashXBrowser.openRichLanding`** left the Custom Tabs `launchUrl()` path
  unguarded (only the `ACTION_VIEW` fallback was wrapped); a provider that was
  disabled/uninstalled after resolution threw `ActivityNotFoundException`
  through the notification rich-landing click flow. It is now wrapped and
  falls back to `ACTION_VIEW`.

## [1.3.0] — 2026-06-04

### Added

- **`subscribeContact` payload now carries device identifiers at the contact
  top level**: `userAgent`, `deviceUid` (`ANDROID_ID`), `deviceAdvertisingUid`
  (Google Advertising ID), and `isDeviceAdTrackingEnabled`. The advertising ID
  / consent is fetched asynchronously off the main thread via `AdvertisingIdClient`;
  subscribe proceeds without it and re-syncs once it resolves (see below).

### Changed

- **Subscribe/unsubscribe concurrency safety.** A generation counter
  (`subscribeGeneration`) plus an in-flight guard (`isUnsubscribeInFlight`)
  ensure an in-flight subscribe can't write `DEVICE_TOKEN` / version markers
  back after an `unsubscribe()`, and stale subscribe responses landing after
  unsubscribe are dropped rather than re-subscribing the device.
- **Subscribe cache is now keyed on SDK version, not just the FCM token.** A
  new `subscribed_library_version` marker means an SDK upgrade re-subscribes
  instead of being short-circuited by an unchanged token. A separate
  `subscribed_ad_info_version` marker tracks advertising-info sync
  independently, so the core subscribe cache isn't blocked waiting on the
  async advertising fetch, and an advertising-ID or consent change invalidates
  only that marker and triggers a re-sync.
- **`refreshSubscriptionDeviceInfo()`** (internal) re-syncs the subscribed
  contact when device/advertising info changes after the initial subscribe.
- `getDeviceId()` coalesces a null `ANDROID_ID` (possible on some OEM builds)
  to `""` so callers can use `isNotEmpty()`.

### Fixed

- First-subscribe race during identity rotation / `reset()`: a first-time
  subscribe in flight (no saved token yet) could write the device token and
  version markers under the rotated identity. The generation counter is now
  bumped on rotation so that write is recognized as stale.

## [1.2.8] — 2026-04-23

### Added

- **`DashX.unsubscribe(onSuccess: ((Boolean) -> Unit)? = null, onError: ((DashXError) -> Unit)? = null)`** — optional terminal callbacks for the unsubscribe flow, matching the convention used by `identify`, `track`, and other public methods. Backend mutation `unsubscribeContact` changed its return type from `Contact!` to `UnsubscribeContactResponse!` (with `success: Boolean`); the SDK now forwards that value to callers. Purely additive — existing call sites calling `DashX.unsubscribe()` compile unchanged because both callbacks default to `null`.
  - **`onSuccess(true)`** — backend found and unsubscribed a matching contact.
  - **`onSuccess(false)`** — non-error outcome meaning "no matching contact found" (typically the anonymous UID rotated since subscribe, the FCM token is stale, the contact is already unsubscribed, or `unsubscribe()` was called on a device that never subscribed in this session). The device ends up unsubscribed in both cases; the boolean is useful for diagnostics and analytics.
  - **`onError(DashXError.NotConfigured)`** — Firebase Messaging dependency missing, or `configure()` not yet called. Distinct from `success: false` so callers can branch on SDK-misuse vs legitimate no-match.
  - **`onError(DashXError.NetworkError)`** — Firebase `deleteToken()` failure (cannot proceed to the GraphQL mutation when the FCM token can't be deleted locally first).
  - **`onError(DashXError.GraphQLError)`** — backend rejected the mutation (auth error, validation, etc.).

## [1.2.7] — 2026-04-21

### Added
- `DashXNotificationListener.onNotificationClicked` now has a 3-arg overload
  that receives the tapped button's `actionIdentifier: String?`. The value is
  `null` when the notification body itself was tapped, or the
  `ActionButton.identifier` when a specific action button was pressed.
  Consumers can now distinguish body taps from per-button taps without
  introspecting the resolved `NavigationAction`.

### Changed
- `DashX.dispatchNotificationClicked` and `NotificationProcessor.handleClick`
  thread the known action-button identifier through to listeners — the SDK
  already had this value from the tap intent extras, it just wasn't being
  surfaced.

### Backward compatibility
- The legacy 2-arg `onNotificationClicked(payload, action)` overload is kept
  as-is. The new 3-arg overload's default implementation delegates to it, so
  pre-1.2.7 implementations continue to work without recompilation. New code
  should override the 3-arg form.

## [1.2.6] — 2026-04-20

### Changed
- `DashX.subscribe()` now sends `ContactMetadata` in the `subscribeContact`
  mutation — `app.{identifier, name, version}` (host app identity, used by
  the backend to scope broadcasts) and
  `library.{name, version}` (SDK slug + version, used by the backend to gate
  per-contact behaviour by SDK version).
- `SubscribeContactInput.metadata` is now typed as `JSON` (kotlinx
  `JsonObject`) rather than a fixed input object, matching the backend
  change that accepts arbitrary JSON for extensibility. `osName` / `osVersion`
  are no longer in the metadata payload because they're already captured at
  the contact top level.

## Earlier releases

For release history before 1.2.6, see git log on `develop` — notable points:

- **1.2.5** — `fetchAsset` API added.
- **1.2.4** — Fix for fatal crash caused by speed `Float` → `Double` conversion
  in `SystemContext`.
- **1.2.3** — Light-settings JSON deserialization fix.
- **1.2.2** — Graceful handling of backend numbers that arrive as `Int` where
  the SDK expected `Double`.
- **1.2.1** — `richLanding` boolean handling in notification payloads.
- **1.2.0** — Deep-linking support: typed `NavigationAction` (deep link,
  screen, rich landing, click action), `DashXNotificationListener` hook,
  `dx_deep_link_opened` / `dx_notification_navigated` analytics, auto-subscribe
  only after identity is set.
