package com.singularity.todo.feature.auth

import com.singularity.todo.core.database.ChecklistItemEntity
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.NoteEntity
import com.singularity.todo.core.database.ProfileEntity
import com.singularity.todo.core.database.ProjectEntity
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.TaskEntity
import com.singularity.todo.core.database.TaskTagCrossRef
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.FakeSyncPrefs
import com.singularity.todo.core.sync.RoomSyncStateRepository
import com.singularity.todo.core.sync.SequentialIdGenerator
import com.singularity.todo.core.sync.SyncDeadLetterEntity
import com.singularity.todo.core.sync.SyncOutboxEntity
import com.singularity.todo.core.sync.SyncScope
import com.singularity.todo.core.sync.SyncShadowEntity
import com.singularity.todo.core.sync.SyncStateEntity
import com.singularity.todo.feature.timetracking.data.TimeEntryEntity
import com.singularity.todo.test.fakes.FakeAppDatabase
import com.singularity.todo.test.fakes.FakeUnitOfWork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("slow")
@Tag("slow:data")
class OwnerScopedEraserRealDatabaseTest {
    @Test
    fun `a failed owner erase rolls back the outbox and cursor together`() =
        runTest {
            DatabaseTestFixture.onDisk().use { fixture ->
                val db = fixture.database()
                val owner = UserId("erased-owner")
                val state = SyncStateEntity(owner.value, "default", lastLsn = 42)
                val patch =
                    SyncOutboxEntity(
                        patchId = "pending",
                        ownerId = owner.value,
                        profileId = "default",
                        entityId = "task",
                        entityType = "task",
                        payload = "{}",
                        createdAt = 1,
                    )
                db.syncStateDao().insertIfAbsent(state)
                db.syncStateDao().createOwnerIncarnation(owner.value)
                val incarnation = db.syncStateDao().ownerIncarnation(owner.value)
                db.syncOutboxDao().insert(patch)
                fixture.connect().use { connection ->
                    connection
                        .prepare(
                            "CREATE TRIGGER fail_owner_erase BEFORE DELETE ON sync_state " +
                                "BEGIN SELECT RAISE(ABORT, 'erase failed'); END",
                        ).use { it.step() }
                }
                assertFailsWith<Exception> {
                    OwnerScopedEraser(db).erase(OwnerRowIdResolver(db).resolve(owner))
                }
                assertEquals(state, db.syncStateDao().get(owner.value, "default"))
                assertEquals(incarnation, db.syncStateDao().ownerIncarnation(owner.value))
                assertEquals(1, db.syncOutboxDao().countForOwner(owner.value))
            }
        }

    @Test
    fun `cancellation before erase commits restores the owner incarnation and cursor`() =
        runTest {
            DatabaseTestFixture.onDisk().use { fixture ->
                val db = fixture.database()
                val owner = UserId("erased-owner")
                val state = SyncStateEntity(owner.value, "default", lastLsn = 42)
                db.syncStateDao().insertIfAbsent(state)
                db.syncStateDao().createOwnerIncarnation(owner.value)
                val before = assertNotNull(db.syncStateDao().ownerIncarnation(owner.value))
                val transaction = RoomUnitOfWork(db)
                val cancelled =
                    object : UnitOfWork by transaction {
                        override suspend fun <R> write(block: suspend () -> R): R =
                            transaction.write {
                                block()
                                throw CancellationException("cancel erase before commit")
                            }
                    }
                val resolved = OwnerRowIdResolver(db).resolve(owner)
                assertFailsWith<CancellationException> { OwnerScopedEraser(db, unitOfWork = cancelled).erase(resolved) }
                val reader = fixture.anotherInstance()
                assertEquals(state, reader.syncStateDao().get(owner.value, "default"))
                assertEquals(before, reader.syncStateDao().ownerIncarnation(owner.value))
                OwnerScopedEraser(db).erase(resolved)
                assertNull(reader.syncStateDao().get(owner.value, "default"))
                assertNotEquals(before.token, assertNotNull(reader.syncStateDao().ownerIncarnation(owner.value)).token)
            }
        }

