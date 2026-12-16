package com.singularity.todo.core.backup

/*
 * The one rule every reference the importer writes is resolved against.
 *
 * The rule and the decision for each kind of reference live here, together,
 * so the next row type added has a rule to follow rather than a precedent to
 * guess at.
 */

/**
 * The rows a restore will write — the set every reference is resolved against.
 *
 * The rows are the ones that are there when the restore has run: the rows the
 * chain carries, and the rows the account already holds (a restore is additive
 * everywhere but the removals). A row the chain takes out is not among them,
 * and neither is a row the chain leaves out.
 */
internal class BackupWriteTargets(
    val tasks: Set<String> = emptySet(),
    val notes: Set<String> = emptySet(),
    val projects: Set<String> = emptySet(),
    val tags: Set<String> = emptySet(),
    val tagGroups: Set<String> = emptySet(),
)

/**
 * The link, when the row it names will be there; `null` when it will not.
 *
 * A link to a row that will not exist is cleared: the row comes back on its
 * own rather than as the child of a row nothing writes — a dangling id hides
 * the row from every list that asks for the rows at the top.
 */
internal fun String?.resolvedAgainst(known: Set<String>): String? = if (this != null && this !in known) null else this

// ── the rule, per kind of reference ───────────────────────────────────────────

/*
 * The rule, and the decision for each kind of reference.
 *
 * Every reference the importer writes is resolved against the rows the restore
 * will write, and the decision is the same shape for every kind:
 *
 * - a row's **own pointer** to a row that will not exist is **cleared** — the
 *   row comes back on its own, instead of pointing at a row nothing writes;
 * - a **join row** whose other end will not exist is **not written** — the link
 *   tables carry no foreign key, so a link written for a row that is not there
 *   is a link to nothing;
 * - a **child row** whose parent will not exist is **not written** — the column
 *   that names the parent cannot be cleared, so the row has nowhere to hang.
 *
 * The decisions, one per kind of reference:
 *
 * | reference | shape | decision |
 * |---|---|---|
 * | task → parent task | own pointer | cleared |
 * | task → project | own pointer | cleared |
 * | note → parent note | own pointer | cleared |
 * | note → task | own pointer (a foreign key) | cleared |
 * | note → project | own pointer (a foreign key) | cleared |
 * | project → parent project | own pointer | cleared |
 * | tag → tag group | own pointer | cleared |
 * | task ↔ tag | join row | not written |
 * | task → task (dependency) | join row | not written |
 * | project ↔ tag group | join row | not written |
 * | checklist item → task | child row | not written |
 * | task reminder → task | child row | not written |
 * | time entry → task | child row | not written |
 * | project reminder → project | child row | not written |
 * | attachment → task | child row | written as the payload carries it |
 * | annotation → attachment | child row | written as the payload carries it |
 * | chat message → conversation | child row | not written |
 *
 * The attachment and the annotation are the two rows the rule leaves alone: the
 * file and the notes written against it are the person's data, and dropping
 * them because the archive did not repeat the task would lose the bytes and
 * the words with them.
 *
 * The chat message's row is checked before the writes by
 * [BackupImporter]'s transcript check, which refuses a payload whose message
 * hangs off a conversation the archive does not carry and the account does not
 * hold — so the rule above never gets to decide it.
 */

/** The task, with the links it cannot keep cleared. */
internal fun TaskDto.withResolvedReferences(targets: BackupWriteTargets): TaskDto =
    copy(
        parentTaskId = parentTaskId.resolvedAgainst(targets.tasks),
        projectId = projectId.resolvedAgainst(targets.projects),
    )

/** The note, with the links it cannot keep cleared. */
internal fun NoteDto.withResolvedReferences(targets: BackupWriteTargets): NoteDto =
    copy(
        parentNoteId = parentNoteId.resolvedAgainst(targets.notes),
        taskId = taskId.resolvedAgainst(targets.tasks),
        projectId = projectId.resolvedAgainst(targets.projects),
    )

/** The project, with the link it cannot keep cleared. */
internal fun ProjectDto.withResolvedReferences(targets: BackupWriteTargets): ProjectDto =
    copy(parentId = parentId.resolvedAgainst(targets.projects))

/** The tag, with the link it cannot keep cleared. */
internal fun TagDto.withResolvedReferences(targets: BackupWriteTargets): TagDto =
    copy(groupId = groupId.resolvedAgainst(targets.tagGroups))

/** The link between a task and a tag: both ends have to be there. */
internal fun TaskTagDto.isWritable(targets: BackupWriteTargets): Boolean =
    taskId in targets.tasks && tagId in targets.tags

/** The edge between a task and the task it depends on: both ends have to be there. */
internal fun TaskDependencyDto.isWritable(targets: BackupWriteTargets): Boolean =
    taskId in targets.tasks && dependsOnTaskId in targets.tasks

/** The link between a project and the tag group it inherits: both ends have to be there. */
internal fun ProjectTagGroupDto.isWritable(targets: BackupWriteTargets): Boolean =
    projectId in targets.projects && tagGroupId in targets.tagGroups

/** The item of a checklist: the task it hangs off has to be there. */
internal fun ChecklistItemDto.isWritable(targets: BackupWriteTargets): Boolean = taskId in targets.tasks

/** The reminder of a task: the task it hangs off has to be there. */
internal fun TaskReminderDto.isWritable(targets: BackupWriteTargets): Boolean = taskId in targets.tasks

/** The time entry of a task: the task it hangs off has to be there. */
internal fun TimeEntryDto.isWritable(targets: BackupWriteTargets): Boolean = taskId in targets.tasks

/** The reminder of a project: the project it hangs off has to be there. */
internal fun ProjectReminderDto.isWritable(targets: BackupWriteTargets): Boolean = projectId in targets.projects
