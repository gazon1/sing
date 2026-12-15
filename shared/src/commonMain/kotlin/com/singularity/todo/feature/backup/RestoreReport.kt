package com.singularity.todo.feature.backup

import com.singularity.todo.core.backup.EntityCounts
import com.singularity.todo.core.backup.RestoreResult
import com.singularity.todo.core.backup.totalRows

/**
 * What a restore did, in the numbers the screen shows.
 *
 * A restore that says "done" and nothing else leaves two very different
 * outcomes looking the same: an archive that brought nothing new because the
 * account already held all of it, and a restore that did not happen. The
 * report is what tells them apart - what the archive carried, what was kept,
 * and what happened to the attachments.
 *
 * The numbers are the ones the restore already produced: the counts of the
 * merged archive and the counts of the rows the account kept. Nothing here is
 * derived from them, because a derived number is a number that can be wrong:
 * the rows the archive carried and the rows that were kept are two answers to
 * two questions, and their difference is not the number of rows that were
 * written.
 *
 * @property mode the mode the restore ran in.
 * @property archiveCounts the rows the archive carried, merged over the chain.
 * @property keptCounts the rows the account already held and the restore left alone.
 * @property restoredAttachmentCount the attachments whose bytes came back.
 * @property missingAttachmentIds the attachments the archive named and the restore could not find.
 */
data class RestoreReport(
    val mode: RestoreMode,
    val archiveCounts: EntityCounts,
    val keptCounts: EntityCounts,
    val restoredAttachmentCount: Int,
    val missingAttachmentIds: List<String>,
) {
    /** The rows the archive carried, in all kinds together. */
    val carriedRows: Int get() = archiveCounts.totalRows

    /** The rows the account kept, in all kinds together. */
    val keptRows: Int get() = keptCounts.totalRows

    /** The attachments the archive named and the restore could not bring back. */
    val missingAttachments: Int get() = missingAttachmentIds.size

    /** Whether there is anything to say about kept rows: an ordinary restore keeps nothing. */
    val keptAnything: Boolean get() = keptRows > 0

    companion object {
        /** The report of a restore that finished with [result]. */
        fun of(
            mode: RestoreMode,
            result: RestoreResult,
        ): RestoreReport =
            RestoreReport(
                mode = mode,
                archiveCounts = result.entityCounts,
                keptCounts = result.keptEntityCounts,
                restoredAttachmentCount = result.restoredAttachmentCount,
                missingAttachmentIds = result.missingAttachmentIds,
            )
    }
}
