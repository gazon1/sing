package com.singularity.todo.core.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Tag("fast")
class SyncProtocolTest {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    @Test
    fun `DeltaPatch serializes and deserializes`() {
        val patch =
            DeltaPatch(
                patchId = "p1",
                entityId = "e1",
                entityType = DocType.Task,
                baseVersion = 5L,
                isDelete = false,
                hlc = Hlc("1000:0:node-a"),
                ops =
                    listOf(
                        FieldChange("title", FieldOp.SET, JsonPrimitive("New Title")),
                    ),
            )

        val serialized = json.encodeToString(patch)
        val deserialized = json.decodeFromString<DeltaPatch>(serialized)

        assertEquals("p1", deserialized.patchId)
        assertEquals("e1", deserialized.entityId)
        assertEquals(DocType.Task, deserialized.entityType)
        assertEquals(5L, deserialized.baseVersion)
        assertEquals(Hlc("1000:0:node-a"), deserialized.hlc)
        assertEquals(1, deserialized.ops.size)
        assertEquals("title", deserialized.ops[0].field)
        assertEquals(FieldOp.SET, deserialized.ops[0].op)
    }

    @Test
    fun `BatchPushRequest serializes correctly`() {
        val request =
            BatchPushRequest(
                deviceId = "device-1",
                profileId = "work",
                patches =
                    listOf(
                        DeltaPatch(
                            patchId = "p1",
                            entityId = "e1",
                            entityType = DocType.Note,
                            baseVersion = 0L,
                            protocolVersion = 1,
                        ),
                    ),
            )

        val serialized = json.encodeToString(request)
        assertTrue(serialized.contains("\"deviceId\":\"device-1\""))
        // The version belongs to the patch: it is the one the server reads,
        // and a second one on the request would be a promise the server
        // never keeps.
        assertTrue(serialized.contains("\"protocolVersion\":1"))
        assertEquals(1, request.patches.single().protocolVersion)
        assertTrue(
            serialized.contains("\"profileId\":\"work\""),
            "the server requires a profile on every patch, so it is part of the request",
        )
    }

    /**
     * Every code the server can return, and whether a second attempt could differ.
     *
     * The wire strings are written out rather than referenced through constants, so
     * this table reads as the server's vocabulary: if the classifier and the server
     * disagree about a spelling, the disagreement is visible here rather than hidden
     * behind a name that both sides share. The last test pins that the two agree about
     * *which* of them are terminal.
     *
     * A table rather than a handful of examples, because the failure mode is a code
     * nobody classified: it inherits "retry" and burns the whole budget with an hour of
     * backoff between attempts before dead-lettering, over a patch the server was never
     * going to accept.
     */
    @Test
    fun `every error code the server can return is classified`() {
        val terminal =
            listOf(
                // The answer is a property of the request, not of the moment.
                "shadow_mismatch",
                "too_old",
                "not_found",
                "too_large",
                "field_not_writable",
                "row_unavailable",
                // The profile this patch belongs to is gone on the server, and the
                // tombstone is final: the id is never given back, so the patch can
                // never be delivered. Retrying it asks the same question and gets
                // the same answer.
                "profile_deleted",
            )
        val transientOrUnknown =
            listOf(
                "network_timeout",
                "server_error",
                "rate_limited",
                // Unseen by this build, and deliberately assumed transient: a wrong guess
                // costs a retry budget and ends in the dead letter store, where the change
                // is still there and someone can see it. Dropping it would lose the edit.
                "a code this build has never seen",
            )

        terminal.forEach { code ->
            assertFalse(
                PatchResult("p1", ok = false, error = code).isRetriable,
                "'$code' cannot improve by waiting, so retrying only burns the budget",
            )
        }
        (transientOrUnknown).forEach { code ->
            assertTrue(
                PatchResult("p1", ok = false, error = code).isRetriable,
                "'$code' may be transient, and assuming otherwise would lose the change",
            )
        }
    }

