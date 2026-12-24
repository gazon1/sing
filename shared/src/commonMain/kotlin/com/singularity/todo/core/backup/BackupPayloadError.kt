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
    /** The archive's own container version is not one this build reads. */
    class UnsupportedFormatVersion(val version: Int, val supported: Int) :
        BackupPayloadError("formatVersion $version is not one this build reads (this build reads up to $supported)")

    /**
     * The archive does not carry the payload entry its layout promises.
     *
     * The manifest says which encoding the payload is in, and the container
     * version says which entry carries it. An archive that does not carry that
     * entry is an archive that does not hold together, and there is no other
     * entry to read instead: reading whatever the archive happens to carry
     * would be a guess about which half of it is the payload.
     *
     * The refusal happens before a byte of the payload is read, and before the
     * first row of the archive is written.
     */
    class MissingPayloadEntry(val expected: String) : BackupPayloadError("the archive has no '$expected' entry")

    /**
     * The archive carries its payload under more than one name.
     *
     * Two entries that both claim to be the payload do not say which one is
     * it, and a reader that picked one would be deciding the archive's
     * contents on its own. So the archive is refused — before the first row of
     * it is written.
     */
    class AmbiguousPayloadEntries(val entries: List<String>) :
        BackupPayloadError(
            "the archive carries its payload under more than one name: " + entries.joinToString(),
        )

    /**
     * The archive carries two entries under one name.
     *
     * A name in an archive says which file it is. Two files under one name do
     * not say which of the two is the file the name stands for — and the
     * reader that picked one of them would be deciding the contents of the
     * archive on its own, by the order the entries happen to be in.
     *
     * So the archive is refused while it is read: the second entry under a
     * name that is already there stops the reading there, before the payload
     * is decoded, before the rows are migrated and before a row of them is
     * written. The account is left exactly as it was found.
     *
     * This is not the same as [AmbiguousPayloadEntries]: that one is about
     * two *different* names that both claim to be the payload, and this one is
     * about one name that appears twice.
     */
    class DuplicateZipEntry(val name: String) :
        BackupPayloadError("the archive carries two entries named '$name'")

    /**
     * The container version and the encoding of the payload do not go together.
     *
     * The layout of v2 has one payload entry, and it is the entry of the
     * Protobuf payload: a JSON payload in that layout is a promise the layout
     * does not keep. The archive is refused rather than read, and the refusal
     * happens before a byte of the payload is read.
     */
    class UnsupportedContainerEncoding(val formatVersion: Int, val encoding: BackupPayloadEncoding) :
        BackupPayloadError(
            "a container of version $formatVersion does not carry a '${encoding.wireName}' payload",
        )

    /** The payload's schema version is newer than this build's. */
    class UnsupportedSchemaVersion(val version: Int, val supported: Int) :
        BackupPayloadError("schemaVersion $version > current $supported")

    /** The payload's schema version is older than this build still reads. */
    class SchemaTooOld(val version: Int, val supported: Int) :
        BackupPayloadError(
            "schemaVersion $version < minimum supported $supported",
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
    class MalformedManifest(reason: String, cause: Throwable? = null) :
        BackupPayloadError("malformed manifest: $reason", cause)

    /**
     * The manifest names an encoding this build does not know.
     *
     * The encoding is how the reader is routed, and the reader does not guess:
     * an archive that names an encoding nobody knows is refused, because
     * reading its bytes as one of the known ones would be a guess.
     */
    class UnknownPayloadEncoding(val encoding: String) :
        BackupPayloadError("unknown payload encoding '$encoding'")

    /**
     * The payload's own schema version is not one this build reads.
     *
     * The payload says which version of the wire format it is written in, and
     * the manifest says the same. A version from the future is refused: the
     * rows it holds may mean something this build does not know, and reading
     * them as if they meant what this build knows would restore a lie.
     */
    class UnsupportedPayloadSchemaVersion(val version: Int, val supported: Int) :
        BackupPayloadError(
            "payload schema version $version is not supported (this build reads $supported)",
        )

    /**
     * The payload carries a field this build cannot read.
     *
     * The wire library drops a field it does not know and reads the rest of
     * the message as if that field had never been there. So the payload would
     * be read, the rows would come back, and the field that was in the archive
     * would not be in the rows — and the next export would not carry it either.
     * Nobody would be told: the restore would say it worked.
     *
     * So the payload is refused instead, while its bytes are read — before the
     * rows are migrated and before a single row of them is written, so the
     * account is left exactly as it was found.
     *
     * The version of the payload's schema does not close this: the version
     * says which schema the payload is written in, and an archive may carry a
     * field that is not in that schema at all. An archive is not trusted
     * because it says the right version.
     */
    class UnknownProtobufField(val fieldNumber: Int) :
        BackupPayloadError(
            "the payload carries a field this build cannot read (field $fieldNumber)",
        )

    /**
     * The manifest and the payload do not agree about the shape of the rows.
     *
     * The manifest says what shape the rows of the archive are, and the
     * payload says the same thing in its own header. The two are the same
     * number in the same numbering system — the shape of a row, and not the
     * shape of the wire — and an archive whose two numbers differ is an
     * archive that does not hold together: one of the two is lying about the
     * rows that the other one describes.
     *
     * The refusal is a refusal of the archive, not a claim about which of the
     * two is right: neither number is taken on trust, and neither is fixed up.
     * It happens before the rows are migrated and before a single row is
     * written, so the account is left exactly as it was found.
     */
    class SchemaVersionMismatch(val manifestVersion: Int, val payloadVersion: Int) :
        BackupPayloadError(
            "the manifest says the rows are of shape $manifestVersion, " +
                "and the payload says they are of shape $payloadVersion",
        )

    /**
     * The payload does not hold together.
     *
     * A row without its identity, a kind this build does not know, a time
     * that is not a time: the bytes are there and they do not say what a row
     * is. The archive is refused rather than restored with half a row in it.
     */
    class MalformedPayload(reason: String, cause: Throwable? = null) :
        BackupPayloadError("malformed payload: $reason", cause)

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

    /**
     * The manifest's counts and the payload's own rows do not agree.
     *
     * The manifest says how many rows of each kind the archive carries, and the
     * payload is the rows. A manifest that counts rows the payload does not
     * hold — or that holds rows it does not count — is an archive that does
     * not hold together, and the two cannot both be right.
     *
     * The refusal happens before the first row of the archive is written: a
     * restore that writes half of what the archive says would leave the
     * account with something nobody wrote and nobody asked for.
     */
    class ManifestCountsMismatch(val expected: EntityCounts, val actual: EntityCounts) :
        BackupPayloadError(
            "the manifest counts do not match the payload: " +
                differences(expected, actual).joinToString("; "),
        )
}

