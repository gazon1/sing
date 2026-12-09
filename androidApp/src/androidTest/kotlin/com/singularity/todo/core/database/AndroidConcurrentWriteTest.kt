package com.singularity.todo.core.database

import android.content.Context
import android.database.sqlite.SQLiteDatabaseLockedException
import androidx.room3.TransactionScope
import androidx.room3.withWriteTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.MediumTest
import com.singularity.todo.core.database.contract.createSqlDriver
import com.singularity.todo.testing.InstrumentedTestBase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.sql.SQLException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import android.database.SQLException as AndroidSQLException

/**
 * Two Room instances over one file, writing at the same time — on a device.
 *
 * ## What is under test
 *
 * A read-modify-write has to happen as one step. A read outside the write
 * transaction is what loses an edit: the read sees the row as it was, another
 * writer changes it, and the write puts back what the read saw — so the other
 * writer's change is gone, and both writes report success.
 *
 * The boundary that closes that window is the database's write transaction: a
 * database has one writer, so write transactions run one after another, and a
 * read *inside* a write transaction sees what the writer before it wrote.
 *
 * The JVM tier proves this on the JVM (TaskRepositoryAtomicWriteTest). This
 * proves it on a device: the app's own SQLite - the bundled driver the app
 * ships - opening a real file in the device's filesystem, in the device's
 * process, with the device's page size behind it. The driver is the same one
 * the JVM tier uses; the device around it is not.
 *
 * ## Two instances, one file
 *
 * The two writers are two *independent Room instances* over the same file, not
 * two writers on one instance. With one instance the second writer waits inside
 * Room's own connection pool, where a test cannot see it, and "the writer is
 * blocked" and "the writer never ran" look the same. With two instances each
 * writer has a connection of its own, and the second one meets the database's
 * write lock — the lock the first writer's transaction holds.
 *
 * ## How the contention is observed
 *
 * The observation is made from the test's own thread, while the first writer
 * holds its transaction open:
 *
 * - the first writer holds its transaction and says so;
 * - a write transaction on the second instance is *refused* — the lock is
 *   exclusive, and the refusal is the proof of it;
 * - the row is unchanged, because a refusal is not a write;
 * - the first writer is released, and the second instance's read-modify-write
 *   then sees what the first writer committed.
 *
 * ## What this does not claim
 *
 * The second writer is *refused*, not *queued*. SQLite answers a write that
 * meets a held lock with `SQLITE_BUSY` once the connection's busy timeout is
 * over — and the timeout bounds a wait, it is not a queue of writers that
 * are served one after another. Nothing in this test says that a writer
 * which already started waits for the lock and then goes on to write: it
 * says that the lock is held against it while it is held, and that the write
 * that follows the commit sees what the commit wrote.
 *
 * Making the second writer *succeed* would take a retry — a policy about
 * when to try again — and that is a decision about the application, not
 * about SQLite. It is not made here, and this test does not stand in for it.
 *
 * Nothing here waits for a duration to make a race happen, and nothing is
 * inferred from a signal raised *before* a call: a thread that says "I am
 * about to write" proves nothing about the lock, because the scheduler may
 * pause it between the signal and the write. The refusal cannot be arranged
 * that way — the first writer's transaction is open, so the write lock is
 * held, so a write from another connection cannot succeed; and it is made on
 * the test's own thread, so no scheduling decision can make the observation
 * vacuous.
 *
 * ## The negative control
 *
 * The same read *outside* a transaction, taken while the first writer still
 * holds its transaction, must see the old value. That is what makes the claim
 * a claim — the two reads differ because of the transaction, and a writer that
 * read outside one would write the old value back and fail the final
 * assertion.
 */
@RunWith(AndroidJUnit4::class)
@MediumTest
@Suppress("NoRunBlocking") // Instrumented test: the database seam is a suspend API.
class AndroidConcurrentWriteTest : InstrumentedTestBase() {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private val databases = mutableListOf<AppDatabase>()

