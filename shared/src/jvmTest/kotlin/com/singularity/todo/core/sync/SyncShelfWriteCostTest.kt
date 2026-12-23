package com.singularity.todo.core.sync

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import com.singularity.todo.core.database.DatabaseTestFixture
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.TimeSource

@Tag("slow")
@Tag("slow:data")
class SyncShelfWriteCostTest {
    @Test
    fun `measure writes for two hundred unreadable events and their redelivery`() =
        runTest {
            DatabaseTestFixture.onDisk().use { fixture ->
                SyncReliabilitySeed.plant(fixture.database())
                val driver = CountingShelfDriver(fixture.driver())
                val dao = fixture.anotherInstance(driver = driver).syncDeadLetterDao()
                val scope = SyncReliabilitySeed.liveScope
                val rows =
                    List(200) { index ->
                        SyncDeadLetterEntity(
                            patchId =
                                SyncDeadLetterEntity.corruptEventId(
                                    scope.ownerId,
                                    scope.profileId,
                                    index.toLong(),
                                    "task",
                                    "event-$index",
                                ),
                            ownerId = scope.ownerId,
                            profileId = scope.profileId,
                            entityId = "event-$index",
                            entityType = "task",
                            payload = "\"unreadable\"",
                            createdAt = index.toLong(),
                            failedAt = index.toLong(),
                            attempts = 1,
                        )
                    }
                // Opening Room, schema validation and the seed are outside the measured interval.
                assertTrue(dao.getAll().isEmpty())
                measure("first delivery", driver, dao, rows)
                assertEquals(200, dao.getAll().size)
                measure("redelivery", driver, dao, rows)
                assertTrue(dao.getAll().all { it.attempts == 2 })
            }
        }

    private suspend fun measure(
        label: String,
        driver: CountingShelfDriver,
        dao: SyncDeadLetterDao,
        rows: List<SyncDeadLetterEntity>,
    ) {
        driver.clear()
        val start = TimeSource.Monotonic.markNow()
        rows.forEach { assertTrue(dao.shelveInboundAndTrim(it, keep = 200)) }
        val elapsed = start.elapsedNow()
        val counts = driver.counts()
        assertTrue(counts.values.sum() >= rows.size, "the driver observed the real SQL executions")
        println("shelf write cost: $label, ${rows.size} events, $counts, elapsed=$elapsed")
    }
}

/** Counts executions, including reuse of prepared statements, without counting SELECT result rows. */
private class CountingShelfDriver(private val delegate: SQLiteDriver) : SQLiteDriver {
    private val executions = ConcurrentHashMap<String, AtomicInteger>()

    override val hasConnectionPool: Boolean get() = delegate.hasConnectionPool

    override fun open(fileName: String): SQLiteConnection {
        val connection = delegate.open(fileName)
        return object : SQLiteConnection by connection {
            override fun prepare(sql: String): SQLiteStatement {
                val statement = connection.prepare(sql)
                val verb = sql.trimStart().substringBefore(' ').uppercase()
                return object : SQLiteStatement by statement {
                    private var started = false

                    override fun step(): Boolean {
                        if (!started) {
                            executions.computeIfAbsent(verb) { AtomicInteger() }.incrementAndGet()
                            started = true
                        }
                        return statement.step()
                    }

                    override fun reset() {
                        statement.reset()
                        started = false
                    }
                }
            }
        }
    }

    fun clear() = executions.clear()

    fun counts(): Map<String, Int> = executions.mapValues { it.value.get() }.toSortedMap()
}
