package com.singularity.todo.core.adk

import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.projects.domain.model.Project
import com.singularity.todo.feature.tags.Tag
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.test.fakes.FakeNotesRepository
import com.singularity.todo.test.fakes.FakeProjectsRepository
import com.singularity.todo.test.fakes.FakeTagsRepository
import com.singularity.todo.test.fakes.FakeTaskRepository
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.serializer

/**
 * The user's data, whole, as a thing two moments can be compared by.
 *
 * ## What a snapshot holds
 *
 * Every row the user owns, in the state it was in when the snapshot was taken:
 * tasks, notes, projects and tags — and not only the ones the tool under test
 * touches. A tool that reaches past its own row and changes another one is
 * caught, because the other row is in the snapshot too.
 *
 * ## Why the rows are encoded
 *
 * A row is encoded with the app's own JSON, so the snapshot holds every field
 * the row has — the ids, the relations, the flags, the timestamps — and not the
 * two or three a hand-written list of names would name. A field that is added to
 * a row later is in the snapshot the day it is added; nothing has to remember to
 * add it here.
 *
 * The encoding is a value: it is a string, and a string is not changed by a
 * write that happens later. A snapshot that held the rows themselves would hold
 * their collections too, and a row changed in place would change the snapshot
 * with it — the comparison would compare the change with itself and find
 * nothing.
 *
 * ## What the encoding leaves out
 *
 * `followsUp` — the relation a task follows another task up on — is device-local
 * and rides in memory, not on the wire. It is added to the snapshot by hand, so
 * that a change of it is a change like any other.
 */
internal data class UserDataSnapshot(
    val tasks: Map<String, String>,
    val notes: Map<String, String>,
    val projects: Map<String, String>,
    val tags: Map<String, String>,
) {
    companion object {
        /**
         * The snapshot of the user's data as the fakes hold it.
         *
         * The rows are read in the order the repository hands them out and are put
         * into the snapshot by id, so the snapshot does not depend on the order the
         * repository happened to answer in.
         */
        suspend fun of(
            tasks: FakeTaskRepository,
            notes: FakeNotesRepository,
            projects: FakeProjectsRepository,
            tags: FakeTagsRepository,
        ): UserDataSnapshot =
            UserDataSnapshot(
                tasks = tasks.rows(),
                notes = notes.rows(),
                projects = projects.rows(),
                tags = tags.rows(),
            )
    }
}

/** The tasks, by id, each one encoded whole. */
private fun FakeTaskRepository.rows(): Map<String, String> =
    tasks.value.values
        .map { task -> task.id.value to task.encoded() }
        .sortedBy { it.first }
        .toMap()

/** The notes, by id, each one encoded whole. */
private fun FakeNotesRepository.rows(): Map<String, String> =
    notes.values
        .map { note -> note.id.value to note.encoded() }
        .sortedBy { it.first }
        .toMap()

/** The projects, by id, each one encoded whole. */
private suspend fun FakeProjectsRepository.rows(): Map<String, String> =
    observeAll()
        .first()
        .map { project -> project.id.value to project.encoded() }
        .sortedBy { it.first }
        .toMap()

/** The tags, by id, each one encoded whole. */
private suspend fun FakeTagsRepository.rows(): Map<String, String> =
    observeAll()
        .first()
        .map { tag -> tag.id.value to tag.encoded() }
        .sortedBy { it.first }
        .toMap()

/** A task, whole: every field it has, and the relation the wire leaves out. */
private fun Task.encoded(): String =
    StableJson.encodeToString(
        JsonElement.serializer(),
        JsonObject(
            StableJson
                .encodeToJsonElement(serializer<Task>(), this)
                .jsonObject +
                ("followsUp" to JsonArray(followsUp.map { it.value }.sorted().map { JsonPrimitive(it) })),
        ),
    )

/** A note, whole: every field it has. */
private fun Note.encoded(): String = StableJson.encodeToString(serializer<Note>(), this)

/** A project, whole: every field it has. */
private fun Project.encoded(): String = StableJson.encodeToString(serializer<Project>(), this)

/** A tag, whole: every field it has. */
private fun Tag.encoded(): String = StableJson.encodeToString(serializer<Tag>(), this)

/** One field of one row, read out of the row's encoding. */
internal fun rowField(
    row: String,
    field: String,
): String? =
    Json
        .parseToJsonElement(row)
        .jsonObject[field]
        ?.toString()
        ?.trim('"')
