package com.singularity.todo.core.sync.engine

import com.singularity.todo.core.auth.CurrentUser
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.NoteEntity
import com.singularity.todo.core.database.textIndex
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.FakeSyncRepository
import com.singularity.todo.core.sync.fakeSyncDocumentWriter
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.notes.data.NotesRepositoryImpl
import com.singularity.todo.feature.notes.domain.port.NotesRepository
import com.singularity.todo.feature.profile.Profile
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.feature.profile.scopedUserIdFor
import com.singularity.todo.test.fakes.FakeAuthRepository
import com.singularity.todo.test.fakes.FakeProfileRepository
import com.singularity.todo.test.fakes.FakeUnitOfWork
import io.github.gazon1.syncengine.contract.ApplyOutcome
import io.github.gazon1.syncengine.contract.HlcTimestamp
import io.github.gazon1.syncengine.contract.SyncEvent
import io.github.gazon1.syncengine.contract.SyncEventKind
import io.github.gazon1.syncengine.contract.SyncScopeLease
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * The scope of a delete, and the row it is allowed to take away.
 *
 * ## What is at stake
 *
 * The lease and the delete are two different questions, and only one of them is the
 * lease's. The lease says that the incarnation of the scope is still the live one —
 * that the profile the event belongs to was not deleted and the account was not
 * switched away from. It says nothing about *which namespace a delete lands in*: the
 * repositories resolve the owner of a row themselves, and the owner they resolve is
 * the profile the device works in *now*.
 *
 * For an ordinary document the repositories' own guard saves the row: they delete
 * with the current user id in the where clause and refuse a delete that matched no
 * row, so the delete of a document of the old scope finds nothing in the new one and
 * is refused. For a **profile** document there is no such guard — the profile is
 * deleted by its id, and the content of the profile goes with it — so the binding of
 * the delete to the scope of the event is a property of the write path itself.
 *
 * The tests below are made against a real database and the real write path, because
 * the property is about which row of which table survives, and a fake of the write
 * path would only prove that the fake agrees with itself.
 */
@Tag("slow")
@Tag("slow:data")
class AppSyncEventApplierScopeIsolationTest {
    private lateinit var fixture: DatabaseTestFixture
    private lateinit var db: AppDatabase
    private lateinit var issuer: SyncScopeLeaseIssuer
    private lateinit var identity: SwitchableCurrentUser
    private lateinit var profiles: FakeProfileRepository
    private lateinit var auth: FakeAuthRepository
    private lateinit var dispatcher: HeldDispatcher
    private lateinit var outbox: FakeSyncRepository

    @BeforeTest
    fun setUp() {
        fixture = DatabaseTestFixture.inMemory()
        db = fixture.database()
        issuer = SyncScopeLeaseIssuer(db.syncStateDao())
        profiles = FakeProfileRepository()
        auth = FakeAuthRepository(Session.Anonymous(UserId(OWNER)))
        outbox = FakeSyncRepository()
    }

    @AfterTest
    fun tearDown() {
        fixture.close()
    }

    @Test
    fun `a delete of the current scope takes the row of that scope away`() =
        runTest {
            givenProfilesOfTheAccount()
            givenIdentity()
            identity.workIn(ProfileId(PROFILE))
            db.noteDao().upsert(note(NOTE_ID, namespace(PROFILE)))

            val outcome = apply(engineScope(OWNER, PROFILE), deleteEvent(NOTE_ID))

            assertEquals(ApplyOutcome.Applied, outcome)
            assertNotNull(
                db.noteDao().getByIdForUser(NOTE_ID, namespace(PROFILE))?.deletedAt,
                "the row of the scope the event belongs to was not deleted",
            )
        }