    @Test
    fun `erase includes an owned profile created after the preview`() =
        runTest {
            DatabaseTestFixture.onDisk().use { fixture ->
                val db = fixture.database()
                val owner = UserId("erased-owner")
                val resolved = OwnerRowIdResolver(db).resolve(owner)
                val writer = fixture.anotherInstance()
                writer.profileDao().upsert(
                    ProfileEntity("new-profile", "Work", "", 0, false, 1, 1, owner.value),
                )
                val uid = "new-profile/${owner.value}"
                writer.noteDao().upsert(
                    NoteEntity(
                        id = "note",
                        userId = uid,
                        bodyMarkdown = "unsent",
                        bodyHtml = null,
                        parentNoteId = null,
                        createdAt = 1,
                        updatedAt = 1,
                        deletedAt = null,
                        archivedAt = null,
                    ),
                )
                assertEquals(1, db.noteDao().listAllForUser(uid).size)
                OwnerScopedEraser(db).erase(resolved)
                assertTrue(writer.noteDao().listAllForUser(uid).isEmpty())
            }
        }

    @Test
    fun `the erased account restarts with a fresh cursor and the other account keeps its state`() =
        runTest {
            DatabaseTestFixture.onDisk().use { fixture ->
                val db = fixture.database()
                val owner = UserId("erased-owner")
                val other = SyncStateEntity("other-owner", "default", lastLsn = 71, autoSyncEnabled = false)
                val profiles = listOf("", "default", "deleted-profile")
                profiles.forEach { profileId ->
                    db.syncStateDao().insertIfAbsent(
                        SyncStateEntity(owner.value, profileId, lastLsn = 42, lastSuccessfulSyncAt = 100),
                    )
                }
                db.syncStateDao().insertIfAbsent(other)

                OwnerScopedEraser(db).erase(OwnerRowIdResolver(db).resolve(owner))
                db.close()

                val reopened = fixture.reopen()
                profiles.forEach { assertNull(reopened.syncStateDao().get(owner.value, it)) }
                assertEquals(other, reopened.syncStateDao().get(other.ownerId, other.profileId))
                val state =
                    RoomSyncStateRepository(
                        reopened.syncStateDao(),
                        FakeSyncPrefs().apply { setLastLsn(999) },
                        SequentialIdGenerator(),
                    )
                val fresh = state.get(SyncScope(owner.value, "default"))
                assertEquals(0L, fresh.lastLsn)
                assertNull(fresh.lastSuccessfulSyncAt)
            }
        }
}

/**
 * Removing one account's rows must leave no orphans behind.
 *
 * Four tables carry no `user_id` and no foreign keys, so they are selected through their
 * parent. Delete a parent first and its children are orphaned: unreachable rows that
 * belong to neither the account that left nor the account that arrives, and that a later
 * sign-in can collide with.
 *
 * The assertion is deliberately about **what survives** rather than about the counts.
 * A count can be right while the survivors are wrong — deleting everything also deletes
 * nothing incorrectly-surviving — so each test here checks that the departing account's
 * child rows are gone AND that another account's are still present. The second half is
 * what makes the first half mean anything.
 *
 * See ADR 2026-10-06-a-profile-is-owned-and-an-erase-resolves-its-ids-first.
 */
@Tag("fast")
class OwnerScopedEraserTest {
    private val owner = UserId("u1")
    private val other = UserId("u2")

    private fun profile(
        id: String,
        ownerId: String,
    ) = ProfileEntity(
        id = id,
        name = id,
        emoji = "🏠",
        colorIdx = 0,
        isDefault = false,
        createdAt = 1_000L,
        updatedAt = 1_000L,
        userId = ownerId,
    )

    private fun task(
        id: String,
        userId: String,
    ) = TaskEntity(
        id = id,
        userId = userId,
        title = id,
        description = null,
        projectId = null,
        dueDate = null,
        dueTime = null,
        startDate = null,
        startTime = null,
        endDate = null,
        endTime = null,
        accentColor = null,
        emoji = null,
        completedAt = null,
        archivedAt = null,
        createdAt = 1_000L,
        updatedAt = 1_000L,
    )

