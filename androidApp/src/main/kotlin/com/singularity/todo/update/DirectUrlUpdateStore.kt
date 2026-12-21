package com.singularity.todo.update

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri

private const val TAG = "DirectUrlUpdateStore"

/**
 * [UpdateStorePort] that opens a custom URL in a browser.
 *
 * Used when no in-app update SDK is available (e.g. F-Droid, Amazon Appstore,
 * or a direct APK distribution). The URL typically points to the app's page
 * on the relevant store.
 *
 * Since there is no SDK to query for update availability, the store cannot
 * tell the caller whether an update exists: it opens the page on request.
 */
class DirectUrlUpdateStore(private val context: Context) : DirectUrlStore {
    /**
     * Opens [url] in a browser via [Intent.ACTION_VIEW].
     * The user can then manually trigger the update from the store page.
     */
    override fun open(url: String): Boolean =
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (e: ActivityNotFoundException) {
            // No browser on the device can handle ACTION_VIEW for this URL. Logging rather
            // than returning a bare `false`, so a user reporting "the update button does
            // nothing" is diagnosable from a bug report.
            android.util.Log.w(TAG, "No activity can open $url", e)
            false
        }
}