    /**
     * The thread that holds the write lock, while one is running.
     *
     * The teardown waits for it before it closes the databases: a database
     * closed while a writer still holds it fails the writer in a way that has
     * nothing to do with the property under test, and the next test finds a
     * database with a transaction in it.
     */
    private var writer: Thread? = null

    @After
    fun tearDown() {
        // The writer is waited for before the databases are closed. A writer
        // that is still alive when the wait is over is a test that has already
        // failed, and the databases are left open rather than closed under it:
        // closing them would fail the writer in a way that has nothing to do
        // with the property under test.
        writer?.join(JOIN_SECONDS * 1000)
        if (writer?.isAlive == true) {
            return
        }
        databases.forEach { it.close() }
        databases.clear()
        listOf(FIXTURE_NAME, "$FIXTURE_NAME-wal", "$FIXTURE_NAME-shm", "$FIXTURE_NAME-journal")
            .forEach { name -> context.getDatabasePath(name).delete() }
    }

    @Test
    fun theWriteLockIsExclusiveTheRefusedWriteChangesNothingAndTheNextWriteSeesTheCommit() =
        runBlocking {
            val file = context.getDatabasePath(FIXTURE_NAME)
            file.parentFile?.mkdirs()
            val first = open(file)
            val second = open(file)
            seed(first)

            // The first writer holds its transaction open until the test lets it go.
            val holding = CountDownLatch(1)
            val release = CountDownLatch(1)
            // Whatever went wrong in the writer's thread, if anything.
            val writerFailure = AtomicReference<Throwable?>()
            // What the second writer read inside its transaction.
            val read = AtomicReference<String>()

            val firstWriter =
                thread(name = "first-writer") {
                    try {
                        runBlocking {
                            // The transaction's own result is Unit: the last
                            // thing it does is wait for the test to let it
                            // go. The type is spelled out because the value
                            // of the transaction would otherwise be inferred
                            // from the catch branch below, which is a
                            // Boolean.
                            first.withWriteTransaction<Unit> {
                                writeName(FIRST_WRITER_NAME)
                                holding.countDown()
                                // No timeout: the transaction is held until the
                                // test says so. A writer that let go of the
                                // lock on its own would release it before the
                                // test looked at the second writer, and the
                                // contention would be observed after the
                                // commit instead of during it.
                                release.await()
                            }
                        }
                    } catch (failure: Throwable) {
                        writerFailure.compareAndSet(null, failure)
                    }
                }
            writer = firstWriter

            try {
                assertTrue(
                    "the first writer never took the write lock" + writerFailureSuffix(writerFailure),
                    holding.await(HOLD_SECONDS, TimeUnit.SECONDS),
                )

                // The negative control: the same read, outside any transaction, while the
                // first writer still holds its transaction. It must see the value from
                // before the commit — the difference between this read and the second
                // writer's is the transaction, and nothing else.
                assertEquals(
                    "a read outside the transaction must not see the write the first writer has not committed",
                    SEEDED_NAME,
                    readName(second),
                )

                // The contention, observed where it happens: the first writer's
                // transaction is open, so the write lock is held, so a write
                // transaction on the other instance cannot get it.
                val refused =
                    runCatching {
                        second.withWriteTransaction {
                            writeName(REFUSED_NAME)
                        }
                    }.exceptionOrNull()
                assertTrue(
                    "a write transaction on the second instance must be refused while the first " +
                        "writer holds the write lock — that refusal is the proof the lock is " +
                        "exclusive, was: $refused",
                    refused != null && isLockFailure(refused),
                )
                assertEquals(
                    "a refused write transaction must not have changed the row",
                    SEEDED_NAME,
                    readName(second),
                )
            } finally {
                // The writer is released whatever happened above, and waited for: a
                // writer left waiting on the latch would keep the file open after
                // the test, and the next test would find a database with a
                // transaction in it.
                release.countDown()
                firstWriter.join(JOIN_SECONDS * 1000)
            }

            assertFalse(
                "the first writer's thread did not end" + writerFailureSuffix(writerFailure),
                firstWriter.isAlive,
            )
            writerFailure.get()?.let { throw it }

            // The lock is free again: the second instance's read-modify-write runs
            // the whole way through, and it must see what the first writer
            // committed — a read outside a transaction would have seen the value
            // from before the commit and written it back.
            second.withWriteTransaction {
                val seen = readName()
                read.set(seen)
                writeName("$seen (second writer)")
            }

            assertEquals(
                "the second writer must read what the first writer wrote — a read outside the " +
                    "transaction would have seen the value from before the commit",
                FIRST_WRITER_NAME,
                read.get(),
            )
            assertEquals(
                "both writers' changes must be on the row: the second writer writes back what it read",
                "$FIRST_WRITER_NAME (second writer)",
                readName(second),
            )
        }

