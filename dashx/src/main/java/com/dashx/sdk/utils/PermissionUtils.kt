package com.dashx.android.utils

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.ActivityCompat
import com.dashx.android.DashX
import com.dashx.android.DashXLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

object PermissionUtils {
    private val tag = PermissionUtils::class.java.simpleName

    private const val PREFS_NAME = "com.dashx.android.permissions"
    private const val KEY_MIGRATED = "_migrated_from_encrypted_prefs"

    fun hasPermissions(context: Context, vararg permissions: String): Boolean {
        if (requireRuntimePermissions()) {
            for (permission in permissions) {
                if (ActivityCompat.checkSelfPermission(
                        context,
                        permission
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    return false
                }
            }
        }

        return true
    }

    fun requestPermission(activity: Activity, permission: String, requestCode: Int) {
        if (!requireRuntimePermissions()) {
            DashXLog.d(tag, "no permissions required")
        }

        if (hasPermissions(activity, permission)) {
            DashXLog.d(tag, "requestPermission(): already granted")
            return
        }

        // A dialog shown on an activity that is going away throws BadTokenException.
        if (activity.isFinishing || activity.isDestroyed) return

        val permissionName =
            permission.substringAfterLast(".").lowercase().replaceFirstChar { it.titlecase() }

        if (ActivityCompat.shouldShowRequestPermissionRationale(activity, permission)) {
            val builder = buildAlertDialog(activity)

            with(builder)
            {
                setMessage("$permissionName permission is needed for this app to function properly.")
                setPositiveButton("Proceed", DialogInterface.OnClickListener { dialog, id ->
                    markPermissionAsAskedTwice(activity, permission)
                    ActivityCompat.requestPermissions(activity, arrayOf(permission), requestCode)
                })
                showSafely()
            }
        } else {
            val flags = flagPreferences(activity)
            when {
                flags.getBoolean(permission, false) -> showSettingsDialog(activity, permissionName)
                flags.getBoolean(KEY_MIGRATED, false) ->
                    ActivityCompat.requestPermissions(activity, arrayOf(permission), requestCode)
                else -> requestAfterMigration(activity, permission, permissionName, requestCode)
            }
        }
    }

    private fun showSettingsDialog(activity: Activity, permissionName: String) {
        val builder = buildAlertDialog(activity)

        with(builder)
        {
            setMessage("$permissionName permission is needed for this app to function properly. Go to settings to enable this permission?")
            setPositiveButton("Proceed", DialogInterface.OnClickListener { dialog, id ->
                goToAppSettings(activity)
            })
            showSafely()
        }
    }

    /** A window token that is gone or not attached yet makes show() throw BadTokenException. */
    private fun AlertDialog.Builder.showSafely() {
        try {
            show()
        } catch (t: Throwable) {
            DashXLog.e(tag, "Failed to show the permission dialog: ${t.message}")
        }
    }

    /**
     * The first request after an upgrade, before the flags have been copied out of the encrypted
     * preferences: the copy runs off the main thread, as opening those preferences goes through the
     * Android Keystore, and the request is decided once the flag is known. A user who has already
     * denied the permission twice is still sent to Settings.
     */
    private fun requestAfterMigration(
        activity: Activity,
        permission: String,
        permissionName: String,
        requestCode: Int
    ) {
        val appContext = activity.applicationContext ?: activity
        DashX.storageScope.launch {
            val askedTwice = try {
                val encrypted = getDashXSharedPreferences(appContext)
                migratePermissionFlagsFrom(
                    appContext,
                    encrypted,
                    canMarkMigrated = dashXSharedPreferencesOpenedPrimaryStore
                )
                flagPreferences(appContext).getBoolean(permission, false) ||
                    encrypted.getBooleanOrDefault(permission, false)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                DashXLog.e(tag, "Failed to read the stored permission flags: ${t.message}")
                false
            }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                runCatching {
                    if (askedTwice) {
                        showSettingsDialog(activity, permissionName)
                    } else {
                        ActivityCompat.requestPermissions(activity, arrayOf(permission), requestCode)
                    }
                }.onFailure { DashXLog.e(tag, "Failed to request the permission: ${it.message}") }
            }
        }
    }

    /**
     * Copies the asked-twice flags from the encrypted preferences, where they were kept before, to
     * the plain file they are read from now. Runs once; [canMarkMigrated] is false when the encrypted
     * preferences could not be opened and [encryptedPrefs] is the empty fallback file, so the copy
     * is tried again on a later launch rather than recorded as done with nothing copied.
     */
    internal fun migratePermissionFlagsFrom(
        context: Context,
        encryptedPrefs: SharedPreferences,
        canMarkMigrated: Boolean
    ) {
        val flags = flagPreferences(context)
        if (flags.getBoolean(KEY_MIGRATED, false)) return

        val entries = try {
            encryptedPrefs.all
        } catch (t: Throwable) {
            DashXLog.e(tag, "Failed to migrate permission flags: ${t.message}")
            return
        }

        val editor = flags.edit()
        for ((key, value) in entries) {
            if (value == true && isPermissionFlag(key)) editor.putBoolean(key, true)
        }
        if (canMarkMigrated) editor.putBoolean(KEY_MIGRATED, true)
        editor.apply()
    }

    /** Every SDK key carries the SDK's prefix except the two advertising-info booleans. */
    private fun isPermissionFlag(key: String): Boolean =
        !key.startsWith(SHARED_PREFERENCES_PREFIX) &&
            key != SystemContextConstants.AD_TRACKING_ENABLED &&
            key != SystemContextConstants.ADVERTISING_INFO_FETCHED

    /**
     * A plain file of its own: whether a permission was asked for twice is not secret, and it is read
     * on the UI thread, where the encrypted preferences must not be opened.
     */
    private fun flagPreferences(context: Context): SharedPreferences =
        (context.applicationContext ?: context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun requireRuntimePermissions(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
    }

    private fun goToAppSettings(activity: Activity) {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", activity.packageName, null)
        )
        intent.addCategory(Intent.CATEGORY_DEFAULT)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            activity.startActivity(intent)
        } catch (t: Throwable) {
            DashXLog.e(tag, "Failed to open the app settings: ${t.message}")
        }
    }

    private fun markPermissionAsAskedTwice(activity: Activity, permission: String) {
        flagPreferences(activity)
            .edit()
            .putBoolean(permission, true)
            .apply()
    }

    private fun buildAlertDialog(activity: Activity): AlertDialog.Builder {
        val builder = AlertDialog.Builder(activity)

        with(builder)
        {
            setTitle("Permission needed")
            setCancelable(false)
            setNegativeButton("Maybe Later", DialogInterface.OnClickListener { dialog, id ->
                dialog.cancel()
            })
        }

        return builder
    }
}
