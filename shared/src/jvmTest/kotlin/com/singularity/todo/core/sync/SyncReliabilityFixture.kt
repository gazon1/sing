package com.singularity.todo.core.sync

import co.touchlab.kermit.Logger
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.coroutines.testScope
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.core.sync.work.FakeHlcFactory
import com.singularity.todo.core.sync.work.FakeSyncWorkScheduler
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
        api: FakeSyncApiClient,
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
        return SyncEngine(
            log = log,
            api = api,
            authRepository = auth,
            idGenerator = SequentialIdGenerator(),
            stateRepository =
                RoomSyncStateRepository(
                    database.syncStateDao(),
                    FakeSyncPrefs(),
                    SequentialIdGenerator(),
                ),
            scopeProvider = scopes,
            shadowDao = database.syncShadowDao(),
            patchBuilder = patchBuilder,
            outboxService = outbox,
            _outboxDao = database.syncOutboxDao(),
            _deadLetterDao = deadLetterDao,
            syncAuthBridge = fakeSyncAuthBridge(auth),
            writerProvider = writer,
            scheduler = FakeSyncWorkScheduler(),
            clock = clock,
            scope = scope,
            crashReporter = NoOpCrashReportingPort(),
            hlcFactory = FakeHlcFactory(),
            state = state,
        )
    }

    override fun close() = fixture.close()
}
