@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.sync

import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.coroutines.testScope
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.sync.DevicePlatform
import com.singularity.todo.core.sync.DeviceRegistryRepository
import com.singularity.todo.core.sync.DeviceRegistrySnapshot
import com.singularity.todo.core.sync.FakeSyncRepository
import com.singularity.todo.core.sync.FakeSyncScopeProvider
import com.singularity.todo.core.sync.FakeSyncStateRepository
import com.singularity.todo.core.sync.LegacyClientObservation
import com.singularity.todo.core.sync.RegisteredSyncDevice
import com.singularity.todo.core.sync.SyncEngineStatus
import com.singularity.todo.core.sync.SyncScope
import com.singularity.todo.feature.sync.presentation.SyncIntent
import com.singularity.todo.feature.sync.presentation.SyncViewModel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("fast")
class SyncViewModelDevicesTest {
    private val scope = SyncScope("owner-1", "profile-1")

    private class FakeDeviceRegistry : DeviceRegistryRepository {
        var snapshot: DeviceRegistrySnapshot = DeviceRegistrySnapshot(emptyList())
        var loadFailure: Throwable? = null
        var deleteFailure: Throwable? = null
        val deleted = mutableListOf<String>()
        var loadCalls = 0

        override suspend fun load(): Result<DeviceRegistrySnapshot> {
            loadCalls++
            loadFailure?.let { return Result.failure(it) }
            return Result.success(snapshot)
        }

        override suspend fun delete(deviceId: String): Result<Unit> {
            deleteFailure?.let { return Result.failure(it) }
            deleted += deviceId
            return Result.success(Unit)
        }
    }

    private fun device(
        id: String,
        capabilities: Set<String>,
        needsUpdate: Boolean,
        active: Boolean,
        name: String = "Device $id",
        version: String = "1.0",
    ) = RegisteredSyncDevice(
        deviceId = id,
        deviceName = name,
        platform = DevicePlatform.Android,
        appVersion = version,
        protocolVersion = 1,
        capabilities = capabilities,
        missingCapabilities = if (needsUpdate) setOf("profile") else emptySet(),
        needsUpdate = needsUpdate,
        isActive = active,
        lastSeenAt = 1_000L,
        createdAt = 500L,
    )

    private fun createVm(
        repo: FakeSyncRepository = FakeSyncRepository(),
        registry: FakeDeviceRegistry? = null,
        scope: TestScope,
    ): Pair<SyncViewModel, AutoCloseableCoroutineScope> {
        val vmScope = testScope(scope)
        val vm =
            SyncViewModel(
                repository = repo,
                stateRepository = FakeSyncStateRepository(),
                scopeProvider = FakeSyncScopeProvider(this.scope),
                deviceRegistry = registry,
                scope = vmScope,
            )
        scope.runCurrent()
        return vm to vmScope
    }

    @Test
    fun `devices load on screen open and distinguish active outdated from inactive`() =
        runTest {
            val registry =
                FakeDeviceRegistry().apply {
                    snapshot =
                        DeviceRegistrySnapshot(
                            devices =
                                listOf(
                                    device("current", setOf("profile", "task"), needsUpdate = false, active = true),
                                    device("outdated", setOf("task"), needsUpdate = true, active = true),
                                    device("inactive", setOf("task"), needsUpdate = true, active = false),
                                ),
                        )
                }
            val (vm, vmScope) = createVm(registry = registry, scope = this)
            advanceUntilIdle()

            val devices = vm.stateFlow.value.devices
            assertEquals(3, devices.devices.size)
            assertTrue(devices.shouldWarn, "an active outdated device drives the warning")
            assertFalse(devices.devices.single { it.deviceId == "current" }.needsUpdate)
            assertTrue(devices.devices.single { it.deviceId == "outdated" }.needsUpdate)
            assertFalse(devices.devices.single { it.deviceId == "inactive" }.isActive)
            assertTrue(devices.devices.single { it.deviceId == "inactive" }.needsUpdate)
            vmScope.job?.cancel()
        }

    @Test
    fun `only inactive outdated devices do not leave a warning`() =
        runTest {
            val registry =
                FakeDeviceRegistry().apply {
                    snapshot =
                        DeviceRegistrySnapshot(
                            devices = listOf(device("inactive", setOf("task"), needsUpdate = true, active = false)),
                        )
                }
            val (vm, vmScope) = createVm(registry = registry, scope = this)
            advanceUntilIdle()

            assertFalse(vm.stateFlow.value.devices.shouldWarn)
            vmScope.job?.cancel()
        }