/**
 * The kinds whose counts the manifest and the payload disagree about.
 *
 * Every kind that differs is named, with the number the manifest gives and the
 * number the payload holds: a person reading the refusal has to be able to
 * see which kind is out, and not only that something is.
 */
private fun differences(
    expected: EntityCounts,
    actual: EntityCounts,
): List<String> =
    listOf(
        "tasks" to (expected.tasks to actual.tasks),
        "notes" to (expected.notes to actual.notes),
        "projects" to (expected.projects to actual.projects),
        "tags" to (expected.tags to actual.tags),
        "attachments" to (expected.attachments to actual.attachments),
        "attachmentAnnotations" to (expected.attachmentAnnotations to actual.attachmentAnnotations),
        "taskTags" to (expected.taskTags to actual.taskTags),
        "taskDependencies" to (expected.taskDependencies to actual.taskDependencies),
        "agendaViews" to (expected.agendaViews to actual.agendaViews),
        "taskReminders" to (expected.taskReminders to actual.taskReminders),
        "projectReminders" to (expected.projectReminders to actual.projectReminders),
        "checklistItems" to (expected.checklistItems to actual.checklistItems),
        "tagGroups" to (expected.tagGroups to actual.tagGroups),
        "projectTagGroups" to (expected.projectTagGroups to actual.projectTagGroups),
        "savedSearches" to (expected.savedSearches to actual.savedSearches),
        "timeEntries" to (expected.timeEntries to actual.timeEntries),
        "profiles" to (expected.profiles to actual.profiles),
        "chatConversations" to (expected.chatConversations to actual.chatConversations),
        "chatMessages" to (expected.chatMessages to actual.chatMessages),
    ).mapNotNull { (kind, counts) ->
        val (manifestCount, payloadCount) = counts
        if (manifestCount == payloadCount) {
            null
        } else {
            "$kind: the manifest says $manifestCount, the payload holds $payloadCount"
        }
    }
