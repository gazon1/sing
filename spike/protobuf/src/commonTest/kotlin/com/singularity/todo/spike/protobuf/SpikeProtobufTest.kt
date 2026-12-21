package com.singularity.todo.spike.protobuf

import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import org.junit.jupiter.api.Tag
import spike.v1.SpikeEvent
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What the generator does with the four properties the sync transport needs.
 *
 * The spike is a measurement, so every claim in the decision document is a
 * claim this file demonstrates: a 64-bit LSN that survives the round trip over
 * the whole range of the type it comes from, a field that says "not set" as
 * distinct from "set to nothing", a oneof that carries exactly one member,
 * and an unknown field that an old client keeps instead of dropping the event
 * on the floor.
 *
 * The tests live in `commonTest`, so they run on BOTH targets — the JVM and
 * the Android host test — and a behaviour that only holds on one of them is a
 * behaviour the decision cannot claim.
 */
@Tag("fast")
class SpikeProtobufTest {
    @Test
    fun `an event survives the round trip`() {
        val event =
            SpikeEvent(
                lsn = 42L,
                document_id = "task-1",
                summary = "renamed",
                text = "the body",
            )

        val decoded = SpikeEvent.ADAPTER.decode(SpikeEvent.ADAPTER.encode(event))

        assertEquals(event, decoded)
    }

    @Test
    fun `an LSN round-trips over the whole range of the type it comes from`() {
        // The source of the cursor is PostgreSQL's `bigint`: a SIGNED 64-bit
        // column (`sync_events.lsn`, filled by the `sync_events_lsn_seq`
        // sequence), which the client reads as a Kotlin `Long`. So the range
        // that has to survive is exactly Long's: -2^63 .. 2^63-1.
        //
        // The values below are the two ends of that range, the point where
        // a JSON number stops being exact, and the two cursors a client
        // really has: nothing applied yet, and the first event. A cursor is
        // a position in the server's event log, so it is not negative in
        // practice - but the wire format is measured against the type it
        // carries, not against today's data.
        val values =
            listOf(
                0L,
                1L,
                9_007_199_254_740_993L, // 2^53 + 1: the first integer a JSON number cannot carry
                Long.MAX_VALUE,
                Long.MIN_VALUE,
            )

        for (value in values) {
            val encoded = SpikeEvent.ADAPTER.encode(SpikeEvent(lsn = value))
            val decoded = SpikeEvent.ADAPTER.decode(encoded)

            assertEquals(value, decoded.lsn)
            // And the bits are on the wire, not a rounded version of them:
            // the varint of field 1 is read back out of the encoded bytes
            // and compared with the value itself. A 53-bit truncation would
            // decode to a different number here.
            assertEquals(value, readLsnVarint(encoded))
        }
    }

    @Test
    fun `the LSN field is a signed 64-bit number, and the source is signed too`() {
        // The generated type is a signed Kotlin `Long`. That is not a
        // limitation of the generator: Wire 7.2.2 maps a `uint64` field to a
        // `Long` as well (ProtoAdapter.UINT64 is a ProtoAdapter<Long>), so
        // an unsigned field would not widen the range the client can hold -
        // it would only claim a wider type than the database has.
        //
        // The database has none: `sync_events.lsn` is `bigint`, filled by a
        // sequence, so a value above Long.MAX_VALUE is not a value the
        // server can issue and not a value the client has to carry. The
        // correspondence is exact, and this is the code that says so:
        // `SyncStateEntity.lastLsn` is a `Long`, `SyncEvent.serverLsn` is a
        // `Long`, and `SyncWire.requiredLong` parses the server's number as
        // text precisely so that it stays exact for every value a `bigint`
        // column can hold.
        val lsn: Long = SpikeEvent(lsn = Long.MAX_VALUE).lsn

        assertEquals(Long.MAX_VALUE, lsn)
    }

    @Test
    fun `a zero LSN is absent on the wire and comes back as zero`() {
        // Proto3 leaves a field at its default value off the wire. Zero is the
        // cursor before the first event ("nothing applied yet"), and the
        // server's sequence starts at one, so zero is the only zero that
        // travels - and it reads back as the same zero whether it was written
        // or left out.
        val encoded = SpikeEvent.ADAPTER.encode(SpikeEvent(lsn = 0L))

        assertTrue(encoded.isEmpty())
        assertEquals(0L, SpikeEvent.ADAPTER.decode(encoded).lsn)
    }

    @Test
    fun `an absent field is not an empty one`() {
        val absent = SpikeEvent.ADAPTER.decode(SpikeEvent.ADAPTER.encode(SpikeEvent(summary = null)))
        val empty = SpikeEvent.ADAPTER.decode(SpikeEvent.ADAPTER.encode(SpikeEvent(summary = "")))

        assertNull(absent.summary)
        assertEquals("", empty.summary)
    }

