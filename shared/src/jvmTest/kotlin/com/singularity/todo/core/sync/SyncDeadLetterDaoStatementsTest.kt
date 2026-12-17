package com.singularity.todo.core.sync

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.feature.auth.OwnerRowIds
import com.singularity.todo.feature.auth.OwnerScopedEraser
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The dead-letter shelf's statements, as the real database runs them.
 *
 * ## Why a real database and not a fake
 *
 * The shelf is exercised everywhere else through hand-written fakes, and a fake is
 * written by reading the SQL — so a disagreement between the two (an insert that
 * replaces instead of being ignored, a bump that counts another account's row, a trim
 * that touches an outbound patch) is invisible until the app runs it. These tests run
 * against Room itself, so the fake and the SQL cannot drift apart unnoticed: the fake
 * has to agree with what the database does, or the guard contract fails.
 *
 * ## The two kinds of row
 *
 * The shelf holds an outbound patch (this device could not deliver it) and an inbound
 * event (this device could not read it), told apart by the key. They cannot be treated
 * alike: an outbound patch can be put back on the outbox and an inbound event cannot,
 * the inbound rows are capped per account, and the erase's summary has to say which
 * kind it is counting.
 */
@Tag("slow")
@Tag("slow:data")
class SyncDeadLetterDaoStatementsTest {
    @field:AutoClose
    private val fixture = DatabaseTestFixture.inMemory()

    private val db: AppDatabase by lazy { fixture.database("dead-letter-statements") }

    private val dao: SyncDeadLetterDao get() = db.syncDeadLetterDao()

    // ─── the ignored insert ──────────────────────────────────────────────────

    /**
     * An inbound row is written once, and a second write of the same key is ignored.
     *
     * The row says when this device first saw the change and how many deliveries there
     * have been since. A second write that replaced it would move those timestamps and
     * reset the count — so the second sighting is dropped, not stored.
     */
    @Test
    fun `an inbound row is written once and a second write is ignored`() =
        runTest {
            val first = inboundRow("event-1", OWNER, failedAt = 100L, attempts = 1)
            assertTrue(dao.insertInbound(first) > 0, "the first sighting is written")

            val second = inboundRow("event-1", OWNER, failedAt = 200L, attempts = 9)
            assertTrue(dao.insertInbound(second) < 0, "the second sighting is ignored")

            val rows = dao.getAll()
            assertEquals(1, rows.size, "the shelf holds one row")
            val row = assertNotNull(rows.firstOrNull())
            assertEquals(100L, row.failedAt, "the first sighting's timestamp stands")
            assertEquals(1, row.attempts, "and so does its delivery count")
        }

    // ─── the delivery counter ────────────────────────────────────────────────

    /**
     * The delivery counter goes up by one — for the owning account only.
     *
     * The bump is owner-scoped: a key that belongs to another account is not this
     * account's row to count, and a bump that reached it would report deliveries of
     * somebody else's event.
     */
    @Test
    fun `the delivery counter counts the owner's row and nobody else's`() =
        runTest {
            dao.insertInbound(inboundRow("event-1", OWNER, failedAt = 100L, attempts = 1))
            dao.insertInbound(inboundRow("event-2", OTHER_OWNER, failedAt = 100L, attempts = 1))

            assertEquals(1, dao.bumpInboundDelivery(inboundKey(OWNER, "event-1"), OWNER))
            assertEquals(
                0,
                dao.bumpInboundDelivery(inboundKey(OTHER_OWNER, "event-2"), OWNER),
                "another account's key is not this account's row to count",
            )

            val mine = assertNotNull(dao.getAll().firstOrNull { it.ownerId == OWNER })
            assertEquals(2, mine.attempts, "the owner's row counted one more delivery")
            val theirs = assertNotNull(dao.getAll().firstOrNull { it.ownerId == OTHER_OWNER })
            assertEquals(1, theirs.attempts, "and the other account's row did not move")
        }

