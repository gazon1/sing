package com.singularity.todo.core.backup

import kotlinx.datetime.LocalTime
import org.junit.jupiter.api.Tag
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Protobuf payload, and the rows it carries.
 *
 * ## What this is about
 *
 * The Protobuf payload is a mirror of [BackupPayload]: every row type, every
 * field, the same meaning. A mirror that leaves a field out is a backup that
 * loses that field — quietly, and only for the people whose rows happen to
 * carry it.
 *
 * So the round trip is checked over every kind with every field of every row
 * set to a value that is not its default: a field that does not come back is
 * reported **by name**. The values are set by reflection rather than by hand,
 * so a field added to a row type is set without anybody remembering to add it
 * — and a field the mirror forgot is caught the day it is added.
 *
 * ## The refusals
 *
 * The reader refuses what it cannot read: a payload of a version this build
 * does not know, a row without its identity, a kind nobody knows. A refusal
 * is a whole archive, before a single row of it is written.
 */
@Tag("fast")
class BackupPayloadProtobufTest {
    /**
     * Every field of every row comes back.
     */
    @Test
    fun everyFieldOfEveryRowSurvivesTheRoundTrip() {
        val payload = populatedPayload()

        val restored = BackupPayloadProtobuf.decode(BackupPayloadProtobuf.encode(payload))

        assertEquals(
            payload.schemaVersion,
            restored.schemaVersion,
            "the payload lost the shape of its rows on the way out or on the way back",
        )
        val problems = differences(payload, restored)
        assertTrue(
            problems.isEmpty(),
            problems.joinToString("\n"),
        )
    }

    /**
     * The rows of every kind are there — the round trip says the fields come
     * back, and this says the rows themselves are not lost on the way.
     */
    @Test
    fun everyKindOfRowIsCarried() {
        val payload = populatedPayload()

        val restored = BackupPayloadProtobuf.decode(BackupPayloadProtobuf.encode(payload))

        assertEquals(payload.tasks.size, restored.tasks.size, "the tasks were lost")
        assertEquals(payload.notes.size, restored.notes.size, "the notes were lost")
        assertEquals(payload.projects.size, restored.projects.size, "the projects were lost")
        assertEquals(payload.tags.size, restored.tags.size, "the tags were lost")
        assertEquals(payload.attachments.size, restored.attachments.size, "the attachments were lost")
        assertEquals(
            payload.attachmentAnnotations.size,
            restored.attachmentAnnotations.size,
            "the annotations were lost",
        )
        assertEquals(payload.taskTags.size, restored.taskTags.size, "the tag links were lost")
        assertEquals(
            payload.taskDependencies.size,
            restored.taskDependencies.size,
            "the dependency edges were lost",
        )
        assertEquals(payload.agendaViews.size, restored.agendaViews.size, "the agenda views were lost")
        assertEquals(payload.taskReminders.size, restored.taskReminders.size, "the task reminders were lost")
        assertEquals(
            payload.projectReminders.size,
            restored.projectReminders.size,
            "the project reminders were lost",
        )
        assertEquals(payload.checklistItems.size, restored.checklistItems.size, "the checklist items were lost")
        assertEquals(payload.tagGroups.size, restored.tagGroups.size, "the tag groups were lost")
        assertEquals(
            payload.projectTagGroups.size,
            restored.projectTagGroups.size,
            "the inherited tag groups were lost",
        )
        assertEquals(payload.savedSearches.size, restored.savedSearches.size, "the saved searches were lost")
        assertEquals(payload.timeEntries.size, restored.timeEntries.size, "the time entries were lost")
        assertEquals(payload.profiles.size, restored.profiles.size, "the profiles were lost")
        assertEquals(
            payload.chatConversations.size,
            restored.chatConversations.size,
            "the conversations were lost",
        )
        assertEquals(payload.chatMessages.size, restored.chatMessages.size, "the messages were lost")
        assertEquals(payload.removals, restored.removals, "the removals were lost")
    }

