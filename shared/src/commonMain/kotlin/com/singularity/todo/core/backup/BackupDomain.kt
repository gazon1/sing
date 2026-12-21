package com.singularity.todo.core.backup

import com.singularity.todo.core.ids.UserId
import okio.Buffer

object BackupDomain {
    fun sha256Hex(bytes: ByteArray): String = Buffer().write(bytes).sha256().hex()

    fun extractUserIdHash(userId: UserId): String = sha256Hex(userId.value.encodeToByteArray())

    fun buildManifest(
        appVersion: String,
        nowEpochMillis: Long,
        userId: UserId,
        payloadBytes: ByteArray,
        counts: EntityCounts,
        /**
         * How the payload bytes are written.
         *
         * There is no default, because the manifest is a fact about the bytes
         * and not a preference: the caller says what it wrote, and the reader
         * is routed by that word. An archive whose manifest names an encoding
         * its bytes are not in is refused.
         */
        payloadEncoding: BackupPayloadEncoding,
    ): BackupManifest =
        BackupManifest(
            // The container version follows the encoding: the layout of the
            // archive is the layout the encoding is written in — v1 for the
            // JSON payload, v2 for the Protobuf one.
            formatVersion = BackupFormat.containerVersionFor(payloadEncoding),
            appName = BackupFormat.APP_NAME,
            appVersion = appVersion,
            createdAtEpochMillis = nowEpochMillis,
            userIdHash = extractUserIdHash(userId),
            schemaVersion = BackupFormat.json_schema_version,
            entityCounts = counts,
            payloadChecksum = sha256Hex(payloadBytes),
            payloadEncoding = payloadEncoding.wireName,
            // A JSON payload's shape is the manifest's own schemaVersion, so it
            // declares no separate one; a Protobuf payload declares the shape
            // of the wire format it is written in.
            payloadSchemaVersion =
                if (payloadEncoding == BackupPayloadEncoding.PROTOBUF) {
                    BackupFormat.protobuf_schema_version
                } else {
                    0
                },
        )

    /**
     * What a payload holds, counted.
     *
     * The counts of the **merged** payload are what a restore reports: the base
     * alone says what the snapshot held, and a chain's whole point is that the
     * account moved on since the snapshot was written.
     */
    fun countsOf(payload: BackupPayload): EntityCounts =
        EntityCounts(
            tasks = payload.tasks.size,
            notes = payload.notes.size,
            projects = payload.projects.size,
            tags = payload.tags.size,
            attachments = payload.attachments.size,
            attachmentAnnotations = payload.attachmentAnnotations.size,
            taskTags = payload.taskTags.size,
            taskDependencies = payload.taskDependencies.size,
            agendaViews = payload.agendaViews.size,
            taskReminders = payload.taskReminders.size,
            projectReminders = payload.projectReminders.size,
            checklistItems = payload.checklistItems.size,
            tagGroups = payload.tagGroups.size,
            projectTagGroups = payload.projectTagGroups.size,
            savedSearches = payload.savedSearches.size,
            timeEntries = payload.timeEntries.size,
            profiles = payload.profiles.size,
            chatConversations = payload.chatConversations.size,
            chatMessages = payload.chatMessages.size,
        )

    fun validateManifest(
        manifest: BackupManifest,
        payloadBytes: ByteArray,
    ): Result<Unit> =
        runCatching {
            // The container version is asked in the one place that knows the
            // versions this build reads. The payload entry is chosen by the
            // same version, so an archive of a version this build does not
            // read is refused before its entries are looked at.
            if (!BackupFormat.containerVersionIsSupported(manifest.formatVersion)) {
                throw BackupPayloadError.UnsupportedFormatVersion(
                    manifest.formatVersion,
                    BackupFormat.FORMAT_VERSION,
                )
            }
            if (manifest.schemaVersion > BackupFormat.json_schema_version) {
                throw BackupPayloadError.UnsupportedSchemaVersion(
                    manifest.schemaVersion,
                    BackupFormat.json_schema_version,
                )
            }
            if (manifest.schemaVersion < BackupFormat.MIN_SUPPORTED_SCHEMA_VERSION) {
                throw BackupPayloadError.SchemaTooOld(
                    manifest.schemaVersion,
                    BackupFormat.MIN_SUPPORTED_SCHEMA_VERSION,
                )
            }
            // The versions above only mean something for our own rows: an archive
            // written by another app can carry a plausible-looking schemaVersion.
            if (manifest.appName != BackupFormat.APP_NAME) {
                throw BackupPayloadError.ForeignArchive(manifest.appName)
            }
            val actualChecksum = sha256Hex(payloadBytes)
            if (manifest.payloadChecksum != actualChecksum) {
                throw BackupPayloadError.ChecksumMismatch(manifest.payloadChecksum, actualChecksum)
            }
        }

    /**
     * The manifest's counts against the payload's own rows.
     *
     * The manifest says how many rows of each kind the archive carries, and
     * the payload is the rows. The two have to agree: an archive that counts
     * rows it does not hold is an archive that does not hold together, and a
     * restore that wrote it anyway would leave the account with rows the
     * archive never said it had.
     *
     * The check needs the payload, so it happens after the payload is read and
     * before anything is written — the same window as every other check, and
     * the one place a wrong count can still be refused without a trace.
     */
    fun validateCounts(
        manifest: BackupManifest,
        payload: BackupPayload,
    ) {
        val expected = manifest.entityCounts
        val actual = countsOf(payload)
        if (expected != actual) {
            throw BackupPayloadError.ManifestCountsMismatch(expected, actual)
        }
    }
}
