package com.singularity.todo.core.sync

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Tag("fast")
class SyncCapabilitiesTest {
    private class RecordingRpc(private val respond: (String, JsonObject) -> String) : SyncRpc {
        val calls = mutableListOf<Pair<String, JsonObject>>()

        override suspend fun call(
            function: String,
            params: JsonObject,
        ): String {
            calls += function to params
            return respond(function, params)
        }
    }

    @Test
    fun `legacy capabilities do not contain Profile`() {
        assertFalse(DocType.Profile in SyncContract.LEGACY_CAPABILITIES)
        assertEquals(
            docTypesExceptProfile(),
            SyncContract.LEGACY_CAPABILITIES,
            "legacy is exactly the six types that existed before the profile document",
        )
    }

    @Test
    fun `current capabilities contain Profile`() {
        assertTrue(DocType.Profile in SyncContract.CURRENT_CAPABILITIES)
        assertEquals(DocType.entries.toSet(), SyncContract.CURRENT_CAPABILITIES)
    }

    @Test
    fun `capabilities serialize to the sorted wire key array`() {
        val keys = SyncContract.wireCapabilityKeys(SyncContract.CURRENT_CAPABILITIES)
        assertEquals(
            listOf("note", "profile", "project", "tag", "tag_group", "task", "time_entry"),
            keys,
        )
        assertEquals(
            SyncContract.CURRENT_CAPABILITIES,
            SyncContract.capabilitiesFromWire(keys + "future_unknown"),
        )
    }

    @Test
    fun `the server freshness window matches the Kotlin contract`() {
        val root =
            File(
                System.getProperty("commonMain.root")
                    ?: error("commonMain.root is not set"),
            ).parentFile.parentFile.parentFile.parentFile
        val sql =
            File(root, "infra/supabase/migrations/2026-12-17-sync-capabilities-devices.sql")
                .readText()
        assertTrue(
            "interval '${SyncContract.DEVICE_ACTIVE_WINDOW_DAYS} days'" in sql,
            "the SQL active window must match SyncContract.DEVICE_ACTIVE_WINDOW_DAYS",
        )
    }

    @Test
    fun `a new client sends its capabilities and reads the cursor page`() =
        runTest {
            val exactNext = 9_007_199_254_740_993L
            val rpc =
                RecordingRpc { _, _ ->
                    """{"events":[{"serverLsn":7,"entityId":"e1","entityType":"task",
                        "eventType":"created","data":{"title":"t"},"serverTs":1700000000000}],
                        "nextLsn":$exactNext,"hasMore":true}"""
                }
            val client = SupabaseSyncApiClient(rpc)

            val page = client.getEventsSincePage(10, limit = 25, capabilities = SyncContract.CURRENT_CAPABILITIES)

            assertEquals(1, page.events.size)
            assertEquals(exactNext, page.nextLsn)
            assertTrue(page.hasMore)
            val params = rpc.calls.single().second
            assertEquals(
                setOf("p_since_lsn", "p_limit", "p_capabilities"),
                params.keys,
            )
            assertEquals(
                SyncContract.wireCapabilityKeys(SyncContract.CURRENT_CAPABILITIES),
                (params.getValue("p_capabilities") as JsonArray).map { (it as JsonPrimitive).content },
            )
        }

    @Test
    fun `an unknown type on a page becomes a reported violation without losing valid events`() =
        runTest {
            val rpc =
                RecordingRpc { _, _ ->
                    """{"events":[
                        {"serverLsn":5,"entityId":"bad","entityType":"habit","eventType":"created","data":{}},
                        {"serverLsn":6,"entityId":"ok","entityType":"task","eventType":"created","data":{"title":"ok"}}
                    ],"nextLsn":6,"hasMore":false}"""
                }
            val page =
                SupabaseSyncApiClient(rpc).getEventsSincePage(
                    0,
                    capabilities = SyncContract.CURRENT_CAPABILITIES,
                )

            assertEquals(listOf("ok"), page.events.map { it.entityId })
            val violation = page.protocolViolations.single()
            assertEquals(5L, violation.serverLsn)
            assertEquals("habit", violation.entityTypeKey)
            assertEquals("sync.unknown_entity_type", violation.code)
        }

