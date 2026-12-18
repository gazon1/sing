package com.singularity.todo.core.sync

import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.SharedSyncClient
import com.singularity.todo.test.fakes.SharedSyncServer
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

@Tag("fast")
class SyncCapabilitiesDeviceRegistryTest {
    private val now = Instant.fromEpochMilliseconds(1_760_000_000_000)

    private fun legacyKeys() = SyncContract.wireCapabilityKeys(SyncContract.LEGACY_CAPABILITIES).toSet()

    private fun currentKeys() = SyncContract.wireCapabilityKeys(SyncContract.CURRENT_CAPABILITIES).toSet()

    private fun registration(
        id: String,
        capabilities: Set<String>,
        platform: DevicePlatform = DevicePlatform.Android,
        version: String = "1.0",
    ) = DeviceRegistration(
        deviceId = id,
        deviceName = "Device $id",
        platform = platform,
        appVersion = version,
        protocolVersion = SyncContract.CURRENT_PROTOCOL_VERSION,
        capabilities = capabilities,
    )

    @Test
    fun `a legacy client gets only legacy events and a current client gets profile too`() =
        runTest {
            val server = SharedSyncServer()
            val a: SharedSyncClient = server.client(ACCOUNT)
            val b: SharedSyncClient = server.client(ACCOUNT)

            a.registerDevice(registration("device-a", legacyKeys()))
            b.registerDevice(registration("device-b", currentKeys(), DevicePlatform.Desktop, "2.0"))

            val profilePatch =
                profilePatch(
                    "p-profile",
                    ProfileId("work"),
                    name = "Work",
                    clock = Hlc.of(1_000, 0, "device-b"),
                )
            val taskPatch =
                taskPatch(
                    "p-task",
                    "task-1",
                    clock = Hlc.of(2_000, 0, "device-b"),
                )
            b.batchPush(pushRequest(b, listOf(profilePatch, taskPatch), profile = "default", index = 1))

            val legacyPage =
                a.getEventsSincePage(0, 100, SyncContract.LEGACY_CAPABILITIES)
            assertEquals(listOf("task-1"), legacyPage.events.map { it.entityId })
            assertTrue(
                legacyPage.events.none { it.entityType == DocType.Profile },
                "a legacy client must never receive a profile event",
            )

            val currentPage =
                b.getEventsSincePage(0, 100, SyncContract.CURRENT_CAPABILITIES)
            assertEquals(
                setOf("work", "task-1"),
                currentPage.events.map { it.entityId }.toSet(),
            )

            val snapshot = b.listDevices()
            assertEquals(2, snapshot.devices.size)
            val deviceA = snapshot.devices.single { it.deviceId == "device-a" }
            assertTrue(deviceA.needsUpdate)
            assertTrue(deviceA.isActive)
            assertTrue("profile" in deviceA.missingCapabilities)
            assertEquals(legacyKeys(), deviceA.capabilities)
            assertTrue(snapshot.shouldWarn)
            val deviceB = snapshot.devices.single { it.deviceId == "device-b" }
            assertFalse(deviceB.needsUpdate)
            assertTrue(deviceB.missingCapabilities.isEmpty())
        }

    @Test
    fun `updating a device's capabilities clears the warning and it receives profile events`() =
        runTest {
            val server = SharedSyncServer()
            val a = server.client(ACCOUNT)
            val b = server.client(ACCOUNT)
            a.registerDevice(registration("device-a", legacyKeys()))
            b.registerDevice(registration("device-b", currentKeys()))
            assertTrue(b.listDevices().shouldWarn)

            a.registerDevice(registration("device-a", currentKeys(), version = "2.0"))
            val snapshot = b.listDevices()
            assertFalse(snapshot.shouldWarn)
            val updated = snapshot.devices.single { it.deviceId == "device-a" }
            assertFalse(updated.needsUpdate)
            assertEquals("2.0", updated.appVersion)
            assertEquals(1, snapshot.devices.count { it.deviceId == "device-a" })
            assertFalse(snapshot.shouldWarn)
            assertFalse(snapshot.hasActiveOutdatedDevice)

            b.batchPush(
                pushRequest(
                    b,
                    listOf(
                        profilePatch(
                            "p-profile-2",
                            ProfileId("work"),
                            name = "Work 2",
                            clock = Hlc.of(3_000, 0, "device-b"),
                        ),
                    ),
                    profile = "default",
                    index = 2,
                ),
            )
            val page = a.getEventsSincePage(0, 100, SyncContract.CURRENT_CAPABILITIES)
            assertTrue(page.events.any { it.entityType == DocType.Profile && it.entityId == "work" })
        }