    private fun note(
        id: String,
        userId: String,
    ) = NoteEntity(
        id = id,
        userId = userId,
        title = id,
        bodyMarkdown = null,
        bodyHtml = null,
        parentNoteId = null,
        createdAt = 1_000L,
        updatedAt = 1_000L,
        deletedAt = null,
        archivedAt = null,
    )

    private fun checklist(
        id: String,
        taskId: String,
    ) = ChecklistItemEntity(
        id = id,
        taskId = taskId,
        title = id,
        createdAt = 1_000L,
        updatedAt = 1_000L,
    )

    private fun project(
        id: String,
        userId: String,
    ) = ProjectEntity(
        id = id,
        userId = userId,
        name = id,
        color = 0,
        icon = null,
        description = null,
        dueDate = null,
        team = null,
        deletedAt = null,
        parentId = null,
        externalId = null,
        createdAt = 1_000L,
        updatedAt = 1_000L,
    )

    private fun timeEntry(
        id: String,
        userId: String,
        taskId: String,
    ) = TimeEntryEntity(
        id = id,
        userId = userId,
        taskId = taskId,
        startedAt = 1_000L,
        endedAt = 2_000L,
        kind = "Work",
        source = "Manual",
        note = null,
        createdAt = 1_000L,
        updatedAt = 1_000L,
    )

    /** A patch still waiting in the outbox, as the queue holds it. */
    private fun outboxPatch(
        patchId: String,
        ownerId: String,
    ) = SyncOutboxEntity(
        patchId = patchId,
        ownerId = ownerId,
        profileId = "prof",
        entityId = "entity-$patchId",
        entityType = "task",
        payload = """{"title":"patch"}""",
        createdAt = 1_000L,
    )

    /** A patch that gave up, as the shelf holds it. */
    private fun shelvedPatch(
        patchId: String,
        ownerId: String,
    ) = SyncDeadLetterEntity(
        patchId = patchId,
        ownerId = ownerId,
        entityId = "entity-$patchId",
        entityType = "task",
        payload = """{"title":"patch"}""",
        createdAt = 1_000L,
        failedAt = 2_000L,
        attempts = 10,
    )

    /**
     * A remote change this device could not read, as the shelf holds it.
     *
     * The other kind of row on the same shelf: the key carries the `pull:` prefix, so
     * the shelf can tell the two apart, and the two cannot be treated alike — this one
     * cannot be put back on the outbox, and it is not a patch of this device's own.
     */
    private fun unreadableEvent(
        entityId: String,
        ownerId: String,
    ) = SyncDeadLetterEntity(
        patchId =
            SyncDeadLetterEntity.corruptEventId(
                ownerId = ownerId,
                profileId = "prof",
                lsn = 42L,
                entityType = "task",
                entityId = entityId,
            ),
        ownerId = ownerId,
        profileId = "prof",
        entityId = entityId,
        entityType = "task",
        payload = """{"broken":true}""",
        createdAt = 1_000L,
        failedAt = 2_000L,
        attempts = 1,
        lastError = "the event payload does not decode",
    )

    /** The server's known state for one entity, as the shadow holds it. */
    private fun shadow(
        ownerId: String,
        profileId: String,
        entityId: String,
    ) = SyncShadowEntity(
        ownerId = ownerId,
        profileId = profileId,
        entityType = "task",
        entityId = entityId,
        confirmedJson = "{}",
    )

    private fun db() = FakeAppDatabase()

    @Test
    fun `erasing an owner removes every sync cursor and keeps other owners`() =
        runTest {
            val db = db()
            val state = db.syncStateDao()
            val otherState = SyncStateEntity(other.value, "default", lastLsn = 43)
            val profiles = listOf("", "default", "deleted-profile")
            profiles.forEach { profileId ->
                state.insertIfAbsent(SyncStateEntity(owner.value, profileId, lastLsn = 42))
            }
            state.insertIfAbsent(otherState)

            OwnerScopedEraser(db, unitOfWork = FakeUnitOfWork()).eraseOwner(db, owner)

            profiles.forEach { profileId -> assertNull(state.get(owner.value, profileId)) }
            assertEquals(otherState, state.get(other.value, "default"))
        }

