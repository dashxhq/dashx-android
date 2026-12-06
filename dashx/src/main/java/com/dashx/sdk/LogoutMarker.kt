package com.dashx.android

import android.content.Context
import android.content.SharedPreferences

/**
 * Stands for a logout until the encrypted identity store holds it. A logout's save waits on the
 * storage lane, behind a Keystore that can stall for seconds, so a process ending meanwhile would
 * load the logged-out account again. The marker is written at once, to a plain file that needs no
 * Keystore.
 *
 * While the Keystore fails the identity is saved in a plaintext file instead, whose entries are
 * copied into the encrypted file once it opens again. A copy brings over what is saved but not
 * what was removed, so a logout saved there leaves the marker standing for the encrypted file. A
 * sign-in saved there settles it: the copy carries the new account over.
 *
 * Best effort: the marker is written with apply(), so that a logout does not wait for the marker
 * write to finish on the caller's thread. A process that ends before that write lands, with the logout's save still
 * queued, loads the logged-out account again on the next launch.
 */
internal object LogoutMarker {
    private const val FILE = "com.dashx.android.pending_logout"
    private const val KEY_PENDING = "pending"
    private const val KEY_ANONYMOUS_UID = "anonymous_uid"
    private const val KEY_CLEAR_SUBSCRIPTION = "clear_subscription"
    private const val TAG = "LogoutMarker"

    /**
     * A logout an earlier process marked, with the anonymous uid it left the account on.
     * [clearSubscription] when it was a reset(), whose unsubscribe may not have cleared the
     * recorded push subscription.
     */
    class Earlier(val anonymousUid: String?, val clearSubscription: Boolean)

    private val lock = Any()

    /** Bumped by each logout this process marks; 0 until the first. */
    private var generation = 0L

    /** Whether a marker is on disk: one this process wrote, or one an earlier process left that the load found. */
    private var onDisk = false

    /** The marker an earlier process left, read once, before this process's first mark writes over it. */
    private var earlier: Earlier? = null
    private var earlierRead = false

    private fun file(ctx: Context): SharedPreferences = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Caller holds [lock]. */
    private fun loadEarlier(ctx: Context) {
        if (earlierRead) return
        val marker = file(ctx)
        val found = if (!marker.getBoolean(KEY_PENDING, false)) null else Earlier(
            marker.getString(KEY_ANONYMOUS_UID, null),
            marker.getBoolean(KEY_CLEAR_SUBSCRIPTION, false)
        )
        earlierRead = true
        if (found != null) onDisk = true
        earlier = found
    }

    /**
     * Marks a logout; returns the generation saves made after it carry. What a marker still on
     * disk holds is kept: its anonymous uid when [anonymousUid] is not known yet, and a pending
     * [clearSubscription].
     */
    fun mark(ctx: Context, anonymousUid: String?, clearSubscription: Boolean): Long = synchronized(lock) {
        generation += 1
        onDisk = true
        runCatching {
            loadEarlier(ctx)
            val marker = file(ctx)
            marker.edit()
                .putBoolean(KEY_PENDING, true)
                .putString(KEY_ANONYMOUS_UID, anonymousUid ?: marker.getString(KEY_ANONYMOUS_UID, null))
                .putBoolean(KEY_CLEAR_SUBSCRIPTION, clearSubscription || marker.getBoolean(KEY_CLEAR_SUBSCRIPTION, false))
                .apply()
        }.onFailure { DashXLog.e(TAG, "Failed to mark the logout: ${it.message}") }
        generation
    }

    /** The generation a save queued now carries: it settles nothing a logout marked after it stands for. */
    fun generation(): Long = synchronized(lock) { generation }

    /** Whether a save has a marker to settle, and so is committed before it does. */
    fun isOnDisk(): Boolean = synchronized(lock) { onDisk }

    /**
     * The marker an earlier process left, read by the load before the Keystore so that a logout made
     * while it stalls finds the file open. Handed out once: null when there is none, and to every
     * load after the first, as after a shutdown() and configure().
     */
    fun readEarlier(ctx: Context): Earlier? = synchronized(lock) {
        loadEarlier(ctx)
        earlier.also { earlier = null }
    }

    /**
     * A save made at [savedAt], or the load's write of an earlier logout at 0, is on disk in the
     * store that is open. Nothing is settled once a later logout is marked, nor by a logout saved
     * in the plaintext file, which the encrypted one does not hold yet: the marker, its
     * [KEY_CLEAR_SUBSCRIPTION] included, stands until the encrypted file opens.
     */
    fun settle(ctx: Context, savedAt: Long, encrypted: Boolean, signedIn: Boolean) {
        synchronized(lock) {
            if (!onDisk || generation != savedAt || !(encrypted || signedIn)) return
            runCatching {
                file(ctx).edit().clear().apply()
                onDisk = false
            }.onFailure { DashXLog.e(TAG, "Failed to settle the logout marker: ${it.message}") }
        }
    }

    /**
     * A subscription has been recorded since the logout: a pending [KEY_CLEAR_SUBSCRIPTION] is for
     * the one before it and must not clear this one on a later launch, as it would on every launch
     * while the marker cannot settle. Not once a logout has been marked after [recordedAt], taken
     * before the subscription was recorded: that logout's cleanup is for this subscription.
     */
    fun subscriptionRecorded(ctx: Context, recordedAt: Long) {
        synchronized(lock) {
            if (!onDisk || generation != recordedAt) return
            runCatching { file(ctx).edit().putBoolean(KEY_CLEAR_SUBSCRIPTION, false).apply() }
                .onFailure { DashXLog.e(TAG, "Failed to update the logout marker: ${it.message}") }
        }
    }

    /** Visible for testing — starts as a new process does, with no marker known. */
    internal fun resetForTesting() {
        synchronized(lock) {
            generation = 0L
            onDisk = false
            earlier = null
            earlierRead = false
        }
    }
}
