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
     * A claim released without a settlement keeps its identity and stays queued, so
     * the facade counts it the way it counts a record that is retried: it is not
     * done, and it is still waiting.
     *
     * The engine of today reports no released claim at all - it always settles or
     * releases before it counts - but the field is part of its summary, and a
     * translation that dropped it would say "nothing was left behind" about records
     * that were left behind.
     */
    @Test
    fun `a released claim is neither done nor gone`() =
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
            assertEquals(2, ran.push?.failed)
            assertEquals(2, ran.push?.pending)
            assertEquals(0, ran.push?.discarded)
        }

    /**
     * A zero the engine reports is a zero the facade passes on: it adds nothing of
     * its own to the counts, and the counts are the engine's own arithmetic.
     */
    @Test
    fun `a measured zero of released claims changes nothing`() =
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
            assertEquals(1, ran.push?.pending)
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
            assertEquals(
                0,
                ran.push?.pending,
                "the facade counted the claims the engine does not report",
            )
        }

    /**
     * The engine's summary reports no lost race and no superseded patch, and the
     * facade does not invent them: a conflict the engine settles is visible in the
     * diagnostics, not as a number the app made up.
     */
    @Test
    fun `the counts the engine does not report stay at zero`() =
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
            assertEquals(0, ran.push?.lost)
            assertEquals(0, ran.push?.superseded)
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
