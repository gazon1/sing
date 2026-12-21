@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.core.sync

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.test.fakes.FakeAppDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The ownership guards of the sync shadow and the sync dead-letter shelf.
 *
 * ## Why these guards are worth one contract
 *
 * The outbox is the reference: `getPending` filters on the owner *and* the profile,
 * `deleteForOwner` and `countForOwner` scope an erase to one account, `delete` and
 * `clearAll` are patch-id-keyed and global, and the table is documented as holding
 * several accounts' work at once (REQ-UA-006 keeps work across a sign-out).
 *
 * The shadow and the shelf sit on either side of it — the shadow records what the
 * server holds, the shelf records what gave up — and a guard that is missing on one
 * of them is a row one account can read, count or delete on another account's behalf.
 * A fake that quietly drops a condition is the other half of the same failure: it
 * lets a test assert the guard works while the fake never had it.
 *
 * ## Which members are pinned, and by what
 *
 * The scenarios pin the guard set (owner-scoped erase/count, patch-id deletes, the
 * stale-token promotion/release, and the shadow's composite key). They do not pin
 * everything: `insert` conflict behavior and the global reads are left to the DAO
 * contract and production callers.
 *
 * | member | pinned by |
 * | --- | --- |
 * | queue `watchPending` flow delivery | `the queue reports a patch queued after the flow was taken` |
 * | queue `getPending` | `the queue's pending read is the account's and the profile's` |
 * | queue `deleteForOwner` / `countForOwner` | `the queue's owner erase takes only that owner's rows` |
 * | shelf `deleteForOwner` | `the shelf's owner erase takes only that owner's rows` |
 * | shelf `countForOwner` | `the shelf's count is the owner's own` |
 * | shelf `bumpInboundDelivery` | `the shelf's delivery counter does not reach an outbound patch` |
 * | shelf `delete` | `the shelf's patch-id delete takes that patch and nothing else` |
 * | shelf `clearAll` | `the shelf's global drain empties every account` |
 * | shelf `watch` / `watchCount` flow delivery | `the shelf reports a patch shelved after the flow was taken` |
 * | shadow `deleteForOwner` / `countForOwner` | `the shadow's owner erase takes every profile of that owner` |
 * | shadow `clearScope` | `the shadow's scope clear leaves the owner's other profiles alone` |
 * | shadow `get` / `upsert` | `the shadow's row belongs to one account's one profile` |
 * | shadow `confirm` | `the shadow promotes only the patch that still owns the marker` and `the shadow's promotion does not reach another account's row` |
 * | shadow `release` | `the shadow's release does not reach another account's row`, `releasing the marker that still owns the row clears it`, `a stale release does not clear the current marker` |
 * | shadow `updateConfirmed` | `updating the confirmed state leaves the queued patch's marker alone` and `the shadow's confirmed update does not reach another account's row` |
 *
 * ## Why this class is abstract, and what actually runs it
 *
 * Every scenario here is a JUnit `@Test` on an abstract class, so this file on its own
 * executes nothing — by design, since the point is one contract over three
 * implementations. What runs is the three concrete subclasses at the bottom of this
 * file, one per implementation, and the contract is only as good as their being
 * registered as tests by the build:
 *
 * - `RoomSyncDaoGuardContractTest` — the real DAO. `@Tag("slow")`, because it is a
 *   real database file and the guards live in the SQL.
 * - `SharedFakeSyncDaoGuardContractTest` — the fakes inside `FakeAppDatabase`.
 * - `JvmFakeSyncDaoGuardContractTest` — the fakes in `SyncEngineFakes`, the copy most
 *   sync-engine tests use.
 *
 * A fourth implementation, or a fake that drifts from the query it stands in for, is
 * added by subclassing rather than by copying a scenario.
 *
 * ## What is deliberately not asserted here
 *
 * The shelf's global reads (`watch`/`getAll`/`watchCount`) are a known cross-account
 * weakness shared with the outbox; the contract pins owner-scoped erase/count and
 * flow delivery, not global-read behavior as a desired invariant.
 *
 * Also not asserted: that an `owner_id = ''` row is visible to `deleteForOwner`. It is
 * not, and it must not be, because no live row can carry one: the empty string is the
 * SQL default `Migration37To38` needs for its `ALTER`, and that migration clears both
 * tables before the default can address a row. The shelf's `insert` requires an owner
 * in Kotlin, exactly as the outbox's does.
 */
@Tag("slow")
@Tag("slow:data")
abstract class SyncDaoGuardContractTest {
    /** The queue under test. */
    protected abstract val outboxDao: SyncOutboxDao

    /** The shelf under test. */
    protected abstract val deadLetterDao: SyncDeadLetterDao

    /** The shadow under test. */
    protected abstract val shadowDao: SyncShadowDao

    /**
     * A patch queued after the flow was taken still arrives.
     *
     * The queue's flow is taken *before* the row exists — that is the whole point of
     * a flow rather than a read. A fake that captured a snapshot when `watchPending()`
     * was called hands back an empty queue forever, and every test that then asserts
     * "the patch is on the queue" passes against a queue that cannot report anything.
     * #2138.
     */
    @Test
    fun `the queue reports a patch queued after the flow was taken`() =
        runTest {
            val queue = outboxDao.watchPending()

            assertTrue(queue.first().isEmpty(), "the queue starts empty")

            val queued = CompletableDeferred<Int>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                queue.collect { rows -> if (rows.isNotEmpty()) queued.complete(rows.size) }
            }

            outboxDao.insert(outboxRow("patch-a", OWNER_A, PROFILE_ONE))

            assertEquals(
                1,
                awaitEmission(queued, "the queued patch"),
                "a flow taken before the patch was queued must report it without being re-collected",
            )
            assertEquals(1, queue.first().size, "and re-collecting reports it as well")
        }

    @Test
    fun `pending documents combine outgoing queue and shelf within an owner`() =
        runTest {
            val documents = outboxDao.watchPendingDocuments(OWNER_A)
            assertTrue(documents.first().isEmpty())
            outboxDao.insert(outboxRow("patch-a", OWNER_A, PROFILE_ONE))
            deadLetterDao.insert(shelfRow("patch-a", OWNER_A).copy(profileId = PROFILE_ONE))
            deadLetterDao.insert(shelfRow("shelf-b", OWNER_A).copy(profileId = PROFILE_TWO))
            deadLetterDao.insert(rejectedShelfRow("refused", OWNER_A))
            outboxDao.insert(outboxRow("other", OWNER_B, PROFILE_ONE))
            deadLetterDao.insert(inboundShelfRow(OWNER_A, "incoming"))

            assertEquals(
                setOf(
                    // A queued row is waiting, and a shelf row whose retry budget ran
                    // out is waiting too — only the refusal is a refusal.
                    PendingSyncDocumentRow(PROFILE_ONE, TASK, "entity-patch-a", false),
                    PendingSyncDocumentRow(PROFILE_TWO, TASK, "entity-shelf-b", false),
                    PendingSyncDocumentRow(DEFAULT_PROFILE_ID, TASK, "entity-refused", true),
                ),
                documents.first().toSet(),
            )
        }

    /**
     * The sending read is the account's and the profile's.
     *
     * `getPending` is what a push is built from, and the push is authenticated as
     * one account under one profile. A row belonging to another account — or to
     * another profile of the same account — must not be in that list, or it is sent
     * as this account's work. REQ-UA-019.
     */
    @Test
    fun `the queue's pending read is the account's and the profile's`() =
        runTest {
            outboxDao.insert(outboxRow("patch-a", OWNER_A, PROFILE_ONE))
            outboxDao.insert(outboxRow("patch-b", OWNER_A, PROFILE_TWO))
            outboxDao.insert(outboxRow("patch-c", OWNER_B, PROFILE_ONE))

            val pending = outboxDao.getPending(now = NOW, ownerId = OWNER_A, profileId = PROFILE_ONE)

            assertEquals(
                listOf("patch-a"),
                pending.map { it.patchId },
                "only the account's own profile's work is sendable",
            )
        }

    /**
     * The owner erase takes the owner's rows and reports how many it took.
     *
     * The count is what the erase preview shows, so a DAO that returned a wrong
     * number would have the account told what it is about to lose. And the erase is
     * owner-scoped: another account's queued work survives it, because the queue
     * holds several accounts' work at once (REQ-UA-006 keeps work across a sign-out).
     */
    @Test
    fun `the queue's owner erase takes only that owner's rows`() =
        runTest {
            outboxDao.insert(outboxRow("patch-a", OWNER_A, PROFILE_ONE))
            outboxDao.insert(outboxRow("patch-b", OWNER_A, PROFILE_TWO))
            outboxDao.insert(outboxRow("patch-c", OWNER_B, PROFILE_ONE))

            assertEquals(2, outboxDao.countForOwner(OWNER_A), "the count is the owner's own")
            assertEquals(1, outboxDao.countForOwner(OWNER_B))

            assertEquals(2, outboxDao.deleteForOwner(OWNER_A), "the erase reports how many rows it took")

            assertEquals(0, outboxDao.countForOwner(OWNER_A))
            assertEquals(1, outboxDao.countForOwner(OWNER_B), "another account's queued work survives")
        }

    @Test
    fun `the shelf's owner erase takes only that owner's rows`() =
        runTest {
            deadLetterDao.insert(shelfRow("patch-a", OWNER_A))
            deadLetterDao.insert(shelfRow("patch-b", OWNER_B))

            val removed = deadLetterDao.deleteForOwner(OWNER_A)

            assertEquals(1, removed, "the erase reports how many rows it took")
            assertEquals(0, deadLetterDao.countForOwner(OWNER_A))
            assertEquals(1, deadLetterDao.countForOwner(OWNER_B), "another account's shelved work survives")
            assertEquals(1, deadLetterDao.getAll().size, "and the shelf holds only what is left")
        }

    @Test
    fun `the shelf's count is the owner's own`() =
        runTest {
            deadLetterDao.insert(shelfRow("patch-a", OWNER_A))
            deadLetterDao.insert(shelfRow("patch-b", OWNER_A))
            deadLetterDao.insert(shelfRow("patch-c", OWNER_B))

            assertEquals(2, deadLetterDao.countForOwner(OWNER_A))
            assertEquals(1, deadLetterDao.countForOwner(OWNER_B))
            assertEquals(0, deadLetterDao.countForOwner("owner-c"))
        }

    /**
     * The delivery counter moves the owner's inbound row and nothing else.
     *
     * The `attempts` column means two different things depending on the kind of row,
     * and only one of them is a delivery count: for an outbound patch it is the number
     * of *failed deliveries*, which is what decides when the user's own patch is moved
     * to the shelf; for an inbound row it is the number of times the server delivered an
     * event this device cannot read. A bump that reached an outbound patch would raise
     * that number without a single delivery having failed — and the user's patch would
     * be shelved sooner than its own policy says.
     *
     * Three things are pinned, because a statement can get any of them wrong: the
     * owner's inbound row is counted; an outbound key of the same owner is not; and
     * another account's inbound key is not this account's row to count.
     */
    @Test
    fun `the shelf's delivery counter does not reach an outbound patch`() =
        runTest {
            deadLetterDao.insertInbound(inboundShelfRow(OWNER_A, "event-a"))
            deadLetterDao.insertInbound(inboundShelfRow(OWNER_B, "event-b"))
            deadLetterDao.insert(shelfRow("patch-a", OWNER_A))

            assertEquals(
                1,
                deadLetterDao.bumpInboundDelivery(inboundKey(OWNER_A, "event-a"), OWNER_A),
                "the owner's inbound row is counted",
            )
            assertEquals(
                0,
                deadLetterDao.bumpInboundDelivery("patch-a", OWNER_A),
                "an outbound patch has no deliveries to count, and its retry budget is not the counter's to spend",
            )
            assertEquals(
                0,
                deadLetterDao.bumpInboundDelivery(inboundKey(OWNER_B, "event-b"), OWNER_A),
                "another account's key is not this account's row to count",
            )

            val inbound =
                assertNotNull(
                    deadLetterDao.getAll().firstOrNull { it.patchId == inboundKey(OWNER_A, "event-a") },
                )
            assertEquals(2, inbound.attempts, "the owner's inbound row counted one more delivery")
            val outbound =
                assertNotNull(
                    deadLetterDao.getAll().firstOrNull { it.patchId == "patch-a" },
                )
            assertEquals(
                10,
                outbound.attempts,
                "the user's own patch must not spend its retry budget on a delivery that never failed",
            )
            val theirs =
                assertNotNull(
                    deadLetterDao.getAll().firstOrNull { it.patchId == inboundKey(OWNER_B, "event-b") },
                )
            assertEquals(1, theirs.attempts, "and the other account's row did not move")
        }

    /**
     * The shelf's trim keeps the row the pull has just written.
     *
     * The pull writes an unreadable event's row and trims the shelf in one breath, and
     * the trim is what keeps the shelf at its cap. A trim that dropped the row the
     * pull had just written would leave the pull reporting the event as shelved and the
     * cursor moving past it — while the row is gone, and the event is lost with nothing
     * to say so.
     *
     * All three rows here carry the same timestamp, because `failed_at` has
     * millisecond resolution and rows tie: a trim that picked "the newest" by
     * timestamp alone would be picking by a tie the database does not break for us. The
     * protected row is named, so it has to survive whatever the tie says.
     */
    @Test
    fun `the shelf's trim keeps the row the pull has just written`() =
        runTest {
            deadLetterDao.insertInbound(inboundShelfRow(OWNER_A, "event-a"))
            deadLetterDao.insertInbound(inboundShelfRow(OWNER_A, "event-b"))
            deadLetterDao.insertInbound(inboundShelfRow(OWNER_A, "event-c"))
            val protected = inboundKey(OWNER_A, "event-a")

            deadLetterDao.trimInboundForOwner(
                ownerId = OWNER_A,
                keep = 2,
                protectedPatchId = protected,
            )

            val keys = deadLetterDao.getAll().map { it.patchId }
            assertTrue(
                protected in keys,
                "the row the pull has just written survives the trim",
            )
            assertEquals(
                2,
                keys.count { it.startsWith(SyncDeadLetterEntity.INBOUND_PREFIX) },
                "and the cap still holds",
            )
        }

    /**
     * The shelf's trim refuses a limit below one.
     *
     * The cap is a policy about how many rows the account keeps, and a cap of zero
     * is not a policy — it is the statement that would take every inbound row of the
     * account, the protected one included. The operation says so rather than assuming
     * it: an invalid argument is an error, and an error that deletes nothing is the
     * only kind that is safe.
     */
    @Test
    fun `the shelf's trim refuses a limit below one`() =
        runTest {
            deadLetterDao.insertInbound(inboundShelfRow(OWNER_A, "event-a"))
            deadLetterDao.insertInbound(inboundShelfRow(OWNER_A, "event-b"))
            val protected = inboundKey(OWNER_A, "event-a")

            assertFailsWith<IllegalArgumentException> {
                deadLetterDao.trimInboundForOwner(
                    ownerId = OWNER_A,
                    keep = 0,
                    protectedPatchId = protected,
                )
            }
            assertFailsWith<IllegalArgumentException> {
                deadLetterDao.trimInboundForOwner(
                    ownerId = OWNER_A,
                    keep = -1,
                    protectedPatchId = protected,
                )
            }

            assertEquals(
                2,
                deadLetterDao.getAll().size,
                "a refused trim deletes nothing",
            )
        }

    /**
     * The shelf's write of an unreadable event leaves it on the shelf.
     *
     * The write and the trim that follows it are one operation, and the operation
     * says whether the event is on record: the pull may only move its cursor past an
     * event the shelf can vouch for. A redelivery of the same event is the same row
     * with one more delivery counted — not a second row, and not a row that replaces
     * the first sighting's payload and timestamps.
     */
    @Test
    fun `the shelf's write of an unreadable event leaves it on the shelf`() =
        runTest {
            val row = inboundShelfRow(OWNER_A, "event-a")

            assertTrue(
                deadLetterDao.shelveInboundAndTrim(row = row, keep = 10),
                "the event is on the shelf when the operation ends",
            )
            val shelved =
                assertNotNull(
                    deadLetterDao.getAll().firstOrNull { it.patchId == row.patchId },
                    "and the row is there",
                )
            assertEquals(1, shelved.attempts, "the first sighting is one delivery")

            // The same event, delivered again with different bytes.
            assertTrue(
                deadLetterDao.shelveInboundAndTrim(
                    row = row.copy(payload = """{"broken":"again"}""", failedAt = 99L),
                    keep = 10,
                ),
                "the redelivery is on the shelf too",
            )
            val rows = deadLetterDao.getAll().filter { it.patchId == row.patchId }
            assertEquals(1, rows.size, "one logical event is one row")
            assertEquals(2, rows.single().attempts, "and the delivery count went up by one")
            assertEquals(row.payload, rows.single().payload, "the first sighting's payload stands")
            assertEquals(row.failedAt, rows.single().failedAt, "and so do its timestamps")
        }

    /**
     * The shelf's write refuses a limit below one, like the trim does.
     */
    @Test
    fun `the shelf's write refuses a limit below one`() =
        runTest {
            assertFailsWith<IllegalArgumentException> {
                deadLetterDao.shelveInboundAndTrim(
                    row = inboundShelfRow(OWNER_A, "event-a"),
                    keep = 0,
                )
            }
            assertTrue(
                deadLetterDao.getAll().isEmpty(),
                "a refused write leaves nothing on the shelf",
            )
        }

    /**
     * The shelf's write takes a row of the account scope.
     *
     * The account scope names no profile — its profile id is empty — so there is no
     * profile row to ask about and no profile that could have been deleted under it.
     * A guard that asked anyway would find nothing and refuse the write, and the pull
     * would stop on the first unreadable event of the account's own — for good,
     * because the server delivers the same bytes on every cycle.
     *
     * All three implementations of the shelf have to agree on this: the real
     * database, the fakes inside the fake database, and the fakes the sync-engine
     * tests use. A fake that dropped the account scope would let a test assert that
     * the shelf takes the row while the real database refused it.
     */
    @Test
    fun `the shelf's write takes a row of the account scope`() =
        runTest {
            val row = inboundShelfRow(OWNER_A, "event-a", profileId = "")

            assertTrue(
                deadLetterDao.shelveInboundAndTrim(row = row, keep = 10),
                "the account scope has no profile row and is always alive",
            )
            val shelved =
                assertNotNull(
                    deadLetterDao.getAll().firstOrNull { it.patchId == row.patchId },
                    "and the row is there",
                )
            assertEquals("", shelved.profileId, "in the account namespace")
            assertEquals(1, shelved.attempts, "the first sighting is one delivery")
        }

    /**
     * A flow taken from the shelf before the shelf changed reports the change.
     *
     * Two things are pinned here, and they are different. Re-collecting the flow reports
     * the row, which is what a fake that captured a snapshot in `watch()` fails — its
     * frozen list stays empty forever. And a collector started on the flow *taken above*
     * sees the row arrive, which is what makes this a flow rather than a re-read of
     * whatever the caller happens to ask next.
     */
    @Test
    fun `the shelf reports a patch shelved after the flow was taken`() =
        runTest {
            val shelf = deadLetterDao.watch()
            val count = deadLetterDao.watchCount()

            assertTrue(shelf.first().isEmpty(), "the shelf starts empty")
            assertEquals(0, count.first())

            val shelved = CompletableDeferred<Int>()
            val counted = CompletableDeferred<Int>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                shelf.collect { rows -> if (rows.isNotEmpty()) shelved.complete(rows.size) }
            }
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                count.collect { total -> if (total > 0) counted.complete(total) }
            }

            deadLetterDao.insert(shelfRow("patch-a", OWNER_A))

            assertEquals(
                1,
                awaitEmission(shelved, "the shelved row"),
                "a flow taken before the row was shelved must report it without being re-collected",
            )
            assertEquals(
                1,
                awaitEmission(counted, "the shelf's count"),
                "the count taken before the row was shelved must report it too",
            )

            assertEquals(1, shelf.first().size, "and re-collecting reports it as well")
            assertEquals(1, count.first())
        }

    @Test
    fun `the shadow's owner erase takes every profile of that owner`() =
        runTest {
            shadowDao.upsert(shadowRow(OWNER_A, PROFILE_ONE, "entity-1"))
            shadowDao.upsert(shadowRow(OWNER_A, PROFILE_TWO, "entity-2"))
            shadowDao.upsert(shadowRow(OWNER_B, PROFILE_ONE, "entity-3"))

            assertEquals(2, shadowDao.countForOwner(OWNER_A))
            assertEquals(
                2,
                shadowDao.deleteForOwner(OWNER_A),
                "the erase takes both of the owner's profiles, and reports both rows",
            )

            assertEquals(0, shadowDao.countForOwner(OWNER_A))
            assertNotNull(
                shadowDao.get(OWNER_B, PROFILE_ONE, TASK, "entity-3"),
                "another account's shadow survives",
            )
        }

    @Test
    fun `the shadow's scope clear leaves the owner's other profiles alone`() =
        runTest {
            shadowDao.upsert(shadowRow(OWNER_A, PROFILE_ONE, "entity-1"))
            shadowDao.upsert(shadowRow(OWNER_A, PROFILE_TWO, "entity-2"))

            shadowDao.clearScope(OWNER_A, PROFILE_ONE)

            assertNull(shadowDao.get(OWNER_A, PROFILE_ONE, TASK, "entity-1"))
            assertNotNull(
                shadowDao.get(OWNER_A, PROFILE_TWO, TASK, "entity-2"),
                "the owner's other profile keeps its shadow",
            )
        }

    @Test
    fun `the shadow promotes only the patch that still owns the marker`() =
        runTest {
            shadowDao.upsert(
                shadowRow(
                    OWNER_A,
                    PROFILE_ONE,
                    "entity-1",
                    confirmedJson = """{"title":"old"}""",
                    inFlightJson = """{"title":"new"}""",
                    inFlightPatchId = "patch-new",
                    serverVersion = 7,
                ),
            )

            val stale = shadowDao.confirm(OWNER_A, PROFILE_ONE, TASK, "entity-1", "patch-old", """{"title":"stale"}""")
            assertEquals(0, stale, "a response for a superseded patch promotes nothing")

            val unchanged = assertNotNull(shadowDao.get(OWNER_A, PROFILE_ONE, TASK, "entity-1"))
            assertEquals(
                """{"title":"old"}""",
                unchanged.confirmedJson,
                "the confirmed state stays where the server left it",
            )
            assertEquals("patch-new", unchanged.inFlightPatchId, "the queued patch keeps its marker")

            val current =
                shadowDao.confirm(OWNER_A, PROFILE_ONE, TASK, "entity-1", "patch-new", """{"title":"confirmed"}""")
            assertEquals(1, current, "the patch that owns the marker is promoted")

            val promoted = assertNotNull(shadowDao.get(OWNER_A, PROFILE_ONE, TASK, "entity-1"))
            assertEquals("""{"title":"confirmed"}""", promoted.confirmedJson)
            assertNull(promoted.inFlightPatchId)
            assertNull(promoted.inFlightJson)
            assertEquals(
                7L,
                promoted.serverVersion,
                "a response with no version must not reset the one the client had",
            )
        }

    @Test
    fun `updating the confirmed state leaves the queued patch's marker alone`() =
        runTest {
            shadowDao.upsert(
                shadowRow(
                    OWNER_A,
                    PROFILE_ONE,
                    "entity-1",
                    confirmedJson = """{"title":"old"}""",
                    inFlightJson = """{"title":"new"}""",
                    inFlightPatchId = "patch-new",
                ),
            )

            val changed = shadowDao.updateConfirmed(OWNER_A, PROFILE_ONE, TASK, "entity-1", """{"title":"pulled"}""")

            assertEquals(1, changed)
            val row = assertNotNull(shadowDao.get(OWNER_A, PROFILE_ONE, TASK, "entity-1"))
            assertEquals("""{"title":"pulled"}""", row.confirmedJson)
            assertEquals("patch-new", row.inFlightPatchId, "the pull must not clobber the queued patch's base")
            assertEquals("""{"title":"new"}""", row.inFlightJson)
        }

    /**
     * The patch-id delete is the shelf's patch-id-keyed operation.
     *
     * It names one row, so it takes one row and leaves the rest — the account's
     * other shelved work included.
     */
    @Test
    fun `the shelf's patch-id delete takes that patch and nothing else`() =
        runTest {
            deadLetterDao.insert(shelfRow("patch-a", OWNER_A))
            deadLetterDao.insert(shelfRow("patch-b", OWNER_B))

            assertEquals(1, deadLetterDao.delete("patch-a"))
            assertEquals(0, deadLetterDao.countForOwner(OWNER_A))
            assertEquals(1, deadLetterDao.countForOwner(OWNER_B), "another account's shelved work survives")
            assertEquals(0, deadLetterDao.delete("no-such-patch"), "a missing patch is not an error")
        }

    /**
     * The patch-id delete refuses an inbound row.
     *
     * The delete exists so a shelved patch can be put back on the outbox, and an
     * inbound row is a remote change this device could not read: on the outbox it
     * would travel as this device's own work. Nothing in production restores a patch
     * yet, and the guard is here so the first caller cannot get it wrong.
     */
    @Test
    fun `the patch-id delete refuses an inbound row`() =
        runTest {
            deadLetterDao.insertInbound(inboundShelfRow(OWNER_A, "event-a"))

            assertEquals(0, deadLetterDao.delete(inboundKey(OWNER_A, "event-a")))
            assertEquals(
                1,
                deadLetterDao.countInboundForOwner(OWNER_A),
                "the inbound row is still on the shelf",
            )
        }

    /**
     * The global drain empties the shelf for every account.
     *
     * Wholesale reset with no owner to name. Sign-out keeps local data (REQ-UA-006)
     * and must not call this; account switches use [SyncDeadLetterDao.deleteForOwner].
     */
    @Test
    fun `the shelf's global drain empties every account`() =
        runTest {
            deadLetterDao.insert(shelfRow("patch-a", OWNER_A))
            deadLetterDao.insert(shelfRow("patch-b", OWNER_B))

            deadLetterDao.clearAll()

            assertEquals(0, deadLetterDao.countForOwner(OWNER_A))
            assertEquals(0, deadLetterDao.countForOwner(OWNER_B))
            assertTrue(deadLetterDao.getAll().isEmpty())
        }

    /**
     * The patch-id delete refuses a terminally rejected row.
     *
     * A change the server refused for good is not waiting to go back on the outbox —
     * it is waiting for the user, and the user resolves it by editing the document
     * again, not by a delete that names a patch id. The delete therefore leaves the
     * refusal alone, the same way it leaves an inbound row alone.
     */
    @Test
    fun `the shelf's patch-id delete refuses a terminally rejected row`() =
        runTest {
            val key = SyncDeadLetterEntity.rejectedKey("patch-refused")
            deadLetterDao.insert(shelfRow(key, OWNER_A))

            assertEquals(0, deadLetterDao.delete(key))
            assertEquals(0, deadLetterDao.deleteOutbound(key, OWNER_A))
            assertEquals(
                1,
                deadLetterDao.countForOwner(OWNER_A),
                "the refusal is still on the shelf — only the user's newer edit clears it",
            )
        }

    /**
     * A shadow row belongs to one account's one profile.
     *
     * The composite key is the scope, so another account's read — and another
     * profile's read — must not find it. A fake that keyed its rows by entity id
     * alone would hand the row to both, and would let the rest of this file pass.
     */
    @Test
    fun `the shadow's row belongs to one account's one profile`() =
        runTest {
            shadowDao.upsert(shadowRow(OWNER_A, PROFILE_ONE, "entity-1"))

            assertNull(
                shadowDao.get(OWNER_B, PROFILE_ONE, TASK, "entity-1"),
                "another account must not see the row",
            )
            assertNull(
                shadowDao.get(OWNER_A, PROFILE_TWO, TASK, "entity-1"),
                "another profile of the same account must not see it either",
            )
        }

    /**
     * A write for one account does not land on another's row.
     *
     * The confirmed-state update is the one that would silently corrupt a row: it
     * reports 0 when there is no row to update, and a fake that reported 1 would
     * hide the guard behind the return value.
     */
    @Test
    fun `the shadow's confirmed update does not reach another account's row`() =
        runTest {
            shadowDao.upsert(shadowRow(OWNER_A, PROFILE_ONE, "entity-1", confirmedJson = """{"title":"old"}"""))

            val changed = shadowDao.updateConfirmed(OWNER_B, PROFILE_ONE, TASK, "entity-1", """{"title":"theirs"}""")

            assertEquals(0, changed, "there is no row of that account to update")
            val row = assertNotNull(shadowDao.get(OWNER_A, PROFILE_ONE, TASK, "entity-1"))
            assertEquals("""{"title":"old"}""", row.confirmedJson, "the owner's row is untouched")
        }

    /**
     * A promotion for one account does not promote another's row.
     *
     * The stale-response guard and the ownership guard are separate, and both have
     * to hold: a response carrying the right patch id but the wrong owner still
     * promotes nothing.
     */
    @Test
    fun `the shadow's promotion does not reach another account's row`() =
        runTest {
            shadowDao.upsert(
                shadowRow(
                    OWNER_A,
                    PROFILE_ONE,
                    "entity-1",
                    confirmedJson = """{"title":"old"}""",
                    inFlightJson = """{"title":"new"}""",
                    inFlightPatchId = "patch-new",
                ),
            )

            val promoted =
                shadowDao.confirm(OWNER_B, PROFILE_ONE, TASK, "entity-1", "patch-new", """{"title":"theirs"}""")

            assertEquals(0, promoted, "another account's response promotes nothing")
            val row = assertNotNull(shadowDao.get(OWNER_A, PROFILE_ONE, TASK, "entity-1"))
            assertEquals("""{"title":"old"}""", row.confirmedJson)
            assertEquals("patch-new", row.inFlightPatchId, "the owner's queued patch keeps its marker")
        }

    /**
     * Releasing the marker that still owns the row clears it.
     */
    @Test
    fun `releasing the marker that still owns the row clears it`() =
        runTest {
            shadowDao.upsert(
                shadowRow(
                    OWNER_A,
                    PROFILE_ONE,
                    "entity-1",
                    confirmedJson = """{"title":"old"}""",
                    inFlightJson = """{"title":"new"}""",
                    inFlightPatchId = "patch-new",
                    serverVersion = 7,
                ),
            )

            val released = shadowDao.release(OWNER_A, PROFILE_ONE, TASK, "entity-1", "patch-new")

            assertEquals(1, released)
            val row = assertNotNull(shadowDao.get(OWNER_A, PROFILE_ONE, TASK, "entity-1"))
            assertNull(row.inFlightPatchId)
            assertNull(row.inFlightJson)
            assertEquals("""{"title":"old"}""", row.confirmedJson)
            assertEquals(7L, row.serverVersion)
        }

    /**
     * A stale release (same owner, wrong patch id) must not clear the current marker.
     */
    @Test
    fun `a stale release does not clear the current marker`() =
        runTest {
            shadowDao.upsert(
                shadowRow(
                    OWNER_A,
                    PROFILE_ONE,
                    "entity-1",
                    confirmedJson = """{"title":"old"}""",
                    inFlightJson = """{"title":"new"}""",
                    inFlightPatchId = "patch-new",
                ),
            )

            val released = shadowDao.release(OWNER_A, PROFILE_ONE, TASK, "entity-1", "patch-old")

            assertEquals(0, released)
            val row = assertNotNull(shadowDao.get(OWNER_A, PROFILE_ONE, TASK, "entity-1"))
            assertEquals("patch-new", row.inFlightPatchId)
            assertEquals("""{"title":"new"}""", row.inFlightJson)
        }

    /**
     * A release for one account does not clear another's marker.
     *
     * The release is the mirror of the promotion: it drops the in-flight marker so
     * the next edit re-diffs, and dropping another account's marker would lose the
     * fields that account's queued patch carried.
     */
    @Test
    fun `the shadow's release does not reach another account's row`() =
        runTest {
            shadowDao.upsert(
                shadowRow(
                    OWNER_A,
                    PROFILE_ONE,
                    "entity-1",
                    confirmedJson = """{"title":"old"}""",
                    inFlightJson = """{"title":"new"}""",
                    inFlightPatchId = "patch-new",
                ),
            )

            val released = shadowDao.release(OWNER_B, PROFILE_ONE, TASK, "entity-1", "patch-new")

            assertEquals(0, released)
            val row = assertNotNull(shadowDao.get(OWNER_A, PROFILE_ONE, TASK, "entity-1"))
            assertEquals("patch-new", row.inFlightPatchId)
            assertEquals("""{"title":"new"}""", row.inFlightJson)
        }

    /**
     * Waits for [deferred] in real time, and says what never arrived.
     *
     * Real time rather than the test scheduler's virtual clock: the Room tiers' flows
     * emit from the database's own dispatcher, which the test scheduler does not drive,
     * and a virtual `withTimeout` would fire the moment the test's own queue went idle.
     */
    private suspend fun <T> awaitEmission(
        deferred: CompletableDeferred<T>,
        what: String,
    ): T =
        withContext(Dispatchers.Default) {
            withTimeoutOrNull(FLOW_TIMEOUT_MS) { deferred.await() }
                ?: fail("$what never arrived on a flow taken before the change")
        }

    /** A shelved patch, as the shelf holds it. */
    private fun shelfRow(
        patchId: String,
        ownerId: String,
    ) = SyncDeadLetterEntity(
        patchId = patchId,
        ownerId = ownerId,
        entityId = "entity-$patchId",
        entityType = TASK,
        payload = """{"title":"patch"}""",
        createdAt = 1L,
        failedAt = 2L,
        attempts = 10,
    )

    /**
     * A terminally refused row, as the shelf holds it.
     *
     * The key is built with the entity's own function, so the key the query looks
     * for and the key the shelf is written under cannot drift apart without this
     * test failing.
     */
    private fun rejectedShelfRow(
        patchId: String,
        ownerId: String,
        profileId: String = DEFAULT_PROFILE_ID,
    ) = SyncDeadLetterEntity(
        patchId = SyncDeadLetterEntity.rejectedKey(patchId),
        ownerId = ownerId,
        profileId = profileId,
        entityId = "entity-$patchId",
        entityType = TASK,
        payload = """{"title":"patch"}""",
        createdAt = 1L,
        failedAt = 2L,
        attempts = 10,
    )

    /**
     * The key an unreadable inbound event is shelved under.
     *
     * Built with the entity's own function, so the key the counter is asked about is
     * the key the shelf is written under — and the two copies of the `pull:` prefix
     * cannot drift apart without this test failing.
     */
    private fun inboundKey(
        ownerId: String,
        entityId: String,
        profileId: String = DEFAULT_PROFILE_ID,
    ) = SyncDeadLetterEntity.corruptEventId(
        ownerId = ownerId,
        // The default profile: the one profile that is always alive, so the shelf's
        // scenarios are about the shelf and not about the profile's liveness — that
        // guard has its own contract, in `SyncProfileLivenessGuardContractTest`.
        profileId = profileId,
        lsn = 42L,
        entityType = TASK,
        entityId = entityId,
    )

    /** An inbound row: a remote change this device could not read. */
    private fun inboundShelfRow(
        ownerId: String,
        entityId: String,
        profileId: String = DEFAULT_PROFILE_ID,
    ) = SyncDeadLetterEntity(
        patchId = inboundKey(ownerId, entityId, profileId),
        ownerId = ownerId,
        profileId = profileId,
        entityId = entityId,
        entityType = TASK,
        payload = """{"broken":true}""",
        createdAt = 1L,
        failedAt = 2L,
        attempts = 1,
    )

    /** A queued patch, as the queue holds it. */
    private fun outboxRow(
        patchId: String,
        ownerId: String,
        profileId: String,
    ) = SyncOutboxEntity(
        patchId = patchId,
        ownerId = ownerId,
        profileId = profileId,
        entityId = "entity-$patchId",
        entityType = TASK,
        payload = """{"title":"patch"}""",
        createdAt = 1L,
    )

    /** A shadow row, as the shadow holds it. */
    private fun shadowRow(
        ownerId: String,
        profileId: String,
        entityId: String,
        confirmedJson: String = "{}",
        inFlightJson: String? = null,
        inFlightPatchId: String? = null,
        serverVersion: Long = 0,
    ) = SyncShadowEntity(
        ownerId = ownerId,
        profileId = profileId,
        entityType = TASK,
        entityId = entityId,
        confirmedJson = confirmedJson,
        inFlightJson = inFlightJson,
        inFlightPatchId = inFlightPatchId,
        serverVersion = serverVersion,
    )

    protected companion object {
        const val OWNER_A = "owner-a"
        const val OWNER_B = "owner-b"
        const val PROFILE_ONE = "profile-1"
        const val PROFILE_TWO = "profile-2"
        const val TASK = "task"

        /** A moment late enough that no patch is held back by its backoff. */
        private const val NOW = 1_000L

        /** How long an open flow is given to report a change. Generous: it is a wait, not a deadline. */
        private const val FLOW_TIMEOUT_MS = 10_000L
    }
}

