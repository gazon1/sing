@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.core.sync

import co.touchlab.kermit.Logger
import com.singularity.todo.core.error.AppError
import com.singularity.todo.test.helpers.MutableClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The pull and the dead-letter shelf: what a pull writes when it cannot read an event.
 *
 * ## What this suite is for
 *
 * The shelf's statements are pinned against the real database in
 * `SyncDeadLetterDaoStatementsTest`, and that is not the same thing as proving the
 * pull writes them. A DAO can hold every row the production pull never makes, and a
 * production pull can shelve rows no test looks at: both leave a green suite and a
 * device that drops a remote change on the floor.
 *
 * So the pull is driven here the way production drives it — through the real
 * `PullEventHandler`, so the corrupt classification is the production one — and the
 * shelf is read afterwards. The engine is the one the cursor suite drives as well
 * (`pullTestEngine`), so a claim made here is a claim about the engine that runs on
 * the device.
 */
@Tag("fast")
class SyncEnginePullDeadLetterTest {
    /**
     * The engine reads this for every timestamp, and the tests below assert on two of
     * them. Movable rather than fixed so a second delivery can be observed arriving
     * later without the test waiting in real time.
     */
    private val clock = MutableClock()

    private val log = Logger.withTag("SyncEnginePullDeadLetterTest")

    /**
     * A payload that is there and is not a document is shelved as an inbound row.
     *
     * The bytes arrived and this device cannot make sense of them, so the event is
     * corrupt: the cursor holds before it, the pull fails, and the event is written to the
     * shelf — with everything that identifies it, because a row nobody can place is a
     * row nobody can act on.
     */
    @Test
    fun `a payload that is not a document is shelved as an inbound row`() =
        runTest {
            val api = FakeSyncApiClient(pullEvents = listOf(corruptEvent(10, "not a document")))
            val auth = FakeSyncAuthRepository(signedIn())
            val state = FakeSyncStateRepository()
            val syncScope = pullTestScopeFor(auth)
            val shelf = FakeSyncDeadLetterDao()
            val engine =
                pullTestEngine(
                    clock = clock,
                    log = log,
                    api = api,
                    scope = this,
                    stateRepository = state,
                    auth = auth,
                    deadLetterDao = shelf,
                )
            engine.registerApplyingHandler(DocType.Task, PullEventHandler(writer = fakeSyncDocumentWriter())) { }

            val pull = (engine.syncOnce() as SyncOutcome.Completed).pull

            assertEquals("sync.unsupported_event", assertIs<AppError.Network>(pull.exceptionOrNull()).code)
            assertEquals(0L, state.lastLsn(syncScope), "the cursor holds before the corrupt event")

            val row = assertNotNull(shelf.rows.singleOrNull(), "the event is on the shelf")
            assertTrue(
                row.patchId.startsWith(SyncDeadLetterEntity.INBOUND_PREFIX),
                "an inbound row's key says which kind it is",
            )
            assertEquals(syncScope.ownerId, row.ownerId, "the row belongs to the account that received it")
            assertEquals(syncScope.profileId, row.profileId, "and to the profile that received it")
            assertEquals("task", row.entityType)
            assertEquals("e-10", row.entityId)
            assertTrue(row.payload.contains("not a document"), "the payload as it arrived is the evidence")
            assertNotNull(row.lastError, "and the reason it could not be read is kept with it")
            assertEquals(1, row.attempts, "the first sighting is one delivery")
            assertNull(
                state.get(syncScope).lastSuccessfulSyncAt,
                "a stalled pull does not stamp a successful sync",
            )
        }

    /**
     * A payload that is a document and does not decode is shelved too, and the next
     * delivery of the same event does not make a second row.
     *
     * The same class of failure as a payload that is not a document at all — the bytes
     * are there and this device cannot read them — and it gets the same treatment: the
     * cursor holds and the event is shelved. The decode happens
     * in the apply, so the test throws from the apply: the writer's `upsert` is where a
     * real document fails to decode, and that is the failure this path exists for.
     */
    @Test
    fun `a payload that does not decode is shelved once and not duplicated`() =
        runTest {
            val api =
                FakeSyncApiClient(pullEvents = listOf(undecodableEvent(10))).apply {
                    ignoreSinceLsn = true
                }
            val auth = FakeSyncAuthRepository(signedIn())
            val state = FakeSyncStateRepository()
            val syncScope = pullTestScopeFor(auth)
            val shelf = FakeSyncDeadLetterDao()
            val engine =
                pullTestEngine(
                    clock = clock,
                    log = log,
                    api = api,
                    scope = this,
                    stateRepository = state,
                    auth = auth,
                    deadLetterDao = shelf,
                )
            engine.registerApplyingHandler(DocType.Task, PullEventHandler(writer = fakeSyncDocumentWriter())) {
                throw SerializationException("the document does not decode")
            }

            val pull = (engine.syncOnce() as SyncOutcome.Completed).pull

            assertEquals("sync.unsupported_event", assertIs<AppError.Network>(pull.exceptionOrNull()).code)
            assertEquals(0L, state.lastLsn(syncScope), "the cursor holds before the corrupt event")

            val row = assertNotNull(shelf.rows.singleOrNull(), "the event is on the shelf")
            assertTrue(row.patchId.startsWith(SyncDeadLetterEntity.INBOUND_PREFIX))
            assertTrue(
                row.lastError.orEmpty().contains("does not decode"),
                "the reason is kept with the row: ${row.lastError}",
            )

            // The same event, delivered again: the server sends the same bytes every
            // time, so this is one row counted twice and not two rows.
            engine.syncOnce()

            assertEquals(1, shelf.rows.size, "one logical event is one row")
            assertEquals(row.copy(attempts = 2), shelf.rows.single())
        }

