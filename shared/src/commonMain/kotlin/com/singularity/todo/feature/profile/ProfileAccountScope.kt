package com.singularity.todo.feature.profile

/**
 * The account the profiles belong to, and what that account says about them.
 *
 * A profile is a local row, but its lifecycle is an account-wide affair: the
 * account names it, the server's tombstones outlive the device that saw them,
 * and the journal that carries a change between devices belongs to the account
 * too. These are the questions the repository asks about the account, and they
 * live here so that the repository itself stays about profiles.
 *
 * @param collaborators the seams the account is read through.
 */
internal class ProfileAccountScope(private val collaborators: ProfileRepositoryCollaborators) {
    /** The account that owns the profiles, or null when nobody is signed in. */
    fun accountId(): String? = collaborators.currentAccountIdProvider()?.takeIf { it.isNotBlank() }

    /**
     * The account the profiles belong to.
     *
     * The session names it, and the current user carries the same id: a process
     * that knows the session but not the ambient user still knows its account.
     */
    fun ownerId(): String? =
        accountId()
            ?: collaborators
                .currentUserProvider()
                ?.userId
                ?.value
                ?.value
                ?.takeIf { it.isNotBlank() }

    /**
     * Refuses a change to a profile that another device has deleted.
     *
     * The tombstone is the server's answer, and it is final: a profile that was
     * deleted on another device must not come back because this device renamed it.
     */
    suspend fun rejectTombstoned(
        ownerId: String?,
        profileId: ProfileId,
    ) {
        if (ownerId != null &&
            collaborators.lifecycleJournalProvider()?.isTombstoned(ownerId, profileId) == true
        ) {
            error("Profile was deleted on another device: ${profileId.value}")
        }
    }

    /** Records the profile in the account-level lifecycle journal, when there is one. */
    suspend fun journalUpsert(
        ownerId: String?,
        profile: Profile,
    ) {
        if (ownerId == null) return
        collaborators.lifecycleJournalProvider()?.recordUpsert(ownerId, profile)
    }

    /** Runs the block in the transaction that is open around it, when there is one. */
    suspend fun <T> inTransaction(block: suspend () -> T): T =
        collaborators.unitOfWorkProvider()?.write(block) ?: block()
}
