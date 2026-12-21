package com.singularity.todo.core.seed

import com.singularity.todo.core.attachments.AttachmentId
import com.singularity.todo.core.attachments.AttachmentRepository
import com.singularity.todo.core.attachments.AttachmentStorage
import com.singularity.todo.core.attachments.annotation.AttachmentAnnotationId
import com.singularity.todo.core.attachments.annotation.AttachmentAnnotationRepository
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.feature.checklist.ChecklistItemId
import com.singularity.todo.feature.checklist.domain.port.ChecklistRepository
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.tags.TagsRepository
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * The content a seeded task carries besides its own fields: the tags it is
 * filed under, the steps of its checklist, the file attached to it and the note
 * written against that file.
 *
 * ## Why this is a class of its own
 *
 * A task's own fields are written by [SeedWriter], which replaces the row it
 * names and holds the rule "the profile holds exactly one row with this
 * name". The content *around* the task is not that row: a tag, a checklist
 * step, a file and a note are rows of their own, and they are written after the
 * task is there to hang them on.
 *
 * Keeping them apart is also what makes the seed's rule checkable: the rule
 * about the task's identity is one rule, and it is the rule a test holds.
 *
 * ## Why the file is written by this class
 *
 * An attachment is a row *and* a file, and the two have to agree: the row
 * carries the path of the file and the checksum of its bytes. A fixture that
 * had a row without a file would restore a record of a file that is not
 * there, and the restore would have nothing to check the bytes against - so
 * the bytes are written here, through the same storage the restore writes
 * through.
 *
 * ## The content is written once
 *
 * The task the link names is *replaced* - the seed holds one row per name -
 * and the content around it follows the same rule: a step the task already
 * carries is not written a second time, a file the task already has under
 * that name is written again (the bytes are the fixture's, so they are the
 * bytes that are wanted) rather than a second file beside it, and a note the
 * file already carries is not written twice.
 *
 * A fixture that grew with every run would not be the fixture the link
 * asked for, and a flow that counts what came back would count the runs
 * before it rather than the profile it seeded.
 *
 * ## What this class is: a facade over two writers
 *
 * The content is two kinds of thing, and they fail differently. The tags and
 * the steps are rows in the database: a write that fails can be taken back by
 * writing the opposite thing. The file is a file on the disk: a row that rolls
 * back does not take the file with it, so the bytes the account had are kept
 * and put back by hand.
 *
 * So the two live apart - [SeedRelationWriter] and [SeedAttachmentWriter] -
 * and this class is the face they are both reached through. There is one
 * vocabulary of the content a seed can write, and it is this class.
 *
 * ## The content is written as a whole
 *
 * The four kinds of content are written in an order that matters - the note
 * is anchored at a span of the file - and they are one thing the seed does.
 * A failure in the last of them therefore has to take back the first three: a
 * profile that holds a tag, a step and a file without the note is half a
 * fixture, and the next run of the same flow finds rows it did not write.
 *
 * So [writeContent] writes the whole content and owns the take-back of it: the
 * writers behind this class take back their own failures, and this class takes
 * back the writes that landed when a later one did not. What the account had
 * is never taken away - a tag the profile already had, a step the task already
 * carried, the file the account already had under that name and the note it
 * already carried against it.
 *
 * The take-back runs when the seed is cancelled as well: a seed that is cut
 * short between two writes leaves the account as it was, and not with the
 * first half of the fixture on it.
 *
 * ## The task is not part of the take-back
 *
 * The task is written before the content — the content hangs on it — so a
 * failure in the content leaves the task on the device. That is deliberate: the
 * task may have been there before the seed ran, and the seed *replaces* the row
 * it names, so taking the task back would take away a row the account had. The
 * take-back is of the content, and not of the whole fixture.
 */
