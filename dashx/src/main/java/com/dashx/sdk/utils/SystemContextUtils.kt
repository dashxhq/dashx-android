package com.dashx.android.utils

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Resources
import android.location.Location
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Looper
import android.provider.Settings
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.dashx.android.DashX
import com.dashx.android.DashXLog
import com.dashx.android.utils.SystemContextConstants.ADVERTISING_ID
import com.dashx.android.utils.SystemContextConstants.ADVERTISING_INFO_FETCHED
import com.dashx.android.utils.SystemContextConstants.AD_TRACKING_ENABLED
import com.google.android.gms.ads.identifier.AdvertisingIdClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface
import java.util.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private val displayMetricsInfo by lazy { Resources.getSystem().displayMetrics }

fun getIpHostAddresses(): HashMap<String, String> {
    val ipAddressHashMap = hashMapOf<String, String>()
    // NetworkInterface.getNetworkInterfaces() throws SocketException on some
    // devices/network states — return whatever we have rather than crashing.
    runCatching { NetworkInterface.getNetworkInterfaces()?.toList() }.getOrNull()?.map { networkInterface ->
        networkInterface.inetAddresses?.toList()?.filter {
            !it.isLoopbackAddress && (it is Inet4Address || it is Inet6Address)
        }?.map {
            when (it) {
                is Inet4Address -> {
                    ipAddressHashMap.put(SystemContextConstants.IPV4, it.hostAddress ?: "")
                }
                is Inet6Address -> {
                    ipAddressHashMap.put(SystemContextConstants.IPV6, it.hostAddress ?: "")
                }
                else -> {

                }
            }
        }
    }
    return ipAddressHashMap
}

fun getAppLocale(context: Context): Locale? {
    val configuration = context.resources.configuration
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
        configuration.locales[0]
    } else {
        configuration.locale
    }
}

fun getAppTimeZone(): String {
    return TimeZone.getDefault().id
}

fun getAppUserAgent(): String {
    return System.getProperty("http.agent") ?: ""
}

fun getBluetoothInfo(context: Context): Boolean {
    // On API 31+ reading the adapter state requires BLUETOOTH_CONNECT; on
    // older releases the legacy BLUETOOTH permission covers it. Without the
    // right permission `adapter.isEnabled` throws SecurityException.
    val requiredPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        android.Manifest.permission.BLUETOOTH_CONNECT
    } else {
        android.Manifest.permission.BLUETOOTH
    }
    if (!PermissionUtils.hasPermissions(context, requiredPermission)) {
        return false
    }

    // The service/adapter is absent on devices without Bluetooth (cast and
    // adapter are null), and `isEnabled` can still throw SecurityException on
    // some OEM builds even with the permission granted — degrade to false.
    return runCatching {
        val bluetoothManager =
            context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        bluetoothManager?.adapter?.isEnabled ?: false
    }.getOrDefault(false)
}

fun getWifiInfo(context: Context): Boolean {
    return if (PermissionUtils.hasPermissions(
            context,
            android.Manifest.permission.ACCESS_WIFI_STATE
        )
    ) {
        // WIFI_SERVICE can be null on devices without Wi-Fi hardware, and the
        // state read can throw SecurityException on some OEM builds — degrade
        // to false, consistent with the other network/device-state reads.
        runCatching {
            val wifiManager =
                context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wifiManager?.isWifiEnabled ?: false
        }.getOrDefault(false)
    } else false
}

@SuppressLint("MissingPermission")
fun getCellularInfo(context: Context): Boolean {
    if (PermissionUtils.hasPermissions(context, android.Manifest.permission.ACCESS_NETWORK_STATE)) {
        val connectivityManager =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false

        // Network-state reads can throw SecurityException on some OEM builds
        // even with the permission declared — degrade to "not cellular".
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val capabilities =
                    connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork)
                capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ?: false
            } else {
                connectivityManager.activeNetworkInfo?.isConnected ?: false
            }
        }.getOrDefault(false)
    }

    return false
}

fun getCarrierInfo(context: Context): String {
    // TELEPHONY_SERVICE is absent on non-telephony devices (many tablets,
    // Android TV, Wear), so the service can be null — coalesce to "".
    val telephonyManager =
        context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    return telephonyManager?.networkOperatorName ?: ""
}

