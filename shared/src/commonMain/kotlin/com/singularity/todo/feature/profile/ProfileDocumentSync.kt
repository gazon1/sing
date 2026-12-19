package com.singularity.todo.feature.profile

import com.singularity.todo.core.database.ProfileDao
import com.singularity.todo.core.database.ProfileEntity
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.repository.ProfileScopeGoneException
import com.singularity.todo.core.sync.SyncScope

/**
 * A profile document that arrived from the server, and what it does to the row.
 *
 * ## Why this is a class and not a part of the repository
 *
 * A profile travels as a **document** in the **account** scope — the scope whose
 * profile id is empty — because a profile belongs to the account rather than to
 * one of the account's profiles: a device working in `work` still has to learn
 * that `home` was deleted. See ADR
 * `2026-12-16-the-profile-deletion-travels-as-a-document-at-account-scope`.
 *
 * ## Why the write is here and not in the repository
 *
 * The write rules (`SyncedWriteEnqueuesTest`) ask every method that writes a
 * synced row to enqueue a patch about it — and a document that *arrived* from the
 * server is the one write that must not: enqueueing it would push the server's
 * own document straight back. The rules know that write by the name of the
 * method the server's writer calls, and the name they know is the repository's
 * own.
 *
 * So the remote apply is not the repository's method: it is this one, and the
 * repository's `applyRemote` is the port's name for it. The repository keeps what
 * is the repository's — the profile record, the active profile, the guarded
 * delete, and the patch that describes a write *this* device made.
 *
 * @param profileDao where the profile's own row lives.
 * @param unitOfWorkProvider the transaction a remote deletion is applied in.
 */
class ProfileDocumentSync(private val profileDao: ProfileDao, private val unitOfWorkProvider: () -> UnitOfWork?) {
    /**
     * Applies a profile document that arrived from the server.
     *
     * A document without a tombstone is the profile as it is: the row is written, and
     * the profile's own fields travel with it. A document with a tombstone is a
     * deletion: the profile and its content go — a profile is a namespace, and a
     * namespace whose rows are gone but whose row is not would be a namespace that
     * looks alive and holds nothing.
     *
     * The default profile is not applied. It is a per-device sentinel with a fixed
     * id, it does not travel, and the server's copy of it is not this device's
     * business.
     *
     * @param onProfileGone what the removal of a namespace is, in this process:
     *   the wipe of the content under it, in a transaction of its own, with the
     *   work that waits for the commit. The repository owns it, and this only says
     *   that the profile is gone.
     */
    suspend fun apply(
        document: ProfileDocument,
        onProfileGone: suspend (ProfileId, (suspend () -> Unit) -> Unit) -> Unit,
    ) {
        if (document.isDefault || document.id == ProfileId.default) {
            // The default profile does not travel: it is a per-device sentinel.
            return
        }
        if (document.deletedAt != null) {
            applyDeletion(document.id, document.userId.value, onProfileGone)
        } else {
            val written =
                profileDao.upsertInbound(
                    document.userId.value,
                    ProfileEntity(
                        id = document.id.value,
                        name = document.name,
                        emoji = document.emoji,
                        colorIdx = document.colorIdx,
                        isDefault = document.isDefault,
                        createdAt = document.createdAt.toEpochMilliseconds(),
                        updatedAt = document.updatedAt.toEpochMilliseconds(),
                    ),
                )
            if (!written) throw ProfileScopeGoneException("The owner of the inbound profile document was erased")
        }
    }

    /**
     * Removes a profile the server says is gone — and the content under it.
     *
     * The removal is not the local delete: it has no unsent-count guard, because
     * the server's word is the last word about this profile, and a queue that
     * still holds changes for a profile the server has deleted is a queue whose
     * rows belong to a namespace that no longer exists. Nor does it enqueue a
     * tombstone — the server already holds one, and announcing it again would be
     * a loop rather than a fact.
     *
     * The row and the content are one transaction: without a [UnitOfWork] the
     * deletion fails before touching either. Removing the row without wiping the
     * content would strand that content under a namespace nobody can reach, and
     * the successful result would let pull advance past the tombstone so it is
     * never delivered again.
     */
    private suspend fun applyDeletion(
        id: ProfileId,
        owner: String,
        onProfileGone: suspend (ProfileId, (suspend () -> Unit) -> Unit) -> Unit,
    ) {
        val unitOfWork =
            unitOfWorkProvider()
                ?: error(
                    "No unit of work is available to apply the deletion of profile ${id.value} safely",
                )
        unitOfWork.writeWithAfterCommit { registerAfterCommit ->
            checkOwner(owner)
            // The content goes first, so that the rows do not orphan under the
            // profile's scoped id; the row goes with them.
            onProfileGone(id, registerAfterCommit)
            profileDao.eraseSyncHistory(owner, id.value)
            profileDao.deleteById(id.value)
        }
    }

    private suspend fun checkOwner(owner: String) {
        if (!profileDao.acceptsInbound(SyncScope.account(owner))) {
            throw ProfileScopeGoneException("The owner of the inbound profile document was erased")
        }
    }
}
