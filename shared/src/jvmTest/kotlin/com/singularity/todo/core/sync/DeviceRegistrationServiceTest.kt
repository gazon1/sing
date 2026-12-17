package com.singularity.todo.core.sync

import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.platform.DeviceMetadata
import com.singularity.todo.test.fakes.FakeClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

@Tag("fast")
class DeviceRegistrationServiceTest {
    private class RecordingDeviceApi : SyncDeviceApi {
        val registrations = mutableListOf<DeviceRegistration>()
        var failure: Throwable? = null

        override suspend fun registerDevice(registration: DeviceRegistration) {
            failure?.let { throw it }
            registrations += registration
        }

        override suspend fun listDevices(): DeviceRegistrySnapshot = DeviceRegistrySnapshot(emptyList())

        override suspend fun deleteDevice(deviceId: String): Boolean = true
    }

    private class FixedMetadata(
        override val platform: DevicePlatform = DevicePlatform.Android,
        override val deviceName: String = "Pixel test",
    ) : DeviceMetadata

    private class MutableMetadata(
        override var platform: DevicePlatform = DevicePlatform.Android,
        override var deviceName: String = "Pixel test",
    ) : DeviceMetadata

    private class GatedDeviceApi : SyncDeviceApi {
        val registrations = mutableListOf<DeviceRegistration>()
        val entered = CompletableDeferred<Unit>()
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun registerDevice(registration: DeviceRegistration) {
            entered.complete(Unit)
            gate?.await()
            registrations += registration
        }

        override suspend fun listDevices(): DeviceRegistrySnapshot = DeviceRegistrySnapshot(emptyList())

        override suspend fun deleteDevice(deviceId: String): Boolean = true
    }

    private class FixedDeviceId(private val id: String = "device-uuid") : DeviceIdProvider {
        override suspend fun getOrInitDeviceId(): String = "$id:nonce"

        override suspend fun getOrInitStableDeviceId(): String = id
    }

    @Test
    fun `registration sends platform, app version, protocol and current capabilities`() =
        runTest {
            val api = RecordingDeviceApi()
            val service =
                DeviceRegistrationService(
                    deviceIdProvider = FixedDeviceId(),
                    metadata = FixedMetadata(),
                    api = api,
                    appVersionName = "1.2.3",
                    clock = FakeClock(),
                )

            assertTrue(service.registerIfDue().isSuccess)

            val sent = api.registrations.single()
            assertEquals("device-uuid", sent.deviceId)
            assertEquals("Pixel test", sent.deviceName)
            assertEquals(DevicePlatform.Android, sent.platform)
            assertEquals("1.2.3", sent.appVersion)
            assertEquals(SyncContract.CURRENT_PROTOCOL_VERSION, sent.protocolVersion)
            assertEquals(
                SyncContract.wireCapabilityKeys(SyncContract.CURRENT_CAPABILITIES).toSet(),
                sent.capabilities,
            )
        }

    @Test
    fun `an unchanged payload is throttled until the heartbeat interval passes`() =
        runTest {
            val clock = FakeClock()
            val api = RecordingDeviceApi()
            val service =
                DeviceRegistrationService(
                    deviceIdProvider = FixedDeviceId(),
                    metadata = FixedMetadata(),
                    api = api,
                    appVersionName = "1.0",
                    clock = clock,
                    heartbeatInterval = 5.minutes,
                )

            service.registerIfDue().getOrThrow()
            service.registerIfDue().getOrThrow()
            assertEquals(1, api.registrations.size, "the second call inside the interval is skipped")

            clock.advance(5.minutes)
            service.registerIfDue().getOrThrow()
            assertEquals(2, api.registrations.size, "the heartbeat refreshes after the interval")
        }

