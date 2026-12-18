package com.singularity.todo.core.sync

import co.touchlab.kermit.Logger
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec.RecurrenceBase
import com.singularity.todo.feature.tasks.domain.model.TaskDocument
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.testTask
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.DateTimeUnit
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Tests for [PullEventHandler.handleEvent].
 *
 * Each test sends a single [SyncEvent] through [PullEventHandler.handleEvent] and
 * asserts the [ApplyOutcome].  The handler is a pure function of the event's fields
 * and the [applyRemote] lambda; no I/O is exercised.
 *
 * The `deleteDocument` parameter is passed as a simple lambda so the DELETED branch
 * can be exercised without constructing six repository stubs.
 *
 * ## What is covered
 *
 * | Branch | Trigger | Expected outcome |
 * |---|---|---|
 * | Protocol version guard | protocolVersion > CURRENT | Unsupported |
 * | Null payload | data == null | Unsupported |
 * | JsonNull payload | data == JsonNull | Unsupported |
 * | Non-object payload | data is not JsonObject | Unsupported |
 * | applyRemote throws SerializationException | — | Unsupported |
 * | applyRemote throws other exception | — | Failed |
 * | corrupt document via writer.upsert leaves repo untouched | — | (regression test) |
 * | DELETED → deleteDocument() → success | — | Applied |
 * | DELETED → deleteDocument() → failure | — | Failed |
 */
@Tag("fast")
class PullEventHandlerTest {
    private val log = Logger.withTag("PullEventHandlerTest")
    private val noOpCrashReporter = NoOpCrashReportingPort()

    // A real-looking writer (from fakeSyncDocumentWriter) satisfies the parameter;
    // delete is overridden via the deleteDocument lambda.
    private fun makeWriter() = fakeSyncDocumentWriter()

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun TestScope.handler(
        deleteDocument: suspend (DocType, String) -> Result<Unit> = { _, _ -> Result.success(Unit) },
        crashReporter: CrashReportingPort = noOpCrashReporter,
    ): PullEventHandler =
        PullEventHandler(
            writer = makeWriter(),
            log = log,
            crashReporter = crashReporter,
            deleteDocument = deleteDocument,
        )

    private fun payload(vararg pairs: Pair<String, String>): JsonObject =
        JsonObject(pairs.associate { (k, v) -> k to JsonPrimitive(v) })

    private fun event(
        eventType: SyncEventType,
        data: kotlinx.serialization.json.JsonElement? = payload("title" to "Hello"),
        protocolVersion: Int = SyncProtocol.CURRENT_PROTOCOL_VERSION,
    ) = SyncEvent(
        serverLsn = 1L,
        entityId = "entity-1",
        entityType = DocType.Task,
        eventType = eventType,
        data = data,
        createdAt = 0L,
        hlc = null,
        protocolVersion = protocolVersion,
    )

    private fun deletedEvent() =
        SyncEvent(
            serverLsn = 1L,
            entityId = "task-1",
            entityType = DocType.Task,
            eventType = SyncEventType.DELETED,
            data = null,
            createdAt = 0L,
            hlc = null,
            protocolVersion = SyncProtocol.CURRENT_PROTOCOL_VERSION,
        )

    // ─── Protocol version guard ─────────────────────────────────────────

    @Test
    fun `protocol version newer than current → Unsupported`() =
        runTest {
            val h = handler()
            val outcome =
                h.handleEvent(
                    event(SyncEventType.CREATED, protocolVersion = SyncProtocol.CURRENT_PROTOCOL_VERSION + 1),
                ) { }

            assertIs<ApplyOutcome.Unsupported>(outcome)
            assertEquals(
                "protocol version ${SyncProtocol.CURRENT_PROTOCOL_VERSION + 1} is newer than ${SyncProtocol.CURRENT_PROTOCOL_VERSION}",
                outcome.reason,
            )
        }

