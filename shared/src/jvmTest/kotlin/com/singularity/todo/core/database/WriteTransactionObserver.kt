package com.singularity.todo.core.database

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteException
import androidx.sqlite.SQLiteStatement
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * The write transactions a database's connections began — and where they are now.
 *
 * ## What is observed
 *
 * Room begins a write transaction with `BEGIN IMMEDIATE`, and SQLite takes the
 * write lock when that statement is **executed**, not when it is prepared. The
 * difference is the whole point of this probe: a driver that only watches
 * `prepare` says that the writer reached the database and *compiled* the
 * statement — a writer that is descheduled between the preparation and the
 * execution looks exactly like a writer that is waiting for the lock, and a test
 * that believes the first one proves the second one proves nothing.
 *
 * So the probe watches the execution:
 *
 * * **entered** — the writer is executing the statement that takes the lock. From
 *   here on the writer is the database's to order: either the lock is free and
 *   the transaction begins, or the lock is held and the writer waits there.
 * * **finished** — the execution returned: the transaction was taken.
 * * **failed** — the execution was refused: the lock could not be taken.
 *
 * A writer that entered and has neither finished nor failed is waiting for the
 * lock. That is the state a concurrency test asserts on: the second writer
 * reached the lock and is held there by the first writer's transaction.
 *
 * ## Entering the statement is not waiting for the lock
 *
 * The signal above says that the writer *reached* the statement that takes the
 * lock. It does not say that the writer is inside SQLite: between the signal and
 * the call into the driver, the thread can be descheduled, and a writer that is
 * merely late looks exactly like a writer that waits.
 *
 * So the probe also remembers the thread the writer runs on, and the test asks
 * that thread for its stack: a writer that waits for the lock is inside SQLite's
 * own step — `nativeStep` of the bundled driver, the call that blocks in
 * `sqlite3_step` until the lock is free or the busy timeout runs out. The frame
 * is the proof; the signal is only the announcement.
 *
 * The bundled driver is the same one on the JVM and on Android — the frame
 * comes from the bundled driver's own `nativeStep` — so what the JVM test
 * proves about the wait is what the Android build does as well.
 *
 * ## What the report starts from
 *
 * The report starts when it is armed, so that the transactions a database began
 * before the test armed it — the ones the database makes for itself — are not
 * mistaken for the writer's attempt.
 */
class WriteTransactionProbe {
    private val executions = Channel<Unit>(Channel.UNLIMITED)
    private val finished = AtomicInteger(0)
    private val failed = AtomicInteger(0)
    private val enteredThread = AtomicReference<Thread?>(null)

    @Volatile
    private var armed = false

    /** Starts the report: the attempts from now on are the ones to wait for. */
    fun arm() {
        armed = true
    }

    /** The execution of the write transaction's statement has begun. */
    internal fun executionEntered() {
        if (!armed) return
        enteredThread.set(Thread.currentThread())
        executions.trySend(Unit)
    }

    /** The execution has returned: the transaction was taken. */
    internal fun executionFinished() {
        if (armed) finished.incrementAndGet()
    }

    /** The execution was refused: the lock could not be taken. */
    internal fun executionFailed() {
        if (armed) failed.incrementAndGet()
    }

    /** Waits until a writer has begun executing the write transaction's statement. */
    suspend fun await() {
        executions.receive()
    }

    /** How many of the observed executions have returned. */
    fun finishedExecutions(): Int = finished.get()

    /** How many of the observed executions were refused. */
    fun failedExecutions(): Int = failed.get()

    /**
     * The writer that began the write transaction last is inside SQLite itself.
     *
     * The thread that began the execution is asked for its stack: a writer that
     * waits for the write lock is inside the native step of the bundled driver.
     *
     * Contention observation seam for issue #3389: no supported Room/SQLite driver API
     * exposes "blocked inside sqlite3_step", so the private bundled-driver frame name is
     * isolated here. A driver upgrade that renames it fails in this single helper rather
     * than spreading stack-trace parsing across the tests.
     */
    fun waitingInNativeStep(): Boolean {
        val thread = enteredThread.get() ?: return false
        return thread.stackTrace.any { it.className == NATIVE_STEP && it.methodName == "nativeStep" }
    }

    /** Diagnostic snapshot for a failed contention observation. */
    fun contentionDiagnostic(): String {
        val thread = enteredThread.get()
        if (thread == null) return "no write-transaction execution was registered"
        return buildString {
            appendLine("registered executions: entered")
            appendLine("finished executions: ${finished.get()}")
            appendLine("failed executions: ${failed.get()}")
            appendLine("observed thread: ${thread.name}")
            appendLine("expected frame: $NATIVE_STEP.nativeStep")
            appendLine("actual stack trace:")
            thread.stackTrace.forEach { appendLine("  at $it") }
        }
    }

    /**
     * Waits for the observed writer to enter the bundled driver's native step.
     *
     * Returns `true` when the frame is observed and `false` when the window
     * expires without seeing it. A `false` result is not by itself a failure of
     * the driver: the caller decides how to report it, using
     * [contentionDiagnostic].
     */
    suspend fun awaitNativeStep(
        window: kotlin.time.Duration,
        poll: kotlin.time.Duration,
    ): Boolean =
        kotlinx.coroutines.withContext(Dispatchers.Default) {
            kotlinx.coroutines.withTimeoutOrNull(window) {
                while (!waitingInNativeStep()) kotlinx.coroutines.delay(poll)
                true
            } ?: false
        }

    private companion object {
        /** The native step of the bundled driver — the call that blocks for the lock. */
        const val NATIVE_STEP = "androidx.sqlite.driver.bundled.BundledSQLiteStatementKt"
    }
}

/**
 * A driver that reports the write transactions its connections execute.
 *
 * The driver is the database's own, with one thing added: the statement that
 * begins a write transaction is wrapped, so that the probe learns when the
 * statement is **executed** — the moment the writer reaches for the lock — and
 * whether the execution returned or was refused.
 *
 * The wrapping costs the writer nothing: the statement behind the wrapper is the
 * real one, and every call goes to it.
 */
class ObservingDriver(private val delegate: SQLiteDriver, private val probe: WriteTransactionProbe) : SQLiteDriver {
    override fun open(fileName: String): SQLiteConnection {
        val connection = delegate.open(fileName)
        return object : SQLiteConnection by connection {
            override fun prepare(sql: String): SQLiteStatement {
                val statement = connection.prepare(sql)
                return if (sql.startsWith(WRITE_TRANSACTION)) {
                    ObservingStatement(statement, probe)
                } else {
                    statement
                }
            }
        }
    }

    override val hasConnectionPool: Boolean get() = delegate.hasConnectionPool

    private companion object {
        /** How Room begins a write transaction. */
        const val WRITE_TRANSACTION = "BEGIN IMMEDIATE"
    }
}

/**
 * A statement that reports its own execution.
 *
 * The report is raised *before* the statement is executed and after it returns,
 * so a test can tell an execution that is waiting for the lock from one that
 * has already got it.
 */
private class ObservingStatement(private val delegate: SQLiteStatement, private val probe: WriteTransactionProbe) :
    SQLiteStatement by delegate {
    override fun step(): Boolean {
        probe.executionEntered()
        try {
            val stepped = delegate.step()
            probe.executionFinished()
            return stepped
        } catch (refused: SQLiteException) {
            // The lock could not be taken: the statement was refused, not
            // executed and abandoned. The refusal is reported and passed on.
            probe.executionFailed()
            throw refused
        }
    }
}