    /** A Room instance over [file] — its own pool, its own connections. */
    private fun open(file: File): AppDatabase =
        AppDatabaseFactory.build(createSqlDriver(), file.absolutePath).also { databases += it }

    /** The row the two writers write to. */
    private fun seed(database: AppDatabase) {
        runBlocking {
            database.withWriteTransaction {
                usePrepared(
                    "INSERT INTO profiles (id, name, emoji, color_idx, is_default, created_at, " +
                        "updated_at) VALUES ('p1', '$SEEDED_NAME', 'W', 0, 1, 1000, 1000)",
                ) { statement -> statement.step() }
            }
        }
    }

    /** The name the row carries, read inside the transaction. */
    private suspend fun TransactionScope<*>.readName(): String =
        usePrepared("SELECT name FROM profiles WHERE id = 'p1'") { statement ->
            if (statement.step()) statement.getText(0) else ""
        }

    /** The name the row carries, read outside any transaction. */
    private suspend fun readName(database: AppDatabase): String =
        database.useConnection(isReadOnly = true) { transactor ->
            transactor.usePrepared("SELECT name FROM profiles WHERE id = 'p1'") { statement ->
                if (statement.step()) statement.getText(0) else ""
            }
        }

    /** Writes the row's name, inside the transaction. */
    private suspend fun TransactionScope<*>.writeName(name: String) {
        usePrepared("UPDATE profiles SET name = '$name' WHERE id = 'p1'") { statement ->
            statement.step()
        }
    }

    /**
     * Whether the failure is SQLite refusing to write because the lock is held.
     *
     * The refusal is recognised by three things together, never by a word that
     * happens to be in the message:
     *
     * 1. **the failure is a SQLite exception** — the type the drivers raise:
     *    the bundled driver raises `android.database.SQLException` on Android
     *    and `java.sql.SQLException` on the JVM, and the framework driver
     *    raises `android.database.sqlite.SQLiteDatabaseLockedException`, which
     *    is an `android.database.SQLException` too;
     * 2. **the message is the format that driver writes** — the bundled
     *    driver's "Error code: 5, message: database is locked", the framework
     *    driver's "database is locked (code 5 SQLITE_BUSY)";
     * 3. **the code is the refusal's code** — `SQLITE_BUSY` (5) or
     *    `SQLITE_LOCKED` (6), and where the format states a name as well, the
     *    name is the name that code goes by.
     *
     * A message that only looks like SQLite's is not enough: "Error code: 5,
     * unrelated failure" in somebody else's exception is not a refusal, and a
     * test that accepts it proves nothing about the lock.
     *
     * The limitation is deliberate, and it is the whole point of the check:
     * neither driver exposes the result code as a field — the bundled one
     * writes it into the message and nowhere else — so the message *is* the
     * contract, and it is read in the driver's own format only. A failure
     * that carries neither the format nor the code is not a refusal this test
     * can claim, and it says so rather than passing.
     */
    private fun isLockFailure(failure: Throwable): Boolean {
        var current: Throwable? = failure
        while (current != null) {
            if (isSqliteRefusal(current)) return true
            current = current.cause
        }
        return false
    }

