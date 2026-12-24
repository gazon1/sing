package com.singularity.todo.core.backup

import org.junit.jupiter.api.Tag
import java.io.File
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The Protobuf schema keeps the promises it makes.
 *
 * ## What is at stake
 *
 * The schema says three things about itself, and a reader of the file has to
 * be able to take them on trust:
 *
 * - a field number belongs to one field, for good: a number that is given up
 *   is reserved, so it cannot be handed to another field later;
 * - every field has presence, so "the row does not carry this" and "the row
 *   carries the default" stay two different things;
 * - the schema is one file, shared by every platform — the payload is written
 *   in `commonMain`, so Android and JVM write the same bytes.
 *
 * None of these can be checked by a test of the rows: the rows come back
 * whole whatever the numbers are, as long as the writer and the reader agree.
 * What can be checked is the file itself.
 *
 * ## Why the file and not the generator
 *
 * The schema is a file with its own numbers, and not the output of a
 * serializer: a serializer that derives the numbers from the order of the
 * declarations renumbers the format the day somebody reorders a property.
 * That is why the numbers are here, and why this test reads them.
 *
 * ## The fourth promise: the version and the schema are one contract
 *
 * The schema file says in its own words: **any change to this file raises
 * `BackupFormat.protobuf_schema_version`.** The rule is right, and until now
 * nothing held it: a developer could add a field to the DTO and to the
 * schema, keep the parity test green, and forget the version. The archive
 * that came out of it declared the old wire version, and the old build read
 * it — dropping the new field on the way through, without saying a word.
 *
 * So the version is pinned to the schema by a fingerprint: the canonical
 * shape of the wire contract, hashed. A schema that changes without the
 * version moving no longer matches the fingerprint registered for that
 * version, and this test fails. A version that moves without a schema
 * registered for it fails too. The version stays a deliberate act of the
 * developer — nothing raises it for them — and the fingerprint is what makes
 * that act checkable.
 */
@Tag("fast")
class BackupProtoSchemaGuardTest {
    /**
     * A number belongs to one field.
     *
     * Two fields of one message with the same number is a schema that says
     * two different things about the same bytes — and the wire format reads
     * one of them, silently.
     */
    @Test
    fun `a field number belongs to one field of its message`() {
        val problems =
            messages().flatMap { message ->
                message.fields
                    .groupBy { it.number }
                    .filter { (_, fields) -> fields.size > 1 }
                    .keys
                    .map { number ->
                        "the message ${message.name} uses the number $number for " +
                            message.fields.filter { it.number == number }.joinToString { it.name }
                    }
            }

        assertTrue(
            problems.isEmpty(),
            problems.joinToString("\n") +
                "\n\nA number that is used twice is a number that says two things about the " +
                "same bytes, and the reader picks one of them without saying so.",
        )
    }

    /**
     * A reserved number is not used.
     *
     * The reservation is what keeps a number that was given up from being
     * handed to another field. A field that takes a reserved number breaks
     * the promise the reservation made — and it breaks it silently, because
     * the bytes still decode.
     */
    @Test
    fun `a reserved number is not used by a field`() {
        val problems =
            messages().flatMap { message ->
                message.fields
                    .filter { field -> field.number in message.reserved }
                    .map { field ->
                        "the message ${message.name} uses the number ${field.number} for the " +
                            "field '${field.name}', and that number is reserved"
                    }
            }

        assertTrue(
            problems.isEmpty(),
            problems.joinToString("\n") +
                "\n\nA reserved number is a number that was given up. A field that takes it " +
                "renames the format under the user's feet.",
        )
    }