    /**
     * An event of the account scope is shelved, in the account scope.
     *
     * The account scope names no profile — its profile id is empty — so there is no
     * profile row to ask about and no profile that could have been deleted under it.
     * A guard that asked anyway would refuse the write, the pull would stop before the
     * event, and it would stop there for good: the server delivers the same bytes on
     * every cycle, so the account's sync would be wedged on one unreadable event of
     * its own.
     *
     * The cursor holds before the event even when it is on record — and the row is
     * filed in the account namespace, because an account-scoped event belongs to the
     * account rather than to one of its profiles. A profile-scoped event is shelved in
     * the profile scope, as the test above shows.
     */
    @Test
    fun `an account-scoped event is shelved in the account scope`() =
        runTest {
            val api =
                FakeSyncApiClient(pullEvents = listOf(accountScopedCorruptEvent(10))).apply {
                    ignoreSinceLsn = true
                }
            val auth = FakeSyncAuthRepository(signedIn())
            val state = FakeSyncStateRepository()
            val accountScope = pullTestScopeFor(auth, profileId = "")
            val shelf = FakeSyncDeadLetterDao()
            val engine =
                pullTestEngine(
                    clock = clock,
                    log = log,
                    api = api,
                    scope = this,
                    stateRepository = state,
                    auth = auth,
                    scopeProvider = FakeSyncScopeProvider(accountScope),
                    deadLetterDao = shelf,
                )
            engine.registerApplyingHandler(DocType.Profile, PullEventHandler(writer = fakeSyncDocumentWriter())) { }

            val pull = (engine.syncOnce() as SyncOutcome.Completed).pull

            assertEquals("sync.unsupported_event", assertIs<AppError.Network>(pull.exceptionOrNull()).code)
            assertEquals(0L, state.lastLsn(accountScope), "the cursor holds before the corrupt event")

            val row = assertNotNull(shelf.rows.singleOrNull(), "the event is on the shelf")
            assertEquals("", row.profileId, "in the account namespace")
            assertEquals(accountScope.ownerId, row.ownerId, "and it belongs to the account")
            assertEquals("profile", row.entityType)
            assertEquals(1, row.attempts, "the first sighting is one delivery")

            // The same event, delivered again: one row, one more delivery.
            engine.syncOnce()

            val again = assertNotNull(shelf.rows.singleOrNull(), "still one row")
            assertEquals(2, again.attempts, "and the delivery count went up by one")
            assertEquals("", again.profileId, "and the row is still in the account namespace")
        }

    /**
     * A second delivery counts one more delivery and changes nothing else.
     *
     * The row says when this device first saw the change and how many deliveries there
     * have been since. Replacing it would move those timestamps and reset the count —
     * and would lose the payload the first delivery carried, which is the evidence the
     * row exists to keep. So the second sighting counts, and writes nothing.
     */
    @Test
    fun `a second delivery counts one more delivery and replaces nothing`() =
        runTest {
            val events = mutableListOf(corruptEvent(10, "the first payload"))
            val api = FakeSyncApiClient(pullEvents = events).apply { ignoreSinceLsn = true }
            val auth = FakeSyncAuthRepository(signedIn())
            val shelf = FakeSyncDeadLetterDao()
            val engine =
                pullTestEngine(
                    clock = clock,
                    log = log,
                    api = api,
                    scope = this,
                    auth = auth,
                    deadLetterDao = shelf,
                )
            engine.registerApplyingHandler(DocType.Task, PullEventHandler(writer = fakeSyncDocumentWriter())) { }

            engine.syncOnce()
            val first = assertNotNull(shelf.rows.singleOrNull())

            // The clock moves and the bytes change: a row that was written again would
            // carry the new timestamp and the new payload.
            clock.advanceBy(60_000L)
            events[0] = corruptEvent(10, "a different payload")
            engine.syncOnce()

            val second = assertNotNull(shelf.rows.singleOrNull(), "still one row")
            assertEquals(2, second.attempts, "the delivery count went up by one")
            assertEquals(first.createdAt, second.createdAt, "the first sighting's timestamp stands")
            assertEquals(first.failedAt, second.failedAt, "and so does the other one")
            assertEquals(first.payload, second.payload, "the payload of the first delivery is not replaced")
            assertTrue(first.payload.contains("the first payload"))
        }

    /**
     * A shelved row belongs to the scope that received the event — and to no other.
     *
     * Two accounts can share one device, and one account can have several profiles. A
     * row that says "this change" without saying whose change it was cannot be found
     * by the person who needs to find it, and a row filed under the wrong profile is
     * filed under the wrong account. So the row carries the scope it arrived in, and a
     * profile switch does not move it.
     */
    @Test
    fun `a shelved row belongs to the scope that received the event`() =
        runTest {
            val api =
                FakeSyncApiClient(
                    pullEvents =
                        listOf(
                            corruptEvent(10, "broken"),
                            corruptEvent(20, "broken", profile = "other"),
                        ),
                ).apply { ignoreSinceLsn = true }
            val auth = FakeSyncAuthRepository(signedIn())
            val syncScope = pullTestScopeFor(auth)
            val scopeProvider = FakeSyncScopeProvider(syncScope)
            val shelf = FakeSyncDeadLetterDao()
            val engine =
                pullTestEngine(
                    clock = clock,
                    log = log,
                    api = api,
                    scope = this,
                    auth = auth,
                    scopeProvider = scopeProvider,
                    deadLetterDao = shelf,
                )
            engine.registerApplyingHandler(DocType.Task, PullEventHandler(writer = fakeSyncDocumentWriter())) { }

            engine.syncOnce()

            val first = assertNotNull(shelf.rows.singleOrNull(), "only this scope's event is shelved")
            assertEquals(syncScope.ownerId, first.ownerId)
            assertEquals(syncScope.profileId, first.profileId)

            // The profile changes under the running device: the row already written
            // keeps its profile, and the same event delivered to the new profile is a
            // row of its own.
            scopeProvider.set(SyncScope(syncScope.ownerId, "profile-2"))
            engine.syncOnce()

            assertEquals(2, shelf.rows.size, "one row per scope that received the event")
            val byProfile = shelf.rows.associateBy { it.profileId }
            assertEquals(syncScope.profileId, byProfile.getValue("profile-1").profileId)
            assertEquals("profile-2", byProfile.getValue("profile-2").profileId)
            assertEquals(
                syncScope.ownerId,
                byProfile.getValue("profile-2").ownerId,
                "and both rows belong to the account",
            )
        }

