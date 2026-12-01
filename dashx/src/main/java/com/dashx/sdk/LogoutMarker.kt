package com.dashx.android

import android.content.Context
import android.content.SharedPreferences

/**
 * Stands for a logout until the identity stores hold it. A logout's save waits on the storage lane,
 * behind a Keystore that can stall for seconds, so a process ending meanwhile would load the
 * logged-out account again. The marker is written at once, to a plain file that needs no Keystore.
 *
 * The identity lives in the encrypted file or, while the Keystore fails, in a plaintext one, whose
 * entries are copied into the encrypted file once it opens again. A copy brings over what is saved
 * but not what was removed, so each store holds the logout only once a save made after it lands
 * there. A sign-in saved in the plaintext file settles both: the copy carries it over.
 */
internal object LogoutMarker {
    private const val FILE = "com.dashx.android.pending_logout"
    private const val KEY_ENCRYPTED_STALE = "encrypted_stale"
    private const val KEY_PLAINTEXT_STALE = "plaintext_stale"
    private const val KEY_ANONYMOUS_UID = "anonymous_uid"
    private const val KEY_PUSH_CLEANUP = "push_cleanup"
    private const val TAG = "LogoutMarker"

    /** A logout the store being loaded may not hold. [pushCleanup] when it was a reset(), which unsubscribes. */
    class Pending(val anonymousUid: String?, val pushCleanup: Boolean)

    /** The marker an earlier process left, as the load finds it before it knows which store opens. */
    class Earlier(
        private val encryptedStale: Boolean,
        private val plaintextStale: Boolean,
        private val pending: Pending
    ) {
        fun pendingIn(encrypted: Boolean): Pending? =
            pending.takeIf { if (encrypted) encryptedStale else plaintextStale }
    }

    private val lock = Any()

    /** Bumped by each logout this process marks; 0 until the first. */
    private var generation = 0L

    /** Whether a marker is on disk: one this process wrote, or one an earlier process left that the load found. */
    private var onDisk = false

    private fun file(ctx: Context): SharedPreferences = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Marks a logout, keeping a pending push cleanup; returns the generation saves made after it carry. */
    fun mark(ctx: Context, anonymousUid: String?, unsubscribing: Boolean): Long = synchronized(lock) {
        generation += 1
        onDisk = true
        runCatching {
            val marker = file(ctx)
            marker.edit()
                .putBoolean(KEY_ENCRYPTED_STALE, true)
                .putBoolean(KEY_PLAINTEXT_STALE, true)
                .putString(KEY_ANONYMOUS_UID, anonymousUid)
                .putBoolean(KEY_PUSH_CLEANUP, unsubscribing || marker.getBoolean(KEY_PUSH_CLEANUP, false))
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
     * while it stalls finds the file open. Null when there is none, and once this process has marked
     * a logout of its own, which is in memory already.
     */
    fun readEarlier(ctx: Context): Earlier? = synchronized(lock) {
        if (generation != 0L) return null
        val marker = file(ctx)
        val encryptedStale = marker.getBoolean(KEY_ENCRYPTED_STALE, false)
        val plaintextStale = marker.getBoolean(KEY_PLAINTEXT_STALE, false)
        if (!encryptedStale && !plaintextStale) return null
        onDisk = true
        Earlier(
            encryptedStale,
            plaintextStale,
            Pending(marker.getString(KEY_ANONYMOUS_UID, null), marker.getBoolean(KEY_PUSH_CLEANUP, false))
        )
    }

    /**
     * A save made at [savedAt], or the load's write of an earlier logout at 0, is on disk in the
     * store that is open. Nothing is settled once a later logout is marked.
     */
    fun settle(ctx: Context, savedAt: Long, encrypted: Boolean, signedIn: Boolean) {
        synchronized(lock) {
            if (!onDisk || generation != savedAt) return
            runCatching {
                if (encrypted || signedIn) {
                    onDisk = false
                    file(ctx).edit().clear().apply()
                } else {
                    file(ctx).edit().putBoolean(KEY_PLAINTEXT_STALE, false).apply()
                }
            }.onFailure { DashXLog.e(TAG, "Failed to settle the logout marker: ${it.message}") }
        }
    }

    /** Visible for testing — starts as a new process does, with no marker known. */
    internal fun resetForTesting() {
        synchronized(lock) {
            generation = 0L
            onDisk = false
        }
    }
}
