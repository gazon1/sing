package com.singularity.todo.core.sync.engine

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.NoteEntity
import com.singularity.todo.core.sync.DocType
import io.github.gazon1.syncengine.contract.HlcTimestamp
import io.github.gazon1.syncengine.contract.PullPage
import io.github.gazon1.syncengine.contract.PushBatchResult
import io.github.gazon1.syncengine.contract.SyncCursor
import io.github.gazon1.syncengine.contract.SyncEvent
import io.github.gazon1.syncengine.contract.SyncEventKind
import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncScopeLease
import io.github.gazon1.syncengine.contract.SyncScopedPatch
import io.github.gazon1.syncengine.contract.SyncShadowConfirmation
import io.github.gazon1.syncengine.contract.SyncShadowConfirmationOutcome
import io.github.gazon1.syncengine.contract.SyncStorage
import io.github.gazon1.syncengine.contract.SyncTransport
import io.github.gazon1.syncengine.contract.SyncValue
import io.github.gazon1.syncengine.contract.WallClock
import io.github.gazon1.syncengine.engine.DEFAULT_PULL_PAGE_LIMIT
import io.github.gazon1.syncengine.engine.PullPhase
import io.github.gazon1.syncengine.engine.PullStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource
import com.singularity.todo.core.sync.SyncScope as AppSyncScope

/** Exercises the released pull phase on file-backed SQLite with an in-process page source. */
@Tag("slow")
@Tag("slow:data")
class RoomSyncPullContractTest {
    @Test
    fun `measure pull confirmation statements and transaction time`() =
        runTest {
            for (size in listOf(1, 50, DEFAULT_PULL_PAGE_LIMIT)) {
                for (concurrentEdits in listOf(false, true)) {
                    val baseline = measure(size, confirm = false, concurrentEdits)
                    val current = measure(size, confirm = true, concurrentEdits)
                    println(
                        "Room pull cost size=$size concurrentEdits=$concurrentEdits " +
                            "baseline=$baseline current=$current",
                    )
                    assertEquals(size, current.transactions - baseline.transactions)
                    assertTrue(current.statements > baseline.statements)
                }
            }
        }

    @Test
    fun `reopening Room after apply but before confirmation resumes from the old cursor`() =
        runTest {
            DatabaseTestFixture.onDisk().use { fixture ->
                val database = fixture.database()
                database.profileDao().upsert(profileRow(PROFILE))
                val scope = engineScope()
                val leases = SyncScopeLeaseIssuer(database.syncStateDao())
                val cursors = RoomSyncCursorStore(database, leases)
                val storage = RoomSyncStorage(database, leases)
                val failure =
                    object : SyncStorage by storage {
                        override suspend fun confirmPulledDocument(
                            scope: SyncScope,
                            confirmation: SyncShadowConfirmation,
                            lease: SyncScopeLease,
                        ): SyncShadowConfirmationOutcome = throw InterruptedConfirmation()
                    }
                val first = phase(database, leases, cursors, failure, PageTransport(1, CompletableDeferred()))

                assertFailsWith<InterruptedConfirmation> { first.run(scope) }
                database.close()

                val reopened = fixture.reopen()
                val reopenedLeases = SyncScopeLeaseIssuer(reopened.syncStateDao())
                val reopenedCursors = RoomSyncCursorStore(reopened, reopenedLeases)
                val reopenedStorage = RoomSyncStorage(reopened, reopenedLeases)
                val original = reopened.noteDao().getByIdForUser("pulled-0", OWNER)
                assertEquals("Note 0", original?.title)
                assertNull(reopenedStorage.loadShadow(scope, "note", "pulled-0"))
                assertNull(reopenedCursors.capture(scope)?.cursor)

                val retry =
                    phase(
                        reopened,
                        reopenedLeases,
                        reopenedCursors,
                        reopenedStorage,
                        PageTransport(1, CompletableDeferred()),
                    )
                assertEquals(PullStatus.COMMITTED, retry.run(scope).status)
                assertEquals(original, reopened.noteDao().getByIdForUser("pulled-0", OWNER))
                assertEquals(1L, reopenedStorage.loadShadow(scope, "note", "pulled-0")?.confirmedVersion)
                assertEquals(SyncCursor("1"), reopenedCursors.capture(scope)?.cursor)
            }
        }

    private fun phase(
        database: AppDatabase,
        leases: SyncScopeLeaseIssuer,
        cursors: RoomSyncCursorStore,
        storage: SyncStorage,
        transport: SyncTransport,
    ): PullPhase =
        PullPhase(
            transport = transport,
            cursorStore = cursors,
            applier = AppSyncEventApplier(database, leases, NoteSink(database)),
            storage = storage,
            wallClock =
                object : WallClock {
                    override fun nowEpochMillis(): Long = 1000L
                },
        )