    @Test
    fun `pagination advances over unsupported events without returning empty pages forever`() =
        runTest {
            val server = SharedSyncServer()
            val client = server.client(ACCOUNT)
            val patches =
                listOf(
                    profilePatch("p1", ProfileId("p1"), "One", Hlc.of(1_000, 0, "d")),
                    profilePatch("p2", ProfileId("p2"), "Two", Hlc.of(2_000, 0, "d")),
                    taskPatch("p3", "task-1", Hlc.of(3_000, 0, "d")),
                )
            client.batchPush(pushRequest(client, patches, profile = "default", index = 1))

            val first = client.getEventsSincePage(0, 2, SyncContract.LEGACY_CAPABILITIES)
            assertTrue(first.events.isEmpty(), "the first window holds only unsupported profile events")
            assertTrue(first.nextLsn > 0)
            assertTrue(first.hasMore)

            val second = client.getEventsSincePage(first.nextLsn, 2, SyncContract.LEGACY_CAPABILITIES)
            assertEquals(listOf("task-1"), second.events.map { it.entityId })
            assertFalse(second.hasMore)
        }

    @Test
    fun `an old client without device id is an aggregate observation that expires`() =
        runTest {
            val clock = FakeClock(now)
            val server = SharedSyncServer(clock)
            val oldClient = server.client(ACCOUNT)
            val currentClient = server.client(ACCOUNT)

            // The old RPC shape is what an already-released client calls.
            oldClient.getEventsSince(0)

            val beforeRegistration = currentClient.listDevices()
            assertNotNull(beforeRegistration.legacyObservation)
            assertTrue(beforeRegistration.shouldWarn)
            assertTrue(
                beforeRegistration.devices.isEmpty(),
                "an unknown old client is not invented as a registered device",
            )

            // Another installation's registration and capabilities handshake must
            // not erase the account-level legacy observation.
            currentClient.registerDevice(registration("device-b", currentKeys()))
            val afterFirstHandshake = currentClient.listDevices()
            assertEquals(1, afterFirstHandshake.devices.size)
            assertNotNull(
                afterFirstHandshake.legacyObservation,
                "a new installation's handshake does not clear the aggregate legacy fact",
            )
            assertTrue(afterFirstHandshake.shouldWarn)

            server.client(ACCOUNT).registerDevice(registration("device-c", currentKeys()))
            val afterSecondInstallation = currentClient.listDevices()
            assertEquals(2, afterSecondInstallation.devices.size)
            assertNotNull(afterSecondInstallation.legacyObservation)

            currentClient.registerDevice(registration("device-b", currentKeys(), version = "2.0"))
            assertNotNull(currentClient.listDevices().legacyObservation)

            clock.advance((SyncContract.DEVICE_ACTIVE_WINDOW_DAYS + 1).days)
            val expired = currentClient.listDevices()
            assertNull(expired.legacyObservation, "an expired legacy observation no longer warns")
            assertFalse(expired.shouldWarn)
            assertEquals(2, expired.devices.size)
        }

    @Test
    fun `an offline device becomes inactive and returning reactivates its status`() =
        runTest {
            val clock = FakeClock(now)
            val server = SharedSyncServer(clock)
            val client = server.client(ACCOUNT)
            client.registerDevice(registration("device-a", legacyKeys()))

            clock.advance((SyncContract.DEVICE_ACTIVE_WINDOW_DAYS + 1).days)
            val inactive = client.listDevices().devices.single()
            assertFalse(inactive.isActive, "a device long offline is marked inactive")
            assertTrue(inactive.needsUpdate, "inactivity does not erase its capability gap")
            assertFalse(
                client.listDevices().shouldWarn,
                "an inactive legacy device does not keep a warning alive forever",
            )

            client.registerDevice(registration("device-a", legacyKeys()))
            val active = client.listDevices().devices.single()
            assertTrue(active.isActive)
            assertTrue(client.listDevices().shouldWarn)

            client.registerDevice(registration("device-a", currentKeys()))
            val updated = client.listDevices()
            assertTrue(updated.devices.single().isActive)
            assertFalse(updated.devices.single().needsUpdate)
            assertFalse(updated.shouldWarn)
        }

    @Test
    fun `device registry is isolated per account and deleting only removes the named row`() =
        runTest {
            val server = SharedSyncServer()
            val accountA = server.client(ACCOUNT)
            val accountB = server.client(OTHER_ACCOUNT)
            accountA.registerDevice(registration("device-a", currentKeys()))
            accountB.registerDevice(registration("device-b", currentKeys()))

            assertEquals(listOf("device-a"), accountA.listDevices().devices.map { it.deviceId })
            assertEquals(listOf("device-b"), accountB.listDevices().devices.map { it.deviceId })

            assertFalse(accountB.deleteDevice("device-a"))
            assertEquals(listOf("device-a"), accountA.listDevices().devices.map { it.deviceId })

            // The same device id in another account is a separate row, not a claim
            // on the first account's device.
            accountB.registerDevice(registration("device-a", currentKeys()))
            val accountADevice = accountA.listDevices().devices.single { it.deviceId == "device-a" }
            assertEquals(1, accountA.listDevices().devices.size)
            assertFalse(accountADevice.needsUpdate)
            assertEquals(
                listOf("device-a", "device-b"),
                accountB
                    .listDevices()
                    .devices
                    .map { it.deviceId }
                    .sorted(),
            )

            assertTrue(accountA.deleteDevice("device-a"))
            assertTrue(accountA.listDevices().devices.isEmpty())
            assertEquals(
                listOf("device-a", "device-b"),
                accountB
                    .listDevices()
                    .devices
                    .map { it.deviceId }
                    .sorted(),
            )
        }

