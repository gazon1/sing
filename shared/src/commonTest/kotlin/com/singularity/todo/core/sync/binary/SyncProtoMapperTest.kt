package com.singularity.todo.core.sync.binary

import com.singularity.todo.core.sync.BatchPushRequest
import com.singularity.todo.core.sync.BatchPushResponse
import com.singularity.todo.core.sync.BatchRejection
import com.singularity.todo.core.sync.DeltaPatch
import com.singularity.todo.core.sync.DocType
import com.singularity.todo.core.sync.FieldChange
import com.singularity.todo.core.sync.FieldOp
import com.singularity.todo.core.sync.Hlc
import com.singularity.todo.core.sync.ParsedEvent
import com.singularity.todo.core.sync.PatchResult
import com.singularity.todo.core.sync.ProfileSnapshot
import com.singularity.todo.core.sync.SyncEvent
import com.singularity.todo.core.sync.SyncEventType
import com.singularity.todo.core.sync.SyncEventsPage
import com.singularity.todo.core.sync.SyncProtocolViolation
import com.singularity.todo.core.sync.toRpcPayload
import com.singularity.todo.sync.proto.v1.toJsonOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.singularity.todo.sync.proto.v1.PushRequest as ProtoPushRequest

/**
 * The protocol's own model, and the contract's.
 *
 * The mapping is where a transport changes what a request means, and it does
 * it silently: a field that is absent on one side and empty on the other is a
 * request that says something different. So the tests here are about the
 * states that must stay apart - absent, default, and explicit - and about the
 * numbers that a JSON number cannot carry exactly.
 *
 * They live in `commonTest`, so they run on BOTH targets: the JVM and the
 * Android host test. A mapping that only holds on one of them is a mapping the
 * contract cannot claim.
 */
@Tag("fast")
@OptIn(ExperimentalSerializationApi::class)
class SyncProtoMapperTest {
    @Test
    fun `a batch of patches survives the round trip`() {
        val request =
            BatchPushRequest(
                deviceId = "device-1",
                profileId = "profile-1",
                patches =
                    listOf(
                        DeltaPatch(
                            patchId = "patch-1",
                            entityId = "task-1",
                            entityType = DocType.Task,
                            baseVersion = 7,
                            protocolVersion = 1,
                            ops = listOf(FieldChange("title", FieldOp.SET, JsonPrimitive("Buy milk"))),
                            hlc = Hlc("1700000000000:3:device-1"),
                            timestampMs = 1_700_000_000_000,
                            profileId = "profile-1",
                        ),
                    ),
            )

        val roundTripped = request.toProto().toBatchPushRequest()

        assertEquals(request, roundTripped)
    }

    @Test
    fun `the scope of a patch is absent, or named, or the account's`() {
        // Three different statements, and the contract has to keep them apart:
        // absent means the request's scope decides, the empty string is the
        // account scope, and a name is that profile's scope.
        val absent = patch(profileId = null)
        val account = patch(profileId = "")
        val named = patch(profileId = "profile-1")

        assertNull(absent.profile_id, "a patch that says nothing about its scope says nothing")
        assertEquals("", account.profile_id, "the account scope is the empty scope, not an absent one")
        assertEquals("profile-1", named.profile_id)

        assertNull(absent.toDeltaPatch().profileId)
        assertEquals("", account.toDeltaPatch().profileId)
        assertEquals("profile-1", named.toDeltaPatch().profileId)
    }

    @Test
    fun `a field operation says which kind of operation it is`() {
        val operations =
            listOf(
                FieldChange("title", FieldOp.SET, JsonPrimitive("Buy milk")),
                FieldChange("title", FieldOp.UNSET),
                FieldChange("tags", FieldOp.APPEND, JsonPrimitive("home")),
                FieldChange("tags", FieldOp.REMOVE, JsonPrimitive("home")),
            )

        val roundTripped = operations.map { it.toProto().toFieldChange() }

        assertEquals(operations, roundTripped)
    }

    @Test
    fun `a set operation tells an absent value from a null one`() {
        // The two are different statements about the row, and the JSON
        // transport keeps them apart too - it writes a null for the second and
        // leaves the key out for the first.
        val absent = FieldChange("title", FieldOp.SET).toProto()
        val nullValue = FieldChange("title", FieldOp.SET, JsonNull).toProto()

        assertNull(absent.set_operation?.field_value, "a set operation that states no value states none")
        assertTrue(
            nullValue.set_operation?.field_value?.toJsonOrNull() == JsonNull,
            "a set operation whose value is null says the field's value is null",
        )

        assertNull(absent.toFieldChange().value)
        assertTrue(nullValue.toFieldChange().value == JsonNull)
    }

