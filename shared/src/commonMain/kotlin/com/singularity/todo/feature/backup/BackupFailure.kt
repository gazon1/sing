package com.singularity.todo.feature.backup

import com.singularity.todo.core.backup.ArchiveEnvelopeError
import com.singularity.todo.core.backup.BackupPayloadError
import com.singularity.todo.core.backup.BackupStorageError
import com.singularity.todo.core.error.AppError

/**
 * A backup failure, said in two ways: a code the crash report groups by, and a
 * sentence a person can act on.
 *
 * ## Why the two are not the same
 *
 * The code says **what kind of thing went wrong**, so that a hundred failures of
 * the same kind are one line in a report. The sentence says **what happened to
 * this person**, so that the screen says "that password does not open the
 * archive" instead of "backup failed".
 *
 * The code is for the machines, the sentence is for the person, and neither is
 * allowed to be the other.
 */
data class BackupFailure(
    /** The code the crash report groups by. */
    val code: String,
    /** The sentence the screen shows. */
    val message: String,
)

/**
 * The failure [error] means, in the project's words.
 *
 * The backup layer reports three families of failure — the container, the payload
 * inside it, and the device's own files — and each case in each family is
 * something a person can act on. The mapping is here, once, so that the screen
 * and the report cannot drift apart: a code that means one thing in the report
 * and another on the screen is worse than no code at all.
 *
 * A failure that is not one of ours keeps the code and the sentence it came with;
 * only the backup's own failures are translated.
 */
fun backupFailure(
    error: Throwable,
    fallback: BackupFailure,
): BackupFailure =
    when (error) {
        is ArchiveEnvelopeError.WrongPassword -> {
            BackupFailure(WRONG_PASSWORD, "That password does not open the archive")
        }

        is ArchiveEnvelopeError.NotEncrypted -> {
            BackupFailure(NOT_ENCRYPTED, "That file is not an encrypted archive")
        }

        is ArchiveEnvelopeError.MissingPassword -> {
            BackupFailure(MISSING_PASSWORD, "A backup needs a password")
        }

        is ArchiveEnvelopeError.UnsupportedArchiveVersion -> {
            BackupFailure(UNSUPPORTED_ARCHIVE_VERSION, "That archive is in a format this app does not read")
        }

        is ArchiveEnvelopeError.BrokenChain -> {
            BackupFailure(BROKEN_CHAIN, "That archive's chain of changes is broken")
        }

        is ArchiveEnvelopeError.ChainTooLong -> {
            BackupFailure(CHAIN_TOO_LONG, "That archive carries more changes than this app reads")
        }

        is ArchiveEnvelopeError.Unusable -> {
            BackupFailure(UNUSABLE_ARCHIVE, "That archive could not be read or written")
        }

        is BackupPayloadError -> {
            payloadFailure(error)
        }

        is BackupStorageError.FileNotFound -> {
            BackupFailure(FILE_NOT_FOUND, "That backup is not on the device")
        }

        is BackupStorageError.DeviceNotAuthorized -> {
            BackupFailure(DEVICE_NOT_AUTHORIZED, "This device is not allowed to back up on its own")
        }

        is BackupStorageError.DestinationNotEmpty -> {
            BackupFailure(DESTINATION_NOT_EMPTY, "That destination already holds a file — save under a new name")
        }

        // A failure that is not one of the backup's own is still ours to phrase
        // when it carries a database constraint: see [notOurFailure].
        else -> {
            notOurFailure(error, fallback)
        }
    }

/**
 * The failure for a refusal of the payload layer.
 *
 * The refusals of the payload are the ones a person can act on: the archive is
 * from the future, the encoding is unknown, the bytes are damaged, the manifest
 * does not match what the archive carries. Each of them has its own code — so
 * that a report groups them apart — and its own sentence — so that the screen
 * says what happened instead of saying "the import failed".
 *
 * They live in their own function because the layer has fifteen of them, and a
 * function that reads every refusal of every layer at once is a function nobody
 * reads twice.
 */
