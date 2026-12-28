package com.singularity.todo.core.sync.engine

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.sync.SyncStateEntity
import io.github.gazon1.syncengine.contract.CursorCheckpoint
import io.github.gazon1.syncengine.contract.SyncCursor
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The cursor port against a real Room database.
 *
 * The cursor is the promise the pull makes about what it has read, so the two
 * things it has to get right are the position it hands out and the position it
 * refuses to move. Both are proved against the database that holds the position.
 */
@Tag("slow")
@Tag("slow:data")
class RoomSyncCursorStoreTest {
    private lateinit var fixture: DatabaseTestFixture
    private lateinit var db: AppDatabase
    private lateinit var leases: SyncScopeLeaseIssuer
    private lateinit var cursors: RoomSyncCursorStore

    @BeforeTest
    fun setUp() {
        fixture = DatabaseTestFixture.inMemory()
        db = fixture.database()
        leases = SyncScopeLeaseIssuer(db.syncStateDao())
        cursors = RoomSyncCursorStore(db, leases)
    }

    @AfterTest
    fun tearDown() {
        fixture.close()
    }

    @Test
    fun `a scope without a cursor is captured with a lease and no position`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))

            val checkpoint = cursors.capture(engineScope())

            assertNotNull(checkpoint)
            assertNull(checkpoint.cursor)
            assertNotNull(checkpoint.lease)
            assertEquals(engineScope(), checkpoint.scope)
        }

    @Test
    fun `the captured cursor is the position the scope has reached`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            db.syncStateDao().insertIfAbsent(
                SyncStateEntity(ownerId = OWNER, profileId = PROFILE),
            )
            db.syncStateDao().setLastLsn(OWNER, PROFILE, 42L)

            val checkpoint = cursors.capture(engineScope())

            assertEquals(SyncCursor("42"), checkpoint?.cursor)
        }

    @Test
    fun `a commit moves the cursor of the scope`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val checkpoint = cursors.capture(engineScope())
            assertNotNull(checkpoint)

            cursors.commit(checkpoint, SyncCursor("17"))

            assertEquals(17L, db.syncStateDao().get(OWNER, PROFILE)?.lastLsn)
        }

    @Test
    fun `a stale lease leaves the cursor where it was`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val checkpoint = cursors.capture(engineScope())
            assertNotNull(checkpoint)
            cursors.commit(checkpoint, SyncCursor("17"))
            db.syncStateDao().rotateOwnerIncarnation(OWNER)

            cursors.commit(checkpoint, SyncCursor("99"))

            assertEquals(17L, db.syncStateDao().get(OWNER, PROFILE)?.lastLsn)
        }

    @Test
    fun `a deleted profile has no cursor to capture and no cursor to move`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val checkpoint = cursors.capture(engineScope())
            assertNotNull(checkpoint)
            db.profileDao().deleteById(PROFILE)

            assertNull(cursors.capture(engineScope()))
            cursors.commit(checkpoint, SyncCursor("17"))

            assertNull(db.syncStateDao().get(OWNER, PROFILE))
        }

    @Test
    fun `a refused commit leaves the pull to replay from the same position`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val checkpoint = cursors.capture(engineScope())
            assertNotNull(checkpoint)
            cursors.commit(checkpoint, SyncCursor("17"))
            db.syncStateDao().rotateOwnerIncarnation(OWNER)

            cursors.commit(checkpoint, SyncCursor("99"))

            // The position the next pull starts from is the one the last safe commit
            // reached, so the events after it are applied again rather than skipped.
            assertEquals(17L, db.syncStateDao().get(OWNER, PROFILE)?.lastLsn)
        }

    @Test
    fun `a checkpoint of another profile cannot move that cursor`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            db.profileDao().upsert(profileRow(OTHER_PROFILE))
            val lease = leases.mint(engineScope())
            assertNotNull(lease)
            // The checkpoint names the other profile and carries the lease of this one:
            // the lease says nothing about that profile, so the cursor is not its to move.
            val checkpoint =
                CursorCheckpoint(
                    scope = engineScope(profileId = OTHER_PROFILE),
                    cursor = null,
                    lease = lease,
                )

            cursors.commit(checkpoint, SyncCursor("17"))

            assertNull(db.syncStateDao().get(OWNER, OTHER_PROFILE))
        }

    @Test
    fun `a commit moves the cursor of the account scope`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val checkpoint = cursors.capture(accountScope())
            assertNotNull(checkpoint)

            cursors.commit(checkpoint, SyncCursor("17"))

            assertEquals(17L, db.syncStateDao().get(OWNER, "")?.lastLsn)
        }
}