    /**
     * A delete that **arrived** announces nothing.
     *
     * The event is the server's own: the server already holds the delete, and a
     * patch queued on the way in would travel back as an echo of it under a new
     * identity. The account would see a deletion that nobody asked for, and every
     * delivery of the event would make another one.
     *
     * So the apply of the event changes the local state of the namespace and stops
     * there. The user's own delete is a different operation, and the test below it
     * says that it still announces itself.
     */
    @Test
    fun `an incoming delete queues no outgoing patch`() =
        runTest {
            givenProfilesOfTheAccount()
            givenIdentity()
            identity.workIn(ProfileId(PROFILE))
            db.noteDao().upsert(note(NOTE_ID, namespace(PROFILE)))

            val outcome = apply(engineScope(OWNER, PROFILE), deleteEvent(NOTE_ID))

            assertEquals(ApplyOutcome.Applied, outcome)
            assertNotNull(
                db.noteDao().getByIdForUser(NOTE_ID, namespace(PROFILE))?.deletedAt,
                "the row of the scope the event belongs to was not deleted",
            )
            assertTrue(
                outbox.enqueuedEntities.isEmpty(),
                "a delete that arrived queued a patch of its own: the server already holds " +
                    "the delete, and the echo of it would travel back under a new identity",
            )
        }

    /**
     * The same event, delivered twice.
     *
     * A delivery that repeats is not a new delete and not a failure: the row is
     * already deleted, the delete of the namespace matches it again, and the event
     * is applied again. What it must not do is queue a patch the second time — a
     * queue that grows with every delivery would push the echo of the echo.
     */
    @Test
    fun `a repeated delivery of the same delete stays applied and queues nothing`() =
        runTest {
            givenProfilesOfTheAccount()
            givenIdentity()
            identity.workIn(ProfileId(PROFILE))
            db.noteDao().upsert(note(NOTE_ID, namespace(PROFILE)))

            val first = apply(engineScope(OWNER, PROFILE), deleteEvent(NOTE_ID))
            val second = apply(engineScope(OWNER, PROFILE), deleteEvent(NOTE_ID))

            assertEquals(ApplyOutcome.Applied, first)
            assertEquals(
                ApplyOutcome.Applied,
                second,
                "a repeated delivery of an applied delete must not turn into a failure that " +
                    "holds the cursor forever",
            )
            assertTrue(
                outbox.enqueuedEntities.isEmpty(),
                "a repeated delivery queued a patch of its own",
            )
        }

    /**
     * The user's own delete still announces itself.
     *
     * The arrival of an event and the action of the user are two different things,
     * and the separation between them is not a way of making the local delete quiet:
     * the local delete is the one that tells the server about the change, and it
     * still does — atomically with the change of the row.
     */
    @Test
    fun `the local delete of a note still queues its patch`() =
        runTest {
            givenProfilesOfTheAccount()
            givenIdentity()
            identity.workIn(ProfileId(PROFILE))
            db.noteDao().upsert(note(NOTE_ID, namespace(PROFILE)))

            val result = notes().delete(NoteId.fromString(NOTE_ID))

            assertTrue(result.isSuccess, "the local delete of a note goes: $result")
            assertEquals(
                1,
                outbox.enqueuedEntities.size,
                "the local delete of a note must still announce itself to the server",
            )
        }

    @Test
    fun `the delete of a scope leaves the rows of another scope alone`() =
        runTest {
            givenProfilesOfTheAccount()
            givenIdentity()
            identity.workIn(ProfileId(PROFILE))
            db.noteDao().upsert(note(NOTE_ID, namespace(PROFILE)))
            db.noteDao().upsert(note(OTHER_NOTE_ID, namespace(OTHER_PROFILE)))

            val outcome = apply(engineScope(OWNER, PROFILE), deleteEvent(NOTE_ID))

            assertEquals(ApplyOutcome.Applied, outcome)
            assertNotNull(
                db.noteDao().getByIdForUser(NOTE_ID, namespace(PROFILE))?.deletedAt,
                "the row of the scope the event belongs to was not deleted",
            )
            assertNull(
                db.noteDao().getByIdForUser(OTHER_NOTE_ID, namespace(OTHER_PROFILE))?.deletedAt,
                "the delete of one scope took a row of another scope away",
            )
        }

