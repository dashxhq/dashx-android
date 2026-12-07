@file:JvmName("Utils")

package com.dashx.android.utils

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.webkit.MimeTypeMap
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import com.dashx.android.DashXLog
import java.io.File
import java.io.InputStream
import java.time.Instant
import java.time.format.DateTimeFormatter

fun getPackageInfo(context: Context): PackageInfo =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.PackageInfoFlags.of(PackageManager.GET_META_DATA.toLong())
        )
    } else {
        context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_META_DATA)
    }

fun getPrefKey(context: Context) = "$PACKAGE_NAME.$DEFAULT_INSTANCE.packageName"

private const val ENCRYPTED_PREFS_FILE = "$PACKAGE_NAME.$DEFAULT_INSTANCE.secure"

private val dashXSharedPreferencesLock = Any()

@Volatile
private var dashXSharedPreferences: SharedPreferences? = null

// Opening the encrypted preferences goes through the Android Keystore, which is too slow to repeat
// for every event on the caller's thread.
fun getDashXSharedPreferences(context: Context): SharedPreferences =
    dashXSharedPreferences ?: synchronized(dashXSharedPreferencesLock) {
        dashXSharedPreferences ?: openThroughSeam(context.applicationContext ?: context)
            .also { dashXSharedPreferences = it }
    }

/** The preferences when they are already open, without opening them or waiting for another thread that is. */
internal fun getDashXSharedPreferencesIfLoaded(): SharedPreferences? = dashXSharedPreferences

/**
 * False only when [openDashXSharedPreferences] hit a Keystore or crypto error on API 23+ and fell
 * back to the plaintext legacy file, so one-time migrations stay pending until encrypted storage
 * recovers.
 */
@Volatile
internal var dashXSharedPreferencesOpenedPrimaryStore: Boolean = false

/** Visible for testing — replaces how the preferences are opened. */
internal var sharedPreferencesOpener: (Context) -> SharedPreferences = ::openDashXSharedPreferences

private fun openThroughSeam(context: Context): SharedPreferences {
    // A test opener stands for the primary store unless it says otherwise; the real one reports its own outcome.
    dashXSharedPreferencesOpenedPrimaryStore = true
    return sharedPreferencesOpener(context)
}

/** Visible for testing — drops the cached preferences so the next read opens them again. */
internal fun resetDashXSharedPreferencesForTesting() {
    synchronized(dashXSharedPreferencesLock) {
        dashXSharedPreferences = null
        dashXSharedPreferencesOpenedPrimaryStore = false
        sharedPreferencesOpener = ::openDashXSharedPreferences
        resetAdvertisingInfoCacheForTesting()
    }
}

/**
 * Visible for testing — as [resetDashXSharedPreferencesForTesting], with [opener] opening them next.
 * In one step, so work left running by an earlier test cannot open them with the default opener
 * in between.
 */
internal fun resetDashXSharedPreferencesForTesting(opener: (Context) -> SharedPreferences) {
    synchronized(dashXSharedPreferencesLock) {
        resetDashXSharedPreferencesForTesting()
        sharedPreferencesOpener = opener
    }
}

/** Reads [key], or null when the stored value cannot be decrypted; see [readOrDrop]. */
internal fun SharedPreferences.getStringOrNull(key: String): String? =
    readOrDrop(key, null) { getString(key, null) }

/** Reads [key], or [default] when the stored value cannot be decrypted; see [readOrDrop]. */
internal fun SharedPreferences.getBooleanOrDefault(key: String, default: Boolean): Boolean =
    readOrDrop(key, default) { getBoolean(key, default) }

/** Reads [key], or [default] when the stored value cannot be decrypted; see [readOrDrop]. */
internal fun SharedPreferences.getLongOrDefault(key: String, default: Long): Long =
    readOrDrop(key, default) { getLong(key, default) }

/**
 * EncryptedSharedPreferences throws `SecurityException: Could not decrypt value` for a value sealed
 * under another keyset. The SDK reads on Firebase and coroutine callback threads, where a throw
 * crashes the host, so an unreadable entry falls back to [fallback] and is removed for the next write
 * to replace.
 */