    /**
     * An event of another profile never reaches the shelf.
     *
     * The profile is checked before the event is read, so an event that names
     * another profile is not this device's corrupt event: it is not a change this
     * profile received and could not read, and it must not become a row of this
     * account's shelf. A row there would say that this profile dropped a change it
     * never saw, and the delivery count of a row nobody owns would move for a
     * delivery that was not this account's.
     *
     * The shelf counts its writes, so the test can say that the event was dropped
     * *before* the shelf was touched, and not merely that no row was left behind.
     */
    @Test
    fun `an event of another profile never reaches the shelf`() =
        runTest {
            val api = FakeSyncApiClient(pullEvents = listOf(corruptEvent(10, "broken", profile = "other")))
            val auth = FakeSyncAuthRepository(signedIn())
            val state = FakeSyncStateRepository()
            val syncScope = pullTestScopeFor(auth)
            val shelf = CountingShelf(FakeSyncDeadLetterDao())
            val engine =
                pullTestEngine(
                    clock = clock,
                    log = log,
                    api = api,
                    scope = this,
                    stateRepository = state,
                    auth = auth,
                    deadLetterDao = shelf,
                )
            engine.registerApplyingHandler(DocType.Task, PullEventHandler(writer = fakeSyncDocumentWriter())) { }

            val pull = (engine.syncOnce() as SyncOutcome.Completed).pull.getOrThrow()

            assertEquals(1, pull.dropped, "the event is another profile's, so it is dropped")
            assertEquals(0, shelf.writes, "the shelf is not touched for another profile's event")
            assertTrue(shelf.rows.isEmpty(), "and no row is left behind")
            assertEquals(
                10L,
                state.lastLsn(syncScope),
                "the cursor advances: the event belongs to another profile, not to this one",
            )
        }

    /**
     * A shelf that cannot be written stops the pull before the event.
     *
     * The row is the only trace of the change this device dropped. A write that failed
     * leaves no trace, and a cursor that moved past the event would hide the loss from
     * every pull that follows: the change would be gone, and nothing would say so.
     *
     * So the pull stops at that event and says why: the cursor stays before it, the
     * cycle reports the stall, and nothing claims the payload was saved when it was
     * not.
     */
    @Test
    fun `a shelf that cannot be written stops the pull before the event`() =
        runTest {
            val api = FakeSyncApiClient(pullEvents = listOf(corruptEvent(10, "broken")))
            val auth = FakeSyncAuthRepository(signedIn())
            val state = FakeSyncStateRepository()
            val syncScope = pullTestScopeFor(auth)
            val backing = FakeSyncDeadLetterDao()
            val shelf = FailingShelf(backing, IllegalStateException("the disk is full"))
            val engine =
                pullTestEngine(
                    clock = clock,
                    log = log,
                    api = api,
                    scope = this,
                    stateRepository = state,
                    auth = auth,
                    deadLetterDao = shelf,
                )
            engine.registerApplyingHandler(DocType.Task, PullEventHandler(writer = fakeSyncDocumentWriter())) { }

            val outcome = engine.syncOnce()
            val pull = (outcome as SyncOutcome.Completed).pull

            assertEquals(
                0L,
                state.lastLsn(syncScope),
                "the cursor must not move past an event that was neither applied nor recorded",
            )
            assertTrue(backing.rows.isEmpty(), "and nothing claims the payload was saved")
            assertNull(
                state.get(syncScope).lastSuccessfulSyncAt,
                "and a pull that stopped is not a successful one",
            )
            val error = assertIs<AppError.Persistence>(pull.exceptionOrNull())
            assertEquals("sync.pull_stalled", error.code)
            assertTrue(
                error.message.orEmpty().contains("10"),
                "the message has to name the position the device is stuck at: ${error.message}",
            )
        }

    /**
     * The event comes back, and the shelf takes it once it can.
     *
     * The stall is only half of the contract: the other half is that the pull recovers.
     * The cursor stayed before the event, so the next pull asks from there, receives the
     * same event again, and shelves it now that the database can hold it — and then the
     * cursor still holds. Without the diagnostic the failure would be one that only
     * looked like a pause.
     */
    @Test
    fun `the event is delivered again and shelved once the shelf recovers`() =
        runTest {
            val api = FakeSyncApiClient(pullEvents = listOf(corruptEvent(10, "broken")))
            val auth = FakeSyncAuthRepository(signedIn())
            val state = FakeSyncStateRepository()
            val syncScope = pullTestScopeFor(auth)
            val backing = FakeSyncDeadLetterDao()
            val shelf = RecoverableShelf(backing)
            val engine =
                pullTestEngine(
                    clock = clock,
                    log = log,
                    api = api,
                    scope = this,
                    stateRepository = state,
                    auth = auth,
                    deadLetterDao = shelf,
                )
            engine.registerApplyingHandler(DocType.Task, PullEventHandler(writer = fakeSyncDocumentWriter())) { }

            engine.syncOnce()
            assertEquals(0L, state.lastLsn(syncScope), "the cursor stayed before the event")
            assertTrue(backing.rows.isEmpty(), "and nothing was shelved")

            // The database comes back.
            shelf.recover()

            val pull = (engine.syncOnce() as SyncOutcome.Completed).pull

            assertEquals("sync.unsupported_event", assertIs<AppError.Network>(pull.exceptionOrNull()).code)
            assertEquals(0L, state.lastLsn(syncScope), "the cursor still holds after the shelf recovers")
            val row = assertNotNull(backing.rows.singleOrNull(), "the event is on the shelf")
            assertTrue(row.patchId.startsWith(SyncDeadLetterEntity.INBOUND_PREFIX))
            assertEquals(1, row.attempts, "and this is its first delivery that was kept")
        }