    private suspend fun OwnerScopedEraser.eraseOwner(
        db: FakeAppDatabase,
        owner: UserId,
    ): EraseCounts = erase(OwnerRowIdResolver(db).resolve(owner))

    private suspend fun OwnerScopedEraser.previewOwner(
        db: FakeAppDatabase,
        owner: UserId,
    ): EraseCounts = preview(OwnerRowIdResolver(db).resolve(owner))

    @Test
    fun `the owner's tasks are gone`() =
        runTest {
            val db = db()
            db.seedTasks(listOf(task("t1", owner.value)))

            val counts = OwnerScopedEraser(db, unitOfWork = FakeUnitOfWork()).eraseOwner(db, owner)

            assertEquals(1, counts.tasks)
            assertTrue(
                db
                    .taskDao()
                    .watchActive(owner.value)
                    .first()
                    .isEmpty(),
            )
        }

    @Test
    fun `another account's tasks survive the erase`() =
        runTest {
            val db = db()
            db.seedTasks(listOf(task("mine", owner.value), task("theirs", other.value)))

            OwnerScopedEraser(db, unitOfWork = FakeUnitOfWork()).eraseOwner(db, owner)

            assertEquals(
                listOf("theirs"),
                db
                    .taskDao()
                    .watchActive(other.value)
                    .first()
                    .map { it.id },
            )
        }

    /**
     * The orphan case: `task_tags` has no `user_id` and no foreign key, so removing the
     * task first would strand the row.
     */
    @Test
    fun `tag references do not outlive the task they point at`() =
        runTest {
            val db = db()
            db.seedTasks(listOf(task("t1", owner.value), task("t2", other.value)))
            db.seedTagRefs(
                listOf(
                    TaskTagCrossRef(taskId = "t1", tagId = "tag1"),
                    TaskTagCrossRef(taskId = "t2", tagId = "tag2"),
                ),
            )

            val counts = OwnerScopedEraser(db, unitOfWork = FakeUnitOfWork()).eraseOwner(db, owner)

            assertEquals(1, counts.tagRefs, "the owner's tag reference survived its task")
            val left = db.taskDao().getTagIdsForTask("t1").first()
            assertTrue(left.isEmpty(), "a tag reference outlived the task that named it")
        }

    @Test
    fun `another account's tag reference survives`() =
        runTest {
            val db = db()
            db.seedTasks(listOf(task("t1", owner.value), task("t2", other.value)))
            db.seedTagRefs(
                listOf(
                    TaskTagCrossRef(taskId = "t1", tagId = "tag1"),
                    TaskTagCrossRef(taskId = "t2", tagId = "tag2"),
                ),
            )

            OwnerScopedEraser(db, unitOfWork = FakeUnitOfWork()).eraseOwner(db, owner)

            assertEquals(listOf("tag2"), db.taskDao().getTagIdsForTask("t2").first())
        }

    @Test
    fun `checklist items do not outlive their task`() =
        runTest {
            val db = db()
            db.seedTasks(listOf(task("t1", owner.value), task("t2", other.value)))
            db.seedChecklist(listOf(checklist("c1", "t1"), checklist("c2", "t2")))

            val counts = OwnerScopedEraser(db, unitOfWork = FakeUnitOfWork()).eraseOwner(db, owner)

            assertEquals(1, counts.checklists)
            assertTrue(
                db
                    .checklistDao()
                    .watchByTask("t1")
                    .first()
                    .isEmpty(),
                "a checklist item outlived the task it hung off",
            )
            assertEquals(
                1,
                db
                    .checklistDao()
                    .watchByTask("t2")
                    .first()
                    .size,
            )
        }

