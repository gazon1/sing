package com.singularity.todo.core.draft

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.test.fakes.RecordingDraftStore
import com.singularity.todo.test.fakes.SuspendingDraftStore
import com.singularity.todo.test.fakes.SwitchableCurrentUser
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * The namespace a draft write lands in, when the identity changes under the write.
 *
 * ## What is under test
 *
 * A draft belongs to the profile that wrote it. The store that scopes the drafts
 * to a profile therefore has to answer one question for every write: *whose*
 * namespace is this? The answer used to be read from the ambient identity at the
 * moment of the write — so an editor that was opened under one profile and kept
 * writing after the user switched to another moved its draft across the switch,
 * and the draft of one profile showed up in the other (#3615).
 *
 * The fix is a *handle*: [DraftStore.bindToSession] returns a store that is bound
 * to one identity and keeps it. The store's own contract is unchanged — an unbound
 * store still follows the ambient identity — so this test pins both halves: the
 * bound handle stays, the unbound one moves.
 */
@Tag("fast")
class DraftSessionBindingTest {
    private val alice = UserId("alice")
    private val bob = UserId("bob")

    /**
     * A write the session asked for before the switch lands in the session's namespace.
     *
     * The write is asked for and then performed: the request is made while the
     * session's profile is active, and the store names the namespace when the
     * write actually happens. A store that reads the ambient identity at that
     * moment names the *new* profile's namespace, and the draft of one profile
     * lands in the other one's.
     */
    @Test
    fun `a write asked for before the switch lands in the session's namespace`() =
        runTest {
            val user = SwitchableCurrentUser(alice)
            val delegate = RecordingDraftStore()
            val session = UserScopedDraftStore(user, delegate).bindToSession()

            // Asked for now, performed later: the write sits in the queue while the
            // switch happens.
            val write =
                async(start = CoroutineStart.LAZY) {
                    session.save(KEY, "alice's text", String.serializer())
                }
            user.switchTo(bob)
            write.start()
            write.await()

            assertEquals(
                listOf("alice:$KEY"),
                delegate.writtenKeys,
                "the write belongs to the session that asked for it, not to the profile " +
                    "that became active while it waited",
            )
        }

    /**
     * A write that is in flight when the switch happens stays where it started.
     *
     * The write has already named its namespace when it enters the store, so the
     * switch that happens while it is suspended cannot move it.
     */
    @Test
    fun `a write in flight when the switch happens stays in the session's namespace`() =
        runTest {
            val user = SwitchableCurrentUser(alice)
            val delegate = SuspendingDraftStore()
            val session = UserScopedDraftStore(user, delegate).bindToSession()

            val write =
                async {
                    session.save(KEY, "alice's text", String.serializer())
                }
            delegate.entered.await()
            user.switchTo(bob)
            delegate.release.complete(Unit)
            write.await()

            assertEquals(
                listOf("alice:$KEY"),
                delegate.writtenKeys,
                "a write that is in flight during a switch must not land in the new namespace",
            )
        }

    /**
     * A handle that is already bound stays where it is.
     *
     * The session that asked for a handle asked for *that* namespace — not for the
     * one that happens to be active now. A handle that followed the active identity
     * on a second bind would undo the pinning on the first call that followed a
     * switch.
     */
    @Test
    fun `binding a bound handle does not move it`() =
        runTest {
            val user = SwitchableCurrentUser(alice)
            val delegate = RecordingDraftStore()
            val session = UserScopedDraftStore(user, delegate).bindToSession()

            user.switchTo(bob)
            session.bindToSession().save(KEY, "alice's text", String.serializer())

            assertEquals(
                listOf("alice:$KEY"),
                delegate.writtenKeys,
                "a bound handle keeps the namespace it was bound to",
            )
        }

    /**
     * The store's own contract is unchanged: a store that is not bound to a session
     * follows the active identity, as it always did.
     *
     * The pinning is a property of the *session*, not of the app: a write that no
     * editor owns — the agenda's prefill draft, the profile reset's cleanup — still
     * belongs to the profile that is active when it happens.
     */
    @Test
    fun `an unbound store follows the active identity`() =
        runTest {
            val user = SwitchableCurrentUser(alice)
            val delegate = RecordingDraftStore()
            val store = UserScopedDraftStore(user, delegate)

            user.switchTo(bob)
            store.save(KEY, "bob's text", String.serializer())

            assertEquals(
                listOf("bob:$KEY"),
                delegate.writtenKeys,
                "the global identity semantics are unchanged: only a session's own " +
                    "handle is pinned",
            )
        }

    /** A store that has no namespace to bind is its own handle. */
    @Test
    fun `a store that is not user-scoped is its own handle`() {
        val store = FakeDraftStore()

        assertSame(store, store.bindToSession(), "there is no namespace to bind, so the store stays itself")
    }

    private companion object {
        const val KEY = "task_create_draft"
    }
}