    @Test
    fun `a failed registration is returned and retried on the next call`() =
        runTest {
            val api = RecordingDeviceApi().apply { failure = AppError.Network("offline", code = "sync.offline") }
            val service =
                DeviceRegistrationService(
                    deviceIdProvider = FixedDeviceId(),
                    metadata = FixedMetadata(),
                    api = api,
                    appVersionName = "1.0",
                    clock = FakeClock(),
                )

            val first = service.registerIfDue()
            assertTrue(first.isFailure)
            assertEquals("sync.offline", assertIs<AppError>(first.exceptionOrNull()).code)
            assertTrue(api.registrations.isEmpty())

            api.failure = null
            assertTrue(service.registerIfDue().isSuccess)
            assertEquals(1, api.registrations.size)
        }

    @Test
    fun `a changed metadata payload is sent before the heartbeat interval`() =
        runTest {
            val api = RecordingDeviceApi()
            val metadata = MutableMetadata()
            val service =
                DeviceRegistrationService(
                    deviceIdProvider = FixedDeviceId(),
                    metadata = metadata,
                    api = api,
                    appVersionName = "1.0",
                    clock = FakeClock(),
                    heartbeatInterval = 5.minutes,
                )

            service.registerIfDue().getOrThrow()
            metadata.deviceName = "Renamed Pixel"
            metadata.platform = DevicePlatform.Desktop
            service.registerIfDue().getOrThrow()

            assertEquals(2, api.registrations.size)
            assertEquals("Renamed Pixel", api.registrations.last().deviceName)
            assertEquals(DevicePlatform.Desktop, api.registrations.last().platform)
        }

    @Test
    fun `cancellation during registration is rethrown and not remembered as success`() =
        runTest {
            val api = GatedDeviceApi()
            api.gate = CompletableDeferred()
            val service =
                DeviceRegistrationService(
                    deviceIdProvider = FixedDeviceId(),
                    metadata = FixedMetadata(),
                    api = api,
                    appVersionName = "1.0",
                    clock = FakeClock(),
                )

            val job = launch { service.registerIfDue() }
            api.entered.await()
            job.cancel()
            job.join()

            assertTrue(job.isCancelled, "cancellation is not converted into a failed Result")
            assertTrue(api.registrations.isEmpty())

            api.gate = null
            assertTrue(service.registerIfDue().isSuccess, "the next cycle still registers")
            assertEquals(1, api.registrations.size)
        }

    @Test
    fun `concurrent unchanged registrations collapse into one request`() =
        runTest {
            val api = GatedDeviceApi()
            api.gate = CompletableDeferred()
            val service =
                DeviceRegistrationService(
                    deviceIdProvider = FixedDeviceId(),
                    metadata = FixedMetadata(),
                    api = api,
                    appVersionName = "1.0",
                    clock = FakeClock(),
                )

            val first = async { service.registerIfDue() }
            api.entered.await()
            val second = async { service.registerIfDue() }
            runCurrent()
            api.gate?.complete(Unit)

            assertTrue(first.await().isSuccess)
            assertTrue(second.await().isSuccess)
            assertEquals(1, api.registrations.size, "the second concurrent caller reuses the first success")
        }

    @Test
    fun `a clock moved backwards does not suppress the heartbeat forever`() =
        runTest {
            val clock = FakeClock(Instant.fromEpochMilliseconds(10 * 60_000))
            val api = RecordingDeviceApi()
            val service =
                DeviceRegistrationService(
                    deviceIdProvider = FixedDeviceId(),
                    metadata = FixedMetadata(),
                    api = api,
                    appVersionName = "1.0",
                    clock = clock,
                    heartbeatInterval = 5.minutes,
                )

            service.registerIfDue().getOrThrow()
            clock.setNow(Instant.fromEpochMilliseconds(0))
            service.registerIfDue().getOrThrow()
            assertEquals(2, api.registrations.size, "a backwards clock still refreshes instead of suppressing")

            clock.advance(5.minutes)
            service.registerIfDue().getOrThrow()
            assertEquals(3, api.registrations.size, "the normal interval resumes from the new clock")
        }
}