    @Test
    fun `the owner's notes are gone and another's are not`() =
        runTest {
            val db = db()
            db.seedNotes(listOf(note("n1", owner.value), note("n2", other.value)))

            val counts = OwnerScopedEraser(db, unitOfWork = FakeUnitOfWork()).eraseOwner(db, owner)

            assertEquals(1, counts.notes)
            assertTrue(
                db
                    .noteDao()
                    .watchAll(owner.value)
                    .first()
                    .isEmpty(),
            )
            assertEquals(
                1,
                db
                    .noteDao()
                    .watchAll(other.value)
                    .first()
                    .size,
            )
        }

    @Test
    fun `the owner's projects are gone and another's are not`() =
        runTest {
            val db = db()
            db.seedProjects(listOf(project("p1", owner.value), project("p2", other.value)))

            val counts = OwnerScopedEraser(db, unitOfWork = FakeUnitOfWork()).eraseOwner(db, owner)

            assertEquals(1, counts.projects)
            assertTrue(
                db
                    .projectDao()
                    .watchAll(owner.value)
                    .first()
                    .isEmpty(),
            )
            assertEquals(
                1,
                db
                    .projectDao()
                    .watchAll(other.value)
                    .first()
                    .size,
            )
        }

    @Test
    fun `an owner with no rows erases nothing and says so`() =
        runTest {
            val db = db()
            db.seedTasks(listOf(task("theirs", other.value)))

            val counts = OwnerScopedEraser(db, unitOfWork = FakeUnitOfWork()).eraseOwner(db, owner)

            assertTrue(counts.isEmpty, "an empty erase reported removing rows")
            assertEquals(
                1,
                db
                    .taskDao()
                    .watchActive(other.value)
                    .first()
                    .size,
            )
        }

    @Test
    fun `an erase with no resolved scope is refused`() =
        runTest {
            val db = db()
            db.seedTasks(listOf(task("t1", owner.value)))

            val failure =
                runCatching {
                    OwnerScopedEraser(
                        db,
                        unitOfWork = FakeUnitOfWork(),
                    ).erase(OwnerRowIds(owner.value, emptyList(), emptyList()))
                }.exceptionOrNull()

            assertTrue(failure is IllegalArgumentException, "an unscoped erase was allowed through")
            assertEquals(
                1,
                db
                    .taskDao()
                    .watchActive(owner.value)
                    .first()
                    .size,
            )
        }

    /**
     * time_entries are hard-deleted, not soft-deleted. There is no `deleted_at` set on
     * them — an erase means the row is gone, because time entries are append-only
     * accounting facts and a correction is a new entry, not a restoration of the old one.
     */
    @Test
    fun `time entries are hard-deleted and leave no trace`() =
        runTest {
            val db = db()
            db.seedTasks(listOf(task("t1", owner.value), task("t2", other.value)))
            db.seedTimeEntries(
                listOf(
                    timeEntry("te1", owner.value, "t1"),
                    timeEntry("te2", owner.value, "t1"),
                    timeEntry("te3", other.value, "t2"),
                ),
            )

            val counts = OwnerScopedEraser(db, unitOfWork = FakeUnitOfWork()).eraseOwner(db, owner)

            assertEquals(2, counts.timeEntries, "both of the owner's time entries were counted")
            assertTrue(
                db
                    .timeEntryDao()
                    .watchForTask("t1")
                    .first()
                    .isEmpty(),
                "the owner's time entries are gone",
            )
            assertEquals(
                1,
                db
                    .timeEntryDao()
                    .watchForTask("t2")
                    .first()
                    .size,
                "the other account's time entry survived",
            )
        }