    /**
     * Every singular field has presence.
     *
     * A field without presence cannot say "the row does not carry this": it
     * says the default, and the mirror cannot tell the two apart. The rows of
     * the payload carry nulls, so the schema has to be able to carry them.
     */
    @Test
    fun `every singular field has presence`() {
        val problems =
            messages().flatMap { message ->
                message.fields
                    .filterNot { it.repeated }
                    .filterNot { it.optional }
                    .map { field ->
                        "the field '${field.name}' of the message ${message.name} is not " +
                            "optional, so it cannot say that the row does not carry it"
                    }
            }

        assertTrue(
            problems.isEmpty(),
            problems.joinToString("\n") +
                "\n\nEvery scalar of the schema is optional: 'the row does not carry this' and " +
                "'the row carries the default' are two different things.",
        )
    }

    /**
     * The schema is one file, and every platform reads it.
     *
     * The payload is written in `commonMain`, so Android and JVM write the
     * same bytes for the same rows. A schema that lived in a platform source
     * set would break that — and the archive written on one device would not
     * restore on the other.
     */
    @Test
    fun `the schema is one file that every platform reads`() {
        val schema = BackupProtoSchema.schemaFile()

        assertTrue(
            schema.path.replace(File.separatorChar, '/').contains("/proto/backup/v1/"),
            "the schema is at ${schema.path}, and it has to be in the shared Protobuf workspace: the payload is " +
                "written in commonMain, so Android and JVM write the same bytes.",
        )
    }

    /**
     * The schema of the current version is the schema that was registered.
     *
     * The version is the number a reader is routed by, and the fingerprint is
     * the schema that number promises. A schema that has moved under the
     * number is an archive that an older build reads as if it meant what this
     * build knows — and the fields it does not know are dropped on the way
     * through. The fingerprint is what turns that mistake into a red test.
     */
    @Test
    fun `the schema of the current version is the schema that was registered`() {
        val version = BackupFormat.protobuf_schema_version
        val fingerprint = BackupProtoSchema.fingerprintOf(BackupProtoSchema.schemaFile().readText())
        val verdict = BackupProtoSchema.verdict(version, fingerprint)

        assertNull(
            verdict,
            verdict ?: "The schema of the version $version is registered and matches.",
        )
    }

    /**
     * Every registered version has a schema of its own.
     *
     * Two versions with one fingerprint are one schema wearing two numbers:
     * the second number says that the wire format moved when it did not. That
     * is how a version becomes a lie — the reader refuses archives it could
     * have read, and the number stops meaning anything.
     */
    @Test
    fun `every registered version has a schema of its own`() {
        val registry = BackupProtoSchema.expectedFingerprints()
        val twins =
            registry.entries
                .groupBy { it.value }
                .filter { (_, entries) -> entries.size > 1 }
                .map { (fingerprint, entries) ->
                    "the versions ${entries.map { it.key }.sorted()} share the fingerprint " +
                        "$fingerprint"
                }

        assertTrue(
            twins.isEmpty(),
            twins.joinToString("\n") +
                "\n\nA version that does not change the wire schema is a version that says the " +
                "wire schema changed. The number is what the reader is routed by, and a number " +
                "that moves for nothing refuses archives it could have read.",
        )
    }

    // ─── the schema ──────────────────────────────────────────────────────────────

    /** The messages of the schema, with their fields. */
    private fun messages(): List<ProtoMessage> = BackupProtoSchema.currentMessages()
}

/**
 * The fingerprint says which schema a version promises.
 *
 * ## What a fingerprint is
 *
 * The canonical shape of the wire contract — the messages, their fields, the
 * numbers, the types, the cardinalities, the reservations — written in one
 * order and hashed. Comments and formatting are not in it: prose is not a
 * change of the wire format, and a schema whose documentation moved is still
 * the same schema. The order of the declarations is not in it either: the
 * numbers carry the meaning, not the way the file is written.
 *
 * ## What it is for
 *
 * `BackupFormat.protobuf_schema_version` is a promise about a schema, and a
 * promise nobody checks is a hope. The registry is the promise in writing:
 * version 1 is this schema and this fingerprint. Change the schema and the
 * fingerprint moves; keep the version and the test fails.
 */
