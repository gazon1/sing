package com.singularity.todo.core.seed

import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.feature.checklist.ChecklistItemId
import com.singularity.todo.feature.checklist.domain.port.ChecklistRepository
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.tags.Tag
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tags.TagsRepository
import com.singularity.todo.feature.tags.domain.model.TagEditActor
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlin.time.Clock

/**
 * The rows a seeded task is related to: the tags it is filed under and the
 * steps of its checklist.
 *
 * ## What is different here and in the file writer
 *
 * These rows live in the database and nowhere else, so a write that fails can
 * be taken back by writing the opposite thing. The file writer cannot say that:
 * a file on the disk is not a row, and a row that rolls back does not take the
 * file with it.
 *
 * ## Preparation, then writing
 *
 * Every write here is split in two. The preparation decides what is going to be
 * written - which tags the profile has and which it does not, which steps the
 * task already carries - and reads nothing else. The writing then does it.
 *
 * The split is what makes the take-back possible: the preparation knows which
 * rows this call is going to make, so a failure knows which rows are its own and
 * which are the account's.
 *
 * ## What is taken back, and what is not
 *
 * Only what this call made is taken back. A tag the profile already had and a
 * step the task already carried are the account's, and a failure of the seed is
 * not a reason to take the account's rows away.
 *
 * A tag the profile had is the account's whatever it is spelled: the app finds
 * a tag by the name with the case and the spaces forgotten, so a seed that says
 * "work" is talking about the tag the profile calls "Work".
 */
