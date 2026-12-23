package com.singularity.todo.core.sync

import com.singularity.todo.core.config.AppConfigValues

/**
 * The budget of the background sync work, as the application configuration declares it.
 *
 * The numbers live in `config/app-config/parts/Sync.pkl` and reach the code
 * through the generated constants of [AppConfigValues]. This object is the
 * place where the budget becomes a policy: a retry schedule the sync engine
 * can hand to the push phase.
 *
 * It is not a settings screen and not a user choice. The budget is the app's
 * own promise about how much work it may do in the background before it waits
 * for the next cycle, and the promise is the same for every user.
 */
object SyncWorkBudget {
    /** The wait before the first retry of a change the server refused. */
    val patchRetryBaseDelayMillis: Long = AppConfigValues.SYNC_PATCH_RETRY_BASE_DELAY_MILLIS

    /** The ceiling of the wait between the retries of a refused change. */
    val patchRetryMaxDelayMillis: Long = AppConfigValues.SYNC_PATCH_RETRY_MAX_DELAY_MILLIS

    /** How many times a refused change is tried before it leaves for the shelf. */
    val patchMaxAttempts: Int = AppConfigValues.SYNC_PATCH_MAX_ATTEMPTS.toInt()

    /**
     * How many unreadable remote events one account may keep on the shelf.
     *
     * A cap, because the pull path writes a row per unreadable event and
     * nothing ever removes one: without it the shelf would grow for as long as
     * the account kept pulling. A few hundred is enough to find the change
     * that was dropped, and small enough not to be a database of its own.
     *
     * The oldest rows above the cap are dropped; the row that was just written
     * is never dropped by the pass that wrote it.
     */
    val inboundShelfRows: Int = AppConfigValues.SYNC_INBOUND_SHELF_ROWS.toInt()

    /**
     * The retry policy of a change the server refused.
     *
     * One instance, because the policy holds no state: it is the schedule, and
     * every caller that asks for it asks for the same schedule.
     */
    val patchRetryPolicy: PatchRetryPolicy =
        PatchRetryPolicy(
            baseDelayMs = patchRetryBaseDelayMillis,
            maxDelayMs = patchRetryMaxDelayMillis,
            maxAttempts = patchMaxAttempts,
        )
}