@Tag("fast")
class BackupProtoSchemaFingerprintTest {
    /**
     * The number of a field is the wire format.
     *
     * A number that moves renames the bytes: the old build reads the field
     * of the old number as the field of the new one. The number is in the
     * fingerprint, so the schema that moved cannot pass for the schema that
     * was registered.
     */
    @Test
    fun `the number of a field is part of the fingerprint`() {
        val changed = SCHEMA.replace("optional int32 count = 2;", "optional int32 count = 20;")

        assertNotEquals(
            fingerprintOf(SCHEMA),
            fingerprintOf(changed),
            "the number of a field is the wire format, and the fingerprint has to see it move",
        )
    }

    /**
     * The type of a field is the wire format.
     *
     * The same number with another type is another set of bytes: the reader
     * of the old schema reads the value as a value of the old type.
     */
    @Test
    fun `the type of a field is part of the fingerprint`() {
        val changed = SCHEMA.replace("optional int32 count = 2;", "optional string count = 2;")

        assertNotEquals(
            fingerprintOf(SCHEMA),
            fingerprintOf(changed),
            "the type of a field is the wire format, and the fingerprint has to see it move",
        )
    }

    /**
     * The cardinality of a field is the wire format.
     *
     * A field that becomes repeated is carried many times and read many
     * times; a field that becomes singular stops saying "the row does not
     * carry this". The two are different bytes.
     */
    @Test
    fun `the cardinality of a field is part of the fingerprint`() {
        val changed = SCHEMA.replace("optional int32 count = 2;", "repeated int32 count = 2;")

        assertNotEquals(
            fingerprintOf(SCHEMA),
            fingerprintOf(changed),
            "the cardinality of a field is the wire format, and the fingerprint has to see it move",
        )
    }

    /**
     * The set of the fields is the wire format.
     *
     * A field that is added is a field the old build does not know, and one
     * it drops on the way through — silently. The composition of the schema
     * is in the fingerprint.
     */
    @Test
    fun `the set of the fields is part of the fingerprint`() {
        val changed =
            SCHEMA.replace(
                "  repeated string tags = 3;",
                "  repeated string tags = 3;\n  optional bool done = 4;",
            )

        assertNotEquals(
            fingerprintOf(SCHEMA),
            fingerprintOf(changed),
            "the set of the fields is the wire format, and the fingerprint has to see it move",
        )
    }

    /**
     * The reserved numbers are the wire format.
     *
     * A reservation says a number is given up for good. A reservation that
     * moves is a number that changes hands, and the fingerprint has to say
     * so: a schema that gives up a number it used to give up is another
     * schema.
     */
    @Test
    fun `the reserved numbers are part of the fingerprint`() {
        val changed = SCHEMA.replace("reserved 5, 7..9;", "reserved 5, 7..8;")

        assertNotEquals(
            fingerprintOf(SCHEMA),
            fingerprintOf(changed),
            "the reserved numbers are the wire format, and the fingerprint has to see them move",
        )
    }

    /**
     * The order of the declarations is not the wire format.
     *
     * The numbers carry the meaning, not the way the file is written. A
     * schema that is tidied up — the fields of a message regrouped, the
     * messages reordered — is the same schema, and the fingerprint says so:
     * otherwise every tidy-up would demand a version, and the versions would
     * stop meaning what they mean.
     */
    @Test
    fun `the order of the declarations is not part of the fingerprint`() {
        assertEquals(
            fingerprintOf(SCHEMA),
            fingerprintOf(REORDERED),
            "the order of the declarations is not the wire format, and the fingerprint has to say so",
        )
    }

