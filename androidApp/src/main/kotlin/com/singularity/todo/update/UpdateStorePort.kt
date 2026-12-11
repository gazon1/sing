package com.singularity.todo.update

/**
 * Port for offering app updates from an app store or distribution platform.
 *
 * Implementations are selected at runtime based on
 * [com.singularity.todo.core.config.RemoteConfigSnapshot.updateStoreType].
 *
 * The offer is a suspend function because the stores it talks to answer
 * asynchronously: a store that has not answered yet is not a store that has
 * nothing to offer.
 */
interface UpdateStorePort {
    /**
     * Offers the update to the user.
     *
     * Returns true when the offer was made — the page was opened — and false
     * when the store could not open it.
     */
    suspend fun offerUpdate(): Boolean
}

/**
 * Opens an update page in a browser.
 *
 * The fallback for a build that has no in-app update SDK — a sideloaded APK,
 * F-Droid, or a store whose SDK is not integrated yet.
 */
interface DirectUrlStore {
    /** Opens [url]. Returns true when a browser was launched. */
    fun open(url: String): Boolean
}

/**
 * The cooldown between two update offers.
 *
 * The offer is recorded only when it was actually made — a check that found
 * nothing, or a flow that never started, must not start the cooldown.
 */
interface UpdateCooldown {
    /** Days elapsed since the last offer that was made. [Long.MAX_VALUE] if there was none. */
    fun daysSinceLastOffer(): Long

    /** Records that an offer was made — shown to the user, accepted or refused. */
    fun recordUpdateOffered()
}