    @Test
    fun `a profile that changed under the cycle does not lose its row to the new profile`() =
        runTest {
            givenProfilesOfTheAccount()
            givenIdentity()
            // The cycle starts for the first profile, and the lease is minted for it.
            identity.workIn(ProfileId(PROFILE))
            db.noteDao().upsert(note(NOTE_ID, namespace(PROFILE)))
            db.noteDao().upsert(note(OTHER_NOTE_ID, namespace(OTHER_PROFILE)))
            val lease = lease(engineScope(OWNER, PROFILE))

            // The user moves to the other profile while the cycle runs. The lease of
            // the first profile is still live — the profile was not deleted — so the
            // lease does not stop the event.
            identity.workIn(ProfileId(OTHER_PROFILE))

            val outcome = apply(engineScope(OWNER, PROFILE), deleteEvent(NOTE_ID), lease)

            assertTrue(
                outcome is ApplyOutcome.RetryableFailure,
                "a delete that lands in another namespace must not be reported as applied: $outcome",
            )
            assertNull(
                db.noteDao().getByIdForUser(OTHER_NOTE_ID, namespace(OTHER_PROFILE))?.deletedAt,
                "the delete of the old scope took the row of the profile the device works " +
                    "in now away",
            )
            assertNull(
                db.noteDao().getByIdForUser(NOTE_ID, namespace(PROFILE))?.deletedAt,
                "the refused delete was redirected instead of refused",
            )
        }

    @Test
    fun `a delete of another scope does not touch the row of this scope`() =
        runTest {
            givenProfilesOfTheAccount()
            givenIdentity()
            identity.workIn(ProfileId(PROFILE))
            db.noteDao().upsert(note(NOTE_ID, namespace(PROFILE)))

            // The event belongs to the other scope, and the lease of that scope is
            // live: the delete is refused because of the namespace it would land in,
            // not because of the lease.
            val outcome = apply(engineScope(OWNER, OTHER_PROFILE), deleteEvent(NOTE_ID))

            assertTrue(
                outcome is ApplyOutcome.RetryableFailure,
                "the delete of another scope must not be reported as applied: $outcome",
            )
            assertNull(
                db.noteDao().getByIdForUser(NOTE_ID, namespace(PROFILE))?.deletedAt,
                "the delete of another scope took the row of this scope away",
            )
        }

    @Test
    fun `the profile that moved under the cycle does not lose its row to the delete of another scope`() =
        runTest {
            givenProfilesOfTheAccount()
            givenIdentity()
            // The cycle is about the first profile, and the device works in it: the
            // check of the write path passes.
            identity.workIn(ProfileId(PROFILE))
            // The row with this id lives in the namespace of the *other* profile.
            db.noteDao().upsert(note(NOTE_ID, namespace(OTHER_PROFILE)))

            // The user moves to the other profile while the cycle runs — after the
            // check has passed and before the row is found. A delete that resolves
            // the namespace at the moment of the mutation lands in the namespace the
            // device moved to, and takes that profile's row away for an event that
            // says nothing about it.
            val outcome =
                apply(
                    engineScope(OWNER, PROFILE),
                    deleteEvent(NOTE_ID),
                    notes = notesThatSwitchProfileTo(ProfileId(OTHER_PROFILE)),
                )

            assertNull(
                db.noteDao().getByIdForUser(NOTE_ID, namespace(OTHER_PROFILE))?.deletedAt,
                "the delete of one scope took the row of the profile the device moved to away",
            )
            assertTrue(
                outcome is ApplyOutcome.RetryableFailure,
                "a delete that found nothing in the namespace of its scope must not be " +
                    "reported as applied: $outcome",
            )
        }