    @Test
    fun `a clock survives the round trip`() {
        val clock = Hlc("1700000000000:3:device-1")

        assertEquals(clock, clock.toProto().toHlc())
    }

    @Test
    fun `a log position survives over the whole range of the type it comes from`() {
        // The server's log position is a signed 64-bit bigint. 2^53 + 1 is the
        // first integer a JSON number cannot carry exactly, so a mapping that
        // went through a double would answer a different position - and a
        // client that resumes from a position the server never issued skips
        // events.
        val positions = listOf(0L, 1L, 9_007_199_254_740_993L, Long.MAX_VALUE, Long.MIN_VALUE)

        positions.forEach { position ->
            val event =
                SyncEvent(
                    serverLsn = position,
                    entityId = "task-1",
                    entityType = DocType.Task,
                    eventType = SyncEventType.UPDATED,
                    data = JsonObject(mapOf("id" to JsonPrimitive("task-1"))),
                    createdAt = position,
                    hlc = Hlc("$position:0:device-1"),
                    protocolVersion = 1,
                    profileId = "profile-1",
                )

            assertEquals(position, event.toProto().server_lsn)
        }
    }

    @Test
    fun `a page of the feed survives the round trip`() {
        val page =
            SyncEventsPage(
                events =
                    listOf(
                        SyncEvent(
                            serverLsn = 12,
                            entityId = "task-1",
                            entityType = DocType.Task,
                            eventType = SyncEventType.CREATED,
                            data = JsonObject(mapOf("id" to JsonPrimitive("task-1"))),
                            createdAt = 1_700_000_000_000,
                            hlc = Hlc("1700000000000:0:device-1"),
                            protocolVersion = 1,
                            profileId = "profile-1",
                        ),
                    ),
                nextLsn = 12,
                hasMore = true,
                protocolViolations =
                    listOf(
                        SyncProtocolViolation(
                            serverLsn = 13,
                            entityTypeKey = "habit",
                            entityId = "habit-1",
                            reason = "this build does not know the type habit",
                            code = "sync.unknown_entity_type",
                        ),
                    ),
            )

        val roundTripped = page.toProto().toSyncEventsPage(sinceLsn = 0)

        assertEquals(page, roundTripped)
    }

    @Test
    fun `an event of a type this build does not know is a violation, not a failure`() {
        val proto =
            SyncEvent(
                serverLsn = 12,
                entityId = "task-1",
                entityType = DocType.Task,
                eventType = SyncEventType.CREATED,
                createdAt = 1,
            ).toProto().copy(entity_type = "habit")

        val parsed = proto.toSyncEventOrViolation()

        assertIs<ParsedEvent.Violation>(parsed)
        assertEquals("sync.unknown_entity_type", parsed.violation.code)
    }

    @Test
    fun `the result of a patch survives the round trip`() {
        val result =
            PatchResult(
                patchId = "patch-1",
                ok = true,
                cached = false,
                conflict = false,
                newVersion = 9,
                newState = JsonObject(mapOf("id" to JsonPrimitive("task-1"))),
                serverState = null,
                error = null,
                lost = false,
            )

        val roundTripped = result.toProto().toPatchResult()

        assertEquals(result, roundTripped)
    }

    @Test
    fun `a refused batch survives the round trip`() {
        val rejection =
            BatchRejection(
                error = "unsupported_protocol_version",
                protocolVersion = 2,
                minProtocolVersion = 1,
                maxProtocolVersion = 1,
                updateRequired = true,
            )

        assertEquals(rejection, rejection.toProto().toBatchRejection())
    }

    @Test
    fun `a snapshot of the account's documents survives the round trip`() {
        val documents =
            listOf(
                JsonObject(
                    mapOf(
                        "id" to JsonPrimitive("profile-1"),
                        "name" to JsonPrimitive("Home"),
                        "colour" to JsonNull,
                    ),
                ),
            )

        val roundTripped =
            ProfileSnapshot(
                documents = documents,
                boundaryLsn = 42L,
            ).toProtoSnapshot().toProfileSnapshot()

        assertEquals(documents, roundTripped.documents)
        assertEquals(42L, roundTripped.boundaryLsn)
    }

