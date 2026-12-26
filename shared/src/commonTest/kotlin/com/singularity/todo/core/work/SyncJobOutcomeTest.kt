package com.singularity.todo.core.work

import com.singularity.todo.core.error.AppError
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertIs

/**
 * The classification of a sync failure into "retry this" and "a retry cannot fix this".
 *
 * The classification is the application's, not a platform's: what differs per platform is
 * what happens next (a WorkManager retry, a `WorkerResult.Retry`), not which failures are
 * permanent.
 */
@Tag("fast")
class SyncJobOutcomeTest {
    @Test
    fun aRejectedSyncIsPermanent() {
        val outcome = AppError.Rejected("the server refused the batch").toJobFailure()
        assertIs<JobOutcome.FailedPermanently>(outcome)
    }

    @Test
    fun anInvalidRequestIsPermanent() {
        val outcome = AppError.Validation("the request was malformed").toJobFailure()
        assertIs<JobOutcome.FailedPermanently>(outcome)
    }

    @Test
    fun aNetworkFailureIsRetryable() {
        val outcome = AppError.Network("the network was down").toJobFailure()
        assertIs<JobOutcome.Failed>(outcome)
    }

    @Test
    fun anUnclassifiedFailureIsRetryable() {
        val outcome = IllegalStateException("something went wrong").toJobFailure()
        assertIs<JobOutcome.Failed>(outcome)
    }
}
