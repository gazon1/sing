package com.singularity.todo.core.repository

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertFailsWith

@Tag("fast")
class UserScopedWriteExtTest {
    @Test
    fun matchesCurrentUser_doesNotThrow() =
        runTest {
            val cu = FakeProfileAwareCurrentUser(initialUserId = UserId("u-1"))
            cu.assertCanWrite(entityId = "task-1", entityUserId = UserId("u-1"))
        }

    @Test
    fun anonymousUser_isAccepted() =
        runTest {
            val cu = FakeProfileAwareCurrentUser(initialUserId = UserId("u-1"))
            cu.assertCanWrite(entityId = "task-1", entityUserId = UserId.anonymous)
        }

    @Test
    fun differentUser_throws() =
        runTest {
            val cu = FakeProfileAwareCurrentUser(initialUserId = UserId("u-1"))
            assertFailsWith<CrossUserWriteException> {
                cu.assertCanWrite(entityId = "task-1", entityUserId = UserId("u-2"))
            }
        }

    /**
     * A scope that is gone refuses the write.
     *
     * The stamp belongs to the current scope, so the cross-user guard has nothing
     * to say — and the scope itself does not exist any more, so the write would
     * land in a namespace nobody reads. See the ADR
     * `2026-12-14-a-writer-may-not-save-into-a-profile-that-is-gone`.
     */
    @Test
    fun aScopeThatIsGone_refusesTheWrite() =
        runTest {
            val cu = DeadScopeContext(UserId("u-1"))

            assertFailsWith<ProfileScopeGoneException> {
                cu.assertCanWrite(entityId = "task-1", entityUserId = UserId("u-1"))
            }
        }

    /**
     * An anonymous stamp is re-stamped with the current scope, so the scope that
     * has to be alive is the current one.
     */
    @Test
    fun anAnonymousStamp_isCheckedAgainstTheCurrentScope() =
        runTest {
            val cu = DeadScopeContext(UserId("u-1"))

            assertFailsWith<ProfileScopeGoneException> {
                cu.assertCanWrite(entityId = "task-1", entityUserId = UserId.anonymous)
            }
        }

    /** A context whose scope is gone — the case the second guard is about. */
    private class DeadScopeContext(private val userId: UserId) : CurrentUserContext {
        override val scopedUserId = MutableStateFlow(userId)
        override val liveScopedUserId: Flow<UserId> = scopedUserId
        override val current: UserId get() = userId

        override suspend fun isScopeAlive(scopedUserId: UserId): Boolean = false
    }
}
