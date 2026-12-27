package com.singularity.todo.core.sync.engine

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import io.github.gazon1.syncengine.contract.SyncScopeLease
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The liveness of a lease, against the database that holds the incarnation rows.
 *
 * The session source asks one question - "is this lease still the live lease of its
 * scope" - and the answer has to come from the rows the database already keeps. The
 * rows are what an account switch, a recreated profile and a deleted profile each
 * change, so they are what the proof is made of here.
 */
@Tag("slow")
@Tag("slow:data")
class RoomLeaseLivenessTest {
    private lateinit var fixture: DatabaseTestFixture
    private lateinit var db: AppDatabase
    private lateinit var issuer: SyncScopeLeaseIssuer
    private lateinit var liveness: RoomLeaseLiveness

    @BeforeTest
    fun setUp() {
        fixture = DatabaseTestFixture.inMemory()
        db = fixture.database()
        issuer = SyncScopeLeaseIssuer(db.syncStateDao())
        liveness = RoomLeaseLiveness(issuer)
    }

    @AfterTest
    fun tearDown() {
        fixture.close()
    }

    @Test
    fun `the lease of a live scope speaks for that scope`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val lease = issuer.mint(engineScope())
            assertNotNull(lease)

            val scope = liveness.liveScopeOf(lease)

            assertEquals(engineScope(), scope)
        }

    @Test
    fun `a lease of a switched account is not live`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val lease = issuer.mint(engineScope())
            assertNotNull(lease)
            // The switch: the account's incarnation moves on, so the lease minted
            // before it does not hold any more.
            db.syncStateDao().rotateOwnerIncarnation(OWNER)

            assertNull(liveness.liveScopeOf(lease))
        }

    @Test
    fun `a lease of a deleted profile is not live`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val lease = issuer.mint(engineScope())
            assertNotNull(lease)
            db.profileDao().deleteById(PROFILE)

            assertNull(liveness.liveScopeOf(lease))
        }

    @Test
    fun `a lease of another adapter speaks for no scope at all`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))

            assertNull(liveness.liveScopeOf(ForeignLease()))
        }

    @Test
    fun `a lease of another scope does not speak for this one`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            db.profileDao().upsert(profileRow(OTHER_PROFILE))
            val lease = issuer.mint(engineScope(profileId = OTHER_PROFILE))
            assertNotNull(lease)

            // The lease is live, but for the other profile: the liveness answers for
            // the scope the lease was minted for, and for nothing else.
            assertEquals(engineScope(profileId = OTHER_PROFILE), liveness.liveScopeOf(lease))
        }

    /** A lease that this adapter did not mint. */
    private class ForeignLease : SyncScopeLease
}
