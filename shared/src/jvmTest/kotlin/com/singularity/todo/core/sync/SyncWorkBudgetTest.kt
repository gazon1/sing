package com.singularity.todo.core.sync

import com.singularity.todo.core.config.AppConfigValues
import com.singularity.todo.core.network.NetworkTimeouts
import com.singularity.todo.core.network.SafeReadRetry
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The background sync budget, as the application sees it.
 *
 * The budget is declared in the application configuration
 * (`config/app-config/parts/Sync.pkl`) and reaches the code through generated
 * constants. These checks say that the numbers the application uses are the
 * numbers the configuration declares: a budget that lives in two places is a
 * budget that can be half-moved.
 */
@Tag("fast")
class SyncWorkBudgetTest {
    @Test
    fun `the retry schedule of a refused change is the configured one`() {
        val policy = SyncWorkBudget.patchRetryPolicy

        assertEquals(
            AppConfigValues.SYNC_PATCH_RETRY_BASE_DELAY_MILLIS,
            policy.delayFor(1),
            "the first retry waits the configured base delay",
        )
        assertEquals(
            AppConfigValues.SYNC_PATCH_MAX_ATTEMPTS.toInt(),
            policy.maxAttempts,
            "and the patch gets the configured number of attempts",
        )
    }

    @Test
    fun `the HTTP budget is the configured one`() {
        assertEquals(
            AppConfigValues.SYNC_HTTP_CONNECT_TIMEOUT_MILLIS,
            NetworkTimeouts.CONNECT_MILLIS,
            "the connection timeout is the configured one",
        )
        assertEquals(
            AppConfigValues.SYNC_HTTP_REQUEST_TIMEOUT_MILLIS,
            NetworkTimeouts.REQUEST_MILLIS,
            "and the exchange budget is the configured one",
        )
        assertEquals(
            AppConfigValues.SYNC_HTTP_READ_MAX_RETRIES.toInt(),
            SafeReadRetry.MAX_RETRIES,
            "the safe read retries the configured number of times",
        )
    }

    @Test
    fun `the shelf keeps the configured number of unreadable events`() {
        assertEquals(
            AppConfigValues.SYNC_INBOUND_SHELF_ROWS.toInt(),
            SyncWorkBudget.inboundShelfRows,
            "the shelf cap is the configured one",
        )
    }
}