    /**
     * The comments are not the wire format.
     *
     * The schema is a file with prose in it, and the prose moves: a sentence
     * is added, a line is wrapped. None of that changes a byte of the
     * payload, and none of it may demand a new version.
     */
    @Test
    fun `the comments are not part of the fingerprint`() {
        val changed =
            SCHEMA.replace(
                "// A row of the test schema.",
                "// A row of the test schema.\n// A note about the row.",
            )

        assertEquals(
            fingerprintOf(SCHEMA),
            fingerprintOf(changed),
            "the comments are not the wire format, and the fingerprint has to say so",
        )
    }

    /**
     * A version that is not registered is refused.
     *
     * A version without a registered schema is a number that promises
     * nothing: nobody can tell whether the schema of the build is the schema
     * that version names. The verdict says so out loud, instead of letting
     * the number pass unnoticed.
     */
    @Test
    fun `a version that is not registered is refused`() {
        val refusal =
            assertNotNull(
                BackupProtoSchema.verdict(9999, fingerprintOf(SCHEMA)),
                "a version that is not registered has to be refused: the registry holds " +
                    "${BackupProtoSchema.expectedFingerprints().keys.sorted()}",
            )

        assertTrue(
            refusal.contains("not registered"),
            "the refusal has to say that the version is not registered, and it says: $refusal",
        )
    }

    /**
     * A schema that is not the registered one is refused.
     *
     * This is the case the mechanism exists for: the schema moved under the
     * version. The refusal names both fingerprints, so the developer can see
     * which schema the number promised and which one the file holds.
     */
    @Test
    fun `a schema that is not the registered one is refused`() {
        val version = BackupFormat.protobuf_schema_version
        val registered =
            BackupProtoSchema.expectedFingerprints()[version]
                ?: error("the version $version is not registered at all")
        val refusal =
            assertNotNull(
                BackupProtoSchema.verdict(version, fingerprintOf(SCHEMA)),
                "a schema that does not match the registered fingerprint has to be refused",
            )

        assertTrue(
            refusal.contains(registered) && refusal.contains(fingerprintOf(SCHEMA)),
            "the refusal has to name the expected and the actual fingerprint, and it says: $refusal",
        )
    }

    // ─── the fingerprint ─────────────────────────────────────────────────────────

    /** The fingerprint of a schema written in full. */
    private fun fingerprintOf(source: String): String = BackupProtoSchema.fingerprintOf(source)

    private companion object {
        /** A schema of two messages, with a reservation and a repeated field. */
        const val SCHEMA =
            """
            syntax = "proto3";

            package test;

            // A row of the test schema.
            message Row {
              optional string id = 1;
              optional int32 count = 2;
              repeated string tags = 3;
              reserved 5, 7..9;
            }

            message Other {
              optional string id = 1;
            }
            """

        /** The same schema, written in another order. */
        const val REORDERED =
            """
            syntax = "proto3";

            package test;

            message Other {
              optional string id = 1;
            }

            // A row of the test schema.
            message Row {
              reserved 5, 7..9;
              repeated string tags = 3;
              optional int32 count = 2;
              optional string id = 1;
            }
            """
    }
}

/**
 * The schema of the backup payload, read as the wire format it is.
 *
 * ## Why it is here
 *
 * The guard above reads the schema to hold it to its own rules. This reads
 * it to hold the *version* to it: the fingerprint of the schema is what the
 * version of the payload schema promises, and the promise is kept in one
 * registry — here, next to the rules, where the change of the schema is
 * noticed.
 *
 * ## Why it refuses what it does not know
 *
 * A parser that skips what it does not understand is a parser that computes
 * a fingerprint of half the schema. The lines this does not know — an enum, a
 * oneof, a map, a nested message, an option — are refused out loud: a
 * fingerprint of a schema this cannot read is a fingerprint of nothing.
 */
private object BackupProtoSchema {
    /** The schema file, read from the source tree of this module. */
    fun schemaFile(): File {
        val repositoryRoot =
            System.getProperty("repo.root")
                ?: error("repo.root system property is not set — see the jvmTest task config")
        val file = File(repositoryRoot).resolve("proto/backup/v1/backup.proto").canonicalFile
        if (!file.isFile) {
            fail("the Protobuf schema is not at ${file.path} — the schema moved and the guard did not.")
        }
        return file
    }