class SeedContentWriter(
    tasks: TaskRepository,
    tags: TagsRepository,
    private val checklist: ChecklistRepository,
    attachments: AttachmentRepository,
    storage: AttachmentStorage,
    private val annotations: AttachmentAnnotationRepository,
    currentUser: ProfileAwareCurrentUser,
) {
    /** The rows the task is related to: the tags and the checklist steps. */
    private val relations = SeedRelationWriter(tasks, tags, checklist, currentUser)

    /** The file the task carries, and the note written against it. */
    private val files = SeedAttachmentWriter(attachments, storage, annotations, currentUser)

    /**
     * Writes the content the seed asks for around the task [taskId].
     *
     * The content is one thing, and it is written as one: a failure in the
     * last of the four writes takes back the first three, so the profile never
     * holds half a fixture. What the account had before the call is left as it
     * was.
     *
     * @throws IllegalArgumentException when the content cannot be written as asked.
     */
    suspend fun writeContent(
        taskId: TaskId,
        spec: SeedContentSpec,
    ) {
        // The rules are checked before the first write: a note without a file,
        // a file name that is a path, a quote that is not the text of the file
        // — a content that cannot be written as asked writes nothing at all.
        SeedContentRules.validate(spec)

        // What the call made, in the order it made it. The take-back walks the
        // list backwards: the last thing written is the first thing taken back,
        // because a note points at a file, and a file at a step.
        var tagWrite: SeedTagWrite? = null
        var steps: List<ChecklistItemId> = emptyList()
        var attachment: SeedAttachmentWrite? = null
        var annotation: AttachmentAnnotationId? = null

        var landed = false
        var failure: Throwable? = null
        try {
            // A cancellation is a failure of the seed like any other: it is
            // kept, so the take-back can add its own failures to it, and it is
            // thrown on, so the caller still sees the very cancellation.
            val written =
                capturingCancellation(onCancellation = { failure = it }) {
                    runCatchingCancellable {
                        if (spec.tags.isNotEmpty()) {
                            tagWrite = relations.writeTags(taskId, spec.tags)
                        }
                        if (spec.checklist.isNotEmpty()) {
                            steps = relations.writeChecklistItems(taskId, spec.checklist)
                        }
                        spec.attachment?.let { file ->
                            attachment = files.writeTextAttachment(taskId, file.fileName, file.content)
                        }
                        spec.annotation?.let { note ->
                            val id =
                                attachment?.id
                                    ?: throw IllegalArgumentException(
                                        "an annotation needs the file it is written against",
                                    )
                            annotation = files.writeAnnotation(id, note.quote, note.note)
                        }
                    }
                }
            if (written.isFailure) {
                failure = written.exceptionOrNull()
                // The failure of the write is the seed's failure, and it is
                // raised as it was raised: the seed says what went wrong, not
                // that something went wrong.
                written.getOrThrow()
            } else {
                landed = true
            }
        } finally {
            if (landed) {
                // The write landed, so the copy of the file the account had is
                // litter: the file on the disk is the one the row describes.
                attachment?.let { files.releaseTheCopy(it, failure) }
            } else {
                takeBackTheContent(tagWrite, steps, attachment, annotation, failure)
            }
        }
    }

    /**
     * Takes back everything the content call made.
     *
     * The take-back runs under [NonCancellable]: a seed that was cancelled
     * half-way is exactly the seed that must not leave its first writes behind,
     * and a cancellation is not a reason to skip the take-back.
     *
     * The failure that stopped the seed is the one the caller has to see, so a
     * take-back that fails is added to it rather than raised on its own.
     */
    private suspend fun takeBackTheContent(
        tagWrite: SeedTagWrite?,
        steps: List<ChecklistItemId>,
        attachment: SeedAttachmentWrite?,
        annotation: AttachmentAnnotationId?,
        error: Throwable?,
    ) {
        withContext(NonCancellable) {
            annotation?.let { id ->
                annotations.delete(id).onFailure { failure -> error?.addSuppressed(failure) }
            }
            attachment?.let { write -> files.giveBack(write, error) }
            for (id in steps) {
                checklist.delete(id).onFailure { failure -> error?.addSuppressed(failure) }
            }
            tagWrite?.let { write -> relations.giveBack(write, error) }
        }
    }

    /**
     * Files the seeded task under each of [names].
     *
     * The content of a seed is written as a whole, by [writeContent]; this is
     * the one kind on its own, for the caller that writes one kind at a time.
     *
     * @throws IllegalArgumentException when a tag cannot be written.
     */
    internal suspend fun writeTags(
        taskId: TaskId,
        names: List<String>,
    ) {
        relations.writeTags(taskId, names)
    }

    /**
     * Adds [titles] as the steps of the seeded task's checklist.
     *
     * The content of a seed is written as a whole, by [writeContent]; this is
     * the one kind on its own, for the caller that writes one kind at a time.
     *
     * @throws IllegalArgumentException when a step cannot be written.
     */
    internal suspend fun writeChecklistItems(
        taskId: TaskId,
        titles: List<String>,
    ) {
        relations.writeChecklistItems(taskId, titles)
    }

    /**
     * Writes the file [fileName] with [content] as bytes, and files it as the
     * seeded task's attachment.
     *
     * The content of a seed is written as a whole, by [writeContent]; this is
     * the one kind on its own, for the caller that writes one kind at a time.
     *
     * @return the id of the attachment, which an annotation is written against.
     * @throws IllegalArgumentException when the file or the row cannot be written.
     */
    internal suspend fun writeTextAttachment(
        taskId: TaskId,
        fileName: String,
        content: String,
    ): AttachmentId {
        val write = files.writeTextAttachment(taskId, fileName, content)
        // The write landed, so the copy of the file the account had is litter.
        files.releaseTheCopy(write, null)
        return write.id
    }

    /**
     * Writes [note] against the first [quote] characters of the attachment
     * [attachmentId].
     *
     * The content of a seed is written as a whole, by [writeContent]; this is
     * the one kind on its own, for the caller that writes one kind at a time.
     *
     * @throws IllegalArgumentException when the note cannot be written.
     */
    internal suspend fun writeAnnotation(
        attachmentId: AttachmentId,
        quote: String,
        note: String,
    ) {
        files.writeAnnotation(attachmentId, quote, note)
    }
}