private inline fun <T> SharedPreferences.readOrDrop(key: String, fallback: T, read: () -> T): T =
    try {
        read()
    } catch (t: Throwable) {
        DashXLog.e(logText = "Unreadable preference '$key': ${t.message}")
        // Dropped only when the value itself is at fault, not for an Error such as a linkage
        // failure or exhausted memory, which says nothing about what is stored.
        if (t is Exception) runCatching { edit().remove(key).apply() }
        fallback
    }

private fun openDashXSharedPreferences(context: Context): SharedPreferences {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        try {
            val masterKeyAlias = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
            val encryptedPrefs = EncryptedSharedPreferences.create(
                ENCRYPTED_PREFS_FILE,
                masterKeyAlias,
                context,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
            migrateFromLegacyPrefs(context, encryptedPrefs)
            dashXSharedPreferencesOpenedPrimaryStore = true
            return encryptedPrefs
        } catch (_: Exception) {
            // Fall through to unencrypted SharedPreferences. Not for an Error: a crypto library
            // version conflict in the host surfaces as a LinkageError on every launch, and the
            // identity token must not settle in the plaintext file for good. It propagates to
            // the callers, which all catch it, and the identity then lives in memory.
            dashXSharedPreferencesOpenedPrimaryStore = false
        }
    } else {
        dashXSharedPreferencesOpenedPrimaryStore = true
    }
    return context.getSharedPreferences(getPrefKey(context), Context.MODE_PRIVATE)
}

private fun migrateFromLegacyPrefs(context: Context, encryptedPrefs: SharedPreferences) =
    migrateLegacyPrefs(context.getSharedPreferences(getPrefKey(context), Context.MODE_PRIVATE), encryptedPrefs)

/** Moves what the plaintext file holds into the encrypted one. */
internal fun migrateLegacyPrefs(legacyPrefs: SharedPreferences, encryptedPrefs: SharedPreferences) {
    val entries = legacyPrefs.all
    if (entries.isEmpty()) return

    val editor = encryptedPrefs.edit()
    for ((key, value) in entries) {
        when (value) {
            is String -> editor.putString(key, value)
            is Boolean -> editor.putBoolean(key, value)
            is Long -> editor.putLong(key, value)
            is Int -> editor.putInt(key, value)
            is Float -> editor.putFloat(key, value)
        }
    }
    // A removed value is not among the entries: an account saved here without a token must not
    // be left with the token the encrypted file holds for the account before it.
    if (SHARED_PREFERENCES_KEY_ACCOUNT_UID in entries && SHARED_PREFERENCES_KEY_IDENTITY_TOKEN !in entries) {
        editor.remove(SHARED_PREFERENCES_KEY_IDENTITY_TOKEN)
    }
    editor.apply()
    legacyPrefs.edit().clear().apply()
}

/**
 * The MIME type of [file], from its extension: the content resolver reports one for content://
 * URIs only, not for the file:// URI of a plain file.
 */
internal fun mimeTypeOf(context: Context?, file: File): String? =
    runCatching { MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) }.getOrNull()
        ?: runCatching { context?.contentResolver?.getType(Uri.fromFile(file)) }.getOrNull()

fun getFileContentType(context: Context?, file: File): String {
    val mimeType = mimeTypeOf(context, file)
    if (mimeType != null && mimeType.startsWith("image")) {
        return FileConstants.IMAGE_CONTENT_TYPE
    } else if (mimeType != null && mimeType.startsWith("video")) {
        return FileConstants.VIDEO_CONTENT_TYPE
    }
    return FileConstants.FILE_CONTENT
}

fun generateMuxVideoUrl(playbackId: String?): String {
    return "https://stream.mux.com/$playbackId.m3u8"
}

/** Formats an event time (epoch milliseconds) as the ISO 8601 `timestamp` sent with a track event. */
internal fun trackTimestamp(epochMillis: Long): String =
    DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(epochMillis))
