package com.singularity.todo.core.sync

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.ProfileEntity
import com.singularity.todo.feature.auth.OwnerRowIds
import com.singularity.todo.feature.auth.OwnerScopedEraser
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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

            val dropped =
                dao.trimInboundForOwner(
                    ownerId = OWNER,
                    keep = 2,
                    protectedPatchId = inboundKey(OWNER, "newest"),
                )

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

    /**
     * The row the pull has just written survives the trim that follows it.
     *
     * The trim is what keeps the shelf at its cap, and the pull writes the row and
     * trims in one breath. If the trim could drop the row the pull has just written,
     * the pull would report a successful diagnostic write — while
     * the row is gone, and the event is lost with nothing to say so.
     *
     * The timestamps here all tie: `failed_at` has millisecond resolution, so several
     * unreadable events can carry the same one, and SQLite does not promise an order
     * among rows that tie. "The newest rows" is therefore not a set a caller can
     * rely on, and the row being protected has to be excluded from the candidates for
     * deletion rather than merely sorted first among equals.
     */
    @Test
    fun `the trim keeps the row the pull has just written even when the timestamps tie`() =
        runTest {
            repeat(5) { index ->
                dao.insertInbound(inboundRow("event-$index", OWNER, failedAt = 1000L))
            }
            val protected = inboundKey(OWNER, "event-0")

            val dropped =
                dao.trimInboundForOwner(
                    ownerId = OWNER,
                    keep = 2,
                    protectedPatchId = protected,
                )

            val keys = dao.getAll().map { it.patchId }
            assertTrue(
                protected in keys,
                "the row the pull has just written must survive the trim",
            )
            assertEquals(
                2,
                keys.count { it.startsWith(SyncDeadLetterEntity.INBOUND_PREFIX) },
                "and the cap still holds",
            )
            assertEquals(3, dropped, "the rows over the cap were dropped")
        }

    /**
     * The protected row survives even when it is the oldest one on the shelf.
     *
     * The order of the timestamps is not the point: a row that is *oldest* and a row
     * that is *newest* are both rows the pull has just written, and both have to
     * survive. A trim that only sorted the protected row first among equals would
     * still drop it here, because an old timestamp puts it last.
     */
    @Test
    fun `the trim keeps the protected row even when it is the oldest one`() =
        runTest {
            dao.insertInbound(inboundRow("oldest", OWNER, failedAt = 100L))
            dao.insertInbound(inboundRow("middle", OWNER, failedAt = 200L))
            dao.insertInbound(inboundRow("newest", OWNER, failedAt = 300L))
            val protected = inboundKey(OWNER, "oldest")

            dao.trimInboundForOwner(
                ownerId = OWNER,
                keep = 2,
                protectedPatchId = protected,
            )

            val keys = dao.getAll().map { it.patchId }
            assertTrue(protected in keys, "the protected row survives the trim")
            assertTrue(inboundKey(OWNER, "newest") in keys, "and so does the newest row")
            assertTrue(inboundKey(OWNER, "middle") !in keys, "the row over the cap is the one that goes")
        }

    /**
     * The trim is scoped to one account and to the inbound rows.
     *
     * The cap is a policy about rows this device could not read: it takes another
     * account's rows with it if it is not scoped, and it takes the user's own
     * shelved patches with it if it does not name the kind of row.
     */
    @Test
    fun `the trim takes neither another account's rows nor an outbound patch`() =
        runTest {
            repeat(3) { index ->
                dao.insertInbound(inboundRow("mine-$index", OWNER, failedAt = 100L))
            }
            repeat(3) { index ->
                dao.insertInbound(inboundRow("theirs-$index", OTHER_OWNER, failedAt = 100L))
            }
            dao.insert(outboundRow("patch-1", OWNER))
            dao.insert(outboundRow("patch-2", OWNER))

            dao.trimInboundForOwner(
                ownerId = OWNER,
                keep = 1,
                protectedPatchId = inboundKey(OWNER, "mine-0"),
            )

            val keys = dao.getAll().map { it.patchId }
            assertEquals(
                1,
                keys.count { it.startsWith(SyncDeadLetterEntity.INBOUND_PREFIX) && it.contains(OWNER) },
                "the owner's own inbound rows are capped",
            )
            assertEquals(
                3,
                keys.count { it.startsWith(SyncDeadLetterEntity.INBOUND_PREFIX) && it.contains(OTHER_OWNER) },
                "another account's shelf is not this account's to trim",
            )
            assertTrue("patch-1" in keys, "an outbound patch is never trimmed away")
            assertTrue("patch-2" in keys, "nor is the other one")
        }

    /**
     * A cap of one keeps one row, and a cap below one is refused.
     *
     * The cap is a policy about how many rows the account keeps, and zero is not a
     * policy: the statement behind it would take every inbound row of the account,
     * the protected one included. So the operation refuses the argument outright
     * rather than assuming the caller got it right — and a refusal that deleted
     * rows would be worse than the bug it prevents.
     */
    @Test
    fun `a cap of one keeps one row and a cap below one is refused`() =
        runTest {
            dao.insertInbound(inboundRow("event-1", OWNER, failedAt = 100L))
            dao.insertInbound(inboundRow("event-2", OWNER, failedAt = 200L))
            val protected = inboundKey(OWNER, "event-1")

            val dropped =
                dao.trimInboundForOwner(
                    ownerId = OWNER,
                    keep = 1,
                    protectedPatchId = protected,
                )

            assertEquals(1, dropped, "the row over the cap was dropped")
            assertEquals(
                listOf(protected),
                dao.getAll().map { it.patchId },
                "and the protected row is the one that stays",
            )

            assertFailsWith<IllegalArgumentException> {
                dao.trimInboundForOwner(
                    ownerId = OWNER,
                    keep = 0,
                    protectedPatchId = protected,
                )
            }
            assertFailsWith<IllegalArgumentException> {
                dao.trimInboundForOwner(
                    ownerId = OWNER,
                    keep = -1,
                    protectedPatchId = protected,
                )
            }
            assertEquals(
                listOf(protected),
                dao.getAll().map { it.patchId },
                "a refused trim deletes nothing",
            )
        }

    /**
     * The write of an unreadable event and the trim that follows it are one operation.
     *
     * The pull writes the row of an event it could not read and then trims the shelf
     * it wrote to. Written as two statements, the shelf could change in between — an
     * erase of the account can take the row — and the trim of a row that is no longer
     * there is not an error: it deletes nothing and reports success. The pull would
     * then report the event as shelved, while the row is
     * gone.
     *
     * So the operation says whether the event is on record, and it says so by looking
     * at the shelf when it is done.
     */
    @Test
    fun `the write of an unreadable event leaves it on the shelf`() =
        runTest {
            withProfile()
            val row = inboundRow("event-1", OWNER, failedAt = 100L)

            assertTrue(
                dao.shelveInboundAndTrim(row = row, keep = 10),
                "the event is on the shelf when the operation ends",
            )
            val shelved =
                assertNotNull(
                    dao.getAll().firstOrNull { it.patchId == row.patchId },
                    "and the row is there",
                )
            assertEquals(1, shelved.attempts, "the first sighting is one delivery")

            // The same event, delivered again with different bytes.
            assertTrue(
                dao.shelveInboundAndTrim(
                    row = row.copy(payload = """{"broken":"again"}""", failedAt = 999L),
                    keep = 10,
                ),
                "the redelivery is on the shelf too",
            )
            val rows = dao.getAll().filter { it.patchId == row.patchId }
            assertEquals(1, rows.size, "one logical event is one row")
            assertEquals(2, rows.single().attempts, "and the delivery count went up by one")
            assertEquals(row.payload, rows.single().payload, "the first sighting's payload stands")
            assertEquals(row.failedAt, rows.single().failedAt, "and so do its timestamps")
        }

    /**
     * The write refuses a cap below one, and a refusal leaves the shelf alone.
     */
    @Test
    fun `the write refuses a cap below one`() =
        runTest {
            assertFailsWith<IllegalArgumentException> {
                dao.shelveInboundAndTrim(
                    row = inboundRow("event-1", OWNER, failedAt = 100L),
                    keep = 0,
                )
            }
            assertTrue(dao.getAll().isEmpty(), "a refused write leaves nothing on the shelf")
        }

    @Test
    fun `a failed trim rolls back both a new diagnostic and a delivery increment`() =
        runTest {
            DatabaseTestFixture.onDisk().use { disk ->
                val shelf = disk.database().syncDeadLetterDao()
                val first = inboundRow("event-1", OWNER, failedAt = 100L, profileId = "")
                val second = inboundRow("event-2", OWNER, failedAt = 200L, profileId = "")
                assertTrue(shelf.shelveInboundAndTrim(first, keep = 2))
                assertTrue(shelf.shelveInboundAndTrim(second, keep = 2))
                val before = shelf.getAll().toSet()
                disk.connect().use { connection ->
                    connection
                        .prepare(
                            "CREATE TRIGGER fail_shelf_trim BEFORE DELETE ON sync_dead_letter " +
                                "BEGIN SELECT RAISE(ABORT, 'trim failed'); END",
                        ).use { it.step() }
                }

                assertFailsWith<Exception> {
                    shelf.shelveInboundAndTrim(
                        inboundRow("event-3", OWNER, failedAt = 300L, profileId = ""),
                        keep = 2,
                    )
                }
                assertEquals(before, shelf.getAll().toSet())
                assertFailsWith<Exception> {
                    shelf.shelveInboundAndTrim(second.copy(failedAt = 300L), keep = 1)
                }
                assertEquals(before, shelf.getAll().toSet())
            }
        }

    // ─── the account scope ───────────────────────────────────────────────────

    /**
     * An event of the account scope is shelved, and it stays in the account scope.
     *
     * The account scope names no profile — its profile id is empty — so there is no
     * profile row to ask about and no profile that could have been deleted under it.
     * A guard that asked anyway would find nothing and refuse the write, and the pull
     * would stop on the first unreadable event the account itself sent — for good,
     * because the server delivers the same bytes on every cycle.
     *
     * The row keeps the account namespace it was written in: an account-scoped event
     * belongs to the account, not to one of its profiles.
     */
    @Test
    fun `an account-scoped event is shelved and stays in the account scope`() =
        runTest {
            val row = inboundRow("event-1", OWNER, failedAt = 100L, profileId = "")

            assertTrue(
                dao.shelveInboundAndTrim(row = row, keep = 10),
                "the account scope names no profile, so there is no profile that could have been deleted",
            )
            val shelved = assertNotNull(dao.getAll().firstOrNull { it.patchId == row.patchId })
            assertEquals("", shelved.profileId, "and the row stays in the account namespace")
            assertEquals(1, shelved.attempts, "the first sighting is one delivery")

            // The same event, delivered again: one row, one more delivery.
            assertTrue(
                dao.shelveInboundAndTrim(
                    row = row.copy(payload = """{"broken":"again"}""", failedAt = 999L),
                    keep = 10,
                ),
                "the redelivery is on the shelf too",
            )
            val rows = dao.getAll().filter { it.patchId == row.patchId }
            assertEquals(1, rows.size, "one logical event is one row")
            assertEquals(2, rows.single().attempts, "and the delivery count went up by one")
            assertEquals(row.payload, rows.single().payload, "the first sighting's payload stands")
            assertEquals(row.failedAt, rows.single().failedAt, "and so do its timestamps")
        }

    /**
     * The account scope is exempt; an ordinary profile is not.
     *
     * The exemption is about the account scope, not about the shelf in general: a row
     * under a profile that was deleted is a row nobody reads, and the pull must be
     * told that the event is not on record rather than be told that it is.
     */
    @Test
    fun `the write still refuses a row for a profile that is gone`() =
        runTest {
            withProfile()
            db.profileDao().deleteById(PROFILE)

            assertFalse(
                dao.shelveInboundAndTrim(row = inboundRow("event-1", OWNER, failedAt = 100L), keep = 10),
                "the row is not shelved under a profile that does not exist",
            )
            assertTrue(dao.getAll().isEmpty(), "and nothing is left behind")
        }

    /**
     * The default profile is shelved without a profile row.
     *
     * The default profile cannot be deleted, and on a fresh install its row may not
     * exist yet — so a guard that insisted on the row would refuse the very first
     * pull of every account.
     */
    @Test
    fun `the default profile is shelved without a profile row`() =
        runTest {
            val row = inboundRow("event-1", OWNER, failedAt = 100L, profileId = DEFAULT_PROFILE_ID)

            assertTrue(
                dao.shelveInboundAndTrim(row = row, keep = 10),
                "the default profile is alive whether or not its row is there",
            )
            assertNotNull(dao.getAll().firstOrNull { it.patchId == row.patchId })
        }

    /**
     * A legacy row with an unknown profile is not an account-scoped row.
     *
     * The migration carries the old rows forward with an empty profile id — unassigned
     * rather than attributed to a guess. Those rows are this device's own patches,
     * and the empty profile id says only that their profile is unknown; it does not
     * turn them into remote changes of the account scope.
     */
    @Test
    fun `a legacy row with an unknown profile stays an outbound patch`() =
        runTest {
            dao.insert(outboundRow("patch-legacy", OWNER).copy(profileId = ""))

            assertEquals(
                1,
                dao.countOutboundForOwner(OWNER),
                "the legacy row is still a patch of this device's",
            )
            assertEquals(
                0,
                dao.countInboundForOwner(OWNER),
                "and it is not an unreadable remote change of the account scope",
            )
            assertEquals(
                0,
                dao.bumpInboundDelivery("patch-legacy", OWNER),
                "and the delivery counter cannot reach it",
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

            assertEquals(0, dao.deleteOutbound(inboundKey(OWNER, "event-1"), OWNER))
            assertEquals(
                1,
                dao.countInboundForOwner(OWNER),
                "the inbound row is still on the shelf",
            )

            assertEquals(0, dao.deleteOutbound("patch-1", OTHER_OWNER), "another owner cannot take the patch")
            assertEquals(1, dao.countOutboundForOwner(OWNER))
            assertEquals(1, dao.deleteOutbound("patch-1", OWNER), "an outbound patch is deleted")
            assertEquals(0, dao.countOutboundForOwner(OWNER))
        }

    /**
     * The patch-id delete refuses an inbound key too.
     *
     * The delete exists so a shelved patch can be put back on the outbox, and an
     * inbound row is a remote change this device could not read: on the outbox it
     * would travel as this device's own work. Nothing in production restores a patch
     * yet, and the guard is here so the first caller cannot get it wrong.
     */
    @Test
    fun `the patch-id delete refuses an inbound key`() =
        runTest {
            dao.insertInbound(inboundRow("event-1", OWNER, failedAt = 100L))
            dao.insert(outboundRow("patch-1", OWNER))

            assertEquals(0, dao.delete(inboundKey(OWNER, "event-1")))
            assertEquals(
                1,
                dao.countInboundForOwner(OWNER),
                "the inbound row is still on the shelf",
            )

            assertEquals(1, dao.delete("patch-1"), "an outbound patch is deleted")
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
        profileId: String = PROFILE,
    ) = SyncDeadLetterEntity.corruptEventId(
        ownerId = ownerId,
        profileId = profileId,
        lsn = 42L,
        entityType = "task",
        entityId = entityId,
    )

    /**
     * The profile the rows belong to.
     *
     * The profile's row is the truth about a profile's life, and the shelf's write
     * reads it: a row shelved under a profile that is not there is a row nobody
     * reads, so the write is refused. The scenarios that shelve a row therefore need
     * a profile that is there.
     */
    private suspend fun withProfile(profileId: String = PROFILE) {
        db.profileDao().upsert(
            ProfileEntity(
                id = profileId,
                name = profileId,
                emoji = "🙂",
                colorIdx = 0,
                isDefault = false,
                createdAt = 0L,
                updatedAt = 0L,
                userId = OWNER,
            ),
        )
    }

    /** An inbound row: a remote change this device could not read. */
    private fun inboundRow(
        entityId: String,
        ownerId: String,
        failedAt: Long,
        attempts: Int = 1,
        profileId: String = PROFILE,
    ) = SyncDeadLetterEntity(
        patchId = inboundKey(ownerId, entityId, profileId),
        ownerId = ownerId,
        profileId = profileId,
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
