package com.singularity.todo.core.sync

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@Tag("fast")
class ProfileLifecycleApiTest {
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
    fun `changes keep the 64-bit lifecycle cursor and tombstone field exact`() =
        runTest {
            val exact = 9_007_199_254_740_993L
            val rpc =
                RecordingRpc { _, _ ->
                    """[{"profileId":"work","name":"Work","colorIdx":2,"isDefault":false,
                    "createdAt":10,"updatedAt":20,"deletedAt":30,"lifecycleLsn":$exact}]"""
                }

            val change = SupabaseProfileLifecycleApi(rpc).changesSince(0).single()

            assertEquals(exact, change.lifecycleLsn)
            assertEquals(30L, change.deletedAt)
            assertEquals("work", change.profileId)
        }

    @Test
    fun `upsert sends the complete profile and operation id`() =
        runTest {
            val rpc = RecordingRpc { _, _ -> """{"profileId":"work","lifecycleLsn":5}""" }

            SupabaseProfileLifecycleApi(rpc).upsert(
                "op-1",
                ProfileLifecycleProfile(
                    id = "work",
                    name = "Work",
                    emoji = "💼",
                    colorIdx = 2,
                    isDefault = false,
                    createdAt = 10,
                    updatedAt = 20,
                ),
            )

            val params = rpc.calls.single().second
            assertEquals("op-1", params.getValue("p_operation_id").jsonPrimitive.content)
            val profile = (params.getValue("p_profile") as JsonObject)
            assertEquals("work", profile.getValue("id").jsonPrimitive.content)
            assertEquals("20", profile.getValue("updatedAt").jsonPrimitive.content)
        }

    @Test
    fun `delete sends no owner supplied by the caller`() =
        runTest {
            val rpc = RecordingRpc { _, _ -> """{"profileId":"work","deletedAt":30,"lifecycleLsn":6}""" }

            val result = SupabaseProfileLifecycleApi(rpc).delete("op-2", "work")

            assertEquals(6L, result.lifecycleLsn)
            assertEquals(
                setOf("p_operation_id", "p_profile_id"),
                rpc.calls
                    .single()
                    .second.keys,
            )
            assertNull(rpc.calls.single().second["p_owner_id"])
        }

    @Test
    fun `a list response is parsed as lifecycle changes, not document events`() =
        runTest {
            val rpc = RecordingRpc { _, _ -> "[]" }

            val changes = SupabaseProfileLifecycleApi(rpc).changesSince(7, 25)

            assertEquals(emptyList(), changes)
            val params = rpc.calls.single().second
            assertEquals("7", params.getValue("p_since_lsn").jsonPrimitive.content)
            assertEquals("25", params.getValue("p_limit").jsonPrimitive.content)
        }
}