@Suppress("CyclomaticComplexMethod") // dispatch table over a sealed hierarchy; every refusal has words
private fun payloadFailure(error: BackupPayloadError): BackupFailure =
    when (error) {
        is BackupPayloadError.ChecksumMismatch -> {
            BackupFailure(CHECKSUM_MISMATCH, "That archive's contents do not match its manifest")
        }

        is BackupPayloadError.MalformedManifest -> {
            BackupFailure(MALFORMED_MANIFEST, "That archive's manifest cannot be read")
        }

        is BackupPayloadError.DuplicateZipEntry -> {
            BackupFailure(DUPLICATE_ZIP_ENTRY, "That archive carries the same file twice — nothing was changed")
        }

        is BackupPayloadError.UnsupportedFormatVersion -> {
            BackupFailure(UNSUPPORTED_FORMAT_VERSION, "That archive's format is newer than this app")
        }

        is BackupPayloadError.UnsupportedSchemaVersion -> {
            BackupFailure(UNSUPPORTED_SCHEMA_VERSION, "That archive's data is newer than this app")
        }

        is BackupPayloadError.SchemaTooOld -> {
            BackupFailure(SCHEMA_TOO_OLD, "That archive is too old for this app to restore")
        }

        is BackupPayloadError.ForeignArchive -> {
            BackupFailure(FOREIGN_ARCHIVE, "That file is not a Singularity backup")
        }

        is BackupPayloadError.InconsistentSnapshot -> {
            BackupFailure(INCONSISTENT_SNAPSHOT, PayloadSentence.INCONSISTENT_SNAPSHOT)
        }

        is BackupPayloadError.UnsupportedPayloadSchemaVersion -> {
            BackupFailure(UNSUPPORTED_PAYLOAD_SCHEMA_VERSION, "That archive's data format is newer than this app")
        }

        is BackupPayloadError.UnknownProtobufField -> {
            BackupFailure(UNKNOWN_PROTOBUF_FIELD, PayloadSentence.UNKNOWN_PROTOBUF_FIELD)
        }

        is BackupPayloadError.UnknownPayloadEncoding -> {
            BackupFailure(UNKNOWN_PAYLOAD_ENCODING, PayloadSentence.UNKNOWN_PAYLOAD_ENCODING)
        }

        is BackupPayloadError.MalformedPayload -> {
            BackupFailure(MALFORMED_PAYLOAD, "That archive's contents are damaged")
        }

        is BackupPayloadError.ForeignProfileOwnership -> {
            BackupFailure(FOREIGN_PROFILE_OWNERSHIP, PayloadSentence.FOREIGN_PROFILE_OWNERSHIP)
        }

        is BackupPayloadError.UnknownChatRole -> {
            BackupFailure(UNKNOWN_CHAT_ROLE, "That archive's chat carries a speaker this app does not know")
        }

        is BackupPayloadError.UnknownChatStatus -> {
            BackupFailure(UNKNOWN_CHAT_STATUS, PayloadSentence.UNKNOWN_CHAT_STATUS)
        }

        is BackupPayloadError.InvalidChatTranscript -> {
            BackupFailure(INVALID_CHAT_TRANSCRIPT, "That archive's chat does not hold together — nothing was changed")
        }

        is BackupPayloadError.ManifestCountsMismatch -> {
            BackupFailure(MANIFEST_COUNTS_MISMATCH, PayloadSentence.MANIFEST_COUNTS_MISMATCH)
        }

        is BackupPayloadError.SchemaVersionMismatch -> {
            BackupFailure(SCHEMA_VERSION_MISMATCH, PayloadSentence.SCHEMA_VERSION_MISMATCH)
        }

        is BackupPayloadError.MissingPayloadEntry -> {
            BackupFailure(MISSING_PAYLOAD_ENTRY, "That archive does not hold the contents its manifest promises")
        }

        is BackupPayloadError.AmbiguousPayloadEntries -> {
            BackupFailure(AMBIGUOUS_PAYLOAD_ENTRIES, "That archive holds its contents under more than one name")
        }

        is BackupPayloadError.UnsupportedContainerEncoding -> {
            BackupFailure(UNSUPPORTED_CONTAINER_ENCODING, "That archive's format and its contents do not go together")
        }
    }

/**
 * The sentences the refusals of the payload are said in, for the ones that do
 * not fit on the line beside their code.
 *
 * The dispatch table above is one line per refusal, and a sentence that does
 * not fit on that line lives here instead. The words do not change — only the
 * place they are written in does.
 */
private object PayloadSentence {
    /** The account's data does not hold together, so the archive was refused. */
    const val INCONSISTENT_SNAPSHOT =
        "This backup could not be made because the account's data does not hold together — nothing was changed"

    /** The payload carries a field this app does not read. */
    const val UNKNOWN_PROTOBUF_FIELD =
        "That archive's contents carry something this app does not read — nothing was changed"

    /** The archive names an encoding this app does not know. */
    const val UNKNOWN_PAYLOAD_ENCODING =
        "That archive says it is written in a format this app does not read"

    /** The archive carries a row that belongs to another profile. */
    const val FOREIGN_PROFILE_OWNERSHIP =
        "That archive carries data that belongs to another profile — nothing was changed"

    /** The archive's chat names a status this app does not know. */
    const val UNKNOWN_CHAT_STATUS =
        "That archive's chat carries a message this app does not know how to read"

    /** The manifest's counts and the payload's rows do not agree. */
    const val MANIFEST_COUNTS_MISMATCH =
        "That archive's manifest does not match what it carries — nothing was changed"

    /** The manifest and the payload do not agree about the shape of the rows. */
    const val SCHEMA_VERSION_MISMATCH =
        "That archive's manifest does not match the version of the data in it — nothing was changed"
}

/**
 * The failure for an error the backup layer did not name itself.
 *
 * An [AppError] keeps its own code and words. Everything else keeps the
 * fallback code and its own words — except a foreign-key violation, which says
 * what happened in a sentence a person can act on instead of the database's.
 */