internal class SeedRelationWriter(
    private val tasks: TaskRepository,
    private val tags: TagsRepository,
    private val checklist: ChecklistRepository,
    private val currentUser: ProfileAwareCurrentUser,
) {
    /**
     * Files the seeded task under each of [names].
     *
     * A name the profile does not have yet is created: a tag is a word the
     * profile learns, and a fixture that could only file a task under a tag
     * somebody else had made first could not be written down.
     *
     * @return what this call made: the tags it created and the links it added.
     *   The caller takes them back when a later write of the same seed fails.
     * @throws IllegalArgumentException when a tag cannot be written.
     */
    suspend fun writeTags(
        taskId: TaskId,
        names: List<String>,
    ): SeedTagWrite {
        if (names.isEmpty()) return SeedTagWrite(taskId, emptyList(), emptyList())

        // -- preparation --
        // The profile's tags are read once, and the names are resolved against
        // them: a name the profile has is filed under the tag it has, and a
        // name it does not have is a tag this seed is going to make.
        val known = tags.observeAll().first().filter { it.deletedAt == null }
        val made = mutableSetOf<TagId>()
        // The names are resolved the way the app resolves them: by the name
        // with the case and the spaces forgotten. A seed that says "work" means
        // the tag the profile calls "Work" — a word the profile learns is not
        // learned twice under two spellings, and the tag the account already
        // has under its own spelling is the account's.
        val byName = known.associateBy { normalizedName(it.name) }.toMutableMap()
        val ids = mutableListOf<TagId>()
        // The links the task already carries. A link this call adds is one the
        // task did not carry before, and only that one is this call's to take
        // back: a link the account had is the account's.
        val carried = tasks.getTagIds(taskId).first().toSet()
        // The links this call adds are named before the write that adds them:
        // a write that is cut short after the links landed leaves links that
        // the caller never heard about, and nobody else knows them.
        val added = mutableListOf<TagId>()

        // The rows this call makes are taken back when the write does not land:
        // a write that failed, and a write that was cut short, both leave the
        // profile as it was. The `finally` is what does it — the failure is
        // raised by the write itself, and the take-back happens on the way out.
        var landed = false
        var failure: Throwable? = null
        try {
            // A cancellation is a failure of the seed like any other: it is
            // kept, so the take-back can add its own failures to it, and it is
            // thrown on, so the caller still sees the very cancellation.
            val written =
                capturingCancellation(onCancellation = { failure = it }) {
                    runCatchingCancellable {
                        for (name in names) {
                            val existing = byName[normalizedName(name)]
                            if (existing != null) {
                                ids += existing.id
                                continue
                            }
                            val now = Clock.System.now()
                            // The id is named here, so a write that is cut short
                            // after the row was written can still be taken back:
                            // only the caller that named the id knows it.
                            val candidate = TagId.generate()
                            made += candidate
                            val tag =
                                tags
                                    .create(
                                        Tag(
                                            id = candidate,
                                            name = name,
                                            color = SEEDED_TAG_COLOR,
                                            createdAt = now,
                                            updatedAt = now,
                                            userId = currentUser.current,
                                        ),
                                    ).getOrThrow()
                            if (tag.id != candidate) {
                                // The repository made no row of its own: it
                                // handed back a tag the account already had —
                                // the profile knows a tag by the name with the
                                // case and the spaces forgotten. The id this
                                // call named was never written, and the tag is
                                // the account's: a failure of the seed is not a
                                // reason to take it away.
                                made -= candidate
                            }
                            byName[normalizedName(name)] = tag
                            ids += tag.id
                        }
                        // One link table, one write: the task is filed under every name
                        // at once, and a task filed under the same tag twice is not a
                        // thing a flow can count around.
                        // The links are named before the write, for the same
                        // reason the ids are.
                        val links = ids.distinct().filterNot { it in carried }
                        added += links
                        tasks.addTags(taskId, links).getOrThrow()
                    }
                }
            if (written.isFailure) {
                failure = written.exceptionOrNull()
                written.getOrThrow()
            } else {
                landed = true
            }
        } finally {
            if (!landed) {
                takeBackTheLinks(taskId, added.toList(), failure)
                takeBackTheTags(made.toList(), failure)
            }
        }
        return SeedTagWrite(taskId, made.toList(), added.toList())
    }

    /**
     * Adds [titles] as the steps of the seeded task's checklist.
     *
     * @return the steps this call made. The caller takes them back when a later
     *   write of the same seed fails.
     * @throws IllegalArgumentException when a step cannot be written.
     */
    suspend fun writeChecklistItems(
        taskId: TaskId,
        titles: List<String>,
    ): List<ChecklistItemId> {
        if (titles.isEmpty()) return emptyList()

        // -- preparation --
        // The steps the task already carries are read once. A step it carries is
        // not written again, and a step it does not carry is one this call is
        // going to make - and one this call can take back.
        val carried =
            checklist
                .watchByTask(taskId.value)
                .first()
                .map { it.title }
                .toMutableSet()
        val made = mutableListOf<ChecklistItemId>()

        var landed = false
        var failure: Throwable? = null
        try {
            // A cancellation is a failure of the seed like any other: it is
            // kept, so the take-back can add its own failures to it, and it is
            // thrown on, so the caller still sees the very cancellation.
            val written =
                capturingCancellation(onCancellation = { failure = it }) {
                    runCatchingCancellable {
                        for (title in titles) {
                            if (!carried.add(title)) continue
                            // The id is named here, so a write that is cut short after the
                            // row was written can still be taken back: only the caller
                            // that named the id knows it.
                            val id = ChecklistItemId.generate()
                            made += id
                            checklist.addItem(taskId.value, title, id).getOrThrow()
                        }
                    }
                }
            if (written.isFailure) {
                failure = written.exceptionOrNull()
                written.getOrThrow()
            } else {
                landed = true
            }
        } finally {
            if (!landed) {
                takeBackTheSteps(taskId, made, failure)
            }
        }
        return made.toList()
    }

    /**
     * Takes back what a call to [writeTags] made.
     *
     * The links come away first and the tags after: a link to a tag that is
     * gone is a link to nothing, and the task has to be as it was before the
     * call, not merely free of the tags the call created.
     *
     * The links are taken off as an undo rather than as a user's edit: the
     * user did not take the tag off, the seed never finished putting it on,
     * and a tag the user never removed must not be recorded as one.
     *
     * The failure that stopped the seed is the one the caller has to see, so a
     * take-back that fails is added to it rather than raised on its own.
     */
    suspend fun giveBack(
        write: SeedTagWrite,
        error: Throwable?,
    ) {
        withContext(NonCancellable) {
            if (write.addedLinks.isNotEmpty()) {
                tasks
                    .removeTags(write.taskId, write.addedLinks, TagEditActor.UserUndo)
                    .onFailure { failure -> error?.addSuppressed(failure) }
            }
            for (id in write.createdTags) {
                tags.delete(id).onFailure { failure -> error?.addSuppressed(failure) }
            }
        }
    }

    /**
     * Takes away the links this call added to the task.
     *
     * The links come away as an undo rather than as a user's edit: the user did
     * not take the tag off, the seed never finished putting it on, and a tag
     * the user never removed must not be recorded as one.
     *
     * The failure that stopped the seed is the one the caller has to see, so a
     * take-back that fails is added to it rather than raised on its own.
     */
    private suspend fun takeBackTheLinks(
        taskId: TaskId,
        added: List<TagId>,
        error: Throwable?,
    ) {
        if (added.isEmpty()) return
        withContext(NonCancellable) {
            tasks
                .removeTags(taskId, added, TagEditActor.UserUndo)
                .onFailure { failure -> error?.addSuppressed(failure) }
        }
    }

    /**
     * Takes away the tags this call made, and leaves the ones the profile had.
     *
     * A tag that is not there is not taken away: the row is only taken away when
     * it is there, because the repository refuses to delete a row that is not
     * there — and a write that was cut short before the row was made leaves
     * nothing to take away.
     *
     * The failure that stopped the seed is the one the caller has to see, so a
     * take-back that fails is added to it rather than raised on its own.
     */
    private suspend fun takeBackTheTags(
        made: List<TagId>,
        error: Throwable?,
    ) {
        withContext(NonCancellable) {
            for (id in made) {
                if (tags.get(id) == null) continue
                tags.delete(id).onFailure { failure -> error?.addSuppressed(failure) }
            }
        }
    }

    /**
     * Takes away the steps this call made, and leaves the ones the task had.
     *
     * A step that is not there is not taken away, for the same reason a tag is
     * not: the repository refuses to delete a row that is not there, and a write
     * that was cut short before the row was made leaves nothing to take away.
     *
     * The failure that stopped the seed is the one the caller has to see, so a
     * take-back that fails is added to it rather than raised on its own.
     */
    private suspend fun takeBackTheSteps(
        taskId: TaskId,
        made: List<ChecklistItemId>,
        error: Throwable?,
    ) {
        withContext(NonCancellable) {
            val there = checklist.watchByTask(taskId.value).first().mapTo(mutableSetOf()) { it.id }
            for (id in made) {
                if (id !in there) continue
                checklist.delete(id).onFailure { failure -> error?.addSuppressed(failure) }
            }
        }
    }

    private companion object {
        /** The colour of a seeded tag: a fixed blue, so a fixture does not depend on a palette. */
        const val SEEDED_TAG_COLOR = 0xFF2196F3.toInt()
    }

    /**
     * The name a tag is found by: the name with the case and the spaces forgotten.
     *
     * It is the app's own rule (`name_normalized = lower(trim(:name))`), and the
     * seed follows it: a seed that says "work" is talking about the tag the
     * profile calls "Work", not about a second tag of its own.
     */
    private fun normalizedName(name: String): String = name.trim().lowercase()
}

/**
 * What a call to [SeedRelationWriter.writeTags] made, and what it can take back.
 *
 * The two lists are different kinds of thing and both are this call's own: the
 * tags are rows the profile did not have, and the links are the task's filing
 * under them, which the task did not carry before.
 */
internal class SeedTagWrite(
    /** The task the tags were filed under. */
    val taskId: TaskId,
    /** The tags this call created. */
    val createdTags: List<TagId>,
    /** The links this call added. */
    val addedLinks: List<TagId>,
)
