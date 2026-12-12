@file:JvmName("Constants")

package com.dashx.android.utils

const val PACKAGE_NAME = "com.dashx.android"
const val DEFAULT_INSTANCE = "default"

const val SHARED_PREFERENCES_PREFIX = PACKAGE_NAME
const val SHARED_PREFERENCES_KEY_ACCOUNT_UID =
    "$SHARED_PREFERENCES_PREFIX.$DEFAULT_INSTANCE.account_uid"
const val SHARED_PREFERENCES_KEY_ACCOUNT_ANONYMOUS_UID =
    "$SHARED_PREFERENCES_PREFIX.$DEFAULT_INSTANCE.account_anonymous_uid"
const val SHARED_PREFERENCES_KEY_IDENTITY_TOKEN =
    "$SHARED_PREFERENCES_PREFIX.$DEFAULT_INSTANCE.identity_token"
const val SHARED_PREFERENCES_KEY_DEVICE_TOKEN =
    "$SHARED_PREFERENCES_PREFIX.$DEFAULT_INSTANCE.device_token"
/// The account uid the saved device token was subscribed for; empty for an anonymous account,
/// absent when recorded by a version before 1.8.0.
const val SHARED_PREFERENCES_KEY_SUBSCRIBED_ACCOUNT_UID =
    "$SHARED_PREFERENCES_PREFIX.$DEFAULT_INSTANCE.subscribed_account_uid"
const val SHARED_PREFERENCES_KEY_BUILD = "$SHARED_PREFERENCES_PREFIX.$DEFAULT_INSTANCE.build"
const val SHARED_PREFERENCES_KEY_VERSION = "$SHARED_PREFERENCES_PREFIX.$DEFAULT_INSTANCE.version"
const val SHARED_PREFERENCES_KEY_SUBSCRIBED_LIBRARY_VERSION =
    "$SHARED_PREFERENCES_PREFIX.$DEFAULT_INSTANCE.subscribed_library_version"
/// SDK version for which the contact's advertising info was last synced.
/// Separate from [SHARED_PREFERENCES_KEY_SUBSCRIBED_LIBRARY_VERSION] so the
/// core subscribe cache isn't blocked waiting for the async
/// [getAdvertisingInfo] fetch.
const val SHARED_PREFERENCES_KEY_SUBSCRIBED_AD_INFO_VERSION =
    "$SHARED_PREFERENCES_PREFIX.$DEFAULT_INSTANCE.subscribed_ad_info_version"
const val INTERNAL_EVENT_APP_INSTALLED = "Application Installed"
const val INTERNAL_EVENT_APP_UPDATED = "Application Updated"
const val INTERNAL_EVENT_APP_OPENED = "Application Opened"
const val INTERNAL_EVENT_APP_BACKGROUNDED = "Application Backgrounded"
const val INTERNAL_EVENT_APP_CRASHED = "Application Crashed"
const val INTERNAL_EVENT_APP_SCREEN_VIEWED = "\$screen"
/** Emitted when a deep link URI is processed (push, app links, etc.). */
const val EVENT_DEEP_LINK_OPENED = "Deep Link Opened"
/** Emitted on every notification tap regardless of navigation type (deep link, screen, click action, etc.). */
const val EVENT_NOTIFICATION_NAVIGATED = "Push Notification Tapped"

const val DATA = "data"

object UserAttributes {
    const val UID = "uid"
    const val ANONYMOUS_UID = "anonymousUid"
    const val EMAIL = "email"
    const val PHONE = "phone"
    const val NAME = "name"
    const val FIRST_NAME = "firstName"
    const val LAST_NAME = "lastName"
}

object RequestType {
    const val PUT = "PUT"
}

object FileConstants {
    const val CONTENT_TYPE = "Content-Type"
    const val IMAGE_CONTENT_TYPE = "image/*"
    const val VIDEO_CONTENT_TYPE = "video/*"
    const val FILE_CONTENT = "*/*"
}

object UploadConstants {
    const val POLL_INTERVAL: Long = 3000
    const val POLL_TIME_OUT = 10

    const val READY = "ready"
    const val WAITING = "waiting"
}

object SystemContextConstants {
    const val LOCALE = "locale"
    const val TIME_ZONE = "timeZone"
    const val USER_AGENT = "userAgent"
    const val IPV4 = "ipV4"
    const val IPV6 = "ipV6"

    /**
     * Sent as [IPV4], as the web SDK does. The device sees only its own interface address, often a
     * private one that no IP database locates, so the API uses the IP the request came from, over
     * IPv4 or IPv6, when this is not one.
     */
    const val UNKNOWN_IPV4 = "NA"

    // App
    const val APP = "app"
    const val NAMESPACE = "namespace"
    const val VERSION_NUMBER = "version"
    const val VERSION_CODE = "versionCode"
    const val BUILD = "build"
    const val RELEASE_MODE = "releaseMode"
    const val RELEASE = "release"
    const val DEBUG = "debug"

    // Library
    const val LIBRARY = "library"
    const val VERSION = "version"

    // Network
    const val NETWORK = "network"
    const val WIFI = "wifi"
    const val CELLULAR = "cellular"
    const val CARRIER = "carrier"
    const val BLUETOOTH = "bluetooth"

    // Device
    const val DEVICE = "device"
    const val AD_TRACKING_ENABLED = "adTrackingEnabled"
    const val ADVERTISING_ID = "advertisingId"
    /// `true` once [getAdvertisingInfo] has resolved (success or failure).
    /// Subscribe checks this before committing the ad-info version marker.
    const val ADVERTISING_INFO_FETCHED = "advertisingInfoFetched"
    const val ID = "id"
    const val KIND = "kind"
    const val MANUFACTURER = "manufacturer"
    const val MODEL = "model"

    // Os
    const val OS = "os"
    const val OS_NAME = "name"
    const val OS_VERSION = "version"

    //Screen
    const val SCREEN = "screen"
    const val HEIGHT = "height"
    const val WIDTH = "width"
    const val DENSITY = "density"
    const val NAME = "name"

    // Location
    const val LOCATION = "location"
    const val CITY = "city"
    const val COUNTRY = "country"
    const val LATITUDE = "latitude"
    const val LONGITUDE = "longitude"
    const val SPEED = "speed"
}