    @Test
    fun `the delete of a scope does not move to the profile the device moved to`() =
        runTest {
            givenProfilesOfTheAccount()
            givenIdentity()
            // The cycle is about the second profile, and the device works in it.
            identity.workIn(ProfileId(OTHER_PROFILE))
            // The row with this id lives in the namespace of the *first* profile.
            db.noteDao().upsert(note(NOTE_ID, namespace(PROFILE)))

            // The device moves to the first profile under the cycle.
            val outcome =
                apply(
                    engineScope(OWNER, OTHER_PROFILE),
                    deleteEvent(NOTE_ID),
                    notes = notesThatSwitchProfileTo(ProfileId(PROFILE)),
                )

            assertNull(
                db.noteDao().getByIdForUser(NOTE_ID, namespace(PROFILE))?.deletedAt,
                "the delete of one scope took the row of the profile the device moved to away",
            )
            assertTrue(
                outcome is ApplyOutcome.RetryableFailure,
                "a delete that found nothing in the namespace of its scope must not be " +
                    "reported as applied: $outcome",
            )
        }

    @Test
    fun `the delete of a scope takes the row of that scope even when the device moved on`() =
        runTest {
            givenProfilesOfTheAccount()
            givenIdentity()
            // The cycle is about the first profile, and the device works in it.
            identity.workIn(ProfileId(PROFILE))
            db.noteDao().upsert(note(NOTE_ID, namespace(PROFILE)))
            db.noteDao().upsert(note(OTHER_NOTE_ID, namespace(OTHER_PROFILE)))

            // The device moves to the other profile while the cycle runs. The delete
            // belongs to the scope of the event, and the row of that scope is the row
            // it takes — the profile the device works in now is not a part of it.
            val outcome =
                apply(
                    engineScope(OWNER, PROFILE),
                    deleteEvent(NOTE_ID),
                    notes = notesThatSwitchProfileTo(ProfileId(OTHER_PROFILE)),
                )

            assertEquals(ApplyOutcome.Applied, outcome)
            assertNotNull(
                db.noteDao().getByIdForUser(NOTE_ID, namespace(PROFILE))?.deletedAt,
                "the row of the scope the event belongs to was not deleted",
            )
            assertNull(
                db.noteDao().getByIdForUser(OTHER_NOTE_ID, namespace(OTHER_PROFILE))?.deletedAt,
                "the delete of one scope took a row of another scope away",
            )
        }

    @Test
    fun `the delete of a profile keeps the semantics of a namespace`() =
        runTest {
            givenProfilesOfTheAccount()
            givenIdentity()
            // A profile is a namespace of the account: its delete is a real one, with
            // the profile's content, and it is not a soft delete of a row. The profile
            // itself is one of the ones the account really has.
            identity.workIn(ProfileId(PROFILE))

            val outcome =
                apply(
                    engineScope(OWNER, PROFILE),
                    deleteEvent(PROFILE, documentType = "profile"),
                )

            assertEquals(ApplyOutcome.Applied, outcome)
            assertNull(
                profiles.get(ProfileId(PROFILE)),
                "the namespace of the deleted profile is still there",
            )
        }

    @Test
    fun `the delete of a profile of another account is refused`() =
        runTest {
            givenProfilesOfTheAccount()
            givenIdentity()
            identity.workIn(ProfileId(PROFILE))

            // The event belongs to another account. The profile repository would
            // delete the profile of *this* account, whose id happens to be the same.
            val outcome =
                apply(
                    engineScope(OTHER_OWNER, PROFILE),
                    deleteEvent(PROFILE, documentType = "profile"),
                )

            assertTrue(
                outcome is ApplyOutcome.RetryableFailure,
                "the delete of another account's profile must not be reported as applied: $outcome",
            )
            assertNotNull(
                profiles.get(ProfileId(PROFILE)),
                "the profile of this account was deleted by an event of another account",
            )
        }