    /**
     * Whether this one failure is SQLite's own refusal, in a driver's own words.
     *
     * The chain of causes is walked by [isLockFailure], so a refusal that Room
     * or the driver wrapped is still found.
     */
    private fun isSqliteRefusal(failure: Throwable): Boolean {
        if (!isSqliteException(failure)) return false
        val message = failure.message ?: return false
        return isBundledRefusal(message) || isFrameworkRefusal(message)
    }

    /**
     * The bundled driver's own refusal: "Error code: 5, message: database is locked".
     *
     * The message has to be that format — a number in somebody else's words is
     * not a result code — the words after it have to be SQLite's own — a result
     * code in somebody else's words is not a refusal — and the code has to be
     * the refusal's code.
     */
    private fun isBundledRefusal(message: String): Boolean {
        val match = BUNDLED_REFUSAL.matchEntire(message) ?: return false
        val code = match.groupValues[1].toIntOrNull() ?: return false
        return code == SQLITE_BUSY || code == SQLITE_LOCKED
    }

    /**
     * The framework driver's own refusal: "database is locked (code 5 SQLITE_BUSY)".
     *
     * The whole message has to be the driver's own wording — the words SQLite
     * writes and nothing in front of them — and the format states the code
     * and the name, and the two have to agree: a message that says `code 5
     * SQLITE_LOCKED` says two things at once, and SQLite says neither.
     */
    private fun isFrameworkRefusal(message: String): Boolean {
        val match = FRAMEWORK_REFUSAL.matchEntire(message) ?: return false
        val code = match.groupValues[1].toIntOrNull() ?: return false
        val name = match.groupValues[2]
        return NAME_BY_CODE[code] == name
    }

    /**
     * Whether the failure is one of the types the SQLite drivers raise.
     *
     * Android's own `SQLException` is not a `java.sql.SQLException` — it is a
     * `RuntimeException` of its own — so the two are asked separately: the
     * JVM's driver raises the `java.sql` one, Android's raises the other.
     */
    private fun isSqliteException(failure: Throwable): Boolean =
        failure is SQLException || failure is AndroidSQLException

    @Test
    fun aRefusalIsRecognisedByTheResultCodeSqliteStates() {
        assertTrue(
            "the busy error of the bundled driver must be recognised — it is the refusal " +
                "this test is about",
            isLockFailure(AndroidSQLException("Error code: 5, message: database is locked")),
        )
        assertTrue(
            "the locked error of the bundled driver must be recognised — it is the same " +
                "refusal in another wording",
            isLockFailure(AndroidSQLException("Error code: 6, message: database table is locked")),
        )
        assertTrue(
            "the locked schema of the bundled driver must be recognised — it is the same " +
                "refusal in a third wording",
            isLockFailure(AndroidSQLException("Error code: 6, message: database schema is locked")),
        )
        assertTrue(
            "the same refusal of the JVM's driver — which raises java.sql.SQLException — must " +
                "be recognised too",
            isLockFailure(SQLException("Error code: 5, message: database is locked")),
        )
        assertTrue(
            "the busy error of the framework driver must be recognised",
            isLockFailure(SQLiteDatabaseLockedException("database is locked (code 5 SQLITE_BUSY)")),
        )
        assertTrue(
            "the locked error of the framework driver must be recognised",
            isLockFailure(SQLiteDatabaseLockedException("database table is locked (code 6 SQLITE_LOCKED)")),
        )
        assertTrue(
            "a refusal that Room or the driver wrapped is still a refusal",
            isLockFailure(
                RuntimeException(
                    "the transaction failed",
                    AndroidSQLException("Error code: 5, message: database is locked"),
                ),
            ),
        )
    }

