package com.singularity.todo.core.work

import com.singularity.todo.core.sync.FakeSyncRepository
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * The polling job: the same cycle as the push, under a name of its own.
 *
 * ## What is being tested
 *
 * The split of #4113 is a split of *names*, not of work: the immediate push and the
 * polling run the same sync cycle, and the difference is the identity a cancellation
 * addresses. These are the two facts that split rests on — the names are apart, and the
 * work behind them is one.
 *
 * That the names are apart is what keeps a cancellation of the polling from taking a
 * pending push with it; the behaviour that follows is measured against the real backend
 * in `SyncLifecycleAgainstTheDurableBackendTest`.
 */
@Tag("fast")
class SyncPeriodicJobTest {
    @Test
    fun `the polling has an identity of its own`() {
        assertNotEquals(
            SyncPushJob.ID,
            SyncPeriodicJob.ID,
            "the push and the polling share one identity: cancelling one takes the other with it",
        )
    }

    @Test
    fun `the polling runs the same cycle as the push`() =
        runTest {
            val repo = FakeSyncRepository()

            val push = SyncPushJob(repo).run()
            val polling = SyncPeriodicJob(repo).run()

            // Same cycle, same outcome: the split is of the names, not of the work.
            assertEquals(push, polling)
            assertEquals(2, repo.syncOnceCallCount, "a job did not go through the repository")
        }
}