@SuppressLint("HardwareIds")
fun getDeviceId(context: Context): String {
    // ANDROID_ID can be null on certain OEM builds despite the docs;
    // coalesce to "" so callers can `isNotEmpty()` instead of null-checking.
    return Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: ""
}

internal data class AdvertisingInfoSnapshot(
    val advertisingId: String,
    val adTrackingEnabled: Boolean,
    val fetched: Boolean
)

private val NO_ADVERTISING_INFO = AdvertisingInfoSnapshot(advertisingId = "", adTrackingEnabled = false, fetched = false)

/**
 * The stored advertising info, kept in memory so the system context can be read on the main thread
 * without opening the encrypted preferences.
 */
private val advertisingInfoCache = AtomicReference<AdvertisingInfoSnapshot?>(null)
private val advertisingHydrationStarted = AtomicBoolean(false)

internal fun resetAdvertisingInfoCacheForTesting() {
    advertisingInfoCache.set(null)
    advertisingHydrationStarted.set(false)
}

/**
 * Fills the cache from [prefs] only while it is empty, so a read that was slow to finish can never
 * replace a newer opt-out [storeAdvertisingInfo] has published since.
 */
internal fun hydrateAdvertisingInfoCache(prefs: SharedPreferences): AdvertisingInfoSnapshot {
    val stored = AdvertisingInfoSnapshot(
        advertisingId = prefs.getStringOrNull(ADVERTISING_ID) ?: "",
        adTrackingEnabled = prefs.getBooleanOrDefault(AD_TRACKING_ENABLED, false),
        fetched = prefs.getBooleanOrDefault(ADVERTISING_INFO_FETCHED, false)
    )
    advertisingInfoCache.compareAndSet(null, stored)
    return advertisingInfoCache.get() ?: stored
}

private fun isMainThread(): Boolean {
    val looper = Looper.myLooper()
    return looper != null && looper == Looper.getMainLooper()
}

private fun advertisingInfo(context: Context): AdvertisingInfoSnapshot {
    advertisingInfoCache.get()?.let { return it }
    getDashXSharedPreferencesIfLoaded()?.let { return hydrateAdvertisingInfoCache(it) }
    if (!isMainThread()) {
        return try {
            hydrateAdvertisingInfoCache(getDashXSharedPreferences(context))
        } catch (t: Throwable) {
            DashXLog.e(logText = "Failed to read the stored advertising info: ${t.message}")
            NO_ADVERTISING_INFO
        }
    }

    // Opening the preferences goes through the Android Keystore; the main thread takes the defaults
    // and the stored values are read behind it.
    if (advertisingHydrationStarted.compareAndSet(false, true)) {
        val appContext = context.applicationContext ?: context
        DashX.storageScope.launch {
            try {
                hydrateAdvertisingInfoCache(getDashXSharedPreferences(appContext))
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                advertisingHydrationStarted.set(false)
                DashXLog.e(logText = "Failed to read the stored advertising info: ${t.message}")
            }
        }
    }
    return NO_ADVERTISING_INFO
}

/** Empty when [getAdvertisingInfo] hasn't resolved, the user opted out, or Play Services is unavailable. */
fun getStoredAdvertisingId(context: Context): String = advertisingInfo(context).advertisingId

/** Defaults to `false` — treat unknown as opt-out, matching SystemContext. */
fun isAdTrackingEnabled(context: Context): Boolean = advertisingInfo(context).adTrackingEnabled

/** `true` once [getAdvertisingInfo] has resolved (success or failure). */
fun hasAdvertisingInfoBeenFetched(context: Context): Boolean = advertisingInfo(context).fetched

fun getDeviceManufacturer(): String {
    return Build.MANUFACTURER
}

fun getDeviceModel(): String {
    return Build.MODEL
}

fun getDeviceName(): String {
    val model = Build.MODEL
    val manufacturer = Build.MANUFACTURER
    return if (model.startsWith(manufacturer)) {
        model.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
    } else {
        "$manufacturer $model".replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
    }
}

fun getDeviceKind(): String {
    return "android"
}