    /**
     * The removals travel as the keys of the rows that are gone.
     */
    @Test
    fun theRemovalsTravelAsKeys() {
        val payload =
            populatedPayload().copy(
                removals =
                    mapOf(
                        BackupEntityKind.TASKS to listOf("gone-task"),
                        BackupEntityKind.CHAT_MESSAGES to listOf("gone-message"),
                    ),
            )

        val restored = BackupPayloadProtobuf.decode(BackupPayloadProtobuf.encode(payload))

        assertEquals(payload.removals, restored.removals)
    }

    /**
     * A payload that is cut short is refused.
     *
     * The archive is checked against its checksum before it is read, so a
     * truncated payload is a payload that does not pass the checksum — but the
     * reader refuses it on its own too, because the reader is what a payload
     * is read by.
     */
    @Test
    fun aTruncatedPayloadIsRefused() {
        val bytes = BackupPayloadProtobuf.encode(populatedPayload())

        val truncated = bytes.copyOf(bytes.size - 1)

        assertFailsWith<Exception> {
            BackupPayloadProtobuf.decode(truncated)
        }
    }

    /**
     * A payload of a version this build does not read is refused.
     *
     * The rows it holds may mean something this build does not know, and
     * reading them as if they meant what this build knows would restore a lie.
     */
    @Test
    fun aPayloadOfAFutureVersionIsRefused() {
        val bytes =
            BackupPayloadProto.ADAPTER.encode(
                BackupPayloadProto(
                    schema_version = BackupFormat.json_schema_version,
                    payload_schema_version = BackupFormat.protobuf_schema_version + 1,
                ),
            )

        val failure =
            assertFailsWith<BackupPayloadError.UnsupportedPayloadSchemaVersion> {
                BackupPayloadProtobuf.decode(bytes)
            }

        assertEquals(BackupFormat.protobuf_schema_version + 1, failure.version)
    }

    /**
     * A removal of a kind this build does not know is refused.
     */
    @Test
    fun aRemovalOfAnUnknownKindIsRefused() {
        val bytes =
            BackupPayloadProto.ADAPTER.encode(
                BackupPayloadProto(
                    schema_version = BackupFormat.json_schema_version,
                    payload_schema_version = BackupFormat.protobuf_schema_version,
                    payload_kind = "full",
                    removals = listOf(RemovalProto(kind = "SPACESHIPS", ids = listOf("gone"))),
                ),
            )

        assertFailsWith<BackupPayloadError.MalformedPayload> {
            BackupPayloadProtobuf.decode(bytes)
        }
    }

    /**
     * A row without its identity is refused.
     *
     * The JSON payload fails to decode when such a row is missing, and the
     * Protobuf payload refuses it the same way: half a row is not a row.
     */
    @Test
    fun aRowWithoutItsIdentityIsRefused() {
        val bytes =
            BackupPayloadProto.ADAPTER.encode(
                BackupPayloadProto(
                    schema_version = BackupFormat.json_schema_version,
                    payload_schema_version = BackupFormat.protobuf_schema_version,
                    payload_kind = "full",
                    tasks = listOf(TaskProto(id = "task-1")),
                ),
            )

        assertFailsWith<BackupPayloadError.MalformedPayload> {
            BackupPayloadProtobuf.decode(bytes)
        }
    }

    /**
     * A value that is not there and a value that is the default are two
     * different things.
     *
     * The color of a note is either absent or it is a number, and zero is a
     * number. A format that cannot tell the two apart loses one of them on
     * the way, and the row that comes back is not the row that went in — so
     * the bytes have to be different, and both have to come back as they went.
     */
    @Test
    fun aValueThatIsNotThereAndAValueThatIsTheDefaultAreTwoDifferentThings() {
        val without = BackupPayloadProtobuf.encode(payloadWithANote(color = null))
        val withTheDefault = BackupPayloadProtobuf.encode(payloadWithANote(color = 0))

        assertTrue(
            !without.contentEquals(withTheDefault),
            "a row that does not carry the color and a row that carries zero are not the same bytes",
        )
        assertNull(
            BackupPayloadProtobuf
                .decode(without)
                .notes
                .single()
                .color,
            "a row that did not carry the color comes back without it",
        )
        assertEquals(
            0,
            BackupPayloadProtobuf
                .decode(withTheDefault)
                .notes
                .single()
                .color,
            "a row that carried zero comes back carrying zero",
        )
    }

