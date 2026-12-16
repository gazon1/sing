package com.singularity.todo.desktopai

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * The scope the spike's tools read the active profile through.
 *
 * The spike needs a scope for one reason only: the application's own tools ask
 * for one, and the spike runs those tools unchanged. Nothing in the spike owns a
 * coroutine of its own beyond that.
 *
 * The scope runs on **virtual threads**, which is the thread model Spring's agent
 * graph uses for its own nodes: a run that is cancelled interrupts the thread
 * that is inside the tool, and the tool notices. A scope on a different thread
 * model would make the spike measure something the application would not do.
 */
class SpikeScope : AutoCloseable {
    private val executor: ExecutorService = Executors.newVirtualThreadPerTaskExecutor()
    private val dispatcher = executor.asCoroutineDispatcher()

    /** The scope the tools read the active profile through. */
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + dispatcher)

    /** Cancels the scope and stops the threads it owns. */
    override fun close() {
        scope.cancel()
        executor.shutdownNow()
    }
}
