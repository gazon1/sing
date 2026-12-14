package com.singularity.todo.core.backup

/**
 * What the archive carried is not what it should be.
 *
 * ## What this family is about
 *
 * The container opened, and the container said: here is a manifest, here is a
 * payload, here is what the payload should hash to. Something in there does not
 * hold together — the schema is from the future, the checksum does not match,
 * the manifest is not a manifest.
 *
 * These are the failures that used to be reported as "the archive is broken",
 * which sent the person to their password when their password was fine.
 */
sealed class BackupPayloadError(message: String, cause: Throwable? = null) : BackupError(message, cause) {
    /** The archive's own format version is newer than this build's. */
    class UnsupportedFormatVersion(val version: Int) : BackupPayloadError("formatVersion $version > current")

    /** The payload's schema version is newer than this build's. */
    class UnsupportedSchemaVersion(val version: Int) : BackupPayloadError("schemaVersion $version > current")

    /** The payload's schema version is older than this build still reads. */
    class SchemaTooOld(val version: Int) :
        BackupPayloadError(
            "schemaVersion $version < minimum supported ${BackupFormat.MIN_SUPPORTED_SCHEMA_VERSION}",
        )

    /**
     * The archive's manifest names another application.
     *
     * Every archive this app writes carries [BackupFormat.APP_NAME]; one that
     * names something else was written by another tool, and its versions say
     * nothing about whether this build can read its rows.
     */
    class ForeignArchive(val appName: String) :
        BackupPayloadError("appName '$appName' is not '${BackupFormat.APP_NAME}'")

    /** The payload does not hash to what the manifest says it hashes to. */
    class ChecksumMismatch(val expected: String, val actual: String) :
        BackupPayloadError(
            "checksum mismatch: expected $expected, got $actual",
        )

    /** The manifest is not a manifest this build can read. */
    class MalformedManifest(reason: String) : BackupPayloadError("malformed manifest: $reason")

    /**
     * The archive carries a row that another profile already owns.
     *
     * The ids of the chat tables are the primary key on their own, so the id
     * alone does not say whose row this is: a row of another profile can
     * stand where the archive's row wants to be. Writing over it would move
     * another profile's transcript into this one, and taking it out would
     * take the other profile's words away — neither is something a restore may
     * do on its own.
     *
     * So the restore refuses. Nothing is written, and the rows that were
     * already there stay as they were.
     */
    class ForeignProfileOwnership(val table: String, val id: String, val owner: String?, val reason: String) :
        BackupPayloadError("`$table` row '$id' cannot be restored: $reason")

    /**
     * The archive names a role this build does not know.
     *
     * A role is either a question or an answer, and a name this build cannot
     * read is neither: reading it as an answer would put words in the user's
     * mouth that they did not say there. So the archive is refused instead —
     * on the way out as well as on the way in.
     */
    class UnknownChatRole(val role: String) : BackupPayloadError("unknown chat role '$role'")

    /**
     * The archive names a status this build does not know.
     *
     * The archive carries the end of a turn — `completed` or `interrupted` —
     * and nothing else. A name this build cannot read is not something it may
     * guess at: read as interrupted, it would hide a corrupted transcript
     * behind a plausible row; written as interrupted, it would hide a
     * corrupted row behind a plausible archive. So the archive is refused
     * instead, on the way out as well as on the way in.
     */
    class UnknownChatStatus(val status: String) : BackupPayloadError("unknown chat status '$status'")

    /**
     * The archive carries a transcript that contradicts itself.
     *
     * A payload that says the same thing twice is a payload that cannot be
     * written: the transcript of a conversation holds one message per place,
     * and one row per id. The importer resolves such a collision by taking the
     * row that stands in the way out — which would quietly delete a message
     * the archive carries, and the archive would restore without saying so.
     *
     * So the payload is refused before the first row of it is written. This
     * is not a conflict of ownership — the transcript belongs to the profile
     * being restored into — and it is not said as one: a damaged archive and a
     * foreign row are two different things, and the person restoring has to
     * be able to tell them apart.
     */
    class InvalidChatTranscript(val reason: String) :
        BackupPayloadError("the archive's transcript does not hold together: $reason")

    /**
     * The archive does not hold together.
     *
     * Two things can be wrong with an archive that was assembled, and both are
     * refused the same way:
     *
     * - a link names a row the archive does not carry;
     * - the bytes of a file are not the bytes its row describes.
     *
     * ## The links that are checked
     *
     * The row that **owns** a link:
     *
     * - the task of a task's tag;
     * - the task of a task's dependency;
     * - the project of a project's inherited tag group.
     *
     * The far end of a link is not checked, and neither is the task of an
     * attachment: an attachment is read by its owner, and a row that hangs off
     * a task the account does not have is a state an account may have.
     *
     * ## Why the refusal
     *
     * The tables that hold the links carry no foreign key, so a link can name
     * a row the archive does not carry — and the restore writes the link as it
     * is, a row that hangs off nothing, without saying so. The export refuses
     * the archive instead.
     *
     * The refusal is visible: the export fails, and the archive that was there
     * before stays there.
     */
    class InconsistentSnapshot(val problems: List<String>) :
        BackupPayloadError(
            "the archive does not hold together: " + problems.joinToString("; "),
        )
}
