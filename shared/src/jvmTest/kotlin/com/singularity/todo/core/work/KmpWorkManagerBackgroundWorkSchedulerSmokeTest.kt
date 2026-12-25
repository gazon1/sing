package com.singularity.todo.core.work

import com.singularity.todo.core.observability.CrashReportingPort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Clock

@Tag("slow")
class KmpWorkManagerBackgroundWorkSchedulerSmokeTest {
    @Test
    fun runNowExecutesRegisteredJob() =
        runBlocking {
            val executed = AtomicBoolean(false)
            val job =
                object : BackgroundJob {
                    override val id: String = "smoke-job"

                    override suspend fun run(): JobOutcome {
                        executed.set(true)
                        return JobOutcome.Success
                    }
                }
            val catalog = ListBackgroundJobCatalog(listOf(job))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val scheduler =
                KmpWorkManagerBackgroundWorkScheduler(
                    catalog = catalog,
                    clock = Clock.System,
                    scope = scope,
                    crashReporter =
                        object : CrashReportingPort {
                            override fun report(
                                throwable: Throwable,
                                issueKey: String,
                            ) {}

                            override fun addBreadcrumb(message: String) {}
                        },
                )
            scheduler.runNow("smoke-job")
            delay(2000)
            assertTrue(executed.get())
            scheduler.cancel("smoke-job")
            scope.cancel()
        }
}
