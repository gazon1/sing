package com.singularity.todo.core.sync

import co.touchlab.kermit.Logger
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.coroutines.testScope
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.test.helpers.MutableClock
import kotlinx.coroutines.test.TestScope

/** Each restart opens the same database file with a fresh Room instance. */
internal class SyncReliabilityFixture : AutoCloseable {
    private val fixture = DatabaseTestFixture.onDisk()

    val db: AppDatabase get() = fixture.database()

    suspend fun seed() = SyncReliabilitySeed.plant(db)

    fun restart(): AppDatabase {
        db.close()
        return fixture.reopen()
    }

    fun anotherInstance(): AppDatabase = fixture.anotherInstance()

    fun engine(
        test: TestScope,
        api: SyncApiClient,
        clock: MutableClock,
        active: SyncScope = SyncReliabilitySeed.defaultScope,
        deadLetterDao: SyncDeadLetterDao = db.syncDeadLetterDao(),
        writer: () -> SyncDocumentWriter = { fakeSyncDocumentWriter() },
    ): SyncEngine {
        val database = db
        val scope = testScope(test.backgroundScope)
        val auth = FakeSyncAuthRepository(Session.SignedIn(UserId(active.ownerId), "t@x.com", "access", "refresh"))
        val scopes = FakeSyncScopeProvider(active)
        val patchBuilder = productionPatchBuilder(database.syncShadowDao())
        val log = Logger.withTag("SyncReliability")
        val state = SyncEngineState(log, NoOpCrashReportingPort())
        val outbox =
            OutboxService(
                outboxDao = database.syncOutboxDao(),
                patchBuilder = patchBuilder,
                scopeProvider = scopes,
                engineState = state,
                monoNow = { clock.now().toEpochMilliseconds() },
            )
        return buildTestSyncEngine(
            api = api,
            authRepository = auth,
            scope = scope,
            scopeProvider = scopes,
            log = log,
            clock = clock,
            state = state,
            stateRepository =
                RoomSyncStateRepository(
                    database.syncStateDao(),
                    FakeSyncPrefs(),
                    SequentialIdGenerator(),
                ),
            shadowDao = database.syncShadowDao(),
            patchBuilder = patchBuilder,
            outboxService = outbox,
            outboxDao = database.syncOutboxDao(),
            deadLetterDao = deadLetterDao,
            writerProvider = writer,
        )
    }

    override fun close() = fixture.close()
}