    @Test
    fun `the delete of a scope the device has already left is refused`() =
        runTest {
            givenProfilesOfTheAccount()
            givenIdentity()
            // The cycle is about the first profile, and the device works in it.
            identity.workIn(ProfileId(PROFILE))
            db.noteDao().upsert(note(NOTE_ID, namespace(PROFILE)))
            db.noteDao().upsert(note(OTHER_NOTE_ID, namespace(OTHER_PROFILE)))

            // The upstream has moved to the other profile, and the cached identity
            // has not caught up yet — that lag of one dispatch is what the app's own
            // identity has after a switch, and the check of the namespace used to
            // read that cache. A check that reads a stale identity allows a delete
            // of a scope the device has already left.
            identity.upstreamMovesTo(ProfileId(OTHER_PROFILE))

            val outcome = apply(engineScope(OWNER, PROFILE), deleteEvent(NOTE_ID))

            assertTrue(
                outcome is ApplyOutcome.RetryableFailure,
                "the delete of a scope the device has left must not be reported as " +
                    "applied: $outcome",
            )
            assertNull(
                db.noteDao().getByIdForUser(NOTE_ID, namespace(PROFILE))?.deletedAt,
                "the row of the scope the device has left was deleted",
            )
            assertNull(
                db.noteDao().getByIdForUser(OTHER_NOTE_ID, namespace(OTHER_PROFILE))?.deletedAt,
                "the delete of a scope the device has left took a row of the profile the " +
                    "device works in now away",
            )
        }

    @Test
    fun `the delete of a scope of an account the device has already left is refused`() =
        runTest {
            givenProfilesOfTheAccount()
            givenIdentity()
            identity.workIn(ProfileId(PROFILE))

            // The session has moved to another account, and the cached identity has
            // not caught up yet. A profile is a namespace of its account, so a delete
            // of the profile of the account the device has left is a delete of another
            // account's namespace.
            identity.switchAccountTo(UserId(OTHER_OWNER))

            val outcome =
                apply(
                    engineScope(OWNER, PROFILE),
                    deleteEvent(PROFILE, documentType = "profile"),
                )

            assertTrue(
                outcome is ApplyOutcome.RetryableFailure,
                "the delete of a profile of an account the device has left must not be " +
                    "reported as applied: $outcome",
            )
            assertNotNull(
                profiles.get(ProfileId(PROFILE)),
                "the profile of the account the device has left was deleted",
            )
        }

    // ── the fixtures ──────────────────────────────────────────────────────────

    /**
     * The identity of the device, with a profile that can be switched under it.
     *
     * The identity of the app holds two answers to the same question, and the
     * difference between them is what these tests are about:
     *
     * - the **cached** one ([scopedUserId], [CurrentUser.userId]) is what the
     *   repositories read. The app corrects it by a collector that runs
     *   asynchronously, so right after a switch it still reports the previous
     *   identity — up to one dispatch late;
     * - the **live** one ([ProfileAwareCurrentUser.liveScopedUserId] and
     *   [ProfileAwareCurrentUser.liveLocalUserId]) is derived from the session and
     *   the active profile, and answers with the truth at the moment it is read.
     *
     * [workIn] moves both of them, and [upstreamMovesTo] and [switchAccountTo] move
     * only the upstream — the shape of a switch the cache has not caught up with yet.
     */
    private fun givenIdentity() {
        dispatcher = HeldDispatcher()
        identity =
            SwitchableCurrentUser(
                owner = UserId(OWNER),
                auth = auth,
                profiles = profiles,
                scope = CoroutineScope(dispatcher),
                dispatcher = dispatcher,
            )
        // The cached identity is corrected by a collector; it is released once here,
        // so that the cache holds the identity of the session — as it does in the app
        // once the collector has run.
        identity.settle()
    }

