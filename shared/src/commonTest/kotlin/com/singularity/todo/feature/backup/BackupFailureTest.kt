package com.singularity.todo.feature.backup

import com.singularity.todo.core.backup.ArchiveEnvelopeError
import com.singularity.todo.core.backup.BackupPayloadEncoding
import com.singularity.todo.core.backup.BackupPayloadError
import com.singularity.todo.core.backup.BackupStorageError
import com.singularity.todo.core.backup.EntityCounts
import com.singularity.todo.core.error.AppError
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The failures the backup layer reports, said the way a person can act on.
 *
 * The screen and the crash report used to be told different things: the report
 * got one code for everything and the screen got whatever the exception's message
 * happened to be. A person was told "backup failed" for a wrong password, for a
 * broken chain and for a device that is not allowed to push — three different
 * actions behind one sentence.
 */
@Tag("fast")
class BackupFailureTest {
    /** The fallback is what a failure that is not the backup's own says. */
    private val fallback = BackupFailure("backup.something_else", "Something else went wrong")

    @Test
    fun formatIncompatibilitiesAskForAnAppUpdate() {
        val errors =
            listOf(
                BackupPayloadError.UnknownPayloadEncoding("future"),
                BackupPayloadError.UnsupportedPayloadSchemaVersion(3, 2),
                BackupPayloadError.UnsupportedSchemaVersion(10, 9),
                BackupPayloadError.UnsupportedFormatVersion(3, 2),
            )
        errors.forEach { assertTrue(requiresBackupAppUpdate(backupFailure(it, fallback).code)) }
        val unrelated =
            listOf(
                ArchiveEnvelopeError.WrongPassword(),
                BackupPayloadError.ChecksumMismatch("expected", "actual"),
                BackupPayloadError.MalformedPayload("invalid data"),
                BackupPayloadError.SchemaTooOld(0, 1),
                BackupPayloadError.UnknownProtobufField(999),
            )
        unrelated.forEach { assertFalse(requiresBackupAppUpdate(backupFailure(it, fallback).code)) }
    }

    @Test
    fun `a wrong password says so`() {
        val failure = backupFailure(ArchiveEnvelopeError.WrongPassword(), fallback)

        assertEquals(WRONG_PASSWORD, failure.code)
        assertEquals("That password does not open the archive", failure.message)
    }

    @Test
    fun `a broken chain says so`() {
        val failure = backupFailure(ArchiveEnvelopeError.BrokenChain("the chain is broken"), fallback)

        assertEquals(BROKEN_CHAIN, failure.code)
        assertTrue(
            failure.message.contains("chain"),
            "the sentence must name what is broken: ${failure.message}",
        )
    }

    @Test
    fun `a device that may not push says so`() {
        val failure = backupFailure(BackupStorageError.DeviceNotAuthorized("push on its own"), fallback)

        assertEquals(DEVICE_NOT_AUTHORIZED, failure.code)
        assertEquals("This device is not allowed to back up on its own", failure.message)
    }

    @Test
    fun `a payload that does not match its manifest says so`() {
        val failure = backupFailure(BackupPayloadError.ChecksumMismatch("abc", "def"), fallback)

        assertEquals(CHECKSUM_MISMATCH, failure.code)
        assertTrue(
            failure.message.contains("manifest"),
            "the sentence must say what did not match: ${failure.message}",
        )
    }

    @Test
    fun `an archive that is not encrypted says so`() {
        val failure = backupFailure(ArchiveEnvelopeError.NotEncrypted(), fallback)

        assertEquals(NOT_ENCRYPTED, failure.code)
    }

    @Test
    fun `an archive whose bytes could not be moved says so`() {
        val failure = backupFailure(ArchiveEnvelopeError.Unusable(), fallback)

        assertEquals(UNUSABLE_ARCHIVE, failure.code)
        assertEquals("That archive could not be read or written", failure.message)
    }