    /**
     * A cancelled pull is not swallowed by the shelf.
     *
     * Cancellation is not a failure to report — it is the caller walking away. A shelf
     * that turned it into an ordinary error would let the pull carry on past the point
     * the caller asked it to stop, so the cancellation is re-thrown rather than caught.
     */
    @Test
    fun `a cancelled pull is not swallowed by the shelf`() =
        runTest {
            val api = FakeSyncApiClient(pullEvents = listOf(corruptEvent(10, "broken")))
            val auth = FakeSyncAuthRepository(signedIn())
            val shelf = FailingShelf(FakeSyncDeadLetterDao(), CancellationException("the pull was cancelled"))
            val engine =
                pullTestEngine(
                    clock = clock,
                    log = log,
                    api = api,
                    scope = this,
                    auth = auth,
                    deadLetterDao = shelf,
                )
            engine.registerApplyingHandler(DocType.Task, PullEventHandler(writer = fakeSyncDocumentWriter())) { }

            assertFailsWith<CancellationException> {
                engine.syncOnce()
            }
        }

    /**
     * A shelf that is already full keeps the event that has just been shelved.
     *
     * The pull writes the row and trims the shelf in one breath, and the trim is what
     * keeps the shelf at its cap. If the trim could drop the row the pull has just
     * written, the pull would report a diagnostic that is missing —
     * while the row is gone, and the event is lost with nothing to say so.
     *
     * Every row on the shelf here carries the same timestamp, which is what the pull
     * writes too: `failed_at` has millisecond resolution, so unreadable events that
     * arrive together tie, and a tie is not an order the database promises. "The newest
     * rows" is therefore not a set the caller may rely on, and the row the pull has
     * just written has to be named as the one the trim must not drop.
     */
    @Test
    fun `a shelf that is already full keeps the event that has just been shelved`() =
        runTest {
            val api = FakeSyncApiClient(pullEvents = listOf(corruptEvent(10, "broken")))
            val auth = FakeSyncAuthRepository(signedIn())
            val state = FakeSyncStateRepository()
            val syncScope = pullTestScopeFor(auth)
            val shelf = FakeSyncDeadLetterDao()
            fillShelf(shelf, syncScope, rows = 200)
            val engine =
                pullTestEngine(
                    clock = clock,
                    log = log,
                    api = api,
                    scope = this,
                    stateRepository = state,
                    auth = auth,
                    deadLetterDao = shelf,
                )
            engine.registerApplyingHandler(DocType.Task, PullEventHandler(writer = fakeSyncDocumentWriter())) { }

            val pull = (engine.syncOnce() as SyncOutcome.Completed).pull

            assertEquals("sync.unsupported_event", assertIs<AppError.Network>(pull.exceptionOrNull()).code)
            assertEquals(0L, state.lastLsn(syncScope), "the cursor holds even with the diagnostic on the shelf")
            val shelved =
                assertNotNull(
                    shelf.rows.firstOrNull { it.entityId == "e-10" },
                    "the event that was just shelved is still on the shelf",
                )
            assertEquals(syncScope.ownerId, shelved.ownerId)
            assertEquals(
                200,
                shelf.rows.count { it.ownerId == syncScope.ownerId },
                "and the shelf is still at its cap",
            )
        }

    /**
     * A trim that fails is not a shelved event.
     *
     * The trim is part of the write, not a tidy-up after it: it is what holds the
     * shelf at its cap, and a shelf that could not be trimmed is a shelf this caller
     * cannot vouch for. So the event is not reported as shelved, the cursor stays
     * before it, and the event is delivered again on the next pull — the same contract
     * as a write that failed.
     */
    @Test
    fun `a trim that fails does not count as a shelved event`() =
        runTest {
            val api = FakeSyncApiClient(pullEvents = listOf(corruptEvent(10, "broken")))
            val auth = FakeSyncAuthRepository(signedIn())
            val state = FakeSyncStateRepository()
            val syncScope = pullTestScopeFor(auth)
            val shelf = FailingTrimShelf(FakeSyncDeadLetterDao())
            val engine =
                pullTestEngine(
                    clock = clock,
                    log = log,
                    api = api,
                    scope = this,
                    stateRepository = state,
                    auth = auth,
                    deadLetterDao = shelf,
                )
            engine.registerApplyingHandler(DocType.Task, PullEventHandler(writer = fakeSyncDocumentWriter())) { }

            val outcome = engine.syncOnce()
            val pull = (outcome as SyncOutcome.Completed).pull

            assertEquals(
                0L,
                state.lastLsn(syncScope),
                "the cursor must not move past an event the shelf could not take",
            )
            assertNull(
                state.get(syncScope).lastSuccessfulSyncAt,
                "a pull that stopped is not a successful one, and must not say it is",
            )
            val error = assertIs<AppError.Persistence>(pull.exceptionOrNull())
            assertEquals("sync.pull_stalled", error.code)
        }