    @Test
    fun `device registration and registry RPCs use the wire contract`() =
        runTest {
            val rpc =
                RecordingRpc { function, _ ->
                    when (function) {
                        "sync_register_device" -> {
                            """{"registered":true}"""
                        }

                        "sync_list_devices" -> {
                            """{"devices":[{
                                "deviceId":"d1","deviceName":"Phone","platform":"android",
                                "appVersion":"1.2.3","protocolVersion":1,
                                "capabilities":["task","note","project","tag","tag_group","time_entry"],
                                "missingCapabilities":["profile"],
                                "needsUpdate":true,"active":true,
                                "lastSeenAt":1000,"createdAt":500
                            }],"legacyObservation":{"lastSeenAt":900}}"""
                        }

                        "sync_delete_device" -> {
                            """{"deleted":true}"""
                        }

                        "sync_profile_snapshot" -> {
                            """{"profiles":[{"id":"p1","deletedAt":"2026-01-01T00:00:00Z"}]}"""
                        }

                        else -> {
                            error("unexpected RPC $function")
                        }
                    }
                }
            val client = SupabaseSyncApiClient(rpc)
            val registration =
                DeviceRegistration(
                    deviceId = "device-1",
                    deviceName = "Phone",
                    platform = DevicePlatform.Android,
                    appVersion = "1.2.3",
                    protocolVersion = 1,
                    capabilities = SyncContract.wireCapabilityKeys(SyncContract.LEGACY_CAPABILITIES).toSet(),
                )

            client.registerDevice(registration)
            val snapshot = client.listDevices()
            assertTrue(client.deleteDevice("d1"))
            val profiles = client.getProfileSnapshot()

            val registerParams = rpc.calls.first().second
            assertEquals("device-1", (registerParams.getValue("p_device_id") as JsonPrimitive).content)
            assertEquals("android", (registerParams.getValue("p_platform") as JsonPrimitive).content)
            assertEquals("1.2.3", (registerParams.getValue("p_app_version") as JsonPrimitive).content)
            assertEquals(
                SyncContract.wireCapabilityKeys(SyncContract.LEGACY_CAPABILITIES),
                (registerParams.getValue("p_capabilities") as JsonArray).map { (it as JsonPrimitive).content },
            )

            val device = snapshot.devices.single()
            assertEquals("d1", device.deviceId)
            assertEquals(DevicePlatform.Android, device.platform)
            assertTrue(device.needsUpdate)
            assertTrue(device.isActive)
            assertEquals(setOf("profile"), device.missingCapabilities)
            assertEquals(900L, snapshot.legacyObservation?.lastSeenAt)
            assertEquals(
                "d1",
                (
                    rpc.calls
                        .single { it.first == "sync_delete_device" }
                        .second
                        .getValue("p_device_id") as JsonPrimitive
                ).content,
            )
            assertEquals(1, profiles.documents.size)
            assertEquals("p1", (profiles.documents.single().getValue("id") as JsonPrimitive).content)
            assertEquals(0L, profiles.boundaryLsn, "a server that states no boundary supersedes nothing")
            assertEquals("sync_profile_snapshot", rpc.calls.last().first)
        }

    @Test
    fun `the profile snapshot reads the boundary the server states`() =
        runTest {
            // The boundary is what tells the client which of the feed's events the
            // snapshot already carries. A server that states it is the case that
            // matters; the one that does not is answered with zero, which supersedes
            // nothing (the old behaviour).
            val rpc =
                RecordingRpc { _, _ ->
                    """{"profiles":[{"id":"p1"}],"boundaryLsn":42}"""
                }

            val snapshot = SupabaseSyncApiClient(rpc).getProfileSnapshot()

            assertEquals(42L, snapshot.boundaryLsn)
            assertEquals(1, snapshot.documents.size)
        }

    private fun docTypesExceptProfile(): Set<DocType> =
        setOf(
            DocType.Task,
            DocType.Note,
            DocType.Project,
            DocType.Tag,
            DocType.TagGroup,
            DocType.TimeEntry,
        )
}
