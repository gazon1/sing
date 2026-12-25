package com.singularity.todo.core.work

import com.singularity.todo.core.observability.CrashReportingPort
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.time.Clock

@Tag("slow")
@OptIn(ExperimentalCoroutinesApi::class)
class KmpWorkManagerBackgroundWorkSchedulerSmokeTest {
    @Test
    fun runNowRegistersAndRuns() =
        runTest {
            val job =
                object : BackgroundJob {
                    override val id: String = "smoke-job"

                    override suspend fun run(): JobOutcome = JobOutcome.Success
                }
            val catalog = ListBackgroundJobCatalog(listOf(job))
            val scheduler =
                KmpWorkManagerBackgroundWorkScheduler(
                    catalog = catalog,
                    clock = Clock.System,
                    scope = backgroundScope,
                    crashReporter =
                        object : CrashReportingPort {
                            override fun report(
                                error: Throwable,
                                issueKey: String,
                            ) = Unit

                            override fun addBreadcrumb(message: String) = Unit
                        },
                )
            scheduler.runNow("smoke-job")
            advanceUntilIdle()
            scheduler.cancel("smoke-job")
        }
}