    /**
     * A row that is gone when the shelf has finished is not a shelved event.
     *
     * The shelf is shared with the rest of the app, and the account erase is one of
     * the things that touch it: it can take the row between the write and the shelf's
     * own check. The pull would then report the event as shelved and move the cursor
     * past it — while the row is gone, and the event is lost with nothing to say so.
     *
     * So the shelf checks that the row is really there when it is done, and says so
     * when it is not: the event is not on record, the pull stops before it, and the
     * event is delivered again on the next pull.
     */
    @Test
    fun `a row that is gone when the shelf is done is not a shelved event`() =
        runTest {
            val api = FakeSyncApiClient(pullEvents = listOf(corruptEvent(10, "broken")))
            val auth = FakeSyncAuthRepository(signedIn())
            val state = FakeSyncStateRepository()
            val syncScope = pullTestScopeFor(auth)
            val shelf =
                FakeSyncDeadLetterDao().apply {
                    // The account is erased right after the write: the row is not there
                    // when the shelf looks for it. The erase is what removes it -
                    // the patch-id delete refuses an inbound key, because that
                    // delete exists so a patch can be put back on the outbox.
                    onInboundWritten = { row -> deleteForOwner(row.ownerId) }
                }
            val engine =
                pullTestEngine(
                    clock = clock,
                    log = log,
                    api = api,
                    scope = this,
                    stateRepository = state,
                    auth = auth,
                    deadLetterDao = shelf,
                )
            engine.registerApplyingHandler(DocType.Task, PullEventHandler(writer = fakeSyncDocumentWriter())) { }

            val outcome = engine.syncOnce()
            val pull = (outcome as SyncOutcome.Completed).pull

            assertEquals(
                0L,
                state.lastLsn(syncScope),
                "the cursor must not move past an event that is not on the shelf",
            )
            assertNull(
                state.get(syncScope).lastSuccessfulSyncAt,
                "and a pull that stopped is not a successful one",
            )
            assertTrue(shelf.rows.isEmpty(), "and the shelf really holds no row for the event")
            val error = assertIs<AppError.Persistence>(pull.exceptionOrNull())
            assertEquals("sync.pull_stalled", error.code)
        }

    /**
     * A profile deleted while the pull was running takes the event with it.
     *
     * The profile's row is the truth about its life: the delete removes it, and a
     * write that finds it missing refuses. So the shelf takes nothing, the event is
     * not on record, and the pull stops before it — the cursor stays where it was, so
     * the event is delivered again once there is a profile to deliver it to.
     *
     * Nothing is written into a profile nobody holds: an orphan row under a deleted
     * profile is a row nobody reads, and a cursor that says the event is done is a
     * statement about a history that has just been erased.
     */
    @Test
    fun `a profile deleted while the pull was running takes the event with it`() =
        runTest {
            val api = FakeSyncApiClient(pullEvents = listOf(corruptEvent(10, "broken")))
            val auth = FakeSyncAuthRepository(signedIn())
            val state = FakeSyncStateRepository()
            val syncScope = pullTestScopeFor(auth)
            val shelf = FakeSyncDeadLetterDao().apply { goneProfiles += syncScope.profileId }
            val engine =
                pullTestEngine(
                    clock = clock,
                    log = log,
                    api = api,
                    scope = this,
                    stateRepository = state,
                    auth = auth,
                    deadLetterDao = shelf,
                )
            engine.registerApplyingHandler(DocType.Task, PullEventHandler(writer = fakeSyncDocumentWriter())) { }

            val outcome = engine.syncOnce()
            val pull = (outcome as SyncOutcome.Completed).pull

            assertTrue(shelf.rows.isEmpty(), "nothing is shelved for a profile that does not exist")
            assertEquals(0L, state.lastLsn(syncScope), "the cursor does not move")
            assertNull(
                state.get(syncScope).lastSuccessfulSyncAt,
                "and a pull that stopped is not a successful one",
            )
            val error = assertIs<AppError.Persistence>(pull.exceptionOrNull())
            assertEquals("sync.pull_stalled", error.code)
        }

    /**
     * The cursor does not move for a profile that was deleted after the event was shelved.
     *
     * The other half of the race, and the half that loses the event: the shelf took
     * the row, and then the profile was deleted — which takes the row with it. A
     * cursor written after that would say the event is done for a history that has
     * just been erased, so the event would never be delivered again.
     *
     * The check and the write are one transaction, so the database serializes them:
     * either the cursor is written first and the delete takes it with it, or the
     * delete is written first and the cursor is refused. The second case is this test.
     */
    @Test
    fun `the cursor does not move for a profile deleted after the event was shelved`() =
        runTest {
            val api = FakeSyncApiClient(pullEvents = listOf(corruptEvent(10, "broken")))
            val auth = FakeSyncAuthRepository(signedIn())
            val state = FakeSyncStateRepository()
            val syncScope = pullTestScopeFor(auth)
            val shelf =
                FakeSyncDeadLetterDao().apply {
                    // The profile is deleted right after the row is written: the
                    // shelf takes it, and then the profile goes.
                    onInboundWritten = { state.goneProfiles += syncScope.profileId }
                }
            val engine =
                pullTestEngine(
                    clock = clock,
                    log = log,
                    api = api,
                    scope = this,
                    stateRepository = state,
                    auth = auth,
                    deadLetterDao = shelf,
                )
            engine.registerApplyingHandler(DocType.Task, PullEventHandler(writer = fakeSyncDocumentWriter())) { }

            val outcome = engine.syncOnce()
            val pull = (outcome as SyncOutcome.Completed).pull

            assertEquals(
                0L,
                state.lastLsn(syncScope),
                "the cursor must not move for a profile that does not exist",
            )
            assertNull(
                state.get(syncScope).lastSuccessfulSyncAt,
                "and the sync is not marked as done either",
            )
            val error = assertIs<AppError.Persistence>(pull.exceptionOrNull())
            assertEquals("sync.pull_scope_gone", error.code)
        }