fun getAdvertisingInfo(context: Context?) {
    // Nothing awaits this coroutine, so an exception escaping it would reach the default handler and
    // crash the host.
    CoroutineScope(Dispatchers.IO).launch {
        try {
            storeAdvertisingInfo(context)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            DashXLog.e(logText = "Advertising info refresh failed: ${t.message}")
        }
    }
}

/**
 * The advertising id and whether ad tracking is enabled. The only code that touches the ads
 * identifier library, which a host may exclude: none of its types leaves this function.
 */
private fun fetchAdvertisingId(context: Context?): Pair<String, Boolean> =
    try {
        val info = context?.let { AdvertisingIdClient.getAdvertisingIdInfo(it) }
        (info?.id ?: "") to !(info?.isLimitAdTrackingEnabled ?: true)
    } catch (t: Throwable) {
        // Typically GooglePlayServicesNotAvailableException, or NoClassDefFoundError in a host
        // that excludes the library. The fetch is still marked as completed by the caller, so
        // the backfill trigger converges instead of looping.
        DashXLog.e(logText = "Advertising id unavailable: ${t.message ?: t::class.java.simpleName}")
        "" to false
    }

private suspend fun storeAdvertisingInfo(context: Context?) {
    val (newAdvertisingId, newAdTrackingEnabled) = fetchAdvertisingId(context)
    context?.let {
        // On the storage lane, so concurrent refreshes write and publish in one order and the
        // cache always ends on the latest consent.
        withContext(DashX.storageDispatcher) {
            runCatching {
                val prefs = getDashXSharedPreferences(it)
                val previousAdvertisingId = prefs.getStringOrNull(ADVERTISING_ID) ?: ""
                val previousAdTrackingEnabled = prefs.getBooleanOrDefault(AD_TRACKING_ENABLED, false)
                prefs.edit().apply {
                    putString(ADVERTISING_ID, newAdvertisingId)
                    putBoolean(AD_TRACKING_ENABLED, newAdTrackingEnabled)
                    putBoolean(ADVERTISING_INFO_FETCHED, true)
                    // Invalidate the ad-info version when the ID or consent
                    // changes — otherwise the next refresh short-circuits on
                    // the version match and the new state is stranded.
                    if (newAdvertisingId != previousAdvertisingId ||
                        newAdTrackingEnabled != previousAdTrackingEnabled
                    ) {
                        remove(SHARED_PREFERENCES_KEY_SUBSCRIBED_AD_INFO_VERSION)
                    }
                }.apply()
            }.onFailure { DashXLog.e(logText = "Failed to store the advertising info: ${it.message}") }
            // Published even when it could not be stored, so this process still has it.
            advertisingInfoCache.set(
                AdvertisingInfoSnapshot(newAdvertisingId, newAdTrackingEnabled, fetched = true)
            )
        }
    }
    DashX.refreshSubscriptionDeviceInfo()
}

@SuppressLint("MissingPermission")
fun getLocationCoordinates(context: Context): Location? {
    if (
        ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.ACCESS_COARSE_LOCATION
        ) != PackageManager.PERMISSION_GRANTED &&
        ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.ACCESS_FINE_LOCATION
        ) != PackageManager.PERMISSION_GRANTED
    ) {
        return null
    }

    val locationManager =
        context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null

    // GPS_PROVIDER may not exist on the device (IllegalArgumentException) and
    // the read can still throw SecurityException despite the checks above.
    return runCatching {
        locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
    }.getOrNull()
}

fun getOsName(): String {
    // Reflecting over Build.VERSION_CODES can throw (IllegalAccessException /
    // non-int fields); the OS-name label is best-effort, so degrade to "".
    return runCatching {
        var osName = ""
        val fields = Build.VERSION_CODES::class.java.fields
        fields.filter { it.getInt(Build.VERSION_CODES::class) == Build.VERSION.SDK_INT }
            .forEach {
                osName = it.name
            }
        osName
    }.getOrDefault("")
}

fun getOsVersion(): String {
    return Build.VERSION.RELEASE
}

fun getScreenHeight(): Int {
    return displayMetricsInfo.heightPixels
}

fun getScreenWidth(): Int {
    return displayMetricsInfo.widthPixels
}

fun getScreenDensity(): Int {
    return displayMetricsInfo.densityDpi
}
