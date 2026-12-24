package com.singularity.todo.core.backup

import org.junit.jupiter.api.Tag
import java.io.File
import java.lang.reflect.Modifier
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The schema and the rows say the same fields.
 *
 * ## What is at stake
 *
 * The Protobuf schema is the mirror of the payload: a field of a row type is
 * a field of the schema, and a field of the schema is a field of a row type.
 * One without the other is a mirror that is not a mirror.
 *
 * A field of a row type with no place in the schema is a field that is lost on
 * the way out of the device — the row carries it, the archive does not, and the
 * person who restores the archive gets a row that is missing something. A
 * field of the schema with no place in a row type is a field that is read and
 * dropped: the archive carries it, the row does not, and the value is lost on
 * the way in.
 *
 * Both directions are checked here, because the round trip cannot see either:
 * a field that is missing on both sides is a field nobody ever had.
 *
 * ## Where the names come from
 *
 * The schema is read as a file — the file that holds the field numbers — and
 * the row types are read by reflection, so a field added to a row type is
 * checked without anybody remembering to add it to a list.
 */
@Tag("fast")
class BackupProtoDtoParityTest {
    /**
     * Every field of every row type has a place in the schema.
     */
    @Test
    fun `every field of a row type has a place in the schema`() {
        val problems =
            pairs().flatMap { pair ->
                val schema =
                    schemaMessages()[pair.message]
                        ?: return@flatMap listOf("the schema has no message ${pair.message}")
                fieldsWithoutPlace(pair.dto, schema).map { field ->
                    "the row type ${pair.dto.simpleName} has the field '$field', and the message " +
                        "${pair.message} has no place for it"
                }
            }

        assertTrue(
            problems.isEmpty(),
            problems.joinToString("\n") +
                "\n\nA field of a row type with no place in the schema is a field the archive does " +
                "not carry: the row has it and the restored row does not, and nobody is told.",
        )
    }

    /**
     * Every field of the schema has a place in a row type.
     */
    @Test
    fun `every field of the schema has a place in a row type`() {
        val problems =
            pairs().flatMap { pair ->
                val schema =
                    schemaMessages()[pair.message]
                        ?: return@flatMap listOf("the schema has no message ${pair.message}")
                val fields = fieldsOf(pair.dto).map { it.toSnakeCase() }.toSet()
                schema.fields
                    .filterNot { it.name in fields }
                    .filterNot { it.name in pair.schemaOnly }
                    .map { field ->
                        "the message ${pair.message} has the field '${field.name}', and the row type " +
                            "${pair.dto.simpleName} has no place for it"
                    }
            }

        assertTrue(
            problems.isEmpty(),
            problems.joinToString("\n") +
                "\n\nA field of the schema with no place in a row type is a field that is read and " +
                "dropped: the archive carries it and the restored row does not.",
        )
    }

    /**
     * A list travels as a repeated field, and a value as an optional one.
     *
     * The presence of a field is what tells "the row does not carry this" from
     * "the row carries the default", so a scalar of the schema has to be
     * optional — and a list of the row type has to be a repeated field of the
     * schema, or the list cannot be told from a scalar.
     */
    @Test
    fun `a list travels as a repeated field and a value as an optional one`() {
        val problems =
            pairs().flatMap { pair ->
                val schema =
                    schemaMessages()[pair.message]
                        ?: return@flatMap listOf("the schema has no message ${pair.message}")
                fieldsOf(pair.dto).flatMap { field ->
                    val name = field.toSnakeCase()
                    val protoField =
                        schema.fields.firstOrNull { it.name == name }
                            ?: return@flatMap emptyList()
                    when {
                        name in pair.notAList -> {
                            emptyList()
                        }

                        field.isList() && !protoField.repeated -> {
                            listOf(
                                "the field '$name' of ${pair.dto.simpleName} is a list, and the field " +
                                    "'$name' of ${pair.message} is not repeated",
                            )
                        }

                        !field.isList() && protoField.repeated -> {
                            listOf(
                                "the field '$name' of ${pair.dto.simpleName} is a value, and the field " +
                                    "'$name' of ${pair.message} is repeated",
                            )
                        }

                        else -> {
                            emptyList()
                        }
                    }
                }
            }

        assertTrue(
            problems.isEmpty(),
            problems.joinToString("\n") +
                "\n\nA list that travels as a scalar loses its length, and a scalar that travels as a " +
                "list cannot say that the row does not carry it.",
        )
    }

    /**
     * The scan finds a field that has no place.
     *
     * A gate that cannot report what it found is a gate nobody trusts: the test
     * above could be green over a scan that reads nothing.
     */
    @Test
    fun `the scan finds a field that has no place in the schema`() {
        val taskSchema =
            assertNotNull(
                schemaMessages()["TaskProto"],
                "the schema has no message TaskProto — the schema moved and the scan did not",
            )

        // A schema that has lost a field the row type still carries: the scan
        // has to see the hole, or the test above is green over a scan that
        // reads nothing.
        val withoutTitle =
            Message(taskSchema.name).apply {
                fields += taskSchema.fields.filterNot { it.name == "title" }
            }
        val found = fieldsWithoutPlace(TaskDto::class, withoutTitle)
        assertTrue(
            "title" in found,
            "the scan did not find the field the schema does not carry — the scan is not " +
                "comparing what it says it compares",
        )
    }