    /** The messages of the schema that is on the disk right now. */
    fun currentMessages(): List<ProtoMessage> = parse(schemaFile().readText())

    /**
     * The messages of a schema, with their fields and their reservations.
     *
     * The reading is strict on purpose: a line that is not a field, not a
     * reservation and not the end of a message stops the reading, because a
     * fingerprint has to cover the whole of the wire format.
     */
    fun parse(source: String): List<ProtoMessage> {
        val messages = mutableListOf<ProtoMessage>()
        var current: ProtoMessage? = null
        source.lineSequence().forEach { rawLine ->
            val line = rawLine.substringBefore("//").trim()
            if (line.isEmpty()) return@forEach
            val open = current
            if (open == null) {
                val messageStart = Regex("""^message\s+(\w+)\s*\{""").find(line)
                if (messageStart != null) {
                    val message = ProtoMessage(messageStart.groupValues[1])
                    messages += message
                    current = message
                    return@forEach
                }
                if (line == "}") {
                    fail("the schema closes a message that was never opened: '$line'")
                }
                if (!TOP_LEVEL.matches(line)) {
                    fail(
                        "the guard does not know this line of the schema: '$line' — the " +
                            "fingerprint has to cover every word of the file.",
                    )
                }
                return@forEach
            }
            if (line == "}") {
                current = null
                return@forEach
            }
            val reserved = Regex("""^reserved\s+(.+);""").find(line)
            if (reserved != null) {
                open.reserved += reservedNumbers(reserved.groupValues[1])
                open.reservedParts += reservedParts(reserved.groupValues[1])
                return@forEach
            }
            val field = FIELD.find(line)
            if (field != null) {
                open.fields +=
                    ProtoField(
                        name = field.groupValues[3],
                        number = field.groupValues[4].toInt(),
                        type = field.groupValues[2],
                        optional = field.groupValues[1] == "optional",
                        repeated = field.groupValues[1] == "repeated",
                    )
                return@forEach
            }
            fail(
                "the guard does not know this line inside the message ${open.name}: '$line' — " +
                    "the fingerprint has to cover every word of the file.",
            )
        }
        if (current != null) {
            fail("the message ${current.name} is never closed")
        }
        return messages
    }

