package com.singularity.todo.core.sync

import com.singularity.todo.core.sync.binary.ProtobufSyncApiClient
import com.singularity.todo.test.helpers.MutableClock
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The push guarantee, over the binary wire.
 *
 * ## What is being claimed
 *
 * That the contract of ADR
 * `2026-12-21-a-terminally-rejected-change-is-kept-and-never-resent` holds on
 * the second wire as well as on the first: a change the server refuses for good
 * is kept, it is not offered again, and the user is told about it.
 *
 * ## Why the wire matters here
 *
 * The contract test in the ingress module proves that the two wires answer the
 * same thing. It proves it for the ANSWER. This proves it for the CONSEQUENCE:
 * the reason the server gave travels as a code, the code is what decides
 * whether a refusal is terminal, and the terminal refusal is what puts the
 * change on the shelf instead of back on the queue.
 *
 * So the test drives the engine through the real Protobuf client, over the real
 * contract, with only the server behind the wire a stand-in. A mapper that
 * dropped the reason would turn a terminal refusal into an unknown one, and an
 * unknown one is retried - the change would go back on the queue and be offered
 * again, which is the opposite of what the ADR says.
 */
@Tag("slow")
@Tag("slow:data")
class SyncBinaryWirePushTest {
    @Test
    fun `a change the server refuses for good over the binary wire is kept with its reason`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                fixture.db.syncOutboxDao().insert(SyncReliabilitySeed.patch(scope, "refused"))

                val transport = SyncBinaryWireTransport(refusal = "too_old")
                fixture.engine(this, ProtobufSyncApiClient(transport), MutableClock(), active = scope).syncOnce()

                val rejected = fixture.db.syncDeadLetterDao().rejectedForOwner(scope.ownerId)
                assertEquals(1, rejected.size, "the refused change is kept, not thrown away")
                val row = rejected.single()
                assertEquals("too_old", row.lastError, "the reason survives the binary wire")
                assertEquals(scope.ownerId, row.ownerId)
                assertEquals(scope.profileId, row.profileId)
                assertEquals(
                    0,
                    fixture.db.syncOutboxDao().countForOwner(scope.ownerId),
                    "the queue does not keep a patch the server refused",
                )
            }
        }

    @Test
    fun `a change refused over the binary wire is not offered to the server again`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                fixture.db.syncOutboxDao().insert(SyncReliabilitySeed.patch(scope, "refused"))

                val transport = SyncBinaryWireTransport(refusal = "not_found")
                val clock = MutableClock()
                fixture.engine(this, ProtobufSyncApiClient(transport), clock, active = scope).syncOnce()

                // The next cycle reaches the wire, and the refused bytes are not
                // offered again: they wait for the user on the shelf.
                fixture.engine(this, ProtobufSyncApiClient(transport), clock, active = scope).syncOnce()

                assertEquals(
                    1,
                    transport.pushes.size,
                    "a refused change must not be offered to the server again",
                )
                assertEquals(
                    1,
                    fixture.db
                        .syncDeadLetterDao()
                        .rejectedForOwner(scope.ownerId)
                        .size,
                    "it waits for the user on the shelf",
                )
            }
        }
}