    @Test
    fun aFailureThatMerelyMentionsTheLockIsNotARefusal() {
        assertFalse(
            "somebody else's failure is not a refusal, however much it mentions the lock",
            isLockFailure(IllegalStateException("the writer was busy with another database")),
        )
        assertFalse(
            "a message that looks like SQLite's but is not a SQLite exception is not a refusal",
            isLockFailure(IllegalStateException("Error code: 5, unrelated failure")),
        )
        assertFalse(
            "a SQLite exception whose message is not the driver's own format is not a refusal",
            isLockFailure(AndroidSQLException("Error code: 5")),
        )
        assertFalse(
            "a result code in somebody else's words is not a refusal, however exact the code is",
            isLockFailure(AndroidSQLException("Error code: 5, message: unrelated failure")),
        )
        assertFalse(
            "a refusal that carries something else after SQLite's own words is not the " +
                "message the driver wrote",
            isLockFailure(AndroidSQLException("Error code: 5, message: database is locked: tasks")),
        )
        assertFalse(
            "a code that is neither busy nor locked is not a refusal",
            isLockFailure(AndroidSQLException("Error code: 19, message: constraint failed")),
        )
        assertFalse(
            "a code that disagrees with the name it is written beside is not a refusal",
            isLockFailure(AndroidSQLException("database is locked (code 5 SQLITE_LOCKED)")),
        )
        assertFalse(
            "a message that ends in the driver's words but says something else in front of " +
                "them is not the message the driver wrote",
            isLockFailure(AndroidSQLException("unrelated failure (code 5 SQLITE_BUSY)")),
        )
        assertFalse(
            "a number that is not SQLite's result code at all is not a refusal",
            isLockFailure(AndroidSQLException("Error code: 42, message: the answer")),
        )
    }

    /** What the writer's thread failed with, appended to a message about it. */
    private fun writerFailureSuffix(failure: AtomicReference<Throwable?>): String {
        val cause = failure.get() ?: return ""
        return " — the writer's thread failed with: $cause"
    }

    private companion object {
        /** SQLite's result code for a write that meets a busy database. */
        const val SQLITE_BUSY = 5

        /** SQLite's result code for a write that meets a locked table. */
        const val SQLITE_LOCKED = 6

        /**
         * The bundled driver's own format: "Error code: 5, message: database is locked".
         *
         * The wording is SQLite's own — "database is locked", "database table is locked",
         * "database schema is locked" — because a number in somebody else's words is not a
         * result code, and a result code in somebody else's words is not a refusal.
         */
        val BUNDLED_REFUSAL = Regex("Error code: (\\d+), message: database(?: table| schema)? is locked")

        /**
         * The framework driver's own format: "database is locked (code 5 SQLITE_BUSY)"
         * and "database table is locked (code 6 SQLITE_LOCKED)".
         *
         * The whole message has to be that format — the word SQLite writes and
         * nothing in front of it — because a message that ends in the same
         * words is not the message the driver wrote.
         */
        val FRAMEWORK_REFUSAL = Regex("database(?: table)? is locked \\(code (\\d+) (SQLITE_[A-Z_]+)\\)")

        /** The name each refusal code goes by — the code and the name have to agree. */
        val NAME_BY_CODE = mapOf(SQLITE_BUSY to "SQLITE_BUSY", SQLITE_LOCKED to "SQLITE_LOCKED")

        /** The name of the fixture file, in the app's own databases directory. */
        const val FIXTURE_NAME = "android-concurrency-fixture.db"

        /** The name the row carries before either writer touches it. */
        const val SEEDED_NAME = "Work"

        /** The name the first writer commits. */
        const val FIRST_WRITER_NAME = "written by the first writer"

        /** The name the refused transaction tried to write. */
        const val REFUSED_NAME = "written by a writer that was refused"

        /** How long the first writer is given to take the write lock. */
        const val HOLD_SECONDS = 30L

        /** How long the test waits for a writer's thread to end. */
        const val JOIN_SECONDS = 30L
    }
}