    /**
     * Fills the shelf with inbound rows that all carry the same timestamp.
     *
     * The timestamp is the clock's own reading, so the row the pull writes ties with
     * every row already there — which is the case the trim has to survive.
     */
    private suspend fun fillShelf(
        shelf: FakeSyncDeadLetterDao,
        scope: SyncScope,
        rows: Int,
    ) {
        val now = clock.millis
        repeat(rows) { index ->
            shelf.insertInbound(
                SyncDeadLetterEntity(
                    patchId =
                        SyncDeadLetterEntity.corruptEventId(
                            ownerId = scope.ownerId,
                            profileId = scope.profileId,
                            lsn = index.toLong(),
                            entityType = "task",
                            entityId = "old-$index",
                        ),
                    ownerId = scope.ownerId,
                    profileId = scope.profileId,
                    entityId = "old-$index",
                    entityType = "task",
                    payload = "{\"broken\":true}",
                    createdAt = now,
                    failedAt = now,
                    attempts = 1,
                ),
            )
        }
    }

    /**
     * An event whose payload is there and is not a document.
     *
     * A JSON primitive rather than a JSON object: the bytes arrived, and they are not
     * a document — which is the corrupt case, as against an event that carries no
     * payload at all (not corrupt: there is nothing broken to record).
     */
    private fun corruptEvent(
        lsn: Long,
        payload: String,
        profile: String = "",
    ) = syncEvent {
        serverLsn = lsn
        entityType = DocType.Task
        entityId = "e-$lsn"
        this.profileId = profile
        data = JsonPrimitive(payload)
    }

    /**
     * An event whose payload is a document that does not decode.
     *
     * The shape is right and the content is not: the bytes are a JSON object, so the
     * failure happens one layer deeper than [corruptEvent] — in the decode, inside the
     * apply.
     */
    private fun undecodableEvent(lsn: Long) =
        syncEvent {
            serverLsn = lsn
            entityType = DocType.Task
            entityId = "e-$lsn"
            data = jsonObject("id" to "e-$lsn", "title" to "a title")
        }

    /**
     * An account-scoped event this device cannot read.
     *
     * A profile document belongs to the account rather than to one of its profiles,
     * so it arrives with no profile of its own — which is exactly what puts it in the
     * account scope, and what the shelf has to shelve it under.
     */
    private fun accountScopedCorruptEvent(lsn: Long) =
        syncEvent {
            serverLsn = lsn
            entityType = DocType.Profile
            entityId = "e-$lsn"
            profileId = ""
            data = JsonPrimitive("not a document")
        }

    /** The session the fake auth repository reports. */
    private fun signedIn() = pullTestSession()
}

/** The pull's cursor and shelf are persisted by the actual Room statements. */
@Tag("slow")
@Tag("slow:data")
class SyncEnginePullDeadLetterRoomTest {
    private val clock = MutableClock()