    /**
     * The delivery counter cannot move an outbound patch's `attempts`.
     *
     * The column means two different things depending on the kind of row, and only one
     * of them is a delivery count. For an inbound row `attempts` is the number of times
     * the server delivered an event this device cannot read; for an outbound patch it
     * is the number of *failed deliveries*, and that number is what decides when the
     * user's own patch is moved to the shelf. A counter that reached an outbound patch
     * would spend the user's retry budget without a single delivery having failed — the
     * patch would be shelved sooner than the policy says, and the shelf would claim a
     * failure that never happened.
     *
     * The guard is in the statement, so it is pinned here against the real database:
     * a fake that forgot it would pass every other test in this file.
     */
    @Test
    fun `the delivery counter does not move an outbound patch`() =
        runTest {
            dao.insertInbound(inboundRow("event-1", OWNER, failedAt = 100L, attempts = 1))
            dao.insert(outboundRow("patch-1", OWNER))

            assertEquals(
                1,
                dao.bumpInboundDelivery(inboundKey(OWNER, "event-1"), OWNER),
                "the owner's inbound row is counted",
            )
            assertEquals(
                0,
                dao.bumpInboundDelivery("patch-1", OWNER),
                "an outbound patch has no deliveries to count",
            )
            assertEquals(
                0,
                dao.bumpInboundDelivery(inboundKey(OTHER_OWNER, "event-2"), OWNER),
                "another account's key is not this account's row to count",
            )

            val outbound = assertNotNull(dao.getAll().firstOrNull { it.patchId == "patch-1" })
            assertEquals(
                10,
                outbound.attempts,
                "the user's own patch must not spend its retry budget on a delivery that never failed",
            )
            val inbound = assertNotNull(dao.getAll().firstOrNull { it.ownerId == OWNER })
            assertEquals(2, inbound.attempts, "the owner's inbound row counted one more delivery")
            assertEquals(
                0,
                dao.countInboundForOwner(OTHER_OWNER),
                "and nothing of another account's was touched",
            )
        }

    // ─── the per-account trim ────────────────────────────────────────────────

    /**
     * The trim keeps the newest inbound rows of one account and drops the older ones.
     *
     * The cap is per account, and it applies to the inbound rows only: an outbound
     * patch is the user's own work and is never trimmed away by a policy about rows
     * this device could not read.
     */
    @Test
    fun `the trim keeps the newest inbound rows and leaves the outbound patch alone`() =
        runTest {
            dao.insertInbound(inboundRow("oldest", OWNER, failedAt = 100L))
            dao.insertInbound(inboundRow("middle", OWNER, failedAt = 200L))
            dao.insertInbound(inboundRow("newest", OWNER, failedAt = 300L))
            dao.insert(outboundRow("patch-1", OWNER))
            dao.insertInbound(inboundRow("other-account", OTHER_OWNER, failedAt = 50L))

            val dropped = dao.trimInboundForOwner(OWNER, keep = 2)

            assertEquals(1, dropped, "one row was over the cap")
            val keys = dao.getAll().map { it.patchId }
            assertTrue(inboundKey(OWNER, "oldest") !in keys, "the oldest inbound row is gone")
            assertTrue(inboundKey(OWNER, "middle") in keys, "the newer one stays")
            assertTrue(inboundKey(OWNER, "newest") in keys, "and so does the newest")
            assertTrue("patch-1" in keys, "an outbound patch is never trimmed away")
            assertTrue(
                inboundKey(OTHER_OWNER, "other-account") in keys,
                "another account's rows are not this account's to trim",
            )
        }

    // ─── the outbound-only delete ────────────────────────────────────────────

    /**
     * The outbound-only delete refuses an inbound key.
     *
     * The put-back path is the reason: an inbound row is a remote change this device
     * could not read, and putting it on the outbox would send somebody else's change as
     * this device's own work. The delete reports nothing deleted rather than doing it.
     */
    @Test
    fun `the outbound-only delete refuses an inbound key`() =
        runTest {
            dao.insertInbound(inboundRow("event-1", OWNER, failedAt = 100L))
            dao.insert(outboundRow("patch-1", OWNER))

            assertEquals(0, dao.deleteOutbound(inboundKey(OWNER, "event-1")))
            assertEquals(
                1,
                dao.countInboundForOwner(OWNER),
                "the inbound row is still on the shelf",
            )

            assertEquals(1, dao.deleteOutbound("patch-1"), "an outbound patch is deleted")
            assertEquals(0, dao.countOutboundForOwner(OWNER))
        }

