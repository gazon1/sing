package com.singularity.todo.core.backup

import com.singularity.todo.core.serialization.StableJson
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The reader hands back a payload this build understands.
 *
 * ## What is at stake
 *
 * An archive is written by the build that was on the device that day, and the
 * build that reads it is a later one. Between the two the rows may have
 * changed shape — a list was added, a value was renamed — and the archive
 * carries the shape it was written in. So the reader is not only a decoder:
 * it is the place where an old payload is walked up to this build's shape,
 * and every payload goes through the same walk, whatever it was written in.
 *
 * A payload that skips the walk is a payload whose rows are read as they are:
 * the fields the old build did not have come back as the defaults of the
 * DTOs, not as the values the migration says they hold. The symptom is a
 * restore that succeeds and is wrong.
 *
 * ## What these tests hold
 *
 * - a Protobuf delta of an older shape is migrated, and comes out the same as
 *   the JSON payload of the same rows;
 * - a payload of this build's own shape is left alone;
 * - a payload of a shape this build does not know is refused, and so is one
 *   that is not a delta, one without a cursor, and one whose wire version is
 *   not the version its manifest names;
 * - the legacy JSON delta still migrates.
 */
@Tag("fast")
class BackupPayloadReaderTest {
    /** The shape of the rows an older build wrote. */
    private val olderShape = BackupFormat.json_schema_version - 1

    /**
     * A Protobuf delta of an older shape is migrated.
     *
     * The delta was written by a build whose rows had another shape, and the
     * reader walks it up to this build's shape before anything is applied.
     * The result is the payload the migration chain produces — the same one
     * the JSON payload of the same rows produces, because the chain is one
     * chain and it works on the rows, not on the bytes they arrived in.
     */
    @Test
    fun `a Protobuf delta of an older shape is migrated`() {
        val old = payloadOfShape(olderShape)

        val migrated =
            BackupPayloadReader.decodeDelta(
                protobufManifest(shape = olderShape),
                BackupPayloadProtobuf.encodeDelta(
                    BackupDelta(schemaVersion = olderShape, cursor = 42L, payload = old),
                ),
            )

        assertEquals(
            BackupFormat.json_schema_version,
            migrated.schemaVersion,
            "the delta was not migrated to the shape this build reads",
        )
        assertEquals(listOf("task-1"), migrated.tasks.map { it.id }, "the rows did not travel")
        assertEquals(
            emptyList(),
            migrated.chatConversations,
            "the v8 to v9 step writes an empty transcript, and it has to be written",
        )
        assertEquals(emptyList(), migrated.chatMessages, "the transcript is empty in both of its lists")
        assertEquals(
            decodeMigratedPayload(jsonBytesOf(old), olderShape),
            migrated,
            "the same rows in JSON and in Protobuf come out of the chain the same",
        )
    }

    /**
     * A delta of this build's own shape is left alone.
     *
     * The chain does not run over a payload that is already the shape this
     * build reads: a payload that has been migrated is not migrated again.
     */
    @Test
    fun `a Protobuf delta of this build's shape is left alone`() {
        val current = payloadOfShape(BackupFormat.json_schema_version)

        val decoded =
            BackupPayloadReader.decodeDelta(
                protobufManifest(),
                BackupPayloadProtobuf.encodeDelta(
                    BackupDelta(
                        schemaVersion = BackupFormat.json_schema_version,
                        cursor = 42L,
                        payload = current,
                    ),
                ),
            )

        assertEquals(current, decoded, "a payload of this build's shape must not be touched")
    }

    /**
     * A delta of a shape this build does not know is refused.
     *
     * A payload from the future says rows this build cannot name, and there
     * is no chain that walks a shape nobody wrote a step for. It is refused
     * by the version it names, and it never reaches the restore.
     */
    @Test
    fun `a Protobuf delta of a shape this build does not know is refused`() {
        val future = BackupFormat.json_schema_version + 1

        val failure =
            assertFailsWith<BackupPayloadError.UnsupportedSchemaVersion> {
                BackupPayloadReader.decodeDelta(
                    protobufManifest(),
                    BackupPayloadProtobuf.encodeDelta(
                        BackupDelta(schemaVersion = future, cursor = 42L, payload = payloadOfShape(future)),
                    ),
                )
            }

        assertEquals(future, failure.version)
        assertEquals(BackupFormat.json_schema_version, failure.supported)
    }

    /**
     * A Protobuf frame that is not a delta is refused.
     *
     * The chain is applied to changes, and a frame that says it is a full
     * snapshot is not a change: applying it would write the whole account a
     * second time, over the rows the chain has already merged.
     */
    @Test
    fun `a Protobuf frame that is not a delta is refused`() {
        assertFailsWith<BackupPayloadError.MalformedPayload> {
            BackupPayloadReader.decodeDelta(
                protobufManifest(),
                BackupPayloadProtobuf.encode(payloadOfShape(BackupFormat.json_schema_version)),
            )
        }
    }

    /**
     * A Protobuf delta without a cursor is refused.
     *
     * The cursor says where the change stands in the chain, and a change
     * without one cannot be put in its place: the chain is applied in order,
     * and a change that does not say where it goes is not a change this build
     * can apply.
     */
    @Test
    fun `a Protobuf delta without a cursor is refused`() {
        val bytes =
            BackupPayloadProto.ADAPTER.encode(
                BackupPayloadProto(
                    schema_version = BackupFormat.json_schema_version,
                    payload_schema_version = BackupFormat.protobuf_schema_version,
                    payload_kind = "delta",
                ),
            )

        assertFailsWith<BackupPayloadError.MalformedPayload> {
            BackupPayloadReader.decodeDelta(protobufManifest(), bytes)
        }
    }

