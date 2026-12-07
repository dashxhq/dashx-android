package com.dashx.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent

/**
 * In-app browser helpers for notification "rich landing" URLs.
 * Uses Chrome Custom Tabs when a supporting browser is available; falls back to a plain
 * [Intent.ACTION_VIEW] otherwise.
 */
object DashXBrowser {
    /**
     * Opens [url] in a Custom Tabs browser. When no Custom Tabs provider is installed on the
     * device the URL is opened via [Intent.ACTION_VIEW] as a fallback.
     */
    fun openRichLanding(context: Context, url: String) {
        val uri = Uri.parse(url.trim())
        // Resolved inside a guard as well: the Custom Tabs library may be excluded by the host.
        val packageName = try {
            CustomTabsClient.getPackageName(context, null)
        } catch (e: Throwable) {
            DashXLog.e("DashXBrowser", "Custom Tabs unavailable: ${e.message}; falling back to ACTION_VIEW")
            null
        }
        if (packageName != null) {
            // launchUrl() ultimately calls startActivity() and can throw
            // (e.g. the resolved provider was disabled/uninstalled since
            // resolution). Guard it and fall through to ACTION_VIEW rather
            // than letting it escape the notification-click flow.
            try {
                CustomTabsIntent.Builder()
                    .build()
                    .also { it.intent.setPackage(packageName) }
                    .launchUrl(context, uri)
                return
            } catch (e: Throwable) {
                DashXLog.e(
                    "DashXBrowser",
                    "Custom Tabs launch failed for URL: $url – ${e.message}; falling back to ACTION_VIEW"
                )
            }
        }

        try {
            val fallback = Intent(Intent.ACTION_VIEW, uri)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(fallback)
        } catch (e: Throwable) {
            DashXLog.e("DashXBrowser", "No Activity found for URL: $url – ${e.message}")
        }
    }
}
