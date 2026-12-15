@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.core.sync

import com.singularity.todo.test.fakes.SharedProfile
import com.singularity.todo.test.fakes.SharedSyncServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The server's profile table.
 *
 * The profiles of an account are the server's to hold, so the table beside the
 * document tables is where a device learns of a profile. Three things have to
 * hold of it, and none of them is about the profile itself:
 *
 * - **it is scoped by account** — one account's profiles are invisible to
 *   another, exactly as its rows are;
 * - **it is keyed by id** — the same profile registered twice is one profile,
 *   and two accounts may hold the same profile id without colliding;
 * - **it is written under the server's own lock** — the table is read and
 *   written from the test's thread and the devices' threads alike, and an
 *   unsynchronised map read while another thread writes it is a corrupted
 *   table, not a slow one.
 */
@Tag("fast")
class SharedSyncServerProfileTableTest {
    @Test
    fun `one account's profiles are invisible to another account`() =
        runTest {
            val server = SharedSyncServer()
            server.registerProfile("account-a", profile("p1", "Work"))
            server.registerProfile("account-b", profile("p2", "Personal"))

            assertEquals(1, server.profiles("account-a").size)
            assertEquals("Work", server.profiles("account-a").single().name)
            assertEquals(1, server.profiles("account-b").size)
            assertEquals("Personal", server.profiles("account-b").single().name)
            assertTrue(server.profiles("account-c").isEmpty(), "an account that registered nothing holds nothing")
        }

    @Test
    fun `registering the same profile twice is one profile`() =
        runTest {
            val server = SharedSyncServer()
            server.registerProfile("account-a", profile("p1", "Work"))
            server.registerProfile("account-a", profile("p1", "Work"))

            assertEquals(1, server.profiles("account-a").size, "the profile is registered by its id, once")
        }

    @Test
    fun `two accounts may hold the same profile id`() =
        runTest {
            val server = SharedSyncServer()
            server.registerProfile("account-a", profile("shared-id", "Work"))
            server.registerProfile("account-b", profile("shared-id", "Work"))

            assertEquals(1, server.profiles("account-a").size)
            assertEquals(1, server.profiles("account-b").size)
        }

    /**
     * The table is read and written at the same time, and stays whole.
     *
     * The writers and the readers run on real parallel threads: a
     * single-threaded test would find nothing, because the race needs two
     * threads at once. The readers take a snapshot of the table while the
     * writers are still filling it, so an unsynchronised table is read while
     * it is being written — the read either throws or sees a table that is
     * not the table.
     *
     * The readers are released at the same moment as the writers, and they
     * read until the writers are done: a test where the writers finish before
     * the readers start proves nothing, because there is no overlap left to
     * race in.
     *
     * The overlap comes from the gate, not from the volume: the table is
     * small on purpose, because a test that needs forty thousand rows to
     * create a race is a test whose runtime is a function of the machine. A
     * writer that fails must not leave the readers waiting for a flag nobody
     * is going to set — so the flag is set whatever happens, and the failure
     * travels out instead of hanging the test.
     */
    @Test
    fun `concurrent registration and reading leave the table whole`() =
        runTest {
            val server = SharedSyncServer()
            val writersDone = AtomicBoolean(false)
            val start = CompletableDeferred<Unit>()
            // A pool of real threads: the race needs two of them at once, and a
            // single-threaded dispatcher would serialise the very overlap the
            // test is about.
            val dispatcher =
                Executors
                    .newFixedThreadPool(WRITERS + READERS) { runnable ->
                        Thread(runnable, "profile-table-race")
                    }.asCoroutineDispatcher()
            try {
                withContext(dispatcher) {
                    coroutineScope {
                        // Every writer registers under an account of its own: two
                        // threads must not lose one another's account table.
                        val writers =
                            (1..WRITERS).map { account ->
                                async {
                                    start.await()
                                    repeat(ROWS_PER_WRITER) { row ->
                                        server.registerProfile(
                                            "account-$account",
                                            profile("p-$account-$row", "Profile $account-$row"),
                                        )
                                    }
                                }
                            }
                        val readers =
                            (1..READERS).map {
                                async {
                                    start.await()
                                    var reads = 0
                                    while (!writersDone.get() || reads < READS_AFTER) {
                                        val seen = server.profiles("account-1")
                                        // Every snapshot is a list of whole profiles: a
                                        // read that caught the table mid-write would see
                                        // an entry that is not there, or a half-built one.
                                        assertTrue(
                                            seen.all { it.id.isNotEmpty() && it.name.isNotEmpty() },
                                            "a snapshot must hold whole profiles",
                                        )
                                        assertEquals(
                                            seen.size,
                                            seen.distinctBy { it.id }.size,
                                            "a snapshot must not hold the same profile twice",
                                        )
                                        reads += 1
                                        // A reader that never yields takes the
                                        // thread the writer needs: the race is
                                        // between them, and starving the writers
                                        // would leave nothing to race with.
                                        yield()
                                    }
                                }
                            }
                        // Everyone is at the gate; the door opens for all of them at
                        // once, so the readers are running while the table is being
                        // filled.
                        start.complete(Unit)
                        try {
                            writers.awaitAll()
                        } finally {
                            // A writer that failed must not leave the readers
                            // waiting for a flag nobody will set.
                            writersDone.set(true)
                        }
                        readers.awaitAll()
                    }
                }
            } finally {
                // The pool holds threads that are not daemons: a test that
                // leaves them open holds the JVM open with them.
                dispatcher.close()
            }

            for (account in 1..WRITERS) {
                assertEquals(
                    ROWS_PER_WRITER,
                    server.profiles("account-$account").size,
                    "account-$account kept its own profiles",
                )
            }
        }

    /**
     * The list a caller receives is its own.
     *
     * A read that handed back the server's own collection would let the caller
     * change the server's table by holding on to it — and the change would show
     * up in a later read, from a device that never registered anything.
     */
    @Test
    fun `the list a caller receives is a snapshot of its own`() =
        runTest {
            val server = SharedSyncServer()
            server.registerProfile(ACCOUNT, profile("p1", "Work"))

            val first = server.profiles(ACCOUNT)
            val second = server.profiles(ACCOUNT)

            assertEquals(first, second, "two reads see the same table")
            assertNotSame(first, second, "two reads do not hand back the same collection")
        }

    private fun profile(
        id: String,
        name: String,
    ): SharedProfile = SharedProfile(id = id, name = name, emoji = "🏠", colorIdx = 0)

    private companion object {
        const val ACCOUNT = "account-a"

        /** How many accounts register at once, each on a thread of its own. */
        const val WRITERS = 4

        /**
         * How many profiles each of them registers.
         *
         * Enough that the table is still being filled while the readers are
         * reading it: a write phase that ends before the first read begins
         * leaves no window for the race. The overlap is the gate's doing, so
         * the count only has to be big enough to still be in progress when
         * the readers are let in.
         */
        const val ROWS_PER_WRITER = 200

        /** How many threads read the table while the writers work. */
        const val READERS = 2

        /** How many times each of them reads it after the writers are done. */
        const val READS_AFTER = 16
    }
}