    @Test
    fun `the answer to a batch survives the round trip`() {
        val response =
            BatchPushResponse(
                results =
                    listOf(
                        PatchResult(patchId = "patch-1", ok = true, newVersion = 1),
                        PatchResult(patchId = "patch-2", ok = false, error = "too_old"),
                    ),
            )

        val roundTripped = response.toProto()

        assertEquals(response.results.size, roundTripped.results.size)
        assertEquals(response.results[1].error, roundTripped.results[1].toPatchResult().error)
        assertTrue(roundTripped.rejection == null, "an answer that is not a refusal carries no refusal")
    }

    @Test
    fun `the numbers of a patch keep their digits`() {
        // The document a patch carries is the user's own, and a number in it is
        // as much the user's as the title is. A mapping that rounded a number
        // on the way to the contract would change the row the server writes,
        // and the JSON transport would not have done that.
        val document =
            JsonObject(
                mapOf(
                    "title" to JsonPrimitive("Buy milk"),
                    "priority" to JsonPrimitive(3),
                    "huge" to JsonUnquotedLiteral("9223372036854775808"),
                    "precise" to JsonUnquotedLiteral("0.10000000000000001"),
                    "exponent" to JsonUnquotedLiteral("1e2"),
                    "nested" to JsonObject(mapOf("deep" to JsonUnquotedLiteral("123456789012345678901234567890"))),
                ),
            )
        val change = FieldChange("doc", FieldOp.SET, document)

        val roundTripped = change.toProto().toFieldChange()

        assertEquals(document, roundTripped.value)
    }

    @Test
    fun `the numbers of an event keep their digits`() {
        val data =
            JsonObject(
                mapOf(
                    "id" to JsonPrimitive("task-1"),
                    "amount" to JsonUnquotedLiteral("0.10000000000000001"),
                ),
            )
        val event =
            SyncEvent(
                serverLsn = 12,
                entityId = "task-1",
                entityType = DocType.Task,
                eventType = SyncEventType.UPDATED,
                data = data,
                createdAt = 1_700_000_000_000,
                hlc = Hlc("1700000000000:0:device-1"),
                protocolVersion = 1,
                profileId = "profile-1",
            )

        val roundTripped = event.toProto().toSyncEventOrViolation()

        assertIs<ParsedEvent.Known>(roundTripped)
        assertEquals(data, roundTripped.event.data)
    }

    @Test
    fun `the numbers of a result keep their digits`() {
        val newState =
            JsonObject(
                mapOf(
                    "id" to JsonPrimitive("task-1"),
                    "score" to JsonUnquotedLiteral("9007199254740993"),
                ),
            )
        val result =
            PatchResult(
                patchId = "patch-1",
                ok = true,
                cached = false,
                conflict = false,
                newVersion = 9,
                newState = newState,
                serverState = null,
                error = null,
                lost = false,
            )

        val roundTripped = result.toProto().toPatchResult()

        assertEquals(newState, roundTripped.newState)
    }

    @Test
    fun `the numbers of a snapshot keep their digits`() {
        val documents =
            listOf(
                JsonObject(
                    mapOf(
                        "id" to JsonPrimitive("profile-1"),
                        "weight" to JsonUnquotedLiteral("0.10000000000000001"),
                    ),
                ),
            )

        val roundTripped =
            ProfileSnapshot(
                documents = documents,
                boundaryLsn = 42L,
            ).toProtoSnapshot().toProfileSnapshot()

        assertEquals(documents, roundTripped.documents)
    }

    @Test
    fun `a patch that says nothing about its version keeps saying nothing`() {
        // The server reads an absent version as a LEGACY patch - one that
        // speaks the oldest version it still accepts. Putting the current
        // version in its place would be a claim the patch never made, and the
        // two are different requests as soon as the oldest and the current
        // version are not the same number.
        val legacy = patch(protocolVersion = null)

        assertNull(legacy.protocol_version, "the contract's patch says nothing about its version")
        assertNull(legacy.toDeltaPatch().protocolVersion, "the model's patch says nothing about its version")

        val arguments = batch(legacy.toDeltaPatch()).toRpcPayload()
        val patchOnTheWire = arguments["p_patches"]!!.jsonArray.single().jsonObject
        assertNull(
            patchOnTheWire["protocolVersion"],
            "the arguments must leave the version out, so the server reads the legacy rule",
        )
    }

