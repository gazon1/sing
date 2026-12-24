package com.singularity.todo.core.sync

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.test.fakes.FakeAppDatabase
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The profile-liveness guard, as each implementation of the sync DAOs answers it.
 *
 * ## What this suite is for
 *
 * A profile can be deleted while a pull is running. The delete removes the profile's
 * row, and the pull's writes — the shelf, the shadow — have to notice: a row under a
 * profile that is not there is a row nobody reads, and a shelf row that says the
 * event is on record when the profile's erase has just taken the record away would
 * let the cursor move past an event that is on record nowhere.
 *
 * The guard lives in the SQL, so the real database is the reference. But the fakes
 * stand in for that SQL in most of the sync tests, and a fake that shelved the row
 * anyway would let those tests pass against a guard the database does not have — the
 * test would say "the event is shelved" while production would say "the profile is
 * gone". So the three implementations answer the same question here, and the
 * contract is that they answer it the same way.
 *
 * The transactional half of the guarantee — that the check and the write are one
 * statement, so the delete cannot slip between them — is in
 * `SyncProfileLivenessGuardTest`, against Room itself.
 */
@Tag("slow")
@Tag("slow:data")
abstract class SyncProfileLivenessGuardContractTest {
    /** The shelf under test. */
    protected abstract val deadLetterDao: SyncDeadLetterDao

    /** The shadow under test. */
    protected abstract val shadowDao: SyncShadowDao

    /** Deletes the profile, the way a profile delete does. */
    protected abstract suspend fun deleteProfile(profileId: String)

    /**
     * The shelf refuses a row for a profile that is gone.
     *
     * The write is refused instead of shelved, and nothing is left behind: the pull
     * is told the event is not on the shelf, and the cursor stays before it.
     */
    @Test
    fun `the shelf refuses a row for a profile that is gone`() =
        runTest {
            deleteProfile(PROFILE)

            val shelved =
                deadLetterDao.shelveInboundAndTrim(
                    inboundRow(OWNER, "entity-1"),
                    keep = 200,
                )

            assertFalse(shelved, "the row is not shelved under a profile that does not exist")
            assertTrue(
                deadLetterDao.getAll().none { it.entityId == "entity-1" },
                "and nothing is left behind",
            )
        }

    /**
     * The shadow refuses a row for a profile that is gone.
     *
     * The shadow is what the next push diffs against, so a shadow written under a
     * deleted profile is a diff from a base that is not there.
     */
    @Test
    fun `the shadow refuses a row for a profile that is gone`() =
        runTest {
            deleteProfile(PROFILE)

            val written =
                shadowDao.confirmPulledEntity(
                    ownerId = OWNER,
                    profileId = PROFILE,
                    entityType = ENTITY_TYPE,
                    entityId = "entity-1",
                    json = "{}",
                )

            assertFalse(written, "the shadow is not written under a profile that does not exist")
            assertNull(
                shadowDao.get(OWNER, PROFILE, ENTITY_TYPE, "entity-1"),
                "and nothing is left behind",
            )
        }

    /** An inbound row: a remote change this device could not read. */
    private fun inboundRow(
        ownerId: String,
        entityId: String,
    ) = SyncDeadLetterEntity(
        patchId =
            SyncDeadLetterEntity.corruptEventId(
                ownerId = ownerId,
                profileId = PROFILE,
                lsn = 42L,
                entityType = ENTITY_TYPE,
                entityId = entityId,
            ),
        ownerId = ownerId,
        profileId = PROFILE,
        entityId = entityId,
        entityType = ENTITY_TYPE,
        payload = """{"broken":true}""",
        createdAt = 1L,
        failedAt = 2L,
        attempts = 1,
    )

    protected companion object {
        const val OWNER = "owner-a"
        const val PROFILE = "profile-1"
        const val ENTITY_TYPE = "task"
    }
}

/**
 * The guard as Room implements it.
 *
 * The reference: the other two are measured against this one.
 */
@Tag("slow")
class RoomSyncProfileLivenessGuardContractTest : SyncProfileLivenessGuardContractTest() {
    @field:AutoClose
    private val fixture = DatabaseTestFixture.onDisk()

    private val db: AppDatabase by lazy { fixture.database("profile-liveness-guards") }

    override val deadLetterDao: SyncDeadLetterDao get() = db.syncDeadLetterDao()

    override val shadowDao: SyncShadowDao get() = db.syncShadowDao()

    override suspend fun deleteProfile(profileId: String) {
        db.profileDao().deleteById(profileId)
    }
}

/** The guard as the shared fakes implement it. */
@Tag("fast")
class SharedFakeSyncProfileLivenessGuardContractTest : SyncProfileLivenessGuardContractTest() {
    private val database = FakeAppDatabase()

    override val deadLetterDao: SyncDeadLetterDao get() = database.syncDeadLetterDao()

    override val shadowDao: SyncShadowDao get() = database.syncShadowDao()

    override suspend fun deleteProfile(profileId: String) {
        database.profileDao().deleteById(profileId)
    }
}

/**
 * The guard as the sync-engine test fakes implement it.
 *
 * The second copy of the same two DAOs, living next to the engine tests. It is the
 * copy most sync tests use, so it is the one whose drift would be felt first.
 */
@Tag("fast")
class JvmFakeSyncProfileLivenessGuardContractTest : SyncProfileLivenessGuardContractTest() {
    private val deadLetter = FakeSyncDeadLetterDao()
    private val shadow = FakeSyncShadowDao()

    override val deadLetterDao: SyncDeadLetterDao get() = deadLetter

    override val shadowDao: SyncShadowDao get() = shadow

    override suspend fun deleteProfile(profileId: String) {
        // The two fakes stand in for two tables of one database, and a profile's
        // deletion is a fact about the database: both of them have to hear it.
        deadLetter.goneProfiles += profileId
        shadow.goneProfiles += profileId
    }
}
