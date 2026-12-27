package com.singularity.todo.core.work

import androidx.room3.RoomDatabase
import co.touchlab.kermit.Logger
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.observability.CrashReportingPort
import dev.brewkits.kmpworkmanager.backend.BackendRuntime
import dev.brewkits.kmpworkmanager.jvm.durable.DurableBackendConfig
import dev.brewkits.kmpworkmanager.jvm.durable.DurableJvmBackend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock

/**
 * The backend runtime, created on first use and closed once.
 *
 * Lazy on purpose: a process that never schedules anything never claims the scheduler
 * ownership of the database. The desktop runs a second process over the same database —
 * the tool server — and that process must be able to start even while the application
 * owns the scheduler. When the ownership is refused, the failure is reported and the
 * scheduler stays without a backend; a later command tries again.
 *
 * The database is the application's: the backend keeps the scheduler state in tables it
 * creates inside it, and it never closes a database it was given. The application closes
 * its own database in its own order — after the scheduler is closed.
 */
internal class RuntimeHolder(
    private val scope: CoroutineScope,
    private val catalog: BackgroundJobCatalog,
    private val database: RoomDatabase,
    private val clock: Clock,
    private val armSuccessor: suspend (jobId: String, payload: JobSchedulePayload) -> Unit,
    val logger: Logger,
    val crashReporter: CrashReportingPort,
) {
    private val lock = Mutex()
    private var runtimeOrNull: BackendRuntime? = null

    /** Reports one failure: the log line and the crash report describe the same event. */
    fun report(
        failure: Throwable,
        issueKey: String,
    ) {
        logger.e(failure) { "background work failed: $issueKey" }
        crashReporter.report(failure, issueKey)
    }

    /** The runtime, or null when the backend refused to start. */
    suspend fun get(): BackendRuntime? {
        runtimeOrNull?.let { return it }
        return lock.withLock {
            runtimeOrNull?.let { return@withLock it }
            val created =
                runCatchingCancellable {
                    BackendRuntime.create(
                        backend =
                            DurableJvmBackend(
                                database = database,
                                config = DurableBackendConfig(clock = JavaClockAdapter(clock)),
                            ),
                        workerFactory =
                            CatalogWorkerFactory(
                                catalog = catalog,
                                armSuccessor = { id, payload -> armSuccessor(id, payload) },
                                crashReporter = crashReporter,
                                logger = logger,
                            ),
                        logger = backendLogger(logger),
                        scope = scope,
                    )
                }.fold(
                    onSuccess = { it },
                    onFailure = { failure ->
                        logger.e(failure) { "the background scheduler could not start; it stays without a backend" }
                        crashReporter.report(failure, "background_job.backend_unavailable")
                        null
                    },
                )
            runtimeOrNull = created
            created
        }
    }

    /** Closes the runtime and gives the ownership lease back. */
    suspend fun close() {
        val runtime =
            lock.withLock {
                runtimeOrNull.also { runtimeOrNull = null }
            }
        runtime?.let {
            runCatchingCancellable { it.close() }
                .onFailure { failure ->
                    logger.e(failure) { "the background scheduler runtime did not close cleanly" }
                    crashReporter.report(failure, "background_job.close_failed")
                }
        }
    }
}