    /**
     * The sync queues are erased by owner, not drained whole.
     *
     * Two failures are possible here and this pins both. A switch that reached for the
     * shelf's `clearAll` would take the incoming account's shelved work with it, and a
     * switch that skipped the sync tables altogether would leave the outgoing account's
     * unsent work on the device, to be attributed to whoever signs in next. The other
     * account's rows are asserted to survive for the same reason as everywhere else in
     * this file: "gone" means nothing until something is shown to have stayed.
     */
    @Test
    fun `the erase takes the owner's sync queues and leaves another account's`() =
        runTest {
            val db = db()
            db.syncOutboxDao().insert(outboxPatch("p1", owner.value))
            db.syncOutboxDao().insert(outboxPatch("p2", other.value))
            db.syncDeadLetterDao().insert(shelvedPatch("s1", owner.value))
            db.syncDeadLetterDao().insert(shelvedPatch("s2", other.value))
            db.syncShadowDao().upsert(shadow(owner.value, "prof", "t1"))
            db.syncShadowDao().upsert(shadow(other.value, "prof", "t2"))

            val counts = OwnerScopedEraser(db, unitOfWork = FakeUnitOfWork()).eraseOwner(db, owner)

            assertEquals(1, counts.outbox)
            assertEquals(1, counts.deadLetter)
            assertEquals(1, counts.shadows)

            assertEquals(0, db.syncOutboxDao().countForOwner(owner.value), "the owner's queue is gone")
            assertEquals(0, db.syncDeadLetterDao().countForOwner(owner.value), "the owner's shelf is gone")
            assertEquals(0, db.syncShadowDao().countForOwner(owner.value), "the owner's shadow is gone")

            assertEquals(1, db.syncOutboxDao().countForOwner(other.value), "another account's queue survives")
            assertEquals(1, db.syncDeadLetterDao().countForOwner(other.value), "another account's shelf survives")
            assertEquals(1, db.syncShadowDao().countForOwner(other.value), "another account's shadow survives")
        }

    // ── preview() ─────────────────────────────────────────────────────────────

    /**
     * `preview()` must not delete anything. The key invariant: after preview,
     * `erase()` returns the same counts and then the rows are gone.
     */
    @Test
    fun `preview() counts without deleting`() =
        runTest {
            val db = db()
            db.seedProfiles(listOf(profile("prof", owner.value)))
            db.seedTasks(listOf(task("t1", owner.value), task("t2", other.value)))
            db.seedNotes(listOf(note("n1", owner.value)))

            val previewCounts = OwnerScopedEraser(db, unitOfWork = FakeUnitOfWork()).previewOwner(db, owner)

            assertEquals(1, previewCounts.tasks)
            assertEquals(1, previewCounts.notes)
            // The other account's rows survive.
            assertEquals(
                1,
                db
                    .taskDao()
                    .watchActive(other.value)
                    .first()
                    .size,
            )
            // The owner's rows also survive — preview did not touch them.
            assertEquals(
                1,
                db
                    .taskDao()
                    .watchActive(owner.value)
                    .first()
                    .size,
            )
        }

    @Test
    fun `preview() counts match what erase() will remove`() =
        runTest {
            val db = db()
            db.seedProfiles(listOf(profile("prof", owner.value)))
            db.seedTasks(listOf(task("t1", owner.value)))
            db.seedNotes(listOf(note("n1", owner.value)))
            db.syncOutboxDao().insert(outboxPatch("p1", owner.value))
            db.syncDeadLetterDao().insert(shelvedPatch("s1", owner.value))
            db.syncShadowDao().upsert(shadow(owner.value, "prof", "t1"))

            val preview = OwnerScopedEraser(db, unitOfWork = FakeUnitOfWork()).previewOwner(db, owner)
            val erased = OwnerScopedEraser(db, unitOfWork = FakeUnitOfWork()).eraseOwner(db, owner)

            assertEquals(preview.tasks, erased.tasks)
            assertEquals(preview.notes, erased.notes)
            assertEquals(preview.projects, erased.projects)
            assertEquals(preview.tags, erased.tags)
            assertEquals(preview.tagRefs, erased.tagRefs)
            assertEquals(preview.dependencies, erased.dependencies)
            assertEquals(preview.checklists, erased.checklists)
            assertEquals(preview.chatConversations, erased.chatConversations)
            assertEquals(preview.chatMessages, erased.chatMessages)
            // The sync queues are counted by the same owner filter that erases them, so a
            // preview built from `countForOwner` must promise exactly what the erase takes.
            assertEquals(preview.outbox, erased.outbox)
            assertEquals(preview.deadLetter, erased.deadLetter)
            assertEquals(preview.shadows, erased.shadows)
        }

