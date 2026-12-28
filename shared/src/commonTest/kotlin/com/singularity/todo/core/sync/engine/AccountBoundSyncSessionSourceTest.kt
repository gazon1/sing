package com.singularity.todo.core.sync.engine

import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.DeviceIdProvider
import io.github.gazon1.syncengine.contract.HlcTimestamp
import io.github.gazon1.syncengine.contract.PatchOperation
import io.github.gazon1.syncengine.contract.SyncPatch
import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncScopeLease
import io.github.gazon1.syncengine.contract.SyncScopedPatch
import io.github.gazon1.syncengine.contract.SyncValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The session of a lease, and the account switch that races it.
 *
 * ## What is at stake
 *
 * A cycle captures a lease, and the request that carries it must be the request of
 * the account the lease was minted for. The account may switch in between, and the
 * failure this guards against is silent: the request goes out, it is well formed,
 * and it carries one account's work under another account's credentials.
 *
 * The tests below are deterministic on purpose. Every race is staged with a barrier
 * the test opens itself, and every assertion is about *which token the fake client
 * received* - not about whether something threw. A test that only says "an exception
 * was thrown" cannot tell a refusal of the right reason from a refusal of the wrong
 * one, and the whole point of the guarantee is which account the request belonged to.
 */
@Tag("fast")
class AccountBoundSyncSessionSourceTest {
    private val scope = SyncScope(ownerId = OWNER, profileId = PROFILE)
    private val lease = FakeLease("lease-1")

    @Test
    fun `the session of a live lease of the same account is captured`() =
        runTest {
            val account = Account(FIRST_TOKEN)
            val source = source(account, Liveness(live = true))

            val session = source.capture(lease)

            assertNotNull(session)
            assertEquals(OWNER, session.ownerId)
            assertEquals(FIRST_TOKEN, session.accessToken)
        }

    @Test
    fun `a lease of the previous account is refused after the switch`() =
        runTest {
            val account = Account(FIRST_TOKEN)
            val liveness = Liveness(live = true)
            val source = source(account, liveness)
            assertNotNull(source.capture(lease))

            // The switch: another account becomes current, and the incarnation of
            // the first one is rotated, so the lease it minted no longer holds.
            account.signIn(SECOND_ACCOUNT, SECOND_TOKEN)
            liveness.live = false

            assertNull(source.capture(lease))
        }

    @Test
    fun `a lease of another account is refused even while it still holds`() =
        runTest {
            // The lease still holds - the profile and the account are the ones the
            // lease was minted for - but the account that is signed in is not the
            // account of the lease. The comparison is what refuses it.
            val account = Account(SECOND_TOKEN, owner = SECOND_ACCOUNT)
            val source = source(account, Liveness(live = true))

            assertNull(source.capture(lease))
        }

    @Test
    fun `a signed out session captures nothing`() =
        runTest {
            val account = Account(FIRST_TOKEN)
            account.signOut()
            val source = source(account, Liveness(live = true))

            assertNull(source.capture(lease))
        }

    @Test
    fun `a switch racing the validation never captures a session`() =
        runTest {
            val account = Account(FIRST_TOKEN)
            val barrier = Barrier()
            val liveness = Liveness(live = true, barrier = barrier)
            val source = source(account, liveness)

            val capture = async { source.capture(lease) }
            // The capture is inside the validation when the switch happens: the
            // session has been read, the lease has not been judged yet.
            barrier.entered.await()
            account.signIn(SECOND_ACCOUNT, SECOND_TOKEN)
            liveness.live = false
            barrier.release.complete(Unit)

            assertNull(capture.await())
        }

    @Test
    fun `a request captured for the first account keeps that account's token`() =
        runTest {
            val account = Account(FIRST_TOKEN)
            // The fake client switches the account at the moment it is called: the
            // switch happens after the capture and before the dispatch, and the
            // token the client receives must still be the first account's.
            val rpc = SwitchingRpc(account)
            val transport = transport(rpc, source(account, Liveness(live = true)))

            transport.push(scope, listOf(titlePatch()), lease)

            assertEquals(1, rpc.calls.size)
            assertEquals(FIRST_TOKEN, rpc.calls.single().accessToken)
            // The switch really happened, at dispatch time: the request was not
            // answered by the second account's session.
            assertEquals(SECOND_ACCOUNT, account.currentUserId)
        }

