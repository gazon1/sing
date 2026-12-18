package com.singularity.todo.core.backup

import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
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
                            fieldsOf(message, number).joinToString { it.name }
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
        val schema = schemaFile()

        assertTrue(
            schema.path.replace(File.separatorChar, '/').contains("/src/commonMain/proto/"),
            "the schema is at ${schema.path}, and it has to be in commonMain: the payload is " +
                "written in commonMain, so Android and JVM write the same bytes.",
        )
    }

    // ─── the schema ──────────────────────────────────────────────────────────────

    /** The schema file, read from the source tree of this module. */
    private fun schemaFile(): File {
        val commonMainRoot =
            System.getProperty("commonMain.root")
                ?: error("commonMain.root system property is not set — see the jvmTest task config")
        val file = File(commonMainRoot).resolve("../proto/backup.proto").canonicalFile
        if (!file.isFile) {
            fail("the Protobuf schema is not at ${file.path} — the schema moved and the guard " + "did not.")
        }
        return file
    }

    /** The messages of the schema, with their fields. */
    private fun messages(): List<Message> {
        val messages = mutableListOf<Message>()
        var current: Message? = null
        schemaFile().readLines().forEach { rawLine ->
            val line = rawLine.substringBefore("//").trim()
            if (line.isEmpty()) return@forEach
            val messageStart = Regex("""^message\s+(\w+)\s*\{""").find(line)
            if (messageStart != null) {
                val message = Message(messageStart.groupValues[1])
                current = message
                messages += message
                return@forEach
            }
            if (line == "}") {
                current = null
                return@forEach
            }
            val message = current ?: return@forEach
            val reserved = Regex("""^reserved\s+(.+);""").find(line)
            if (reserved != null) {
                message.reserved += reservedNumbers(reserved.groupValues[1])
                return@forEach
            }
            val field = Regex("""^(optional|repeated)?\s*([\w.]+)\s+(\w+)\s*=\s*(\d+);""").find(line)
            if (field != null) {
                message.fields +=
                    Field(
                        name = field.groupValues[3],
                        number = field.groupValues[4].toInt(),
                        optional = field.groupValues[1] == "optional",
                        repeated = field.groupValues[1] == "repeated",
                    )
            }
        }
        return messages
    }

    /** The numbers a reservation names, with the ranges expanded. */
    private fun reservedNumbers(declaration: String): Set<Int> {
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

    /** The fields of [message] that use [number]. */
    private fun fieldsOf(
        message: Message,
        number: Int,
    ): List<Field> = message.fields.filter { it.number == number }

    /** A message of the schema. */
    private class Message(val name: String) {
        val fields = mutableListOf<Field>()
        val reserved = mutableSetOf<Int>()
    }

    /** A field of a message. */
    private class Field(val name: String, val number: Int, val optional: Boolean, val repeated: Boolean)
}