    @Test
    fun `an archive whose bytes could not be moved does not blame the password`() {
        val failure = backupFailure(ArchiveEnvelopeError.Unusable(), fallback)

        assertFalse(
            failure.message.contains("password", ignoreCase = true),
            "the container opened: the bytes did not survive the move: ${failure.message}",
        )
    }

    @Test
    fun `a codec failure with a cause keeps the person's own words`() {
        val failure =
            backupFailure(
                ArchiveEnvelopeError.Unusable(IllegalStateException("no space left on device")),
                fallback,
            )

        assertEquals(UNUSABLE_ARCHIVE, failure.code)
        assertEquals(
            "That archive could not be read or written",
            failure.message,
            "the cause is the machine's, the sentence is the person's",
        )
    }

    @Test
    fun `an app error keeps its own code and its own words`() {
        val failure = backupFailure(AppError.Validation("The name is too long"), fallback)

        assertEquals("error.validation", failure.code)
        assertEquals("The name is too long", failure.message)
    }

    @Test
    fun `a failure that is not the backup's own keeps the fallback code and its own words`() {
        val failure = backupFailure(IllegalStateException("the bucket refused"), fallback)

        assertEquals(fallback.code, failure.code, "the code groups by the operation that failed")
        assertEquals("the bucket refused", failure.message, "the words are what actually happened")
    }

    @Test
    fun `a failure with no words of its own keeps the fallback words`() {
        val failure = backupFailure(IllegalStateException(), fallback)

        assertEquals(fallback.code, failure.code)
        assertEquals(fallback.message, failure.message, "a failure with nothing to say says the fallback")
    }

    /**
     * The raw SQLite sentence names a constraint, not what the person can do.
     * A restore that trips one carries a row whose reference is missing.
     */
    @Test
    fun `a foreign-key failure says the restore was cancelled, not what SQLite said`() {
        val failure =
            backupFailure(
                IllegalStateException("Error code: 787, message: FOREIGN KEY constraint failed"),
                fallback,
            )

        assertEquals(FOREIGN_KEY_CONSTRAINT, failure.code)
        assertFalse(
            failure.message.contains("SQLite", ignoreCase = true) ||
                failure.message.contains("FOREIGN KEY", ignoreCase = true),
            "the person is told what happened, not the database's own words: ${failure.message}",
        )
        assertTrue(
            failure.message.contains("cancelled", ignoreCase = true),
            "the sentence says the import did not happen: ${failure.message}",
        )
    }

    @Test
    fun `an archive from another app says it is not ours`() {
        val failure = backupFailure(BackupPayloadError.ForeignArchive("another-app"), fallback)

        assertEquals(FOREIGN_ARCHIVE, failure.code)
        assertEquals("That file is not a Singularity backup", failure.message)
    }

    /**
     * A snapshot that does not hold together is a failure of its own.
     *
     * The export refuses an archive whose links or attachment bytes do not
     * agree, and that refusal is a normal outcome — not a crash. It gets its
     * own code, so that a report groups it apart from every other failure,
     * and a sentence that says what happened without naming the rows and the
     * checks that failed.
     */
    @Test
    fun `a snapshot that does not hold together says so in its own words`() {
        val failure =
            backupFailure(
                BackupPayloadError.InconsistentSnapshot(
                    listOf("the task of taskTags.taskId att-1 is not in the archive"),
                ),
                fallback,
            )

        assertEquals(INCONSISTENT_SNAPSHOT, failure.code)
        assertFalse(
            failure.code == fallback.code,
            "the refusal must not fall back to the generic code",
        )
        assertTrue(
            failure.message.contains("does not hold together"),
            "the sentence must say what happened: ${failure.message}",
        )
        assertFalse(
            failure.message.contains("att-1"),
            "the sentence must not carry the internal identifiers: ${failure.message}",
        )
    }