    @Test
    fun `current protocol version → not skipped`() =
        runTest {
            val h = handler()
            val outcome = h.handleEvent(event(SyncEventType.CREATED)) { }

            assertIs<ApplyOutcome.Applied>(outcome)
        }

    // ─── Payload validation ───────────────────────────────────────────

    @Test
    fun `null data → Unsupported`() =
        runTest {
            val h = handler()
            val e =
                SyncEvent(
                    serverLsn = 1L,
                    entityId = "e1",
                    entityType = DocType.Task,
                    eventType = SyncEventType.CREATED,
                    data = null,
                    createdAt = 0L,
                    hlc = null,
                    protocolVersion = SyncProtocol.CURRENT_PROTOCOL_VERSION,
                )
            val outcome = h.handleEvent(e) { }

            assertIs<ApplyOutcome.Unsupported>(outcome)
            assertEquals("the event carries no document", outcome.reason)
        }

    @Test
    fun `JsonNull data → Unsupported`() =
        runTest {
            val h = handler()
            val outcome =
                h.handleEvent(
                    event(SyncEventType.CREATED, data = JsonNull),
                ) { }

            assertIs<ApplyOutcome.Unsupported>(outcome)
            assertEquals("the event carries no document", outcome.reason)
        }

    @Test
    fun `non-object data → Unsupported`() =
        runTest {
            val h = handler()
            val outcome =
                h.handleEvent(
                    event(SyncEventType.CREATED, data = JsonPrimitive("string")),
                ) { }

            assertIs<ApplyOutcome.Unsupported>(outcome)
            assertEquals("the event payload is not a document", outcome.reason)
        }

    // ─── applyRemote outcomes ──────────────────────────────────────────

    @Test
    fun `applyRemote SerializationException → Unsupported`() =
        runTest {
            val h = handler()
            val ex = SerializationException("Unrecognisable format")
            val outcome = h.handleEvent(event(SyncEventType.CREATED)) { throw ex }

            assertIs<ApplyOutcome.Unsupported>(outcome)
            assertEquals("the event payload does not decode: Unrecognisable format", outcome.reason)
        }

    @Test
    fun `a task document with a rule and no series id → Skipped, not Failed`() =
        runTest {
            // A document from a device that predates the series model. The row is the
            // forbidden shape (FR-001), and the same bytes arrive on every delivery —
            // so retrying it would wedge the account's pull forever. The event is
            // skipped and nothing is stored; the sender's repaired series arrives on
            // its next push.
            val tasks = FakeTaskRepository()
            val writer = fakeSyncDocumentWriter(tasks = tasks)
            val weekly = RecurrenceSpec.Interval(RecurrenceBase.FROM_DUE, 1, DateTimeUnit.WEEK)
            val legacy = testTask(id = TaskId("legacy"), title = "Buy bread").copy(recurrence = weekly)

            val h = handler()
            val outcome =
                h.handleEvent(event(SyncEventType.CREATED, data = legacy.toJson())) {
                    writer.upsert(DocType.Task, legacy.toJson())
                }

            assertIs<ApplyOutcome.Skipped>(outcome)
            assertTrue(outcome.reason.contains("series id"), outcome.reason)
            assertTrue(tasks.observeAll().first().isEmpty(), "the forbidden shape was not stored")
        }

    @Test
    fun `applyRemote other exception → Failed with crash report`() =
        runTest {
            val crashReporter = CapturingCrashReporter()
            val h = handler(crashReporter = crashReporter)
            val ex = IllegalStateException("Disk full")
            var called = false

            val outcome =
                h.handleEvent(event(SyncEventType.CREATED)) {
                    called = true
                    throw ex
                }

            assertIs<ApplyOutcome.Failed>(outcome)
            assertEquals("the write did not happen: Disk full", outcome.reason)
            assertEquals(1, crashReporter.reported.size)
            assertEquals(ex, crashReporter.reported[0].first)
            assertEquals("sync.apply_failed", crashReporter.reported[0].second)
            assertTrue(called)
        }