    @Test
    fun `a successful result is not retriable`() {
        // It is not a failure at all, so the flag must be false: the engine branches on
        // it before it branches on `ok`, and a "retryable success" would re-send a patch
        // the server already has.
        assertFalse(PatchResult("p1", ok = true).isRetriable)
    }

    @Test
    fun `the terminal set is exactly the codes the table calls terminal`() {
        // The guard against the two drifting apart: the table above is documentation and
        // could happily list a code the classifier still retries, or omit one it already
        // gives up on. Either would be a bug the table alone cannot see.
        val tableTerminal =
            listOf(
                "shadow_mismatch",
                "too_old",
                "not_found",
                "too_large",
                "field_not_writable",
                "row_unavailable",
                "profile_deleted",
            )

        assertEquals(
            tableTerminal.toSet(),
            SyncProtocol.TERMINAL_ERRORS,
            "the classifier and the documented vocabulary disagree about which codes " +
                "are terminal; a permanent code missing from the set is retried for " +
                "hours, and a transient one added to it is dropped",
        )
    }

    @Test
    fun `the profile refusal is terminal`() {
        // The profile this patch belongs to is gone on the server, and the
        // tombstone is final: the id is never given back, so the patch can never
        // be delivered. A retry asks the same question and gets the same answer,
        // so the client shelves the patch instead -- and the classification is
        // what says so.
        assertTrue(
            SyncProtocol.PROFILE_DELETED in SyncProtocol.TERMINAL_ERRORS,
            "the profile refusal is permanent, so it belongs to the terminal set",
        )
        assertFalse(
            PatchResult("p1", ok = false, error = SyncProtocol.PROFILE_DELETED).isRetriable,
            "the profile refusal must not spend the retry budget",
        )
    }

    @Test
    fun `SyncEvent roundtrips`() {
        val event =
            SyncEvent(
                serverLsn = 12345L,
                entityId = "e1",
                entityType = DocType.Project,
                eventType = SyncEventType.UPDATED,
                createdAt = System.currentTimeMillis(),
            )

        val serialized = json.encodeToString(event)
        val deserialized = json.decodeFromString<SyncEvent>(serialized)

        assertEquals(12345L, deserialized.serverLsn)
        assertEquals("e1", deserialized.entityId)
        assertEquals(DocType.Project, deserialized.entityType)
        assertEquals(SyncEventType.UPDATED, deserialized.eventType)
    }

    @Test
    fun `DocType fromKey returns correct type`() {
        assertEquals(DocType.Task, DocType.fromKey("task"))
        assertEquals(DocType.Note, DocType.fromKey("note"))
        assertEquals(DocType.Project, DocType.fromKey("project"))
        assertEquals(DocType.Tag, DocType.fromKey("tag"))
    }

    @Test
    fun `helper functions create correct patches`() {
        val patch =
            deltaPatchSet(
                "pid1",
                "eid1",
                DocType.Task,
                5L,
                "title",
                kotlinx.serialization.json.JsonPrimitive("New Title"),
            )

        assertEquals("pid1", patch.patchId)
        assertEquals("eid1", patch.entityId)
        assertEquals(DocType.Task, patch.entityType)
        assertEquals(5L, patch.baseVersion)
        assertEquals(1, patch.ops.size)
        assertEquals(FieldOp.SET, patch.ops[0].op)

        val clock = Hlc.of(1_234L, 0, "dev-test")
        val deletePatch = deltaPatchDelete("pid2", "eid2", DocType.Tag, 10L, clock)
        assertEquals("pid2", deletePatch.patchId)
        assertTrue(deletePatch.isDelete)
        // The clock is the one the caller supplied — the helper cannot invent one —
        // and the timestamp is that clock's physical time unless the caller says
        // otherwise, because that is the value the legacy path orders and records.
        assertEquals(clock, deletePatch.hlc)
        assertEquals(1_234L, deletePatch.timestampMs)
    }
}
