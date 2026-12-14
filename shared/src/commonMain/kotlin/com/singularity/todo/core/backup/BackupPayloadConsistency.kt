package com.singularity.todo.core.backup

/**
 * The links the archive carries must resolve inside the archive.
 *
 * ## What this is about
 *
 * An archive is a set of tables and a set of links between them: a task's
 * tags, a task's dependencies, a project's inherited tag group. The tables
 * that hold the links carry no foreign key — see the schema — so a link can
 * name a row the archive does not carry.
 *
 * Such an archive restores into a row that hangs off nothing: the restore
 * writes the links as they are (`BackupImporter.applyLinks`), and nobody is
 * told that a row of the account went missing on the way.
 *
 * ## Why the export refuses rather than repairs
 *
 * A repair is a decision about the account's content that the account did
 * not ask for, and a silent one: the archive would be smaller than the
 * account and would not say where the row went. The refusal is the visible
 * answer — the export fails, the previous archive stays where it is, and the
 * person is told which link does not resolve.
 *
 * ## What is checked
 *
 * The row that **owns** a link:
 *
 * - the task of a task's tag;
 * - the task of a task's dependency;
 * - the project of a project's inherited tag group.
 *
 * The owner is missing only when the archive was assembled from more than one
 * moment: the link is read after the row it hangs off, and the row was read
 * before that row came to be. Every link this export writes is read through a
 * subquery over the row it hangs off (`task_id IN (SELECT id FROM tasks …)`),
 * so a link whose owner is missing cannot come from an account whose rows are
 * in one piece — it can only come from a read that saw two moments.
 *
 * ## What is not checked
 *
 * The **far end** of a link — the tag of a task's tag, the group of a
 * project's inherited tag group, the task a dependency points at. The far end
 * may be a row the account does not have: a tag taken out of the trash, a
 * task of another profile, a task that was removed while the archive was
 * being written. The archive cannot carry a row of another profile, and it
 * does not invent a row the account does not have; a link to such a row is
 * inert, and the restore lands it as it is.
 */
internal object BackupPayloadConsistency {
    /**
     * The links of [payload] that name a row the payload does not carry.
     */
    fun problems(payload: BackupPayload): List<String> {
        val taskIds = payload.tasks.mapTo(HashSet()) { it.id }
        val projectIds = payload.projects.mapTo(HashSet()) { it.id }
        val problems = mutableListOf<String>()

        for (link in payload.taskTags) {
            if (link.taskId !in taskIds) {
                problems += "the tag link of the task '${link.taskId}' names a task the archive does not carry"
            }
        }
        for (edge in payload.taskDependencies) {
            if (edge.taskId !in taskIds) {
                problems += "the dependency of the task '${edge.taskId}' names a task the archive does not carry"
            }
        }
        for (link in payload.projectTagGroups) {
            if (link.projectId !in projectIds) {
                problems +=
                    "the inherited tag group of the project '${link.projectId}' names a project the archive does not carry"
            }
        }
        return problems
    }

    /**
     * What each attachment file of [payload] is expected to hold.
     *
     * The key is the path the file is read from, and the value is what the
     * rows that name that path say about its bytes. A path can be named by
     * more than one row, and the list keeps them all: two rows that disagree
     * about the bytes of one file cannot both be right, and the check below
     * refuses the archive when they are.
     *
     * A row with no path names no file and expects nothing of it: the archive
     * carries the row and no bytes, which is what the account itself holds.
     *
     * A row with no checksum and no size expects nothing of its file either:
     * the row says nothing about the bytes, and there is nothing to compare
     * them with. See [attachmentProblem] for what a row that says something
     * buys.
     */
    fun attachmentExpectations(payload: BackupPayload): Map<String, List<AttachmentBytesExpectation>> {
        val expectations = mutableMapOf<String, MutableList<AttachmentBytesExpectation>>()
        for (attachment in payload.attachments) {
            val path = attachment.localPath
            if (path != null && path.isNotBlank()) {
                val expectation =
                    AttachmentBytesExpectation(
                        attachmentId = attachment.id,
                        checksum = attachment.checksum,
                        sizeBytes = attachment.fileSizeBytes.takeIf { it > 0L },
                    )
                expectations.getOrPut(path) { mutableListOf() } += expectation
            }
        }
        return expectations
    }

    /**
     * The problem with the bytes that were copied for a file, or null when
     * they are the bytes the row describes.
     *
     * ## What a checksum buys
     *
     * The checksum is the verdict when the row has one: it is the digest of
     * the bytes the row was written for, and a file whose bytes hash to
     * something else is not that file. The check is then complete — the bytes
     * in the archive are the bytes the row names, and that is proved, not
     * assumed.
     *
     * ## What a size buys — and what it does not
     *
     * A row without a checksum says only how many bytes its file has. That is
     * a weaker statement, and the check is correspondingly weaker: the size
     * is compared and the content is not. A file that was rewritten with bytes
     * of the same length passes this check, and the archive that is published
     * holds a file the row does not describe. The size check is a check of the
     * size; it is not a check of the content, and it is not reported as one.
     *
     * ## Why the weaker check is not a refusal in itself
     *
     * A checksum is optional in the data: `AttachmentRepository` stores
     * `computeChecksum(localPath).getOrNull()`, so a row whose file could not
     * be read when it was written carries no checksum. Refusing every such
     * row would refuse the export of an account that is perfectly fine, over
     * a product decision that has not been made — what an account without
     * checksums deserves is a decision about the account, not a rule hidden in
     * the exporter.
     *
     * So the promise is stated as it is: with a checksum, the bytes are
     * proved; without one, only the size is checked.
     */
    fun attachmentProblem(
        expectation: AttachmentBytesExpectation,
        copied: CopiedFileDigest,
    ): String? {
        val expectedChecksum = expectation.checksum
        if (expectedChecksum != null) {
            return if (expectedChecksum.equals(copied.checksum, ignoreCase = true)) {
                null
            } else {
                "the file of the attachment '" +
                    expectation.attachmentId +
                    "' holds bytes that hash to '" +
                    copied.checksum +
                    "', and the row says '" +
                    expectedChecksum +
                    "'"
            }
        }
        val expectedSize = expectation.sizeBytes ?: return null
        return if (expectedSize == copied.sizeBytes) {
            null
        } else {
            "the file of the attachment '" +
                expectation.attachmentId +
                "' holds " +
                copied.sizeBytes +
                " bytes, and the row says " +
                expectedSize
        }
    }
}

/**
 * What one attachment row says about the bytes of its file.
 */
internal data class AttachmentBytesExpectation(val attachmentId: String, val checksum: String?, val sizeBytes: Long?)
