@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.core.sync

import co.touchlab.kermit.Logger
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.coroutines.testScope
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.platform.DeviceMetadata
import com.singularity.todo.core.sync.work.FakeHlcFactory
import com.singularity.todo.core.sync.work.FakeSyncWorkScheduler
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.RecordingCrashReportingPort
import com.singularity.todo.test.helpers.MutableClock
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Tag("fast")
class SyncEngineDeviceRegistrationTest {
    private val clock = MutableClock()
    private val log = Logger.withTag("SyncEngineDeviceRegistrationTest")

    private class FailingDeviceApi(private val failure: Throwable) : SyncDeviceApi {
        override suspend fun registerDevice(registration: DeviceRegistration): Unit = throw failure

        override suspend fun listDevices(): DeviceRegistrySnapshot = DeviceRegistrySnapshot(emptyList())

        override suspend fun deleteDevice(deviceId: String): Boolean = true
    }

    private class FixedMetadata : DeviceMetadata {
        override val platform: DevicePlatform = DevicePlatform.Desktop
        override val deviceName: String = "Test desktop"
    }

    private class FixedDeviceId : DeviceIdProvider {
        override suspend fun getOrInitDeviceId(): String = "device-1:node"

        override suspend fun getOrInitStableDeviceId(): String = "device-1"
    }

    @Test
    fun `a registration failure is reported and does not stop push or pull`() =
        runTest {
            val auth = FakeSyncAuthRepository(Session.SignedIn(UserId.generate(), "t@x.com", "a", "r"))
            val scope = SyncScope(auth.currentSession.value.let { (it as Session.SignedIn).userId.value }, "profile-1")
            val handlerLsn = mutableListOf<Long>()
            val events = listOf(taskEvent(1, scope.profileId))
            val api = FakeSyncApiClient(pullEvents = events)
            val reporter = RecordingCrashReportingPort()
            val registration =
                DeviceRegistrationService(
                    deviceIdProvider = FixedDeviceId(),
                    metadata = FixedMetadata(),
                    api = FailingDeviceApi(IllegalStateException("registry unavailable")),
                    appVersionName = "1.0",
                    clock = FakeClock(),
                )
            val engine =
                engine(
                    api = api,
                    auth = auth,
                    scopeProvider = FakeSyncScopeProvider(scope),
                    reporter = reporter,
                    registration = registration,
                    parent = this,
                )
            engine.registerHandler(DocType.Task) { event ->
                handlerLsn += event.serverLsn
                ApplyOutcome.Applied
            }

            val outcome = assertIs<SyncOutcome.Completed>(engine.syncOnce())

            assertTrue(outcome.push.isSuccess, "registration failure must not fail push")
            assertTrue(outcome.pull.isSuccess, "registration failure must not fail pull")
            assertEquals(listOf(1L), handlerLsn, "pulled events still apply")
            assertTrue(
                reporter.reports.any { it.second == "sync.device_registration_failed" },
                "the registry failure is diagnosable through crash reporting",
            )
        }

    private fun taskEvent(
        lsn: Long,
        profileId: String,
    ) = syncEvent {
        serverLsn = lsn
        entityType = DocType.Task
        entityId = "task-$lsn"
        this.profileId = profileId
        data = jsonObject("id" to "task-$lsn")
    }

    private fun TestScope.engine(
        api: FakeSyncApiClient,
        auth: FakeSyncAuthRepository,
        scopeProvider: FakeSyncScopeProvider,
        reporter: RecordingCrashReportingPort,
        registration: DeviceRegistrationService,
        parent: TestScope,
    ): SyncEngine {
        val engineScope = testScope(parent.backgroundScope)
        val state = SyncEngineState(log, reporter)
        val outboxDao = FakeSyncOutboxDao()
        val outboxService =
            OutboxService(
                outboxDao = outboxDao,
                patchBuilder = productionPatchBuilder(),
                scopeProvider = scopeProvider,
                engineState = state,
                monoNow = { clock.now().toEpochMilliseconds() },
            )
        return SyncEngine(
            log = log,
            api = api,
            authRepository = auth,
            idGenerator = SequentialIdGenerator(),
            stateRepository = FakeSyncStateRepository(),
            scopeProvider = scopeProvider,
            shadowDao = FakeSyncShadowDao(),
            patchBuilder = productionPatchBuilder(),
            outboxService = outboxService,
            _outboxDao = outboxDao,
            _deadLetterDao = FakeSyncDeadLetterDao(),
            writerProvider = { fakeSyncDocumentWriter() },
            scheduler = FakeSyncWorkScheduler(),
            clock = clock,
            scope = engineScope,
            crashReporter = reporter,
            hlcFactory = FakeHlcFactory(),
            deviceRegistration = registration,
            syncAuthBridge = fakeSyncAuthBridge(auth),
        )
    }
}