    @Test
    fun `deleting a device removes only the registry row, not synced events`() =
        runTest {
            val server = SharedSyncServer()
            val client = server.client(ACCOUNT)
            client.registerDevice(registration("device-a", currentKeys()))
            client.batchPush(
                pushRequest(
                    client,
                    listOf(taskPatch("p-survive", "task-survive", Hlc.of(1_000, 0, "device-a"))),
                    profile = "default",
                    index = 9,
                ),
            )
            assertTrue(
                client
                    .getEventsSincePage(0, 100, SyncContract.CURRENT_CAPABILITIES)
                    .events
                    .any { it.entityId == "task-survive" },
            )

            assertTrue(client.deleteDevice("device-a"))
            assertTrue(client.listDevices().devices.isEmpty())
            assertTrue(
                client
                    .getEventsSincePage(0, 100, SyncContract.CURRENT_CAPABILITIES)
                    .events
                    .any { it.entityId == "task-survive" },
                "removing a registry entry must not remove sync history or documents",
            )
        }

    @Test
    fun `deleting a device is reversible by its next heartbeat and repeated delete is false`() =
        runTest {
            val server = SharedSyncServer()
            val client = server.client(ACCOUNT)
            client.registerDevice(registration("device-a", legacyKeys()))

            assertTrue(client.deleteDevice("device-a"))
            assertFalse(client.deleteDevice("device-a"))
            assertTrue(client.listDevices().devices.isEmpty())

            // A still-running device's next heartbeat legitimately registers it again.
            client.registerDevice(registration("device-a", currentKeys(), version = "2.0"))
            val devices = client.listDevices().devices
            assertEquals(1, devices.size)
            assertEquals("device-a", devices.single().deviceId)
            assertEquals("2.0", devices.single().appVersion)
            assertTrue(devices.single().isActive)
            assertFalse(devices.single().needsUpdate)
        }

    @Test
    fun `deleting a device does not clear the aggregate legacy observation`() =
        runTest {
            val server = SharedSyncServer()
            val oldClient = server.client(ACCOUNT)
            val currentClient = server.client(ACCOUNT)
            oldClient.getEventsSince(0)
            currentClient.registerDevice(registration("device-a", currentKeys()))

            assertTrue(currentClient.deleteDevice("device-a"))

            val snapshot = currentClient.listDevices()
            assertTrue(snapshot.devices.isEmpty())
            assertNotNull(snapshot.legacyObservation, "the legacy observation is separate from the registry")
            assertTrue(snapshot.shouldWarn)
        }

    @Test
    fun `two concurrent registrations of one device collapse onto one row`() =
        runTest {
            val server = SharedSyncServer()
            val client = server.client(ACCOUNT)

            client.registerDevice(registration("same", legacyKeys()))
            client.registerDevice(registration("same", currentKeys(), version = "3.0"))

            val devices = client.listDevices().devices
            assertEquals(1, devices.size)
            assertEquals("3.0", devices.single().appVersion)
            assertEquals(currentKeys(), devices.single().capabilities)
        }

    private fun pushRequest(
        client: SharedSyncClient,
        patches: List<DeltaPatch>,
        profile: String,
        index: Int,
    ): BatchPushRequest =
        BatchPushRequest(
            deviceId = "device-${client.hashCode()}",
            profileId = profile,
            patches = patches.mapIndexed { i, patch -> patch.copy(patchId = "${patch.patchId}-$index-$i") },
        )

    private fun profilePatch(
        patchId: String,
        id: ProfileId,
        name: String,
        clock: Hlc,
    ): DeltaPatch =
        DeltaPatch(
            patchId = patchId,
            entityId = id.value,
            entityType = DocType.Profile,
            baseVersion = 0L,
            ops =
                listOf(
                    FieldChange("name", FieldOp.SET, JsonPrimitive(name)),
                    FieldChange("colorIdx", FieldOp.SET, JsonPrimitive(0)),
                    FieldChange("isDefault", FieldOp.SET, JsonPrimitive(false)),
                    FieldChange("createdAt", FieldOp.SET, JsonPrimitive("2026-01-01T00:00:00Z")),
                    FieldChange("updatedAt", FieldOp.SET, JsonPrimitive("2026-01-01T00:00:00Z")),
                ),
            hlc = clock,
            profileId = "",
        )

    private fun taskPatch(
        patchId: String,
        id: String,
        clock: Hlc,
    ): DeltaPatch =
        DeltaPatch(
            patchId = patchId,
            entityId = id,
            entityType = DocType.Task,
            baseVersion = 0L,
            ops = listOf(FieldChange("title", FieldOp.SET, JsonPrimitive("Task"))),
            hlc = clock,
            profileId = "default",
        )

    private companion object {
        const val ACCOUNT = "account-a"
        const val OTHER_ACCOUNT = "account-b"
    }
}
