package com.singularity.todo.feature.flows.sync

import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.feature.profile.domain.port.ProfileDeleteOutcome
import com.singularity.todo.test.helpers.TwoInstanceHarness
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The carrier of the profile's deletion: it travels, and the other device lets it.
 *
 * ## The defect this is for
 *
 * The profile record did not travel at all: the server kept a profile table
 * beside the document tables and a device learned of a profile through a channel
 * that only ever **added**. A profile deleted on one device was therefore
 * created again by the next pull of the other — the deletion had nowhere to
 * live, and the fake profile table of the harness papered over it.
 *
 * The profile is a document now, and the deletion is that document's own
 * `deletedAt`. So the carrier is the ordinary one: the tombstone is queued in
 * the account scope, the server merges it into the row, and the feed carries it
 * to every device of the account.
 *
 * ## What the test says
 *
 * Two whole instances, one server, one account:
 *
 * - the profile reaches the other device — it is a document now, and a document
 *   arrives in the feed;
 * - the deletion reaches the other device too, and the other device **lets it
 *   go**: the profile is not there afterwards.
 *
 * The second half is the half that was broken. A tombstone that arrives and is
 * ignored leaves the profile alive on the other device, and the device that
 * deleted it will see it come back on its next pull.
 *
 * See ADR `2026-12-16-the-profile-deletion-travels-as-a-document-at-account-scope`.
 */
@Tag("slow")
class SyncProfileDeletionTravelsTest {
    @Test
    @DisplayName("A profile deleted on one device is gone on the other")
    fun a_profile_deleted_on_one_device_is_gone_on_the_other() =
        runTest {
            TwoInstanceHarness.start().use { harness ->
                val deviceA = harness.instanceA
                val deviceB = harness.instanceB

                // ── A creates a profile and the account learns of it ─────
                val work = deviceA.createProfile("Work")
                deviceA.pull()
                deviceB.pull()

                assertNotNull(
                    deviceB.profiles.get(work.id),
                    "the other device learns of the profile: it is a document now, and a " +
                        "document arrives in the feed",
                )

                // ── A deletes it ─────────────────────────────────────────
                val outcome = deviceA.profiles.deleteWithUnsentChanges(work.id, 0).getOrThrow()
                assertTrue(
                    outcome is ProfileDeleteOutcome.Deleted,
                    "the profile is deleted: $outcome",
                )

                // ── and the deletion travels ──────────────────────────────
                deviceA.pull()
                deviceB.pull()

                assertNull(
                    deviceB.profiles.get(work.id),
                    "the other device let the deletion go: the profile is not there any more",
                )
            }
        }

    /** The default profile is a per-device sentinel, and it is never deleted. */
    @Test
    @DisplayName("The default profile does not travel")
    fun the_default_profile_does_not_travel() =
        runTest {
            TwoInstanceHarness.start().use { harness ->
                val deviceA = harness.instanceA
                val deviceB = harness.instanceB

                deviceA.pull()
                deviceB.pull()

                assertNotNull(
                    deviceB.profiles.get(ProfileId.default),
                    "the other device has a default profile of its own",
                )
            }
        }
}