    @Test
    fun `a patch that names its version keeps it`() {
        val spoken = patch(protocolVersion = 1)

        assertEquals(1, spoken.toDeltaPatch().protocolVersion)

        val arguments = batch(spoken.toDeltaPatch()).toRpcPayload()
        val patchOnTheWire = arguments["p_patches"]!!.jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(1), patchOnTheWire["protocolVersion"])
    }

    @Test
    fun `a patch that names a version the server will refuse keeps it`() {
        // Zero is a version the server reads and refuses: it is outside the
        // accepted range. It is not the same statement as a patch that says
        // nothing, and the transport must not turn one into the other.
        val refused = patch(protocolVersion = 0)

        assertEquals(0, refused.toDeltaPatch().protocolVersion)

        val arguments = batch(refused.toDeltaPatch()).toRpcPayload()
        val patchOnTheWire = arguments["p_patches"]!!.jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(0), patchOnTheWire["protocolVersion"])
    }

    @Test
    fun `the version belongs to the patch and not to the batch`() {
        // The server checks the version of every PATCH, and a batch-level
        // version would be a second place to say it - a place the server
        // never reads. So the batch carries none, and the patch carries the
        // only one there is.
        val request =
            ProtoPushRequest(
                device_id = "device-1",
                profile_id = "profile-1",
                patches = listOf(patch(protocolVersion = 1)),
            )

        val model = request.toBatchPushRequest()

        assertEquals(1, model.patches.single().protocolVersion, "the patch keeps the version")
        assertEquals(
            1,
            model
                .toProto()
                .patches
                .single()
                .protocol_version,
            "and the request keeps it too",
        )
    }

    @Test
    fun `a batch with one refused patch keeps every patch's own version`() {
        // The versions are per patch, and the server refuses the WHOLE batch
        // when one of them is incompatible. The versions therefore have to
        // survive side by side: one that the server accepts and one that it
        // refuses are two different statements, and the second one must not
        // be folded into the first.
        val model =
            BatchPushRequest(
                deviceId = "device-1",
                profileId = "profile-1",
                patches =
                    listOf(
                        DeltaPatch(
                            patchId = "patch-1",
                            entityId = "task-1",
                            entityType = DocType.Task,
                            baseVersion = 0,
                            protocolVersion = 1,
                            ops = listOf(FieldChange("title", FieldOp.SET, JsonPrimitive("Buy milk"))),
                            hlc = Hlc("1700000000000:0:device-1"),
                        ),
                        DeltaPatch(
                            patchId = "patch-2",
                            entityId = "task-2",
                            entityType = DocType.Task,
                            baseVersion = 0,
                            protocolVersion = 0,
                            ops = listOf(FieldChange("title", FieldOp.SET, JsonPrimitive("Sell milk"))),
                            hlc = Hlc("1700000000000:1:device-1"),
                        ),
                    ),
            )

        val arguments = model.toRpcPayload()
        val patchesOnTheWire = arguments["p_patches"]!!.jsonArray.map { it.jsonObject }

        assertEquals(2, patchesOnTheWire.size)
        assertEquals(JsonPrimitive(1), patchesOnTheWire[0]["protocolVersion"])
        assertEquals(JsonPrimitive(0), patchesOnTheWire[1]["protocolVersion"])
        assertNull(
            arguments["protocolVersion"],
            "the batch itself says nothing about a version: the patch is the only source",
        )
    }

    private fun patch(
        profileId: String? = null,
        protocolVersion: Int? = null,
    ): com.singularity.todo.sync.proto.v1.Patch =
        DeltaPatch(
            patchId = "patch-1",
            entityId = "task-1",
            entityType = DocType.Task,
            baseVersion = 0,
            ops = listOf(FieldChange("title", FieldOp.SET, JsonPrimitive("Buy milk"))),
            hlc = Hlc("1700000000000:0:device-1"),
            profileId = profileId,
            protocolVersion = protocolVersion,
        ).toProto()

    /**
     * The batch the arguments are built from.
     *
     * The arguments the database reads are the arguments of a WHOLE batch,
     * so a patch is put into one before it is looked at on the wire.
     */
    private fun batch(patch: DeltaPatch): BatchPushRequest =
        BatchPushRequest(
            deviceId = "device-1",
            profileId = "profile-1",
            patches = listOf(patch),
        )
}
