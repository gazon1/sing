package com.singularity.todo.core.backup

object BackupFormat {
    /**
     * The version of the container — the layout of the zip.
     *
     * ## The two versions there are
     *
     * **v1** is the layout every archive had until the payload got an entry
     * of its own: `manifest.json`, `payload.json`, `attachments/`. The entry
     * of the payload was called `payload.json` whatever the bytes in it were —
     * a JSON payload in the first archives, a Protobuf payload in the ones the
     * rollout wrote, because the manifest said which encoding the bytes were
     * in and the name of the entry said nothing.
     *
     * **v2** is the layout a new archive has: `manifest.json`, `payload.pb`,
     * `attachments/`. The payload of a new archive is Protobuf, and it says so
     * in the name of its entry: `payload.pb` is the binary of a Protobuf, and
     * `payload.proto` is the file that describes the schema — a name that would
     * have meant the second thing to anybody who opened the archive.
     *
     * ## What the version is for
     *
     * The version is the layout, and it moves when the layout moves: the
     * name of an entry is part of the layout, so renaming it is a new version
     * and not a detail. The archives of v1 stay readable — the reader knows
     * both layouts — and the archives of v2 are the ones this build writes.
     */
    const val FORMAT_VERSION = 2

    /**
     * The container version before the payload had an entry of its own.
     *
     * Every archive written before the Protobuf rollout is of this version,
     * and so is every archive the rollout wrote while the payload still lived
     * in `payload.json` — the Protobuf bytes under a name that says JSON.
     */
    const val LEGACY_FORMAT_VERSION = 1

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
    const val protobuf_schema_version = 2
    const val LEGACY_PROTOBUF_SCHEMA_VERSION = 1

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
     * The entry the payload of a legacy archive lives in.
     *
     * The name is the name of the bytes that were in it when the name was
     * given: JSON. An archive of v1 may carry Protobuf under this name — the
     * archives of the rollout did — and the manifest, not the name, says what
     * the bytes are.
     */
    const val ENTRY_JSON_PAYLOAD = "payload.json"

    /**
     * The entry the payload of a new archive lives in.
     *
     * `payload.pb` is the binary of a Protobuf payload. The name says what the
     * bytes are, the way `payload.json` said it before — and the manifest still
     * says it too, and is still what the reader is routed by: the name is a
     * convenience for a person who opens the archive, not the contract.
     */
    const val ENTRY_PROTOBUF_PAYLOAD = "payload.pb"

    const val DIR_ATTACHMENTS = "attachments/"
    const val APP_NAME = "singularity-todo"

    /**
     * The container version an archive of this encoding is written in.
     *
     * The two versions go with the two encodings: a JSON payload is written
     * in the layout of v1, and a Protobuf payload in the layout of v2. The
     * version follows the encoding rather than the other way round, because
     * the encoding is the thing that is written down — the version is what the
     * layout of that writing is.
     */
    fun containerVersionFor(encoding: BackupPayloadEncoding): Int =
        when (encoding) {
            BackupPayloadEncoding.JSON -> LEGACY_FORMAT_VERSION
            BackupPayloadEncoding.PROTOBUF -> FORMAT_VERSION
        }

    /**
     * The entry the payload of this encoding is written in.
     *
     * The archive is written in the layout of its encoding, and the payload
     * goes into the entry that layout gives it.
     */
    fun payloadEntryFor(encoding: BackupPayloadEncoding): String =
        when (encoding) {
            BackupPayloadEncoding.JSON -> ENTRY_JSON_PAYLOAD
            BackupPayloadEncoding.PROTOBUF -> ENTRY_PROTOBUF_PAYLOAD
        }

    /**
     * Whether this build reads a container of this version.
     *
     * The one place the question is answered: the versions this build reads
     * are the versions of the layouts it knows, and a version outside them is
     * refused before anything is written.
     */
    fun containerVersionIsSupported(version: Int): Boolean = version in LEGACY_FORMAT_VERSION..FORMAT_VERSION
}
