package com.singularity.todo.feature.profile.domain.port

import com.singularity.todo.core.repository.GenericUserScopedRepository
import com.singularity.todo.feature.profile.Profile
import com.singularity.todo.feature.profile.ProfileId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Repository for profile CRUD and active-profile selection.
 *
 * Profile records live in Room (durable, syncable), while the active-profile
 * key lives in DataStore (survives DB resets and wipes).
 */
interface ProfileRepository : GenericUserScopedRepository<Profile, ProfileId> {
    /** Watch the currently active profile. Emits the default if none selected. */
    fun activeProfile(): Flow<Profile>

    /** The active profile ID as a StateFlow for cheap reads. */
    val activeProfileId: StateFlow<ProfileId>

    /** Switch the active profile. Not part of generic CRUD. */
    suspend fun switchTo(id: ProfileId): Result<Unit>

    /**
     * Case-insensitive lookup by name.
     * Returns `null` if no profile with that name exists.
     */
    suspend fun findByName(name: String): Profile?

    /**
     * Idempotent first-run seed. If the profiles table is empty, inserts the
     * default 'Personal' profile (and on CLI/MCP hosts also the 'AI Agent'
     * profile used by `--profile=ai-agent`). Safe to call repeatedly.
     */
    suspend fun ensureDefaults(extraProfiles: List<Triple<String, String, Int>> = emptyList())

    /**
     * How many of the profile's changes are still waiting to be sent.
     *
     * Zero means the server has seen everything the profile changed; a
     * positive number means the profile holds changes that are still queued.
     * The queue is per scope — the push path sends the *active* profile's rows
     * — so a profile that is deleted while its changes are queued strands
     * them: the scope they belong to is never active again, and nothing sends
     * them. That is what the delete warning is about.
     */
    suspend fun unsentChangeCount(profileId: ProfileId): Int
}
