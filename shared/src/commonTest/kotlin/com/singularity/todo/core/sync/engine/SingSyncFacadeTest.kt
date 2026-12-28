package com.singularity.todo.core.sync.engine

import io.github.gazon1.syncengine.engine.PullResult
import io.github.gazon1.syncengine.engine.PullStatus
import io.github.gazon1.syncengine.engine.SyncCycleResult
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import io.github.gazon1.syncengine.engine.PushSummary as EnginePushSummary

/**
 * The application's face of the published engine.
 *
 * ## What is at stake
 *
 * Feature code may not speak the library's language: the engine's types belong to a
 * published artifact, they change when the artifact changes, and they say nothing
 * about this app. The facade is the one thing between the two, and its whole job is
 * the translation — a cycle's outcome into the app's words.
 *
 * The translation is worth a test of its own, because a translation that is wrong is
 * invisible: the numbers are right and the meaning is not. A cycle that was coalesced
 * and reported as a run is a caller that believes its work was done when it was
 * absorbed; a phase that never ran and is reported as zero is a caller that believes
 * nothing was sent when nothing was even tried.
 */
@Tag("fast")
class SingSyncFacadeTest {
    @Test
    fun `no scope is no scope`() =
        runTest {
            val facade = SingSyncFacade { SyncCycleResult.NoScope }

            assertEquals(SingSyncOutcome.NoScope, facade.syncOnce())
        }

    @Test
    fun `a coalesced request is not a run`() =
        runTest {
            val facade = SingSyncFacade { SyncCycleResult.Coalesced }

            assertEquals(SingSyncOutcome.Coalesced, facade.syncOnce())
        }

    @Test
    fun `a run reports what the phases did`() =
        runTest {
            val facade =
                SingSyncFacade {
                    SyncCycleResult.Ran(
                        push = enginePushSummary(),
                        pull =
                            PullResult(
                                status = PullStatus.COMMITTED,
                                received = 3,
                                applied = 2,
                                dropped = 1,
                                pages = 1,
                            ),
                        durationNanos = 42L,
                    )
                }

            val outcome = facade.syncOnce()

            val ran = outcome as SingSyncOutcome.Ran
            assertEquals(1, ran.push?.succeeded)
            assertEquals(3, ran.pull?.received)
            assertEquals(2, ran.pull?.applied)
            assertEquals(1, ran.pull?.dropped)
        }

    @Test
    fun `a phase that did not run is not a zeroed phase`() =
        runTest {
            val facade =
                SingSyncFacade {
                    SyncCycleResult.Ran(
                        push = null,
                        pull =
                            PullResult(
                                status = PullStatus.SCOPE_GONE,
                                received = 0,
                                applied = 0,
                                dropped = 0,
                                pages = 0,
                            ),
                        durationNanos = 1L,
                    )
                }

            val outcome = facade.syncOnce()

            val ran = outcome as SingSyncOutcome.Ran
            assertNull(ran.push)
        }

    /**
     * A released claim is not a counter.
     *
     * The engine's `releasedClaims` is not a measurement: every construction site
     * of the engine's summary sets it to zero, including the paths that lose the
     * scope and release the claims in the `finally` of the lease-guarded run. So a
     * non-zero value in the field says nothing about how many claims were released -
     * and the facade may not read it as a number.
     *
     * Reading it as one would say that records failed that the server never
     * refused, and it would say that a number of pending records is exact when one
     * of its two sources is not measured at all. So the field is not counted: the
     * failure count is the count the engine measures, and the number of the records
     * that are still queued stays unknown.
     */
    @Test
    fun `a released claim is not counted as a failure`() =
        runTest {
            val facade =
                SingSyncFacade {
                    SyncCycleResult.Ran(
                        push =
                            EnginePushSummary(
                                processed = 3,
                                accepted = 1,
                                retried = 1,
                                deadLettered = 0,
                                releasedClaims = 1,
                            ),
                        pull = null,
                        durationNanos = 7L,
                    )
                }

            val outcome = facade.syncOnce()

            val ran = outcome as SingSyncOutcome.Ran
            assertEquals(3, ran.push?.processed)
            assertEquals(1, ran.push?.succeeded)
            assertEquals(
                1,
                ran.push?.failed,
                "the facade counted the claims the engine does not report as failures",
            )
            assertEquals(0, ran.push?.discarded)
            assertNull(
                ran.push?.pending,
                "the facade answered with an exact number of pending records while one of " +
                    "its two sources is not measured",
            )
        }

    /**
     * The counts the engine measures are the counts the facade passes on: it adds
     * nothing of its own to them, and they are the engine's own arithmetic.
     */
    @Test
    fun `the counts the engine measures are passed on`() =
        runTest {
            val facade =
                SingSyncFacade {
                    SyncCycleResult.Ran(
                        push =
                            EnginePushSummary(
                                processed = 3,
                                accepted = 2,
                                retried = 1,
                                deadLettered = 0,
                                releasedClaims = 0,
                            ),
                        pull = null,
                        durationNanos = 11L,
                    )
                }

            val outcome = facade.syncOnce()

            val ran = outcome as SingSyncOutcome.Ran
            assertEquals(1, ran.push?.failed)
            assertEquals(2, ran.push?.succeeded)
            assertEquals(3, ran.push?.processed)
        }

    /**
     * The summary of a push that lost its scope: the claims were released, and the
     * engine does not count them - its `releasedClaims` is zero on that path, while
     * the run releases the claims in the `finally` of the lease-guarded block.
     *
     * The facade does not count them either. A number the library does not report is
     * not invented at the facade, and the app's summary carries no count of released
     * claims of its own - so nothing here says that no claim was released, and
     * nothing here says how many were.
     */
    @Test
    fun `the summary of a push that lost its scope is not read as a measurement`() =
        runTest {
            val facade =
                SingSyncFacade {
                    SyncCycleResult.Ran(
                        push =
                            EnginePushSummary(
                                processed = 2,
                                accepted = 0,
                                retried = 0,
                                deadLettered = 0,
                                releasedClaims = 0,
                            ),
                        pull = null,
                        durationNanos = 13L,
                    )
                }

            val outcome = facade.syncOnce()

            val ran = outcome as SingSyncOutcome.Ran
            assertEquals(2, ran.push?.processed)
            assertEquals(
                0,
                ran.push?.failed,
                "the facade counted the claims the engine does not report",
            )
            assertNull(
                ran.push?.pending,
                "the facade answered with an exact number of pending records while one of " +
                    "its two sources is not measured",
            )
        }

    /**
     * The engine's summary reports no lost race and no superseded patch, and the
     * facade does not invent them: a conflict the engine settles is visible in the
     * diagnostics, not as a number the app made up. A missing number is not a zero -
     * a zero would say that nothing was lost, and the engine never said that.
     */
    @Test
    fun `the counts the engine does not report stay unknown`() =
        runTest {
            val facade =
                SingSyncFacade {
                    SyncCycleResult.Ran(
                        push = enginePushSummary(),
                        pull = null,
                        durationNanos = 9L,
                    )
                }

            val outcome = facade.syncOnce()

            val ran = outcome as SingSyncOutcome.Ran
            assertNull(ran.push?.lost)
            assertNull(ran.push?.superseded)
        }

    /**
     * The engine's push summary with one record of each kind: one accepted, two that
     * keep their identity and are retried, and one that was shelved.
     */
    private fun enginePushSummary(): EnginePushSummary =
        EnginePushSummary(
            processed = 4,
            accepted = 1,
            retried = 2,
            deadLettered = 1,
            releasedClaims = 0,
        )
}