    @Test
    fun `a legacy observation is shown separately and warns without inventing a device`() =
        runTest {
            val registry =
                FakeDeviceRegistry().apply {
                    snapshot =
                        DeviceRegistrySnapshot(
                            devices = emptyList(),
                            legacyObservation = LegacyClientObservation(lastSeenAt = 900L),
                        )
                }
            val (vm, vmScope) = createVm(registry = registry, scope = this)
            advanceUntilIdle()

            val devices = vm.stateFlow.value.devices
            assertTrue(devices.devices.isEmpty(), "aggregate legacy activity is not a device row")
            assertNotNull(devices.legacyObservation)
            assertTrue(devices.shouldWarn)
            vmScope.job?.cancel()
        }

    @Test
    fun `warning disappears after capabilities update on refresh`() =
        runTest {
            val registry =
                FakeDeviceRegistry().apply {
                    snapshot =
                        DeviceRegistrySnapshot(
                            devices = listOf(device("phone", setOf("task"), needsUpdate = true, active = true)),
                        )
                }
            val (vm, vmScope) = createVm(registry = registry, scope = this)
            advanceUntilIdle()
            assertTrue(vm.stateFlow.value.devices.shouldWarn)

            registry.snapshot =
                DeviceRegistrySnapshot(
                    devices = listOf(device("phone", setOf("task", "profile"), needsUpdate = false, active = true)),
                )
            vm.onIntent(SyncIntent.RefreshDevices)
            advanceUntilIdle()

            assertFalse(vm.stateFlow.value.devices.shouldWarn)
            assertFalse(
                vm.stateFlow.value.devices.devices
                    .single()
                    .needsUpdate,
            )
            vmScope.job?.cancel()
        }

    @Test
    fun `a status endpoint failure does not break sync state or actions`() =
        runTest {
            val registry = FakeDeviceRegistry().apply { loadFailure = AppError.Network("registry down") }
            val repo = FakeSyncRepository()
            val (vm, vmScope) = createVm(repo = repo, registry = registry, scope = this)
            advanceUntilIdle()

            val state = vm.stateFlow.value
            assertEquals(SyncEngineStatus.Idle, state.status)
            assertNull(state.errorMessage, "the device error is not the sync status error")
            assertNotNull(state.devices.errorMessage)
            assertTrue(state.devices.devices.isEmpty())

            vm.onIntent(SyncIntent.SyncNow)
            advanceUntilIdle()
            assertEquals(1, repo.syncOnceCallCount, "ordinary sync still runs")
            vmScope.job?.cancel()
        }

    @Test
    fun `deleting a device removes it on success and keeps it with an error on failure`() =
        runTest {
            val registry =
                FakeDeviceRegistry().apply {
                    snapshot =
                        DeviceRegistrySnapshot(
                            devices =
                                listOf(
                                    device("phone", setOf("task"), needsUpdate = true, active = true),
                                    device("tablet", setOf("task", "profile"), needsUpdate = false, active = true),
                                ),
                        )
                }
            val (vm, vmScope) = createVm(registry = registry, scope = this)
            advanceUntilIdle()

            vm.onIntent(SyncIntent.RequestDeviceDeletion("phone"))
            assertEquals(
                "phone",
                vm.stateFlow.value.devices.pendingDeletion
                    ?.deviceId,
            )
            registry.deleteFailure = AppError.Network("server refused")
            vm.onIntent(SyncIntent.ConfirmDeviceDeletion)
            advanceUntilIdle()
            assertEquals(
                listOf("phone", "tablet"),
                vm.stateFlow.value.devices.devices
                    .map { it.deviceId },
            )
            assertNotNull(vm.stateFlow.value.devices.errorMessage)
            assertNull(vm.stateFlow.value.devices.pendingDeletion)
            assertTrue(registry.deleted.isEmpty(), "a failed delete must not remove the local row")

            registry.deleteFailure = null
            vm.onIntent(SyncIntent.RequestDeviceDeletion("phone"))
            vm.onIntent(SyncIntent.ConfirmDeviceDeletion)
            advanceUntilIdle()
            assertEquals(
                listOf("tablet"),
                vm.stateFlow.value.devices.devices
                    .map { it.deviceId },
            )
            assertEquals(listOf("phone"), registry.deleted)
            vmScope.job?.cancel()
        }

    @Test
    fun `stale data is marked when a refresh fails after a successful load`() =
        runTest {
            val registry =
                FakeDeviceRegistry().apply {
                    snapshot =
                        DeviceRegistrySnapshot(
                            devices = listOf(device("phone", setOf("task"), needsUpdate = false, active = true)),
                        )
                }
            val (vm, vmScope) = createVm(registry = registry, scope = this)
            advanceUntilIdle()
            registry.loadFailure = AppError.Network("network lost")
            vm.onIntent(SyncIntent.RefreshDevices)
            advanceUntilIdle()

            val devices = vm.stateFlow.value.devices
            assertEquals(1, devices.devices.size, "last known devices stay visible")
            assertTrue(devices.isStale, "the UI is told they are not fresh")
            assertNotNull(devices.errorMessage)
            vmScope.job?.cancel()
        }
}
