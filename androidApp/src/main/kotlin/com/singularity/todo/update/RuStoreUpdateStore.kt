package com.singularity.todo.update

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.CancellationException

private const val TAG = "RuStoreUpdateStore"

/**
 * [UpdateStorePort] backed by RuStore's App Updates SDK.
 *
 * ## Setup
 * Add to `build.gradle.kts` (when ready):
 * ```kotlin
 * implementation("com.rustore.rustoreappupdate:rustoreappupdate:1.0.0")
 * ```
 *
 * Then replace [offerUpdate] implementation with the real SDK call:
 * ```kotlin
 * RustoreUpdateManager.getInstance(context).startUpdateFlow(...)
 * ```
 *
 * Until then, [offerUpdate] falls back to opening [directUpdateUrl] in a browser.
 *
 * The fallback catches the one failure it can name — no activity can open the
 * URL — and lets the others through. A `SecurityException` is not a missing
 * browser, and saying it is would send the reader of the log looking in the
 * wrong place.
 */
class RuStoreUpdateStore(
    private val context: Context,
    private val directUpdateUrl: String = "https://rustore.ru/app/com.singularity.todo",
) : UpdateStorePort {
    override suspend fun offerUpdate(): Boolean =
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(directUpdateUrl))
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: ActivityNotFoundException) {
            // No browser on the device can handle ACTION_VIEW for this
            // URL. Logging rather than a bare `false`, so a user reporting
            // "the update button does nothing" is diagnosable.
            android.util.Log.w(TAG, "No activity can open $directUpdateUrl", e)
            false
        }
}