    @Test
    fun `a oneof carries exactly one member`() {
        // The text alternative: it is on the wire and it comes back.
        val withText = SpikeEvent.ADAPTER.decode(SpikeEvent.ADAPTER.encode(SpikeEvent(text = "body")))

        assertEquals("body", withText.text)
        assertNull(withText.blob)

        // The blob alternative: bytes, not a string, and it comes back as
        // the same bytes.
        val payload: ByteString = "\u0000\u0001the body".encodeUtf8()
        val withBlob = SpikeEvent.ADAPTER.decode(SpikeEvent.ADAPTER.encode(SpikeEvent(blob = payload)))

        assertEquals(payload, withBlob.blob)
        assertNull(withBlob.text)

        // Neither alternative: the oneof is empty, and it stays empty over
        // the round trip. An empty oneof is not an empty member - both
        // members are absent, which is what "neither" looks like.
        val withNeither = SpikeEvent.ADAPTER.decode(SpikeEvent.ADAPTER.encode(SpikeEvent()))

        assertNull(withNeither.text)
        assertNull(withNeither.blob)

        // Both alternatives at once: the generated type refuses to be built
        // at all. This is the behaviour of the generated API - a caller cannot
        // hold a message with two members of the oneof - and not a look at
        // how the generator enforces it.
        assertFailsWith<IllegalArgumentException> {
            SpikeEvent(text = "body", blob = payload)
        }
    }

    @Test
    fun `an unknown field is kept byte for byte`() {
        // Field 99, wire type 2 (length-delimited), one byte of payload: a
        // field this build's schema does not know. A client that meets one
        // must be able to keep it, because the event it belongs to may still
        // be one the client can apply.
        val unknown = byteArrayOf(0x9A.toByte(), 0x06, 0x01, 0x78)
        val known = SpikeEvent.ADAPTER.encode(SpikeEvent(lsn = 7L, document_id = "task-1"))

        val decoded = SpikeEvent.ADAPTER.decode(known + unknown)

        // The known fields are untouched.
        assertEquals(7L, decoded.lsn)
        assertEquals("task-1", decoded.document_id)

        // The unknown bytes are the bytes that were on the wire — the whole
        // field, tag and payload. A size would not tell a preserved field from
        // a mangled one, and "the unknown fields are not null" would not tell
        // them from an empty set; the CONTENT is the claim.
        assertContentEquals(unknown, decoded.unknownFields.toByteArray())

        // And the bytes are the field the claim names: number 99, wire type 2
        // (length-delimited). The tag is read out of the bytes themselves.
        val tag = readVarint(decoded.unknownFields.toByteArray()).value
        assertEquals(99L, tag ushr 3)
        assertEquals(2L, tag and 0x07L)

        // And it is still there after the event is written back out: the bytes
        // an old client received survive a round trip through the new client,
        // unchanged, and the fields around them survive with them.
        val reDecoded = SpikeEvent.ADAPTER.decode(SpikeEvent.ADAPTER.encode(decoded))
        assertContentEquals(unknown, reDecoded.unknownFields.toByteArray())
        assertEquals(7L, reDecoded.lsn)
        assertEquals("task-1", reDecoded.document_id)

        // The check is not vacuous. A message without the unknown field has
        // none — so "the unknown fields are there" is a fact about these
        // bytes and not about every message — and one changed byte is a
        // different answer, so the comparison is of the content.
        assertContentEquals(
            ByteArray(0),
            SpikeEvent.ADAPTER
                .decode(known)
                .unknownFields
                .toByteArray(),
        )
        val changed = unknown.copyOf().also { it[it.size - 1] = 0x79 }
        assertFalse(changed.contentEquals(decoded.unknownFields.toByteArray()))
    }
}

/**
 * The varint at the start of the bytes, read the way the wire reads it.
 *
 * The test reads the tag out of the unknown bytes rather than hard-coding the
 * field number, so the claim "the unknown field is field 99" is checked
 * against the bytes and not against the test's own assumption.
 */
private fun readVarint(
    bytes: ByteArray,
    offset: Int = 0,
): Varint {
    var result = 0L
    var shift = 0
    var index = offset
    while (index < bytes.size) {
        val byte = bytes[index]
        result = result or ((byte.toLong() and 0x7F) shl shift)
        index++
        if (byte.toInt() and 0x80 == 0) return Varint(result, index)
        shift += 7
    }
    throw AssertionError("the varint is not terminated")
}

/** A varint and the offset just after it. */
private data class Varint(val value: Long, val nextOffset: Int)

/**
 * The value of field 1, read out of the encoded message the way the wire
 * reads it: the tag, then the varint that follows it.
 *
 * The test reads the number off the bytes rather than trusting the adapter
 * that produced them, so the claim "the bits are on the wire" is checked
 * against the wire.
 */
private fun readLsnVarint(bytes: ByteArray): Long {
    if (bytes.isEmpty()) {
        // Proto3 leaves a field at its default value off the wire, so a zero
        // LSN is an absent field - and an absent field reads back as zero.
        return 0L
    }
    val tag = readVarint(bytes)
    assertEquals(1L, tag.value ushr 3)
    assertEquals(0L, tag.value and 0x07L)
    return readVarint(bytes, tag.nextOffset).value
}
