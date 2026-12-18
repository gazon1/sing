package com.singularity.todo.core.backup

object BackupFormat {
    const val FORMAT_VERSION = 1 // zip layout version

    /**
     * The version of the **JSON** row shape — what a row looks like.
     *
     * The name says which format it belongs to, because this object holds two
     * schema versions and they are not interchangeable: this one is the shape
     * of the rows as JSON carries them — the number the JSON reader is routed
     * by, and the number the row migrations move.
     *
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
    const val json_schema_version = 9 // entity shape version — full field parity for TaskDto and NoteDto

    /**
     * The version of the Protobuf payload schema — the shape of `backup.proto`.
     *
     * ## Why it is a number of its own
     *
     * [json_schema_version] says what a row looks like; this says what the
     * *wire format* of the rows looks like. The two move for different reasons
     * and at different times: a row may gain a field without the wire format
     * changing (the field is there, with a default), and the wire format may
     * learn a new spelling without a row changing.
     *
     * So a reader is chosen by this number and not by the shape of the rows:
     * a payload of a version this build does not read is refused, and never
     * read as if it were the current one.
     */
    const val protobuf_schema_version = 1

    /**
     * Oldest schema version this client can restore. Backups with schemaVersion < this are rejected.
     *
     * ## Why the number is the lifetime of the JSON reader
     *
     * The JSON reader is what reads the archives that were written before the
     * move to Protobuf. It stays as long as those archives stay readable, and
     * they stay readable as long as this number does not rise past the version
     * they were written in. So the number and the reader are one lifetime:
     * raising this constant past the version of the oldest archive anyone
     * still holds makes the JSON reader dead code, and that is a decision to
     * make on purpose — a separate decision with its own reasons — and not a
     * side effect of implementing something else.
     *
     * ## Why it is not raised to tidy the code away
     *
     * The reader being dead code is not a reason to raise this number. The
     * reason is the archives: the ones people actually hold, and whether they
     * can still be restored. A floor raised to make a file shorter takes the
     * backup of every person whose archive falls under it away from them, and
     * nothing in the repository knows how many such archives there are. So the
     * floor moves only on a deliberate decision, with the real archives in
     * mind — never as a side effect of a cleanup.
     */
    const val MIN_SUPPORTED_SCHEMA_VERSION = 1
    const val ENTRY_MANIFEST = "manifest.json"

    /**
     * The entry the payload lives in.
     *
     * The name stays `payload.json` even though a new archive's payload is
     * Protobuf: the entry name is part of the container's layout, and the
     * container is a thing of its own. What the bytes in it are is said by the
     * manifest (`payloadEncoding`), not by the name of the entry.
     */
    const val ENTRY_PAYLOAD = "payload.json"
    const val DIR_ATTACHMENTS = "attachments/"
    const val APP_NAME = "singularity-todo"
}
