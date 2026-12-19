package com.singularity.todo.core.sync

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A client writes the fields it knows, and nothing else (#3758).
 *
 * ## The defect this file exists for
 *
 * The patch builder diffs the local document against the **server's** row — the
 * shadow's confirmed state — and the diff is symmetric: a field that is in the base
 * and not in the local document reads as *removed*, and the patch says so with an
 * UNSET.
 *
 * The server's row can carry a field this client has never heard of. A newer client
 * wrote it; this build's model has no place to put it, so it cannot even name it.
 * But the server's allowlist is the newest client's contract, so the field *is*
 * writable there: the UNSET lands and the value is deleted. The user loses a field of
 * their own document because another device ran a newer build — and the client that
 * deleted it never intended to touch it.
 *
 * So absence is not a deletion. A field the client does not know is left alone; a
 * known field the user cleared is still unset, because a null value says that
 * outright.
 *
 * The server half of the guarantee — that an old client's edit leaves a field it
 * never knew alone — is proved in
 * `infra/supabase/tests/2026-12-18-sync-unknown-field-preserved.sql`.
 */
@Tag("fast")
class SyncPatchBuilderUnknownFieldTest {
    private val scope = SyncScope("owner-1", "profile-a")

    /** A minimal entity whose JSON the test controls field by field. */
    private class TestEntity(private val fields: JsonObject) : SyncableEntity {
        override val syncId: String = "entity-1"
        override val docType: DocType = DocType.Task
        override val syncServerVersion: Long = 0
        override val syncHlc: Hlc? = null

        override fun toJson(): JsonObject = fields
    }

    private fun entity(vararg pairs: Pair<String, String?>): TestEntity =
        TestEntity(
            buildJsonObject {
                for ((key, value) in pairs) {
                    if (value == null) put(key, JsonNull) else put(key, JsonPrimitive(value))
                }
            },
        )

    /**
     * The server's row, as the shadow holds it: the confirmed state of a document that
     * a newer client has written fields into.
     */
    private suspend fun seedServerRow(
        shadowDao: FakeSyncShadowDao,
        vararg pairs: Pair<String, String?>,
    ) {
        val json =
            buildJsonObject {
                for ((key, value) in pairs) {
                    if (value == null) put(key, JsonNull) else put(key, JsonPrimitive(value))
                }
            }.toString()
        shadowDao.upsert(
            SyncShadowEntity(
                ownerId = scope.ownerId,
                profileId = scope.profileId,
                entityType = DocType.Task.key,
                entityId = "entity-1",
                confirmedJson = json,
                serverVersion = 1,
            ),
        )
    }

    private fun opsOf(patch: DeltaPatch) = patch.ops.associate { it.field to it.op }

    // ─── The rule ──────────────────────────────────────────────────────────────

    @Test
    fun `a field this client does not know is not unset`() =
        runTest {
            val shadowDao = FakeSyncShadowDao()
            // The server's row carries a field a newer client wrote. This build's
            // model has no such field, so the local document simply does not have it.
            seedServerRow(shadowDao, "title" to "Buy milk", "futureField" to "written by a newer client")

            val patch =
                productionPatchBuilder(shadowDao)
                    .build(entity("title" to "Buy milk"), scope, NOW)

            assertEquals(
                emptyList(),
                patch.ops.map { it.field },
                "a field this client cannot name is not removed by this client's edit — the " +
                    "server's allowlist knows it, so an UNSET here would delete a value the " +
                    "user never touched",
            )
        }

    @Test
    fun `an edit of a known field does not name the field this client does not know`() =
        runTest {
            val shadowDao = FakeSyncShadowDao()
            seedServerRow(shadowDao, "title" to "Buy milk", "futureField" to "written by a newer client")

            val patch =
                productionPatchBuilder(shadowDao)
                    .build(entity("title" to "Buy bread"), scope, NOW)

            assertEquals(setOf("title"), patch.ops.map { it.field }.toSet())
            assertEquals(FieldOp.SET, opsOf(patch)["title"])
        }

    @Test
    fun `a known field the user cleared is still unset`() =
        runTest {
            val shadowDao = FakeSyncShadowDao()
            seedServerRow(shadowDao, "title" to "Buy milk", "description" to "aisle 3")

            val patch =
                productionPatchBuilder(shadowDao)
                    .build(entity("title" to "Buy milk", "description" to null), scope, NOW)

            assertEquals(FieldOp.UNSET, opsOf(patch)["description"])
        }

    @Test
    fun `a known field that disappeared from the document is unset`() =
        runTest {
            val shadowDao = FakeSyncShadowDao()
            seedServerRow(shadowDao, "title" to "Buy milk", "description" to "aisle 3")

            val patch =
                productionPatchBuilder(shadowDao)
                    .build(entity("title" to "Buy milk"), scope, NOW)

            assertEquals(
                FieldOp.UNSET,
                opsOf(patch)["description"],
                "a field the client knows and no longer carries is removed on purpose — the " +
                    "difference from an unknown field is exactly that the client can name it",
            )
        }

    @Test
    fun `a mixed row changes only the fields the client knows`() =
        runTest {
            val shadowDao = FakeSyncShadowDao()
            seedServerRow(
                shadowDao,
                "title" to "Buy milk",
                "description" to "aisle 3",
                "futureField" to "written by a newer client",
            )

            val patch =
                productionPatchBuilder(shadowDao)
                    .build(entity("title" to "Buy bread", "description" to "aisle 3"), scope, NOW)

            assertEquals(
                setOf("title"),
                patch.ops.map { it.field }.toSet(),
                "the known field changed and the unknown one is left alone",
            )
        }

    @Test
    fun `a new entity names only the fields the client knows`() =
        runTest {
            val patch =
                productionPatchBuilder(FakeSyncShadowDao())
                    .build(entity("title" to "Buy milk", "localOnlyField" to "x"), scope, NOW)

            assertEquals(
                setOf("title"),
                patch.ops.map { it.field }.toSet(),
                "a field the contract does not name is not sent — the server would refuse the " +
                    "whole patch for it, and the client has no business writing it",
            )
        }

    @Test
    fun `a patch never names a field the server owns`() =
        runTest {
            val patch =
                productionPatchBuilder(FakeSyncShadowDao())
                    .build(
                        entity(
                            "title" to "Buy milk",
                            "id" to "entity-1",
                            "userId" to "owner-1",
                            "hlc" to "1:0:device-a",
                            "serverVersion" to "3",
                        ),
                        scope,
                        NOW,
                    )

            assertEquals(setOf("title"), patch.ops.map { it.field }.toSet())
        }

    @Test
    fun `every operation names a field the server accepts for this type`() =
        runTest {
            val shadowDao = FakeSyncShadowDao()
            seedServerRow(shadowDao, "title" to "Buy milk", "futureField" to "x")

            val patch =
                productionPatchBuilder(shadowDao)
                    .build(entity("title" to "Buy bread", "description" to null), scope, NOW)

            val writable = SyncContract.serverFieldsFor(DocType.Task).toSet()
            assertTrue(
                patch.ops.all { it.field in writable },
                "the patch names only the fields the server accepts for a task, so it cannot be " +
                    "refused whole for a field it does not know",
            )
        }

    private companion object {
        const val NOW = 1_700_000_000_000L
    }
}
