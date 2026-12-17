package com.singularity.todo.feature.profile

import com.singularity.todo.core.auth.AuthRepository
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.sync.AccountLifecycleSync
import com.singularity.todo.feature.profile.domain.port.ProfileRepository
import com.singularity.todo.test.helpers.TwoInstanceHarness
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * Two devices of one account, and a profile deleted on the first one.
 *
 * The single-instance tests can prove that a tombstone is applied to the profile it names
 * and to nothing else. They cannot prove the thing the protocol exists for: that the
 * deletion reaches a device that is *working in another profile*. That needs two
 * databases, one server and two accounts-of-one-session — which is what
 * [TwoInstanceHarness] builds.
 *
 * @see com.singularity.todo.test.helpers.TwoInstanceHarness
 */
@Tag("slow")
@Tag("slow:data")
class ProfileLifecycleTwoInstanceTest {
    /**
     * A deletes profile P. B is working in Q. B receives the tombstone, deletes only P,
     * and stays in Q.
     */
    @Test
    fun `a profile deleted on one device is deleted on the other, which keeps its own profile`() =
        runTest {
            TwoInstanceHarness.start().use { harness ->
                signIn(harness)
                val repoA = harness.instanceA.koin.get<ProfileRepository>()
                val repoB = harness.instanceB.koin.get<ProfileRepository>()
                repoA.ensureDefaults()
                repoB.ensureDefaults()

                // The same profile on both devices: P exists on A and on B, and B is
                // working in Q — its own default.
                val p = ProfileId.fromString("profile-two-instance-p")
                val now = Clock.System.now()
                val profileP =
                    Profile(
                        id = p,
                        name = "Work",
                        emoji = "💼",
                        colorIdx = 1,
                        isDefault = false,
                        createdAt = now,
                        updatedAt = now,
                    )
                assertTrue(repoA.create(profileP).isSuccess)
                assertTrue(repoB.create(profileP).isSuccess)
                assertEquals(ProfileId.default, repoB.activeProfileId.value, "B must start in Q")

                // A deletes P. The intent is durable: it is in A's account-scoped
                // journal before anything reaches the server.
                assertTrue(repoA.delete(p).isSuccess)
                assertNull(repoA.get(p), "A must have removed P locally")

                // A delivers the deletion and reads the account feed back.
                val delivered =
                    harness.instanceA.koin
                        .get<AccountLifecycleSync>()
                        .syncOnce()
                assertTrue(delivered.isSuccess, "A's lifecycle cycle failed: ${delivered.exceptionOrNull()}")

                // B runs its own cycle. It is working in another profile, and the
                // deletion still reaches it.
                val received =
                    harness.instanceB.koin
                        .get<AccountLifecycleSync>()
                        .syncOnce()
                assertTrue(received.isSuccess, "B's lifecycle cycle failed: ${received.exceptionOrNull()}")

                assertNull(repoB.get(p), "B must have removed P after the tombstone")
                assertNotNull(repoB.get(ProfileId.default), "B must still have its own profile")
                assertEquals(
                    ProfileId.default,
                    repoB.activeProfileId.value,
                    "a deletion of another profile must not move B out of Q",
                )

                val tombstone =
                    harness.instanceB.database
                        .profileTombstoneDao()
                        .get(ownerId(harness), p.value)
                assertNotNull(tombstone, "B must remember that P is gone")
            }
        }

    /** Both instances act as the same account: the lifecycle feed is account-wide. */
    private suspend fun signIn(harness: TwoInstanceHarness) {
        listOf(harness.instanceA, harness.instanceB).forEach { instance ->
            instance.koin.get<AuthRepository>().signIn("owner@example.com", "password")
        }
    }

    /** The account both instances are signed in as. */
    private fun ownerId(harness: TwoInstanceHarness): String =
        harness.instanceB.koin
            .get<AuthRepository>()
            .currentSession
            .value
            .let { it as Session.SignedIn }
            .userId
            .value
}
