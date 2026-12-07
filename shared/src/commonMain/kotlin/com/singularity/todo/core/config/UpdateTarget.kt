package com.singularity.todo.core.config

/**
 * The update mechanism selected for one RemoteConfigSnapshot.
 *
 * This is a pure decision so both platform shells and tests can state the
 * selection rule without touching Android's `Intent` or Play Core.
 */
sealed interface UpdateTarget {
    data object GooglePlay : UpdateTarget

    data object RuStore : UpdateTarget

    data class DirectUrl(val url: String) : UpdateTarget
}

/**
 * Selects the store for an Android update offer.
 *
 * [sideloadFallbackUrl] is non-null only for the GitHub Releases APK channel. A
 * sideloaded app keeps the remote-config default `GOOGLE_PLAY`, but Play Core
 * cannot see an update for a copy installed outside Play. In that case the
 * sideload channel must open the GitHub releases page rather than silently
 * suppressing the offer. A future Play build passes `null` here and keeps the
 * existing Google Play behavior.
 */
fun resolveUpdateTarget(
    snapshot: RemoteConfigSnapshot,
    googlePlayUpdateAvailable: Boolean,
    sideloadFallbackUrl: String?,
    defaultDirectUrl: String,
): UpdateTarget {
    val explicitDirectUrl = snapshot.updateStoreUrl?.takeIf { it.isNotBlank() }
    val sideloadUrl = sideloadFallbackUrl?.takeIf { it.isNotBlank() }
    val directUrl = explicitDirectUrl ?: sideloadUrl ?: defaultDirectUrl
    return when (snapshot.updateStoreType) {
        UpdateStoreType.GOOGLE_PLAY -> {
            if (googlePlayUpdateAvailable || sideloadUrl == null) {
                UpdateTarget.GooglePlay
            } else {
                // A Play listing URL in updateStoreUrl belongs to the Play build;
                // it must not route a sideloaded APK back to Google Play.
                UpdateTarget.DirectUrl(sideloadUrl)
            }
        }

        UpdateStoreType.RUSTORE -> {
            UpdateTarget.RuStore
        }

        UpdateStoreType.SAMSUNG -> {
            UpdateTarget.DirectUrl(directUrl)
        }

        UpdateStoreType.DIRECT_URL -> {
            UpdateTarget.DirectUrl(directUrl)
        }
    }
}