    /**
     * A field this build does not know is refused, and not dropped.
     *
     * The wire library would drop such a field and read the rest of the
     * payload as if it had never been there: the rows would come back, and the
     * field that was in the archive would not be in them — and the next export
     * would not carry it either. Nobody would be told, so the payload is
     * refused while its bytes are read.
     */
    @Test
    fun aFieldThisBuildDoesNotKnowIsRefused() {
        val bytes = BackupPayloadProtobuf.encode(payloadWithANote(color = null))

        val withAnUnknownField = bytes + unknownField(number = 999, value = 1)

        val failure =
            assertFailsWith<BackupPayloadError.UnknownProtobufField> {
                BackupPayloadProtobuf.decode(withAnUnknownField)
            }

        assertEquals(999, failure.fieldNumber)
    }

    /**
     * The version of the payload's schema does not make an unknown field
     * readable.
     *
     * The version says which schema the payload is written in, and an archive
     * may carry a field that is not in that schema at all: the version is not
     * a promise about the bytes, it is a number in the bytes. So a payload
     * that says the current version and carries a field this build does not
     * know is refused all the same.
     */
    @Test
    fun aFieldThisBuildDoesNotKnowIsRefusedEvenWhenThePayloadSaysTheCurrentVersion() {
        val bytes =
            BackupPayloadProto.ADAPTER.encode(
                BackupPayloadProto(
                    schema_version = BackupFormat.json_schema_version,
                    payload_schema_version = BackupFormat.protobuf_schema_version,
                    payload_kind = "full",
                    unknownFields = unknownFieldBytes(number = 999, value = 1),
                ),
            )

        assertFailsWith<BackupPayloadError.UnknownProtobufField> {
            BackupPayloadProtobuf.decode(bytes)
        }
    }

    /**
     * A field this build does not know is refused inside a row too.
     *
     * The rows are read by the reader that reads the payload, so there is no
     * path around the check: a row that carries a field this build does not
     * know is a row this build cannot read, and the payload that carries it is
     * refused before a row of it is written.
     */
    @Test
    fun aFieldThisBuildDoesNotKnowInsideARowIsRefused() {
        val bytes = payloadBytesWithAnUnknownFieldInARow()

        val failure =
            assertFailsWith<BackupPayloadError.UnknownProtobufField> {
                BackupPayloadProtobuf.decode(bytes)
            }

        assertEquals(999, failure.fieldNumber)
    }

    /**
     * A field this build does not know is refused in the second row of a kind
     * as well as in the first.
     *
     * The rows of a kind travel one after another, and the reader reads them
     * one after another: a field this build does not know is refused wherever
     * in the payload it sits, and not only where the first row is.
     */
    @Test
    fun aFieldThisBuildDoesNotKnowInTheSecondRowOfAKindIsRefused() {
        val bytes =
            BackupPayloadProto.ADAPTER.encode(
                BackupPayloadProto(
                    schema_version = BackupFormat.json_schema_version,
                    payload_schema_version = BackupFormat.protobuf_schema_version,
                    payload_kind = "full",
                    notes =
                        listOf(
                            NoteProto(id = "note-1"),
                            NoteProto(
                                id = "note-2",
                                unknownFields = unknownFieldBytes(number = 999, value = 1),
                            ),
                        ),
                ),
            )

        val failure =
            assertFailsWith<BackupPayloadError.UnknownProtobufField> {
                BackupPayloadProtobuf.decode(bytes)
            }

        assertEquals(999, failure.fieldNumber)
    }

