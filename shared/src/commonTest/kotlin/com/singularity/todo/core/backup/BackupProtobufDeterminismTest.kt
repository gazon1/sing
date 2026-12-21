package com.singularity.todo.core.backup

import kotlinx.datetime.LocalTime
import okio.ByteString.Companion.decodeHex
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/** Both target test tasks encode the same logical fixture against the same binary golden. */
@Tag("fast")
class BackupProtobufDeterminismTest {
    private val payload =
        BackupPayload(
            schemaVersion = BackupFormat.json_schema_version,
            tasks =
                listOf(
                    TaskDto(
                        id = "t",
                        title = "é",
                        description = "",
                        priority = "high",
                        dueTime = LocalTime(1, 2, 3),
                        accentColor = 0L,
                        workflowState = "next_up",
                        outgoingLinks = listOf("z", "a"),
                        createdAt = 9_007_199_254_740_993L,
                        updatedAt = 1_700_000_000_000L,
                    ),
                ),
            notes =
                listOf(
                    NoteDto(id = "n", createdAt = -1, updatedAt = 0),
                    NoteDto(id = "n2", color = 0, createdAt = -1, updatedAt = 0),
                ),
        )

    @Test
    fun fullSnapshotBytesMatchAcrossTargets() {
        val bytes = BackupPayloadProtobuf.encode(payload)
        assertContentEquals(FULL_HEX.decodeHex().toByteArray(), bytes)
        assertContentEquals(bytes, BackupPayloadProtobuf.encode(payload))
        assertEquals(payload, BackupPayloadProtobuf.decode(bytes))
        val reordered = payload.copy(notes = payload.notes.reversed())
        assertFalse(bytes.contentEquals(BackupPayloadProtobuf.encode(reordered)))
        assertEquals(reordered, BackupPayloadProtobuf.decode(BackupPayloadProtobuf.encode(reordered)))
    }

    @Test
    fun deltaRemovalSetsHaveCanonicalBytes() {
        val removals =
            linkedMapOf(
                BackupEntityKind.TASKS to listOf("gone"),
                BackupEntityKind.NOTES to listOf("z", "a"),
            )
        val reordered =
            hashMapOf(
                BackupEntityKind.NOTES to listOf("a", "z"),
                BackupEntityKind.TASKS to listOf("gone"),
            )
        val delta = BackupDelta(payload.schemaVersion, 1_700_000_000_001L, payload.copy(removals = removals))
        val equivalent = delta.copy(payload = payload.copy(removals = reordered))
        val bytes = BackupPayloadProtobuf.encodeDelta(delta)
        assertContentEquals(DELTA_HEX.decodeHex().toByteArray(), bytes)
        assertContentEquals(bytes, BackupPayloadProtobuf.encodeDelta(delta))
        assertContentEquals(bytes, BackupPayloadProtobuf.encodeDelta(equivalent))
        assertEquals(equivalent, BackupPayloadProtobuf.decodeDelta(bytes))
        assertFailsWith<BackupPayloadError.MalformedPayload> { BackupPayloadProtobuf.decode(bytes) }
        assertFailsWith<BackupPayloadError.MalformedPayload> {
            BackupPayloadProtobuf.decodeDelta(BackupPayloadProtobuf.encode(payload))
        }
    }

    @Test
    fun suppressedTagsAreASetButLinksAreOrdered() {
        val task = payload.tasks.single()
        val first = payload.copy(tasks = listOf(task.copy(aiSuppressedTagIds = listOf("z", "a"))))
        val second = payload.copy(tasks = listOf(task.copy(aiSuppressedTagIds = listOf("a", "z", "a"))))
        assertContentEquals(BackupPayloadProtobuf.encode(first), BackupPayloadProtobuf.encode(second))
        val changedOrder = first.copy(tasks = listOf(first.tasks.single().copy(outgoingLinks = listOf("a", "z"))))
        assertFalse(BackupPayloadProtobuf.encode(first).contentEquals(BackupPayloadProtobuf.encode(changedOrder)))
    }

    private companion object {
        // Binary goldens derived from the version 2 schema with Buf, including explicit default
        // scalar presence, absent nullable values, non-ASCII text and signed 64-bit timestamps.
        const val FULL_HEX =
            "080910021a4e0a01741202c3a91a002a046869676832047461736b48005a" +
                "0830313a30323a3033800100980100a80100ca01076e6578745f7570d201" +
                "017ad2010161e0018180808080808010e80180d095ffbc3122250a016e12" +
                "0028003205706c61696e40005800600068008801ffffffffffffffffff01" +
                "90010022280a026e32120028003205706c61696e40005000580060006800" +
                "8801ffffffffffffffffff01900100ba010466756c6c"
        const val DELTA_HEX =
            "080910021a4e0a01741202c3a91a002a046869676832047461736b48005a" +
                "0830313a30323a3033800100980100a80100ca01076e6578745f7570d201" +
                "017ad2010161e0018180808080808010e80180d095ffbc3122250a016e12" +
                "0028003205706c61696e40005800600068008801ffffffffffffffffff01" +
                "90010022280a026e32120028003205706c61696e40005000580060006800" +
                "8801ffffffffffffffffff01900100b2010d0a054e4f5445531201611201" +
                "7ab2010d0a055441534b531204676f6e65ba010564656c7461c00181d095" +
                "ffbc31"
    }
}
