package com.singularity.todo.feature.profile

import com.singularity.todo.core.ids.nextId
import kotlinx.serialization.Serializable

/**
 * Stable, unique identifier for a user profile.
 * ULID — sortable by creation time, 26-char Crockford base32.
 *
 * Serializable because the profile is a synced document: its id travels on the
 * wire as the row's key. See ADR
 * `2026-12-16-the-profile-deletion-travels-as-a-document-at-account-scope`.
 */
@Serializable
@JvmInline
value class ProfileId(val value: String) {
    companion object {
        fun generate() = ProfileId(nextId())

        fun fromString(value: String) = ProfileId(value)

        val default = ProfileId("default")
    }
}