    /**
     * A field this build does not know is refused in the removals too.
     *
     * The removals are rows of their own, and they travel under the payload
     * like the rows do. A removal that carries a field this build does not
     * know is a removal this build cannot read.
     */
    @Test
    fun aFieldThisBuildDoesNotKnowInARemovalIsRefused() {
        val bytes =
            BackupPayloadProto.ADAPTER.encode(
                BackupPayloadProto(
                    schema_version = BackupFormat.json_schema_version,
                    payload_schema_version = BackupFormat.protobuf_schema_version,
                    payload_kind = "full",
                    removals =
                        listOf(
                            RemovalProto(
                                kind = "task",
                                ids = listOf("task-1"),
                                unknownFields = unknownFieldBytes(number = 999, value = 1),
                            ),
                        ),
                ),
            )

        assertFailsWith<BackupPayloadError.UnknownProtobufField> {
            BackupPayloadProtobuf.decode(bytes)
        }
    }
}

/** A payload of one note, whose color is what the caller says it is. */
private fun payloadWithANote(color: Int?): BackupPayload =
    BackupPayload(
        schemaVersion = BackupFormat.json_schema_version,
        notes =
            listOf(
                NoteDto(
                    id = "note-1",
                    color = color,
                    createdAt = 1,
                    updatedAt = 1,
                ),
            ),
    )

/**
 * The bytes of a field this build does not know: field [number], as a varint.
 *
 * The tag is the field number shifted left by three bits (the wire type
 * follows it) and the value is one, so the field is a varint of one.
 */
private fun unknownField(
    number: Int,
    value: Long,
): ByteArray {
    val tag = number.toLong() shl 3
    val bytes = mutableListOf<Byte>()
    var rest = tag
    while (rest and 0x7FL != 0L) {
        bytes += ((rest and 0x7FL).toInt() or 0x80).toByte()
        rest = rest shr 7
    }
    bytes += rest.toInt().toByte()
    bytes += value.toInt().toByte()
    return bytes.toByteArray()
}

/**
 * The bytes of a field this build does not know, as the wire library keeps
 * them: the tag of the field and its value, and nothing else.
 */
private fun unknownFieldBytes(
    number: Int,
    value: Long,
): okio.ByteString = okio.Buffer().write(unknownField(number, value)).readByteString()

/**
 * A payload of one note, whose note carries a field this build does not know.
 */
private fun payloadBytesWithAnUnknownFieldInARow(): ByteArray =
    BackupPayloadProto.ADAPTER.encode(
        BackupPayloadProto(
            schema_version = BackupFormat.json_schema_version,
            payload_schema_version = BackupFormat.protobuf_schema_version,
            payload_kind = "full",
            notes =
                listOf(
                    NoteProto(
                        id = "note-1",
                        unknownFields = unknownFieldBytes(number = 999, value = 1),
                    ),
                ),
        ),
    )

// ─── The payload with every field of every row set ────────────────────────────

/**
 * The payload of every kind, with every field of every row set to a value
 * that is not its default.
 *
 * The values are set by reflection, so a field that is added to a row type is
 * set without anybody remembering to add it here — which is the whole point:
 * a field the mirror forgot has to be caught the day it is added, and not the
 * day somebody remembers this fixture.
 */
private fun populatedPayload(): BackupPayload {
    val base = payloadWithOneRowOfEveryKind()
    return base.copy(
        tasks = base.tasks.map { populated(it) },
        notes = base.notes.map { populated(it) },
        projects = base.projects.map { populated(it) },
        tags = base.tags.map { populated(it) },
        attachments = base.attachments.map { populated(it) },
        attachmentAnnotations = base.attachmentAnnotations.map { populated(it) },
        taskTags = base.taskTags.map { populated(it) },
        taskDependencies = base.taskDependencies.map { populated(it) },
        agendaViews = base.agendaViews.map { populated(it) },
        taskReminders = base.taskReminders.map { populated(it) },
        projectReminders = base.projectReminders.map { populated(it) },
        checklistItems = base.checklistItems.map { populated(it) },
        tagGroups = base.tagGroups.map { populated(it) },
        projectTagGroups = base.projectTagGroups.map { populated(it) },
        savedSearches = base.savedSearches.map { populated(it) },
        timeEntries = base.timeEntries.map { populated(it) },
        profiles = base.profiles.map { populated(it) },
        chatConversations = base.chatConversations.map { populated(it) },
        chatMessages = base.chatMessages.map { populated(it) },
        removals = mapOf(BackupEntityKind.TASKS to listOf("gone-task")),
    )
}