    @Test
    fun `a stale lease never reaches the transport client`() =
        runTest {
            val account = Account(FIRST_TOKEN)
            val rpc = SwitchingRpc(account)
            val transport = transport(rpc, source(account, Liveness(live = false)))

            assertFailsWith<StaleScopeLeaseException> {
                transport.push(scope, listOf(titlePatch()), lease)
            }

            assertTrue(rpc.calls.isEmpty())
        }

    // -- the fakes ----------------------------------------------------------

    /** The account the device is signed in as, and the switch between accounts. */
    private class Account(token: String, owner: String = OWNER) {
        var current: Session? = signedIn(owner, token)
            private set

        /** The account the device is signed in as, when it is signed in at all. */
        val currentUserId: String?
            get() = (current as? Session.SignedIn)?.userId?.value

        fun signIn(
            account: String,
            token: String,
        ) {
            current = signedIn(account, token)
        }

        fun signOut() {
            current = Session.SignedOut
        }

        private fun signedIn(
            account: String,
            token: String,
        ): Session =
            Session.SignedIn(
                userId = UserId(account),
                email = "$account@example.test",
                accessToken = token,
                refreshToken = "refresh-$token",
            )
    }

    /**
     * The liveness of a lease, with a barrier the test opens itself.
     *
     * The barrier is what makes the race deterministic: the capture waits inside the
     * validation until the test has staged the switch, so the order of the two
     * events is decided by the test and not by the scheduler.
     */
    private class Liveness(var live: Boolean, private val barrier: Barrier? = null) : LeaseLiveness {
        override suspend fun liveScopeOf(lease: SyncScopeLease): SyncScope? {
            barrier?.entered?.complete(Unit)
            barrier?.release?.await()
            return if (live) SCOPE else null
        }
    }

    private class Barrier {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
    }

    /** The transport client: it records the token it was given, and switches first. */
    private class SwitchingRpc(private val account: Account) : SyncSessionRpc {
        data class Call(val function: String, val params: JsonObject, val accessToken: String)

        val calls = mutableListOf<Call>()

        override suspend fun call(
            function: String,
            params: JsonObject,
            accessToken: String,
        ): String {
            // The switch lands here: between the capture and the dispatch.
            account.signIn(SECOND_ACCOUNT, SECOND_TOKEN)
            calls += Call(function, params, accessToken)
            return """{"results":[{"patchId":"patch-1","ok":true,"newVersion":4}]}"""
        }
    }

    private fun source(
        account: Account,
        liveness: LeaseLiveness,
    ): SyncSessionSource =
        AccountBoundSyncSessionSource(
            currentSession = { account.current },
            leaseLiveness = liveness,
        )

    private fun transport(
        rpc: SyncSessionRpc,
        sessions: SyncSessionSource,
    ) = SupabaseSyncTransport(
        rpc = rpc,
        sessions = sessions,
        deviceIdProvider = FakeDeviceId("device-1"),
    )

    private fun titlePatch(): SyncScopedPatch =
        SyncScopedPatch(
            scope = SCOPE,
            patch =
                SyncPatch(
                    patchId = "patch-1",
                    documentType = "task",
                    documentId = "task-1",
                    baseVersion = 3L,
                    operations = listOf(PatchOperation.Set("title", SyncValue.Text("buy milk"))),
                    timestamp =
                        HlcTimestamp(
                            physicalTimeMillis = 1000L,
                            logicalCounter = 1,
                            nodeId = "node-1",
                        ),
                ),
        )

    private class FakeLease(private val token: String) : SyncScopeLease {
        override fun equals(other: Any?): Boolean = other is FakeLease && other.token == token

        override fun hashCode(): Int = token.hashCode()
    }

    private class FakeDeviceId(private val id: String) : DeviceIdProvider {
        override suspend fun getOrInitDeviceId(): String = id
    }

    private companion object {
        const val OWNER: String = "owner-1"
        const val SECOND_ACCOUNT: String = "owner-2"
        const val PROFILE: String = "profile-1"
        const val FIRST_TOKEN: String = "access-token-1"
        const val SECOND_TOKEN: String = "access-token-2"
        val SCOPE: SyncScope = SyncScope(ownerId = OWNER, profileId = PROFILE)
    }
}