    private suspend fun measure(
        size: Int,
        confirm: Boolean,
        concurrentEdits: Boolean,
    ): PullCost =
        coroutineScope {
            DatabaseTestFixture.onDisk().use { fixture ->
                val writer = fixture.database()
                writer.profileDao().upsert(profileRow(PROFILE))
                val trace = PullSqlTrace(fixture.driver())
                val pullDatabase = fixture.anotherInstance(driver = trace)
                val scope = engineScope()
                val leases = SyncScopeLeaseIssuer(pullDatabase.syncStateDao())
                val cursors = RoomSyncCursorStore(pullDatabase, leases)
                checkNotNull(cursors.capture(scope))
                val storage = RoomSyncStorage(pullDatabase, leases)
                val pageFetched = CompletableDeferred<Unit>()
                val localWrites =
                    if (concurrentEdits) {
                        async {
                            pageFetched.await()
                            val local = RoomSyncStorage(writer, SyncScopeLeaseIssuer(writer.syncStateDao()))
                            repeat(size) { index ->
                                val document = "local-$index"
                                val id = "patch-$index"
                                local.enqueueWithShadow(
                                    engineOutbox(scope, enginePatch(id, documentId = document)),
                                    engineShadow(scope, documentId = document, inFlightPatchId = id),
                                )
                            }
                        }
                    } else {
                        null
                    }
                val phase =
                    phase(
                        pullDatabase,
                        leases,
                        cursors,
                        if (confirm) storage else WithoutConfirmation(storage),
                        PageTransport(size, pageFetched),
                    )

                trace.clear()
                val start = TimeSource.Monotonic.markNow()
                val result = phase.run(scope)
                val pullNanos = start.elapsedNow().inWholeNanoseconds
                localWrites?.await()
                assertEquals(PullStatus.COMMITTED, result.status, result.reasonCode)
                assertEquals(size, result.applied)

                trace.cost(pullNanos)
            }
        }

    private class PageTransport(size: Int, private val pageFetched: CompletableDeferred<Unit>) : SyncTransport {
        private val page =
            PullPage(
                events =
                    List(size) { index ->
                        SyncEvent(
                            eventId = (index + 1).toString(),
                            documentType = "note",
                            documentId = "pulled-$index",
                            version = 1L,
                            kind = SyncEventKind.UPDATED,
                            timestamp = HlcTimestamp(1000L, 0, "server"),
                            payload = SyncValue.ObjectValue(mapOf("title" to SyncValue.Text("Note $index"))),
                            protocolVersion = 1,
                            profileId = PROFILE,
                        )
                    },
                nextCursor = SyncCursor(size.toString()),
                hasMore = false,
            )

        override suspend fun pull(
            cursor: SyncCursor?,
            limit: Int,
            lease: SyncScopeLease,
        ): PullPage {
            pageFetched.complete(Unit)
            return page
        }

        override suspend fun push(
            scope: SyncScope,
            patches: List<SyncScopedPatch>,
            lease: SyncScopeLease,
        ): PushBatchResult = error("The pull measurement sends no patches")
    }

    private class NoteSink(private val db: AppDatabase) : PulledDocumentSink {
        override suspend fun upsert(
            type: DocType,
            documentId: String,
            row: JsonObject,
            scope: AppSyncScope,
        ): Result<Unit> {
            db.noteDao().upsert(
                NoteEntity(
                    id = documentId,
                    userId = scope.ownerId,
                    title = row.getValue("title").jsonPrimitive.content,
                    bodyMarkdown = null,
                    bodyHtml = null,
                    parentNoteId = null,
                    createdAt = 1L,
                    updatedAt = 1L,
                    deletedAt = null,
                    archivedAt = null,
                ),
            )
            return Result.success(Unit)
        }

        override suspend fun delete(
            type: DocType,
            documentId: String,
            scope: AppSyncScope,
        ): Result<Unit> = error("The measurement page contains upserts")
    }

    private class InterruptedConfirmation : RuntimeException()

    /** Only the measured baseline removes the confirmation storage interaction. */
    private class WithoutConfirmation(storage: SyncStorage) : SyncStorage by storage {
        override suspend fun confirmPulledDocument(
            scope: SyncScope,
            confirmation: SyncShadowConfirmation,
            lease: SyncScopeLease,
        ): SyncShadowConfirmationOutcome = SyncShadowConfirmationOutcome.Confirmed
    }
}

private data class PullCost(
    val statements: Int,
    val transactions: Int,
    val writerWaitNanos: Long,
    val transactionNanos: Long,
    val pullNanos: Long,
)

private class PullSqlTrace(private val delegate: SQLiteDriver) : SQLiteDriver {
    private data class Execution(val verb: String, val start: Long, val finish: Long)

    private val executions = ConcurrentLinkedQueue<Execution>()
    override val hasConnectionPool: Boolean get() = delegate.hasConnectionPool

    override fun open(fileName: String): SQLiteConnection {
        val connection = delegate.open(fileName)
        return object : SQLiteConnection by connection {
            override fun prepare(sql: String): SQLiteStatement {
                val statement = connection.prepare(sql)
                val verb =
                    sql
                        .trimStart()
                        .substringBefore(' ')
                        .trimEnd(';')
                        .uppercase()
                return object : SQLiteStatement by statement {
                    private var started = false

                    override fun step(): Boolean {
                        if (started) return statement.step()
                        started = true
                        val start = System.nanoTime()
                        return statement.step().also { executions.add(Execution(verb, start, System.nanoTime())) }
                    }

                    override fun reset() {
                        statement.reset()
                        started = false
                    }
                }
            }
        }
    }

    fun clear() = executions.clear()

    fun cost(pullNanos: Long): PullCost {
        val begins = executions.filter { it.verb == "BEGIN" }
        val commits = executions.filter { it.verb == "COMMIT" || it.verb == "END" }
        assertEquals(begins.size, commits.size, "the traced pull commits every transaction")
        return PullCost(
            statements = executions.size,
            transactions = begins.size,
            writerWaitNanos = begins.sumOf { it.finish - it.start },
            transactionNanos = begins.zip(commits).sumOf { (begin, commit) -> commit.finish - begin.finish },
            pullNanos = pullNanos,
        )
    }
}