private fun notOurFailure(
    error: Throwable,
    fallback: BackupFailure,
): BackupFailure =
    when {
        error is AppError -> {
            BackupFailure(error.code, error.message ?: fallback.message)
        }

        error.message?.contains("FOREIGN KEY constraint failed", ignoreCase = true) == true -> {
            BackupFailure(
                FOREIGN_KEY_CONSTRAINT,
                "Some imported data refers to items that are missing, so the restore was cancelled",
            )
        }

        else -> {
            BackupFailure(fallback.code, error.message ?: fallback.message)
        }
    }

/** The password does not open the archive. */
const val WRONG_PASSWORD = "backup.wrong_password"

/** The file is not an archive this app can read. */
const val NOT_ENCRYPTED = "backup.not_encrypted"

/** A backup was asked for without a password. */
const val MISSING_PASSWORD = "backup.missing_password"

/** The archive is in a version this app does not read. */
const val UNSUPPORTED_ARCHIVE_VERSION = "backup.unsupported_archive_version"

/** The chain of changes in the archive does not hold together. */
const val BROKEN_CHAIN = "backup.broken_chain"

/** The chain of changes is longer than this app reads. */
const val CHAIN_TOO_LONG = "backup.chain_too_long"

/** The archive's bytes could not be read from the source, or written to the sink. */
const val UNUSABLE_ARCHIVE = "backup.unusable_archive"

/** The contents do not match the manifest. */
const val CHECKSUM_MISMATCH = "backup.checksum_mismatch"

/** The manifest cannot be read. */
const val MALFORMED_MANIFEST = "backup.malformed_manifest"

/** The archive carries two entries under one name. */
const val DUPLICATE_ZIP_ENTRY = "backup.duplicate_zip_entry"

/** The archive's format is newer than this app. */
const val UNSUPPORTED_FORMAT_VERSION = "backup.unsupported_format_version"

/** The archive's data is newer than this app. */
const val UNSUPPORTED_SCHEMA_VERSION = "backup.unsupported_schema_version"

/** The archive is too old for this app to restore. */
const val SCHEMA_TOO_OLD = "backup.schema_too_old"

/** The archive names another application. */
const val FOREIGN_ARCHIVE = "backup.foreign_archive"

/** The account's data does not hold together, so the archive was refused. */
const val INCONSISTENT_SNAPSHOT = "backup.inconsistent_snapshot"

/** The payload is written in a version of the wire format this app does not read. */
const val UNSUPPORTED_PAYLOAD_SCHEMA_VERSION = "backup.unsupported_payload_schema_version"

/** The payload carries a field this app does not read. */
const val UNKNOWN_PROTOBUF_FIELD = "backup.unknown_protobuf_field"

/** The archive names an encoding this app does not know. */
const val UNKNOWN_PAYLOAD_ENCODING = "backup.unknown_payload_encoding"

/** The payload's bytes do not hold together. */
const val MALFORMED_PAYLOAD = "backup.malformed_payload"

/** The archive carries a row that belongs to another profile. */
const val FOREIGN_PROFILE_OWNERSHIP = "backup.foreign_profile_ownership"

/** The archive's chat names a speaker this app does not know. */
const val UNKNOWN_CHAT_ROLE = "backup.unknown_chat_role"

/** The archive's chat names a status this app does not know. */
const val UNKNOWN_CHAT_STATUS = "backup.unknown_chat_status"

/** The archive's chat contradicts itself. */
const val INVALID_CHAT_TRANSCRIPT = "backup.invalid_chat_transcript"

/** The manifest's counts and the payload's rows do not agree. */
const val MANIFEST_COUNTS_MISMATCH = "backup.manifest_counts_mismatch"

/** The archive does not carry the payload entry its layout promises. */
const val MISSING_PAYLOAD_ENTRY = "backup.missing_payload_entry"

/** The archive carries its payload under more than one name. */
const val AMBIGUOUS_PAYLOAD_ENTRIES = "backup.ambiguous_payload_entries"

/** The container version and the encoding of the payload do not go together. */
const val UNSUPPORTED_CONTAINER_ENCODING = "backup.unsupported_container_encoding"

/** The manifest and the payload do not agree about the shape of the rows. */
const val SCHEMA_VERSION_MISMATCH = "backup.schema_version_mismatch"

/** The file is not on the device. */
const val FILE_NOT_FOUND = "backup.file_not_found"

/** An imported row references an item that is not in the archive. */
const val FOREIGN_KEY_CONSTRAINT = "backup.foreign_key_constraint"

/** The device is not allowed to push on its own. */
const val DEVICE_NOT_AUTHORIZED = "backup.device_not_authorized"

/** The destination already holds bytes, and is not this export's to write into. */
const val DESTINATION_NOT_EMPTY = "backup.destination_not_empty"

/** The structured format incompatibilities for which updating the app is actionable. */
internal fun requiresBackupAppUpdate(code: String): Boolean =
    code in
        setOf(
            UNSUPPORTED_FORMAT_VERSION,
            UNSUPPORTED_SCHEMA_VERSION,
            UNSUPPORTED_PAYLOAD_SCHEMA_VERSION,
            UNKNOWN_PAYLOAD_ENCODING,
        )