    // ─── the pairs ─────────────────────────────────────────────────────────────────

    /** A row type and the message of the schema that mirrors it. */
    private class Pair(
        val dto: KClass<*>,
        val message: String,
        /** Fields of the schema that have no row type behind them, and why. */
        val schemaOnly: Set<String> = emptySet(),
        /** Fields of the row type that are not lists although the schema repeats them. */
        val notAList: Set<String> = emptySet(),
    )

    /** Every row type and the message that mirrors it. */
    private fun pairs(): List<Pair> =
        listOf(
            Pair(
                dto = BackupPayload::class,
                message = "BackupPayloadProto",
                // The version of the wire format is a fact about the archive, not
                // a field of the payload: it is the number the reader is routed
                // by, and it is not a row.
                schemaOnly = setOf("payload_schema_version", "payload_kind", "delta_cursor"),
                // The removals are a map of kind to ids, and the schema carries
                // them as a list of keys.
                notAList = setOf("removals"),
            ),
            Pair(TaskDto::class, "TaskProto"),
            Pair(NoteDto::class, "NoteProto"),
            Pair(ProjectDto::class, "ProjectProto"),
            Pair(TagDto::class, "TagProto"),
            Pair(TagGroupDto::class, "TagGroupProto"),
            Pair(AttachmentDto::class, "AttachmentProto"),
            Pair(AttachmentAnnotationDto::class, "AttachmentAnnotationProto"),
            Pair(TaskTagDto::class, "TaskTagProto"),
            Pair(TaskDependencyDto::class, "TaskDependencyProto"),
            Pair(AgendaViewDto::class, "AgendaViewProto"),
            Pair(TaskReminderDto::class, "TaskReminderProto"),
            Pair(ProjectReminderDto::class, "ProjectReminderProto"),
            Pair(ChecklistItemDto::class, "ChecklistItemProto"),
            Pair(ProjectTagGroupDto::class, "ProjectTagGroupProto"),
            Pair(SavedSearchDto::class, "SavedSearchProto"),
            Pair(TimeEntryDto::class, "TimeEntryProto"),
            Pair(ProfileDto::class, "ProfileProto"),
            Pair(ChatConversationDto::class, "ChatConversationProto"),
            Pair(ChatMessageDto::class, "ChatMessageProto"),
        )

    /** The fields of the row type, read by reflection. */
    private fun fieldsOf(dto: KClass<*>): List<java.lang.reflect.Field> =
        dto.java.declaredFields
            .filter { !it.isSynthetic && !Modifier.isStatic(it.modifiers) }
            .onEach { it.isAccessible = true }

    /** The fields of the row type that the message of the schema does not carry. */
    private fun fieldsWithoutPlace(
        dto: KClass<*>,
        message: Message,
    ): List<String> =
        fieldsOf(dto)
            .map { it.toSnakeCase() }
            .filterNot { it in message.fields.map { field -> field.name } }

    /** Whether the field holds a list. */
    private fun java.lang.reflect.Field.isList(): Boolean = List::class.java.isAssignableFrom(type)

    /** The name of the field as the schema spells it. */
    private fun java.lang.reflect.Field.toSnakeCase(): String =
        name
            .replace(Regex("""([A-Z])"""), "_$1")
            .lowercase()
            .trimStart('_')

    // ─── the schema ─────────────────────────────────────────────────────────────────

    /** A message of the schema. */
    private class Message(val name: String) {
        val fields = mutableListOf<SchemaField>()
    }

    /** A field of a message. */
    private class SchemaField(val name: String, val repeated: Boolean)

    /** The messages of the schema, with their fields. */
    private fun schemaMessages(): Map<String, Message> {
        val messages = mutableMapOf<String, Message>()
        var current: Message? = null
        schemaFile().readLines().forEach { rawLine ->
            val line = rawLine.substringBefore("//").trim()
            if (line.isEmpty()) return@forEach
            val messageStart = Regex("""^message\s+(\w+)\s*\{""").find(line)
            if (messageStart != null) {
                val message = Message(messageStart.groupValues[1])
                current = message
                messages[message.name] = message
                return@forEach
            }
            if (line == "}") {
                current = null
                return@forEach
            }
            val message = current ?: return@forEach
            val field = Regex("""^(optional|repeated)?\s*([\w.]+)\s+(\w+)\s*=\s*(\d+);""").find(line)
            if (field != null) {
                message.fields +=
                    SchemaField(
                        name = field.groupValues[3],
                        repeated = field.groupValues[1] == "repeated",
                    )
            }
        }
        return messages
    }

    /** The schema file, read from the source tree of this module. */
    private fun schemaFile(): File {
        val repositoryRoot =
            System.getProperty("repo.root")
                ?: error("repo.root system property is not set — see the jvmTest task config")
        val file = File(repositoryRoot).resolve("proto/backup/v1/backup.proto").canonicalFile
        if (!file.isFile) {
            error("the Protobuf schema is not at ${file.path} — the schema moved and the scan did not.")
        }
        return file
    }
}
