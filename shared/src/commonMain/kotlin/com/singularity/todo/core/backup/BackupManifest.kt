package com.singularity.todo.core.backup

import kotlinx.serialization.Serializable

@Serializable
data class BackupManifest(
    val formatVersion: Int,
    val appName: String,
    val appVersion: String,
    val createdAtEpochMillis: Long,
    val userIdHash: String,
    val schemaVersion: Int,
    val entityCounts: EntityCounts,
    val payloadChecksum: String,
    /**
     * How the payload bytes are encoded: "json" or "protobuf".
     *
     * This is how the reader is routed — never by what the bytes look like.
     * Empty is a legacy manifest, and a legacy payload is JSON.
     *
     * The word is a word on the wire, and an enum in the code: the reader
     * cannot be routed by a string nobody checked, and every place that asks
     * which encoding an archive is in asks it of a type that has two answers.
     * An encoding nobody knows is refused where the manifest is read.
     */
    val payloadEncoding: BackupPayloadEncoding = BackupPayloadEncoding.JSON,
    /**
     * The version of the payload's own schema — the shape of the wire format.
     *
     * Zero means the payload does not declare one: a JSON payload's shape is
     * the manifest's own schemaVersion, and a legacy manifest names no
     * separate one. A Protobuf payload declares its own, and a version this
     * build does not read is refused.
     */
    val payloadSchemaVersion: Int = 0,
    /** ZIP archives contain full snapshots; deltas are carried in chain frames. */
    val payloadKind: String = "full",
)

@Serializable
data class EntityCounts(
    val tasks: Int = 0,
    val notes: Int = 0,
    val projects: Int = 0,
    val tags: Int = 0,
    val attachments: Int = 0,
    /**
     * Notes written against attachment text.
     *
     * Counted separately from [attachments] because their absence is silent: a restored
     * archive used to import cleanly with the files back and every note gone, and nothing in
     * the log said so. A count is what makes that visible.
     */
    val attachmentAnnotations: Int = 0,
    val taskTags: Int = 0,
    val taskDependencies: Int = 0,
    /** MR-1: saved agenda views. */
    val agendaViews: Int = 0,
    // MR-2: 8 new entity types
    val taskReminders: Int = 0,
    val projectReminders: Int = 0,
    val checklistItems: Int = 0,
    val tagGroups: Int = 0,
    val projectTagGroups: Int = 0,
    val savedSearches: Int = 0,
    val timeEntries: Int = 0,
    val profiles: Int = 0,
    /** The built-in chat transcript: the conversations, and their messages. */
    val chatConversations: Int = 0,
    val chatMessages: Int = 0,
)

/**
 * Every row of every kind, added up.
 *
 * A count per kind is the answer to "how many of *these*", and the screen
 * that reports a restore wants the other answer too: "how many rows in all".
 * The sum is here so that the number the person reads is computed the same way
 * everywhere it is shown.
 */
val EntityCounts.totalRows: Int
    get() =
        tasks +
            notes +
            projects +
            tags +
            attachments +
            attachmentAnnotations +
            taskTags +
            taskDependencies +
            agendaViews +
            taskReminders +
            projectReminders +
            checklistItems +
            tagGroups +
            projectTagGroups +
            savedSearches +
            timeEntries +
            profiles +
            chatConversations +
            chatMessages