    @Test
    fun `a fatal snapshot error escapes the captured database lifetime unchanged`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val active = SyncReliabilitySeed.liveScope
                val fatal = OutOfMemoryError("simulated heap exhaustion")
                val api =
                    object : FakeSyncApiClient(authenticatedAs = active.ownerId) {
                        override suspend fun getProfileSnapshot(): ProfileSnapshot = throw fatal
                    }
                fixture.engine(this, api, clock, active).use { engine ->
                    val thrown = assertFailsWith<OutOfMemoryError> { engine.syncOnce() }
                    assertSame(fatal, thrown)
                    val state = fixture.db.syncStateDao().get(active.ownerId, active.profileId)
                    assertEquals(0L, state?.lastLsn)
                    assertNull(state?.lastSuccessfulSyncAt)
                }
            }
        }

    @Test
    fun `a newer protocol version holds the cursor without shelving the document`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val active = SyncReliabilitySeed.liveScope
                val futureEvent =
                    syncEvent {
                        serverLsn = 10
                        profileId = active.profileId
                        data = jsonObject("title" to "future")
                    }.copy(protocolVersion = SyncProtocol.CURRENT_PROTOCOL_VERSION + 1)
                val api = FakeSyncApiClient(pullEvents = listOf(futureEvent), authenticatedAs = active.ownerId)
                fixture.engine(this, api, clock, active).use { engine ->
                    engine.registerApplyingHandler(
                        DocType.Task,
                        PullEventHandler(writer = fakeSyncDocumentWriter()),
                    ) { error("unsupported protocol must not dispatch a document") }
                    val outcome = (engine.syncOnce() as SyncOutcome.Completed).pull
                    val state = fixture.db.syncStateDao().get(active.ownerId, active.profileId)
                    assertEquals(0L, state?.lastLsn)
                    assertTrue(outcome.isFailure)
                    assertNull(state?.lastSuccessfulSyncAt)
                    assertTrue(
                        fixture.db
                            .syncDeadLetterDao()
                            .getAll()
                            .isEmpty(),
                    )
                }
            }
        }

    @Test
    fun `an unknown type reported by the feed holds the cursor before later known events`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val active = SyncReliabilitySeed.liveScope
                val page =
                    SyncEventsPage(
                        events =
                            listOf(
                                syncEvent {
                                    serverLsn = 5
                                    entityId = "first"
                                    profileId = active.profileId
                                    data = jsonObject("title" to "first")
                                },
                                syncEvent {
                                    serverLsn = 15
                                    entityId = "later"
                                    profileId = active.profileId
                                    data = jsonObject("title" to "later")
                                },
                            ),
                        nextLsn = 15,
                        hasMore = false,
                        protocolViolations =
                            listOf(
                                SyncProtocolViolation(10, "future_type", "unknown", "unknown type"),
                            ),
                    )
                val api =
                    object : FakeSyncApiClient(authenticatedAs = active.ownerId) {
                        override suspend fun getEventsSincePage(
                            sinceLsn: Long,
                            limit: Int,
                            capabilities: Set<DocType>,
                        ): SyncEventsPage = page
                    }
                val applied = mutableListOf<String>()
                fixture.engine(this, api, clock, active).use { engine ->
                    engine.registerApplyingHandler(
                        DocType.Task,
                        PullEventHandler(writer = fakeSyncDocumentWriter()),
                    ) { document -> applied += (document.getValue("id") as JsonPrimitive).content }
                    val outcome = (engine.syncOnce() as SyncOutcome.Completed).pull
                    val state = fixture.db.syncStateDao().get(active.ownerId, active.profileId)
                    assertEquals(5L, state?.lastLsn)
                    assertTrue(outcome.isFailure)
                    assertEquals(listOf("first"), applied)
                    assertNull(state?.lastSuccessfulSyncAt)
                    assertTrue(
                        fixture.db
                            .syncDeadLetterDao()
                            .getAll()
                            .isEmpty(),
                    )
                }
            }
        }

    @Test
    fun `a recorded corrupt event blocks the cursor until the document can be applied`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val active = SyncReliabilitySeed.liveScope
                val events =
                    mutableListOf(
                        syncEvent {
                            serverLsn = 5
                            entityId = "first"
                            profileId = active.profileId
                            data = jsonObject("title" to "first")
                        },
                        syncEvent {
                            serverLsn = 10
                            entityId = "blocked"
                            profileId = active.profileId
                            data = JsonPrimitive("broken")
                        },
                        syncEvent {
                            serverLsn = 15
                            entityId = "later"
                            profileId = active.profileId
                            data = jsonObject("title" to "later")
                        },
                    )
                val api = FakeSyncApiClient(pullEvents = events, authenticatedAs = active.ownerId)
                val applied = mutableListOf<String>()
                val state = fixture.db.syncStateDao()
                val shelf = fixture.db.syncDeadLetterDao()
                fixture.engine(this, api, clock, active).use { engine ->
                    engine.registerApplyingHandler(
                        DocType.Task,
                        PullEventHandler(writer = fakeSyncDocumentWriter()),
                    ) { document -> applied += (document.getValue("id") as JsonPrimitive).content }

                    val first = (engine.syncOnce() as SyncOutcome.Completed).pull
                    val original = shelf.getAll().single()
                    assertEquals(5L, state.get(active.ownerId, active.profileId)?.lastLsn)
                    assertTrue(first.isFailure)
                    assertNull(state.get(active.ownerId, active.profileId)?.lastSuccessfulSyncAt)
                    assertEquals(listOf("first"), applied)

                    clock.advanceBy(60_000L)
                    assertTrue((engine.syncOnce() as SyncOutcome.Completed).pull.isFailure)
                    val redelivery = shelf.getAll().single()
                    assertEquals(original.copy(attempts = 2), redelivery)
                    assertEquals(5L, state.get(active.ownerId, active.profileId)?.lastLsn)
                    assertEquals(listOf("first"), applied)
                    assertNull(state.get(active.ownerId, active.profileId)?.lastSuccessfulSyncAt)

                    events[1] = events[1].copy(data = jsonObject("title" to "repaired"))
                    assertEquals(2, (engine.syncOnce() as SyncOutcome.Completed).pull.getOrThrow().applied)
                    assertEquals(listOf("first", "blocked", "later"), applied)
                    assertEquals(15L, state.get(active.ownerId, active.profileId)?.lastLsn)
                    assertNotNull(state.get(active.ownerId, active.profileId)?.lastSuccessfulSyncAt)
                    assertEquals(redelivery, shelf.getAll().single())
                }
            }
        }

    @Test
    fun `a missing handler prevents later events and preserves the last successful sync`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val active = SyncReliabilitySeed.liveScope
                val events = mutableListOf<SyncEvent>()
                val api = FakeSyncApiClient(pullEvents = events, authenticatedAs = active.ownerId)
                val state = fixture.db.syncStateDao()
                fixture.engine(this, api, clock, active).use { engine ->
                    val applied = mutableListOf<String>()
                    engine.registerApplyingHandler(
                        DocType.Task,
                        PullEventHandler(writer = fakeSyncDocumentWriter()),
                    ) { document -> applied += (document.getValue("id") as JsonPrimitive).content }
                    assertTrue((engine.syncOnce() as SyncOutcome.Completed).pull.isSuccess)
                    val successfulAt = assertNotNull(state.get(active.ownerId, active.profileId)?.lastSuccessfulSyncAt)
                    clock.advanceBy(60_000L)
                    events +=
                        syncEvent {
                            serverLsn = 10
                            entityType = DocType.Note
                            profileId = active.profileId
                            data = jsonObject("title" to "missing handler")
                        }
                    events +=
                        syncEvent {
                            serverLsn = 15
                            entityType = DocType.Task
                            profileId = active.profileId
                            data = jsonObject("title" to "later")
                        }
                    val failed = (engine.syncOnce() as SyncOutcome.Completed).pull
                    assertEquals("sync.pull_stalled", assertIs<AppError.Persistence>(failed.exceptionOrNull()).code)
                    assertEquals(0L, state.get(active.ownerId, active.profileId)?.lastLsn)
                    assertEquals(successfulAt, state.get(active.ownerId, active.profileId)?.lastSuccessfulSyncAt)
                    assertTrue(applied.isEmpty())
                    assertTrue(
                        fixture.db
                            .syncDeadLetterDao()
                            .getAll()
                            .isEmpty(),
                    )
                }
            }
        }

    @Test
    fun `a failed shelf write leaves the cursor and a later delivery is counted under its owner`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val first = SyncReliabilitySeed.defaultScope
                val second = SyncReliabilitySeed.otherScope
                val event =
                    syncEvent {
                        serverLsn = 10
                        entityType = DocType.Task
                        entityId = "e-10"
                        data = JsonPrimitive("unreadable")
                    }
                val realShelf = fixture.db.syncDeadLetterDao()
                val shelf = RecoverableShelf(realShelf)
                val firstApi = FakeSyncApiClient(pullEvents = listOf(event), authenticatedAs = first.ownerId)
                fixture.engine(this, firstApi, clock, first, shelf).use { engine ->
                    engine.registerApplyingHandler(
                        DocType.Task,
                        PullEventHandler(writer = fakeSyncDocumentWriter()),
                    ) { }
                    assertTrue((engine.syncOnce() as SyncOutcome.Completed).pull.isFailure)
                    assertEquals(
                        0L,
                        fixture.db
                            .syncStateDao()
                            .get(first.ownerId, first.profileId)
                            ?.lastLsn,
                    )
                    assertTrue(realShelf.getAll().isEmpty())
                    shelf.recover()
                    assertTrue((engine.syncOnce() as SyncOutcome.Completed).pull.isFailure)
                    assertEquals(
                        0L,
                        fixture.db
                            .syncStateDao()
                            .get(first.ownerId, first.profileId)
                            ?.lastLsn,
                    )
                }
                val original = realShelf.getAll().single()
                val secondApi =
                    FakeSyncApiClient(pullEvents = listOf(event), authenticatedAs = second.ownerId).apply {
                        ignoreSinceLsn = true
                    }
                fixture.engine(this, secondApi, clock, second).use { engine ->
                    engine.registerApplyingHandler(
                        DocType.Task,
                        PullEventHandler(writer = fakeSyncDocumentWriter()),
                    ) { }
                    engine.syncOnce()
                    clock.advanceBy(60_000L)
                    engine.syncOnce()
                }
                val rows = realShelf.getAll()
                assertEquals(2, rows.size)
                assertEquals(original, rows.single { it.ownerId == first.ownerId })
                assertEquals(2, rows.single { it.ownerId == second.ownerId }.attempts)
                assertEquals(
                    0L,
                    fixture.db
                        .syncStateDao()
                        .get(second.ownerId, second.profileId)
                        ?.lastLsn,
                )
            }
        }
}

