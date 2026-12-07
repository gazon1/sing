package com.singularity.todo.core.backup

object BackupFormat {
    const val FORMAT_VERSION = 1 // zip layout version

    /**
     * MR-2: +8 new entity types:
     * task_reminders, project_reminders, checklist_items, tag_groups,
     * project_tag_groups, saved_searches, time_entries, profiles.
     *
     * v5: a dependency edge carries its verb. A v4 backup had only the two ends
     * of the edge, so every relation came back as a block — and a task that
     * followed up on another came back waiting for it. The shape changed, so the
     * version changed too: an older client refuses a v5 backup outright rather
     * than restoring a graph whose edges mean something else.
     *
     * v6: a task record carries the workflow state — `Open`, `NextUp` or
     * `InProgress` — the user claimed for its work. A v5 backup has no such
     * field, so restoring one into a v6 client gives every task the default,
     * `Open`: the tasks come back, and the claims the user made about them do
     * not. The shape changed, so the version changed too, for the same reason
     * v5 changed: an older client refuses a v6 backup rather than restoring a
     * record whose fields mean something else.
     *
     * v7: a payload can say which rows were **removed** (see
     * [BackupPayload.removals]). A v6 payload has no such field, so restoring one
     * into a v7 client restores the rows it holds and nothing else — which is
     * exactly what a v6 payload means, because a v6 change could not carry a
     * removal. The new field is optional, so the old archives still read; the
     * version moved because a payload that *can* say a row is gone is a shape the
     * older client does not know, and an older client that met one would restore
     * a row that the backup says is not there any more.
     *
     * v8: a task and a note name their values by contract, not by the name of
     * the Kotlin constant. A v7 payload spelled a task's priority `High` and its
     * workflow state `NextUp` — the constant's name — so renaming the constant
     * would have renamed the format under the user's feet. A v8 payload spells
     * them `high` and `next_up`: lower case, like every other name that travels
     * off the device. The step rewrites the old spellings, so a v7 backup still
     * restores; and the reader accepts both spellings, so a payload that meets
     * the reader under either name is read as what it says.
     *
     * v9: a payload carries the **built-in chat transcript** — the conversations
     * and the messages that hang off them. The transcript is what the user and
     * the assistant said to each other: without it, an archive restored onto a
     * new device kept every task and every note and left the chat empty, and
     * the person found that out only after they had already moved. A v8 payload
     * has no transcript to carry, so the step writes the two lists empty.
     */
    const val SCHEMA_VERSION = 9 // entity shape version — full field parity for TaskDto and NoteDto

    /** Oldest schema version this client can restore. Backups with schemaVersion < this are rejected. */
    const val MIN_SUPPORTED_SCHEMA_VERSION = 1
    const val ENTRY_MANIFEST = "manifest.json"
    const val ENTRY_PAYLOAD = "payload.json"
    const val DIR_ATTACHMENTS = "attachments/"
    const val APP_NAME = "singularity-todo"
}