    /**
     * The profiles the account really has.
     *
     * A write into a scope whose profile is gone is refused by the app's own guard,
     * and that refusal is not the one these tests are about: the profiles have to be
     * there, so that a refusal can only come from the namespace a delete would land
     * in.
     */
    private suspend fun givenProfilesOfTheAccount() {
        assertTrue(profiles.create(profile(PROFILE)).isSuccess)
        assertTrue(profiles.create(profile(OTHER_PROFILE)).isSuccess)
    }

    /**
     * The event of a delete, in the scope the cycle carries.
     */
    private fun deleteEvent(
        documentId: String,
        documentType: String = "note",
    ): SyncEvent =
        SyncEvent(
            eventId = "lsn-1",
            documentType = documentType,
            documentId = documentId,
            version = 1L,
            kind = SyncEventKind.DELETED,
            timestamp = HlcTimestamp(physicalTimeMillis = 1_700_000_000_000, logicalCounter = 1, nodeId = "node-1"),
            payload = null,
            protocolVersion = 1,
            profileId = PROFILE,
        )

    /**
     * The applier of the event, over the app's own write path.
     */
    private fun applier(notes: NotesRepository = notes()) =
        AppSyncEventApplier(
            database = db,
            leases = issuer,
            documents =
                SyncDocumentWriterSink(
                    fakeSyncDocumentWriter(
                        notes = notes,
                        profiles = profiles,
                        currentUser = identity,
                    ),
                ),
        )

    /**
     * The notes of the app, over the real table.
     */
    private fun notes() =
        NotesRepositoryImpl(
            noteDao = db.noteDao(),
            textIndex = db.textIndex(identity),
            clock = Clock.System,
            currentUser = identity,
            syncRepository = outbox,
            unitOfWork = FakeUnitOfWork(),
        )

    /**
     * The notes, with a profile that changes under the delete.
     *
     * The race is between two readings of the identity: the write path reads it to
     * check the namespace, and the repository reads it again to find the row it is
     * about to delete. The profile can change between those two readings.
     *
     * The change happens here — on the way into the delete, after the check and
     * before the row is found. That is a named point of the call, so the race is
     * reproduced by construction and not by luck: no sleep, no timing, no thread.
     */
    private fun notesThatSwitchProfileTo(profileId: ProfileId): NotesRepository =
        ProfileSwitchingNotesRepository(
            delegate = notes(),
            switchTo = { identity.workIn(profileId) },
        )

    /**
     * Applies the event in the scope, with a lease of that scope.
     */
    private suspend fun apply(
        scope: io.github.gazon1.syncengine.contract.SyncScope,
        event: SyncEvent,
        lease: SyncScopeLease? = null,
        notes: NotesRepository = notes(),
    ): ApplyOutcome = applier(notes).apply(scope, lease ?: lease(scope), event)

    /**
     * The lease of the scope, minted against a profile that is really there.
     */
    private suspend fun lease(scope: io.github.gazon1.syncengine.contract.SyncScope): SyncScopeLease {
        db.profileDao().upsert(profileRow(scope.profileId, scope.ownerId))
        return checkNotNull(issuer.mint(scope))
    }

    /**
     * The namespace of a profile: the rows of that profile live under it.
     */
    private fun namespace(profileId: String): String = "$profileId/$OWNER"

    /** A row of the app's own notes table. */
    private fun note(
        id: String,
        userId: String,
    ): NoteEntity =
        NoteEntity(
            id = id,
            userId = userId,
            title = "a note",
            bodyMarkdown = null,
            bodyHtml = null,
            parentNoteId = null,
            createdAt = 1L,
            updatedAt = 1L,
            deletedAt = null,
            archivedAt = null,
        )

    /** A profile of the account, in the app's own shape. */
    private fun profile(id: String): Profile =
        Profile(
            id = ProfileId(id),
            name = id,
            emoji = "",
            colorIdx = 0,
            isDefault = false,
            createdAt = Instant.fromEpochMilliseconds(0),
            updatedAt = Instant.fromEpochMilliseconds(0),
        )