    /** The fingerprint of a schema: the canonical shape of it, hashed. */
    fun fingerprintOf(source: String): String {
        val canonical = canonicalForm(parse(source))
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte ->
            val value = byte.toInt() and 0xff
            "${HEX[value ushr 4]}${HEX[value and 0x0f]}"
        }
    }

    /**
     * The canonical shape of a schema.
     *
     * One line per message, one line per field, one line per reservation.
     * The messages are ordered by name and the fields by number: the order of
     * the declarations is not part of the wire format, and the fingerprint
     * says so.
     */
    fun canonicalForm(messages: List<ProtoMessage>): String {
        val lines = mutableListOf<String>()
        messages.sortedBy { it.name }.forEach { message ->
            lines += "message ${message.name}"
            message.fields.sortedWith(compareBy({ it.number }, { it.name })).forEach { field ->
                lines += "  field ${field.number} ${field.name} ${cardinalityOf(field)} ${field.type}"
            }
            if (message.reservedParts.isNotEmpty()) {
                lines += "  reserved ${message.reservedParts.sorted().joinToString(", ")}"
            }
        }
        return lines.joinToString("\n")
    }

    /**
     * The fingerprints of the released versions of the schema.
     *
     * The history of the wire format, one line per version. A version is
     * added when the schema changes; a line that is there is never rewritten
     * — the fingerprint of a released version is what the archives of that
     * version were written against.
     */
    fun expectedFingerprints(): Map<Int, String> = mapOf(1 to FINGERPRINT_OF_VERSION_1, 2 to FINGERPRINT_OF_VERSION_2)

    /**
     * The verdict on a version and a fingerprint: null when they agree.
     *
     * The message says what is wrong and what was expected — the version, the
     * fingerprint that was registered and the fingerprint that was found.
     */
    fun verdict(
        version: Int,
        fingerprint: String,
    ): String? {
        val registry = expectedFingerprints()
        val expected =
            registry[version]
                ?: return "the Protobuf schema version $version is not registered: the registry " +
                    "holds ${registry.keys.sorted()}. Register the schema of the version before the " +
                    "version is used."
        if (expected != fingerprint) {
            return "the Protobuf schema of the version $version is not the schema that was " +
                "registered: the registered fingerprint is $expected, the schema has $fingerprint. " +
                "A change of the wire schema raises BackupFormat.protobuf_schema_version and " +
                "registers the fingerprint of the new schema."
        }

        val twins = registry.filterValues { it == fingerprint }.keys - version
        if (twins.isNotEmpty()) {
            return "the Protobuf schema of the version $version has the fingerprint of the " +
                "version(s) ${twins.sorted()}: a version that does not change the wire schema is " +
                "a version that says the wire schema changed."
        }
        return null
    }

    /** The numbers a reservation names, with the ranges expanded. */
    fun reservedNumbers(declaration: String): Set<Int> {
        val numbers = mutableSetOf<Int>()
        declaration
            .removeSuffix(";")
            .split(",")
            .map { it.trim() }
            .forEach { part ->
                val range = Regex("""^(\d+)\s+to\s+(\d+)$""").find(part)
                if (range != null) {
                    numbers += (range.groupValues[1].toInt()..range.groupValues[2].toInt())
                } else {
                    part.toIntOrNull()?.let { numbers += it }
                }
            }
        return numbers
    }

    /** The parts of a reservation, as they are written: a number, or a range. */
    fun reservedParts(declaration: String): List<String> =
        declaration
            .removeSuffix(";")
            .split(",")
            .map { it.trim() }
            .map { part ->
                val range = Regex("""^(\d+)\s+to\s+(\d+|max)$""").find(part)
                if (range != null) "${range.groupValues[1]}..${range.groupValues[2]}" else part
            }

    /** How a field is carried: optional, repeated, or singular. */
    private fun cardinalityOf(field: ProtoField): String =
        when {
            field.optional -> "optional"
            field.repeated -> "repeated"
            else -> "singular"
        }

    /** The lines of a schema that the reading knows: the header of the file. */
    private val TOP_LEVEL = Regex("""^(syntax|package|import|option)\b.*;$""")

    /** A field of a message, as the schema writes it: `optional int64 accent_color = 16;`. */
    private val FIELD = Regex("""^(optional|repeated)?\s*([\w.]+)\s+(\w+)\s*=\s*(\d+);""")

    /** The digits of the hash. */
    private const val HEX = "0123456789abcdef"

    /** The version 2 envelope adds kind and cursor; all version 1 row fields retain their numbers. */
    private const val FINGERPRINT_OF_VERSION_2 = "ccb861511d53d255ef8cc32e5900014cc879586748295252fc3e1aa2735ac09d"

    /** The fingerprint registered before Backup moved into the shared workspace. */
    private const val FINGERPRINT_OF_VERSION_1 = "5efb564e1609437405caf7ebbd9081b4a6371c5c103947e77feceee004f8d327"
}

/** A message of the schema. */
private class ProtoMessage(val name: String) {
    val fields = mutableListOf<ProtoField>()
    val reserved = mutableSetOf<Int>()
    val reservedParts = mutableListOf<String>()
}

/** A field of a message. */
private class ProtoField(
    val name: String,
    val number: Int,
    val type: String,
    val optional: Boolean,
    val repeated: Boolean,
)