    /**
     * Every refusal of the payload layer has its own code and its own words.
     *
     * The refusals of the payload are the ones a person can act on: the
     * archive is from the future, the encoding is unknown, the bytes are
     * damaged, the manifest does not match what the archive carries. Each of
     * them needs its own code — so that a report groups them apart — and its
     * own sentence — so that the screen says what happened instead of saying
     * "the import failed".
     */
    @Test
    fun `every refusal of the payload layer has its own code and its own words`() {
        val refusals =
            listOf(
                BackupPayloadError.UnsupportedFormatVersion(2, 1) to UNSUPPORTED_FORMAT_VERSION,
                BackupPayloadError.UnsupportedSchemaVersion(10, 9) to UNSUPPORTED_SCHEMA_VERSION,
                BackupPayloadError.SchemaTooOld(1, 4) to SCHEMA_TOO_OLD,
                BackupPayloadError.ForeignArchive("another-app") to FOREIGN_ARCHIVE,
                BackupPayloadError.ChecksumMismatch("abc", "def") to CHECKSUM_MISMATCH,
                BackupPayloadError.MalformedManifest("no format version") to MALFORMED_MANIFEST,
                BackupPayloadError.DuplicateZipEntry("payload.pb") to DUPLICATE_ZIP_ENTRY,
                BackupPayloadError.UnknownPayloadEncoding("yaml") to UNKNOWN_PAYLOAD_ENCODING,
                BackupPayloadError.UnsupportedPayloadSchemaVersion(2, 1) to
                    UNSUPPORTED_PAYLOAD_SCHEMA_VERSION,
                BackupPayloadError.UnknownProtobufField(999) to UNKNOWN_PROTOBUF_FIELD,
                BackupPayloadError.MalformedPayload("the bytes do not hold together") to MALFORMED_PAYLOAD,
                BackupPayloadError.ForeignProfileOwnership("chat_messages", "m-1", "other", "it is not ours") to
                    FOREIGN_PROFILE_OWNERSHIP,
                BackupPayloadError.UnknownChatRole("narrator") to UNKNOWN_CHAT_ROLE,
                BackupPayloadError.UnknownChatStatus("halfway") to UNKNOWN_CHAT_STATUS,
                BackupPayloadError.InvalidChatTranscript("the same message twice") to INVALID_CHAT_TRANSCRIPT,
                BackupPayloadError.InconsistentSnapshot(listOf("the link does not resolve")) to
                    INCONSISTENT_SNAPSHOT,
                BackupPayloadError.ManifestCountsMismatch(EntityCounts(tasks = 2), EntityCounts(tasks = 1)) to
                    MANIFEST_COUNTS_MISMATCH,
                BackupPayloadError.SchemaVersionMismatch(8, 9) to SCHEMA_VERSION_MISMATCH,
                BackupPayloadError.MissingPayloadEntry("payload.pb") to MISSING_PAYLOAD_ENTRY,
                BackupPayloadError.AmbiguousPayloadEntries(listOf("payload.json", "payload.pb")) to
                    AMBIGUOUS_PAYLOAD_ENTRIES,
                BackupPayloadError.UnsupportedContainerEncoding(2, BackupPayloadEncoding.JSON) to
                    UNSUPPORTED_CONTAINER_ENCODING,
            )

        val failures =
            refusals.map { (error, code) -> Triple(error, code, backupFailure(error, fallback)) }

        failures.forEach { (error, code, failure) ->
            assertEquals(
                code,
                failure.code,
                "the refusal '$error' must have its own code",
            )
            assertTrue(
                failure.message.isNotBlank(),
                "the refusal '$error' must have a sentence a person can read",
            )
        }

        val codes = failures.map { (_, _, failure) -> failure.code }
        assertEquals(
            codes.size,
            codes.distinct().size,
            "two refusals share a code: a report groups them apart by code",
        )

        val messages = failures.map { (_, _, failure) -> failure.message }
        assertEquals(
            messages.size,
            messages.distinct().size,
            "two refusals share a sentence: the screen cannot tell them apart",
        )

        assertTrue(
            failures.none { (_, _, failure) -> failure.code == fallback.code },
            "no refusal of the payload layer may fall back to the generic code",
        )
    }
}