    /**
     * The identity of the device, with a profile that can be switched under it.
     *
     * The production identity derives the scoped id from the session and the active
     * profile; the shared fake follows the session alone, which would make every
     * profile look like the same namespace. This one follows the profile, because the
     * profile is what a delete of a pulled document is bound to.
     *
     * The cached identity is held apart from the upstream on purpose: the cache is
     * what the repositories read, and it is the one that lags a switch by a dispatch
     * in the app. [upstreamMovesTo] and [switchAccountTo] move the upstream alone, so
     * a test can be sure that the cache is stale rather than hoping that it is.
     */
    private class SwitchableCurrentUser(
        private val owner: UserId,
        private val auth: FakeAuthRepository,
        profiles: FakeProfileRepository,
        scope: CoroutineScope,
        private val dispatcher: HeldDispatcher,
    ) : ProfileAwareCurrentUser(
            currentUser = CurrentUser(auth, scope),
            profileRepository = profiles,
            scope = scope,
        ) {
        private val scoped = MutableStateFlow(owner)

        /** The profile store the upstream identity is derived from. */
        private val activeProfiles = profiles

        override val scopedUserId: StateFlow<UserId> = scoped.asStateFlow()

        /** The profile this device works in, from now on — the cache and the upstream agree. */
        fun workIn(profileId: ProfileId) {
            scoped.value = scopedUserIdFor(profileId, owner)
            activeProfiles.setActiveProfile(profileId)
        }

        /**
         * The upstream moves on, and the cached identity has not caught up yet.
         *
         * This is the shape the app's own identity has after a switch: the active
         * profile is already the new one, and the cached scoped id still reports the
         * previous profile until its collector runs.
         */
        fun upstreamMovesTo(profileId: ProfileId) {
            activeProfiles.setActiveProfile(profileId)
        }

        /** The session moves to another account, and the cached identity has not caught up yet. */
        fun switchAccountTo(userId: UserId) {
            auth.setUserId(userId)
        }

        /** Lets the collectors of the identity run, so that the cache catches up. */
        fun settle() {
            dispatcher.release()
        }
    }

    /**
     * A dispatcher that holds its work until the test releases it.
     *
     * The cached identity of the app is corrected by a collector, and the collector
     * runs on a dispatcher. To hold the cache stale — the upstream has moved and the
     * cache has not caught up — the collector must not run between the switch and the
     * read. So its work waits here, and the test decides when it runs.
     *
     * No sleep and no thread: the work is queued, and [release] runs it on the test's
     * own thread.
     */
    private class HeldDispatcher : CoroutineDispatcher() {
        private val held = ConcurrentLinkedQueue<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            held.add(block)
        }

        /** Runs everything that was held, and whatever that work asks for in turn. */
        fun release() {
            while (true) {
                val next = held.poll() ?: return
                next.run()
            }
        }
    }

    /**
     * The notes repository with a profile that changes under the delete.
     *
     * The delete resolves the namespace of the row it takes, and it resolves it at
     * the moment of the mutation. This decorator changes the profile of the device
     * exactly there — after the write path has checked the namespace, before the row
     * is found — so the delete that follows has to find the row of the namespace it
     * names, and not the one the device happens to be in.
     */
    private class ProfileSwitchingNotesRepository(
        private val delegate: NotesRepository,
        private val switchTo: () -> Unit,
    ) : NotesRepository by delegate {
        override suspend fun delete(id: NoteId): Result<Unit> {
            switchTo()
            return delegate.delete(id)
        }

        override suspend fun deleteInNamespace(
            id: NoteId,
            owner: UserId,
        ): Result<Unit> {
            switchTo()
            return delegate.deleteInNamespace(id, owner)
        }
    }

    private companion object {
        /** The row the deletes of these tests take away. */
        const val NOTE_ID: String = "note-1"

        /** A row of another scope, which no delete of this scope may touch. */
        const val OTHER_NOTE_ID: String = "note-2"
    }
}