    // ─── the erase ───────────────────────────────────────────────────────────

    /**
     * The erase takes both kinds of the owner's rows, and another account's survive.
     */
    @Test
    fun `the erase takes both kinds of the owner's rows`() =
        runTest {
            dao.insert(outboundRow("patch-1", OWNER))
            dao.insertInbound(inboundRow("event-1", OWNER, failedAt = 100L))
            dao.insert(outboundRow("patch-2", OTHER_OWNER))

            assertEquals(2, dao.deleteForOwner(OWNER), "both of the owner's rows go")
            assertEquals(0, dao.countForOwner(OWNER))
            assertEquals(1, dao.countForOwner(OTHER_OWNER), "another account's shelf survives")
        }

    /**
     * The erase's counts tell the two kinds apart.
     *
     * A summary that says "12 shelved patches" is a lie when three of them are remote
     * changes this device could not read: they are not patches, they cannot be
     * retried, and they are evidence of a change the server holds and this device does
     * not.
     */
    @Test
    fun `the erase's counts tell an outbound patch apart from an unreadable remote change`() =
        runTest {
            dao.insert(outboundRow("patch-1", OWNER))
            dao.insert(outboundRow("patch-2", OWNER))
            dao.insertInbound(inboundRow("event-1", OWNER, failedAt = 100L))

            val eraser = OwnerScopedEraser(db)
            val resolved = OwnerRowIds(OWNER, emptyList(), listOf(OWNER))

            val preview = eraser.preview(resolved)
            assertEquals(3, preview.deadLetter, "the shelf held three rows")
            assertEquals(
                1,
                preview.deadLetterInbound,
                "one of them was an unreadable remote change",
            )
            assertEquals(2, preview.deadLetterOutbound, "and two were this device's own patches")

            val erased = eraser.erase(resolved)
            assertEquals(3, erased.deadLetter, "the erase took all three")
            assertEquals(1, erased.deadLetterInbound, "the unreadable remote change went with them")
            assertEquals(0, dao.countForOwner(OWNER), "and the shelf is empty")
        }

    // ─── helpers ─────────────────────────────────────────────────────────────

    /** The key an unreadable inbound event is shelved under. */
    private fun inboundKey(
        ownerId: String,
        entityId: String,
    ) = SyncDeadLetterEntity.corruptEventId(
        ownerId = ownerId,
        profileId = PROFILE,
        lsn = 42L,
        entityType = "task",
        entityId = entityId,
    )

    /** An inbound row: a remote change this device could not read. */
    private fun inboundRow(
        entityId: String,
        ownerId: String,
        failedAt: Long,
        attempts: Int = 1,
    ) = SyncDeadLetterEntity(
        patchId = inboundKey(ownerId, entityId),
        ownerId = ownerId,
        profileId = PROFILE,
        entityId = entityId,
        entityType = "task",
        payload = "{\"broken\":true}",
        createdAt = failedAt,
        failedAt = failedAt,
        attempts = attempts,
        lastError = "the event payload does not decode",
    )

    /** An outbound row: a patch this device could not deliver. */
    private fun outboundRow(
        patchId: String,
        ownerId: String,
    ) = SyncDeadLetterEntity(
        patchId = patchId,
        ownerId = ownerId,
        profileId = PROFILE,
        entityId = "entity-$patchId",
        entityType = "task",
        payload = "{\"patch\":true}",
        createdAt = 1L,
        failedAt = 2L,
        attempts = 10,
        lastError = "the server refused it",
    )

    private companion object {
        const val OWNER = "owner-a"
        const val OTHER_OWNER = "owner-b"
        const val PROFILE = "profile-1"
    }
}
