package com.singularity.todo.core.draft

import com.singularity.todo.core.auth.CurrentUser
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.test.fakes.FakeAuthRepository
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeProfileRepository
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.serializer
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

@Serializable
private data class Draft(val text: String)

@Tag("fast")
class UserScopedDraftStoreTest {
    @Test
    fun prefixIsolatesUsers() =
        runTest {
            val auth = FakeAuthRepository()
            val user = FakeProfileAwareCurrentUser(authRepository = auth)
            val delegate = FakeDraftStore()
            val store = UserScopedDraftStore(user, delegate)
            store.save("k", Draft("hello"), serializer())
            assertEquals("hello", store.load("k", serializer<Draft>())?.text)
            auth.setUserId(UserId.generate())
            // allow collectors to update
            kotlinx.coroutines.yield()
            assertNull(store.load("k", serializer<Draft>()))
        }

    @Test
    fun loadReturnsSaved() =
        runTest {
            val user = FakeProfileAwareCurrentUser()
            val delegate = FakeDraftStore()
            val store = UserScopedDraftStore(user, delegate)
            store.save("k", Draft("hello"), serializer())
            assertEquals("hello", store.load("k", serializer<Draft>())?.text)
        }

    /**
     * A draft written under one profile is not readable under another.
     *
     * The profile is part of the scoped identity — `"work/user_1"` against
     * `"user_1"` — so a draft written in one profile belongs to that profile. The
     * store is what enforces it, and only the real [ProfileAwareCurrentUser] can
     * show it: the test fake overrides `scopedUserId` with a user-only flow, so a
     * profile switch never reaches it.
     */
    @Test
    fun `a draft written under one profile is not readable under another`() =
        // Unconfined, because the scoped identity is settled by a collector that
        // lives in a background scope: `advanceUntilIdle` does not run that work,
        // so under the default dispatcher the identity would still be the one from
        // before the switch when the assertion runs, and the test would prove
        // nothing. Unconfined makes the collector's write land as it happens.
        runTest(UnconfinedTestDispatcher()) {
            val profiles = FakeProfileRepository()
            val currentUser =
                ProfileAwareCurrentUser(
                    CurrentUser(FakeAuthRepository(), backgroundScope),
                    profiles,
                    backgroundScope,
                )
            val store = UserScopedDraftStore(currentUser, FakeDraftStore())

            // The identity is settled before the draft is written: the scoped id is
            // computed from the session and the active profile, and a draft written
            // under one identity and read under another would prove nothing.
            val beforeSwitch = currentUser.scopedUserId.value
            store.save("k", Draft("mine"), serializer())
            assertEquals("mine", store.load("k", serializer<Draft>())?.text)

            profiles.setActiveProfile(ProfileId("work"))

            assertNotEquals(
                beforeSwitch,
                currentUser.scopedUserId.value,
                "the profile switch must move the scoped identity — otherwise the " +
                    "assertion below would be about the same identity twice",
            )

            assertNull(
                store.load("k", serializer<Draft>()),
                "the draft of one profile must not be restored in another — the scoped " +
                    "identity is what keeps the two apart",
            )
        }
}