/**
 * The guards as Room implements them.
 *
 * A real database file, because the guards live in the SQL: the WHERE clauses, the
 * COALESCE, and the promotion that only fires where the in-flight marker still
 * matches. A fake cannot be asked whether it agrees with the query it stands in for
 * — only the query can answer that.
 *
 * A temp file rather than an in-memory database: Room rejects the literal name
 * `":memory:"` in `databaseBuilder`, and the in-memory builder is a JVM-only API
 * unreachable from the commonMain factory.
 */
@Tag("slow")
class RoomSyncDaoGuardContractTest : SyncDaoGuardContractTest() {
    @field:AutoClose
    private val fixture = DatabaseTestFixture.onDisk()

    private val db: AppDatabase by lazy { fixture.database("sync-guards") }

    override val outboxDao: SyncOutboxDao get() = db.syncOutboxDao()

    override val deadLetterDao: SyncDeadLetterDao get() = db.syncDeadLetterDao()

    override val shadowDao: SyncShadowDao get() = db.syncShadowDao()
}

/**
 * The guards as the shared fakes implement them.
 *
 * The fakes the feature tests run against, reached through the fake database rather
 * than through their classes: those classes are private to the file that owns them,
 * and the accessor is the contract the rest of the codebase sees.
 */
@Tag("fast")
class SharedFakeSyncDaoGuardContractTest : SyncDaoGuardContractTest() {
    private val database = FakeAppDatabase()

    override val outboxDao: SyncOutboxDao get() = database.syncOutboxDao()

    override val deadLetterDao: SyncDeadLetterDao get() = database.syncDeadLetterDao()

    override val shadowDao: SyncShadowDao get() = database.syncShadowDao()
}

/**
 * The guards as the sync-engine test fakes implement them.
 *
 * A second copy of the same two DAOs, living next to the engine tests rather than
 * inside the fake database. It is the copy most sync tests use, so it is the one
 * whose drift would be felt first.
 */
@Tag("fast")
class JvmFakeSyncDaoGuardContractTest : SyncDaoGuardContractTest() {
    private val deadLetter = FakeSyncDeadLetterDao()
    private val outbox = FakeSyncOutboxDao(deadLetter.watch())
    private val shadow = FakeSyncShadowDao()

    override val outboxDao: SyncOutboxDao get() = outbox

    override val deadLetterDao: SyncDeadLetterDao get() = deadLetter

    override val shadowDao: SyncShadowDao get() = shadow
}