    @Test
    fun `corrupt document from applyRemote leaves local repository untouched`() =
        runTest {
            val tasks = FakeTaskRepository()
            tasks.upsert(TaskDocument.of(testTask(id = TaskId("existing"), title = "keep me")))
            val writer = fakeSyncDocumentWriter(tasks = tasks)
            val h =
                PullEventHandler(
                    writer = writer,
                    log = log,
                    crashReporter = noOpCrashReporter,
                    deleteDocument = { _, _ -> Result.success(Unit) },
                )

            val before = tasks.observeAll().first()
            val ex = SerializationException("corrupt json")
            val outcome =
                h.handleEvent(event(SyncEventType.CREATED, data = payload("broken" to "data"))) {
                    throw ex
                }

            assertIs<ApplyOutcome.Unsupported>(outcome)
            val after = tasks.observeAll().first()
            assertEquals(before, after, "local repository must remain untouched")
        }

    @Test
    fun `corrupt document via SyncDocumentWriter upsert leaves local repository untouched`() =
        runTest {
            val tasks = FakeTaskRepository()
            tasks.upsert(TaskDocument.of(testTask(id = TaskId("keep-me"), title = "original")))
            val writer = fakeSyncDocumentWriter(tasks = tasks)

            val before = tasks.observeAll().first()
            val broken =
                kotlinx.serialization.json.JsonObject(
                    mapOf("oops" to kotlinx.serialization.json.JsonPrimitive("bad")),
                )
            try {
                writer.upsert(DocType.Task, broken)
            } catch (_: Throwable) {
            }

            val after = tasks.observeAll().first()
            assertEquals(before, after, "corrupt document must leave local repository untouched")
        }

    @Test
    fun `corrupt document leaves local repository untouched`() =
        runTest {
            val tasks = FakeTaskRepository()
            tasks.upsert(TaskDocument.of(testTask(id = TaskId("keep-me"), title = "original")))
            val writer = fakeSyncDocumentWriter(tasks = tasks)

            val before = tasks.observeAll().first()

            val broken =
                kotlinx.serialization.json.JsonObject(
                    mapOf("oops" to kotlinx.serialization.json.JsonPrimitive("bad")),
                )
            try {
                writer.upsert(DocType.Task, broken)
            } catch (_: Throwable) {
            }

            val after = tasks.observeAll().first()
            assertEquals(before, after, "corrupt document must leave local repository untouched")
        }

    // ─── DELETED branch ───────────────────────────────────────────────

    @Test
    fun `DELETED with successful delete → Applied`() =
        runTest {
            var deleted = false
            val h =
                handler(deleteDocument = { type: DocType, id: String ->
                    deleted = true
                    assertEquals(DocType.Task, type)
                    assertEquals("task-1", id)
                    Result.success(Unit)
                })

            val outcome = h.handleEvent(deletedEvent()) { }

            assertIs<ApplyOutcome.Applied>(outcome)
            assertTrue(deleted)
        }

    @Test
    fun `DELETED with failed delete → Failed`() =
        runTest {
            val ex = IllegalStateException("Row not found")
            val h = handler(deleteDocument = { _: DocType, _: String -> Result.failure(ex) })

            val outcome = h.handleEvent(deletedEvent()) { }

            assertIs<ApplyOutcome.Failed>(outcome)
            assertEquals("the delete did not happen: Row not found", outcome.reason)
        }
}

// ======================================================================
// Test double
// ======================================================================

private class CapturingCrashReporter : CrashReportingPort {
    val reported = mutableListOf<Pair<Throwable, String>>()

    override fun report(
        error: Throwable,
        issueKey: String,
    ) {
        reported += error to issueKey
    }

    override fun addBreadcrumb(message: String): Unit = Unit
}