    /**
     * A Protobuf delta whose wire version is not the one its manifest names is refused.
     *
     * The manifest is what routes the reader, and it names the version of the
     * wire format the frames are in. A frame of another version is read by
     * another reader, and reading it by this one would read rows as if they
     * meant what this build knows.
     */
    @Test
    fun `a Protobuf delta whose wire version is not the manifest's is refused`() {
        val bytes =
            BackupPayloadProto.ADAPTER.encode(
                BackupPayloadProto(
                    schema_version = BackupFormat.json_schema_version,
                    payload_schema_version = BackupFormat.LEGACY_PROTOBUF_SCHEMA_VERSION,
                    payload_kind = "delta",
                    delta_cursor = 42L,
                ),
            )

        assertFailsWith<BackupPayloadError.MalformedPayload> {
            BackupPayloadReader.decodeDelta(protobufManifest(), bytes)
        }
    }

    /**
     * A legacy JSON delta of an older shape still migrates.
     *
     * The chain is one chain: a payload that was written as JSON is walked up
     * to this build's shape the same way a payload that was written as
     * Protobuf is.
     */
    @Test
    fun `a legacy JSON delta of an older shape still migrates`() {
        val old = payloadOfShape(olderShape)

        val migrated =
            BackupPayloadReader.decodeDelta(
                jsonManifest(shape = olderShape),
                StableJson
                    .encodeToString(
                        BackupDelta.serializer(),
                        BackupDelta(schemaVersion = olderShape, cursor = 42L, payload = old),
                    ).encodeToByteArray(),
            )

        assertEquals(BackupFormat.json_schema_version, migrated.schemaVersion)
        assertEquals(listOf("task-1"), migrated.tasks.map { it.id })
        assertEquals(emptyList(), migrated.chatConversations)
        assertEquals(emptyList(), migrated.chatMessages)
    }

    /**
     * The rows of a migrated delta keep what they say.
     *
     * A migration changes the shape of the payload, not the rows in it: a row
     * that had a value keeps it, a row that had none keeps having none, and a
     * list that was empty stays empty. A step that filled a list that the
     * archive said was empty would put rows in the account that the archive
     * never carried.
     */
    @Test
    fun `the rows of a migrated delta keep what they say`() {
        val old =
            BackupPayload(
                schemaVersion = olderShape,
                tasks =
                    listOf(
                        TaskDto(
                            id = "task-1",
                            title = "A task",
                            createdAt = 1L,
                            updatedAt = 1L,
                        ),
                    ),
            )

        val migrated =
            BackupPayloadReader.decodeDelta(
                protobufManifest(shape = olderShape),
                BackupPayloadProtobuf.encodeDelta(
                    BackupDelta(schemaVersion = olderShape, cursor = 42L, payload = old),
                ),
            )

        assertEquals(1, migrated.tasks.size)
        assertEquals("A task", migrated.tasks.single().title)
        assertNull(migrated.tasks.single().description, "a row that had no value still has none")
        assertTrue(migrated.notes.isEmpty(), "a list that was empty stays empty")
        assertTrue(migrated.projects.isEmpty(), "a list that was empty stays empty")
    }

    /** A payload of [shape], with one task in it. */
    private fun payloadOfShape(shape: Int): BackupPayload =
        BackupPayload(
            schemaVersion = shape,
            tasks =
                listOf(
                    TaskDto(
                        id = "task-1",
                        title = "A task",
                        createdAt = 1L,
                        updatedAt = 1L,
                    ),
                ),
        )

    /** The manifest of a Protobuf archive, as the base of a chain says it. */
    private fun protobufManifest(shape: Int = BackupFormat.json_schema_version): BackupManifest =
        manifest(
            encoding = BackupPayloadEncoding.PROTOBUF,
            payloadSchemaVersion = BackupFormat.protobuf_schema_version,
            shape = shape,
        )

    /** The manifest of a legacy JSON archive. */
    private fun jsonManifest(shape: Int = BackupFormat.json_schema_version): BackupManifest =
        manifest(
            encoding = BackupPayloadEncoding.JSON,
            payloadSchemaVersion = 0,
            shape = shape,
        )

    /** The manifest of an archive, written by hand. */
    private fun manifest(
        encoding: BackupPayloadEncoding,
        payloadSchemaVersion: Int,
        shape: Int,
    ): BackupManifest =
        BackupManifest(
            formatVersion = BackupFormat.FORMAT_VERSION,
            appName = BackupFormat.APP_NAME,
            appVersion = "test",
            createdAtEpochMillis = 1L,
            userIdHash = "hash",
            schemaVersion = shape,
            entityCounts = EntityCounts(tasks = 1),
            payloadChecksum = "",
            payloadEncoding = encoding,
            payloadSchemaVersion = payloadSchemaVersion,
        )

    /** The payload as the bytes of a JSON archive. */
    private fun jsonBytesOf(payload: BackupPayload): ByteArray =
        StableJson
            .encodeToString(BackupPayload.serializer(), payload)
            .encodeToByteArray()
}