/**
 * A shelf whose write of an inbound row fails.
 *
 * The failure is injected at the write, not at the whole DAO, because the write is
 * what the pull does: everything else about the shelf works, so the test says what
 * happens when *this* call fails and not what happens when the shelf is absent.
 */
private class FailingShelf(private val delegate: SyncDeadLetterDao, private val failure: Throwable) :
    SyncDeadLetterDao by delegate {
    override suspend fun shelveInboundAndTrim(
        row: SyncDeadLetterEntity,
        keep: Int,
    ): Boolean = throw failure
}

/**
 * A shelf that counts the writes the pull makes to it.
 *
 * The count is what says the pull never *tried* to shelve the event, rather than
 * that it tried and left no row behind: the second is also what a successful write
 * followed by an erase looks like.
 */
private class CountingShelf(val delegate: FakeSyncDeadLetterDao) : SyncDeadLetterDao by delegate {
    /** How many times the pull wrote to the shelf. */
    var writes: Int = 0
        private set

    /** The rows on the shelf. */
    val rows: List<SyncDeadLetterEntity> get() = delegate.rows

    override suspend fun shelveInboundAndTrim(
        row: SyncDeadLetterEntity,
        keep: Int,
    ): Boolean {
        writes++
        return delegate.shelveInboundAndTrim(row, keep)
    }
}

/**
 * A shelf whose trim fails.
 *
 * The failure is injected at the trim, because the trim is part of the write: the
 * row is written, and the shelf that holds it cannot be put back in order afterwards.
 */
private class FailingTrimShelf(private val delegate: SyncDeadLetterDao) : SyncDeadLetterDao by delegate {
    /**
     * The write happens, and then the trim fails — and the whole operation is one
     * transaction, so the row is not there when it ends.
     *
     * The row is written and taken away again here rather than left behind, because
     * that is what the transaction does: the shelf is not in a state this caller can
     * vouch for, so nothing of the write survives.
     */
    override suspend fun shelveInboundAndTrim(
        row: SyncDeadLetterEntity,
        keep: Int,
    ): Boolean {
        delegate.insertInbound(row)
        // The row is taken away again through the owner-scoped erase: the patch-id
        // delete refuses an inbound key, and this row is an inbound one.
        delegate.deleteForOwner(row.ownerId)
        error("the shelf cannot be trimmed")
    }
}

/**
 * A shelf whose write of an inbound row fails — until the database comes back.
 *
 * The failure is injected at the write, not at the whole DAO, because the write is
 * what the pull does: everything else about the shelf works, so the test says what
 * happens when *this* call fails and not what happens when the shelf is absent.
 */
private class RecoverableShelf(private val delegate: SyncDeadLetterDao) : SyncDeadLetterDao by delegate {
    private var broken = true

    /** The database is writable again. */
    fun recover() {
        broken = false
    }

    override suspend fun shelveInboundAndTrim(
        row: SyncDeadLetterEntity,
        keep: Int,
    ): Boolean {
        if (broken) error("the disk is full")
        return delegate.shelveInboundAndTrim(row, keep)
    }
}