    @Test
    fun `preview() on empty owner returns zero counts`() =
        runTest {
            val db = db()
            db.seedTasks(listOf(task("t1", other.value)))

            val counts = OwnerScopedEraser(db, unitOfWork = FakeUnitOfWork()).previewOwner(db, owner)

            assertTrue(counts.isEmpty, "preview of an empty owner reported rows")
            assertEquals(
                1,
                db
                    .taskDao()
                    .watchActive(other.value)
                    .first()
                    .size,
                "another account's rows vanished",
            )
        }

    /**
     * The erase's counts tell the two kinds of shelved row apart — and the two places
     * that count them agree.
     *
     * The shelf holds two kinds of row: this device's own patches that the server would
     * not take, and remote changes whose payload arrived and could not be decoded. A
     * summary that says "12 shelved patches" is a lie when three of them are the second
     * kind — they are not patches, they cannot be retried, and they are evidence of a
     * change the server holds and this device does not.
     *
     * Three things are pinned here, because the count can be wrong in three ways. The
     * calculator and the preview must say the same thing — they are two implementations
     * of one contract, and a screen that shows one number and erases another is a screen
     * that lies. The two kinds must add up to the total, so neither can be double
     * counted. And the erase must take both kinds of the owner's rows and leave another
     * account's alone — "gone" means nothing until something is shown to have stayed.
     */
    @Test
    fun `the erase's counts tell the two kinds of shelved row apart`() =
        runTest {
            val db = db()
            db.syncDeadLetterDao().insert(shelvedPatch("s1", owner.value))
            db.syncDeadLetterDao().insertInbound(unreadableEvent("e1", owner.value))
            db.syncDeadLetterDao().insert(shelvedPatch("s2", other.value))
            db.syncDeadLetterDao().insertInbound(unreadableEvent("e2", other.value))

            val resolved = OwnerRowIdResolver(db).resolve(owner)

            val computed = OwnerCountsCalculator(db).compute(resolved).erase
            assertEquals(2, computed.deadLetter, "the owner's shelf holds two rows")
            assertEquals(1, computed.deadLetterInbound, "one of them is an unreadable remote change")
            assertEquals(1, computed.deadLetterOutbound, "and one is this device's own patch")
            assertEquals(
                computed.deadLetter,
                computed.deadLetterInbound + computed.deadLetterOutbound,
                "the two kinds add up to the total, so neither is counted twice",
            )

            val preview = OwnerScopedEraser(db, unitOfWork = FakeUnitOfWork()).preview(resolved)
            assertEquals(
                computed.deadLetter,
                preview.deadLetter,
                "the preview must promise what the erase takes",
            )
            assertEquals(computed.deadLetterInbound, preview.deadLetterInbound)
            assertEquals(computed.deadLetterOutbound, preview.deadLetterOutbound)

            val erased = OwnerScopedEraser(db, unitOfWork = FakeUnitOfWork()).erase(resolved)

            assertEquals(2, erased.deadLetter, "the erase took both of the owner's rows")
            assertEquals(1, erased.deadLetterInbound, "the unreadable remote change went with them")
            assertEquals(1, erased.deadLetterOutbound, "and so did this device's own patch")
            assertEquals(
                erased.deadLetter,
                erased.deadLetterInbound + erased.deadLetterOutbound,
                "the reported counts add up to what was removed",
            )
            assertEquals(
                0,
                db.syncDeadLetterDao().countForOwner(owner.value),
                "the owner's shelf is empty",
            )
            assertEquals(
                2,
                db.syncDeadLetterDao().countForOwner(other.value),
                "another account's shelf survives, both kinds of it",
            )
            assertEquals(
                1,
                db.syncDeadLetterDao().countOutboundForOwner(other.value),
                "and so does its own patch",
            )
            assertEquals(
                1,
                db.syncDeadLetterDao().countInboundForOwner(other.value),
                "and its unreadable remote change",
            )
        }
}