/** The row, with every field of it set to a value that is not its default. */
private fun <T : Any> populated(row: T): T {
    row.javaClass.declaredFields
        .filter { !it.isSynthetic && !Modifier.isStatic(it.modifiers) }
        .forEach { field ->
            field.isAccessible = true
            field.set(row, sampleValue(field))
        }
    return row
}

/** A value of the field's type that is not its default. */
private fun sampleValue(field: Field): Any =
    when {
        field.type == String::class.java -> "s-" + field.name

        // A field of a value type is a primitive when it cannot be null and a
        // box when it can: both are the same value to the row.
        field.type == Int::class.java || field.type == Int::class.javaObjectType -> 7

        field.type == Long::class.java || field.type == Long::class.javaObjectType -> 7L

        field.type == Boolean::class.java || field.type == Boolean::class.javaObjectType -> true

        field.type == List::class.java -> listOf("s-" + field.name)

        field.type == LocalTime::class.java -> LocalTime(1, 2, 3)

        else -> error("the test does not know a value of type " + field.type)
    }

// ─── The comparison ────────────────────────────────────────────────────────────

/**
 * The fields that did not come back, by name.
 *
 * The fields are the row's own, read by reflection, so a field added to a row
 * type is compared without anybody having to remember to add it to a list of
 * assertions.
 */
private fun differences(
    original: BackupPayload,
    restored: BackupPayload,
): List<String> =
    rows(original, restored).flatMap { (label, before, after) ->
        before.javaClass.declaredFields
            .filter { !it.isSynthetic && !Modifier.isStatic(it.modifiers) }
            .filter { field ->
                field.isAccessible = true
                field.get(before) != field.get(after)
            }.map { field ->
                "the $label lost the field '" + field.name + "' on the way out or on the way back"
            }
    }

/** Every row of the payload, with the row that came back beside it. */
private fun rows(
    original: BackupPayload,
    restored: BackupPayload,
): List<Triple<String, Any, Any>> {
    val pairs = mutableListOf<Triple<String, Any, Any>>()

    fun <T : Any> add(
        label: String,
        before: List<T>,
        after: List<T>,
    ) {
        before.forEachIndexed { index, row ->
            pairs += Triple(label, row, after[index])
        }
    }
    add("task", original.tasks, restored.tasks)
    add("note", original.notes, restored.notes)
    add("project", original.projects, restored.projects)
    add("tag", original.tags, restored.tags)
    add("attachment", original.attachments, restored.attachments)
    add("annotation", original.attachmentAnnotations, restored.attachmentAnnotations)
    add("tag link", original.taskTags, restored.taskTags)
    add("dependency edge", original.taskDependencies, restored.taskDependencies)
    add("agenda view", original.agendaViews, restored.agendaViews)
    add("task reminder", original.taskReminders, restored.taskReminders)
    add("project reminder", original.projectReminders, restored.projectReminders)
    add("checklist item", original.checklistItems, restored.checklistItems)
    add("tag group", original.tagGroups, restored.tagGroups)
    add("inherited tag group", original.projectTagGroups, restored.projectTagGroups)
    add("saved search", original.savedSearches, restored.savedSearches)
    add("time entry", original.timeEntries, restored.timeEntries)
    add("profile", original.profiles, restored.profiles)
    add("conversation", original.chatConversations, restored.chatConversations)
    add("message", original.chatMessages, restored.chatMessages)
    return pairs
}
