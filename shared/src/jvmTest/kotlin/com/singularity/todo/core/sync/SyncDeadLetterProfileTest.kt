package com.singularity.todo.core.sync

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The shelf's missing profile, as the real database holds it.
 *
 * The outbox row names the profile it was queued under and the shadow's key is
 * `(owner, profile)`, so the shelved patch was the one row of the three sync tables
 * that could not say where it came from — and putting it back on the outbox had to
 * *choose* a profile rather than know one. #2138.
 *
 * A real database, because the property is the row's content: a fake that carried the
 * profile because it was told to would pass while the column itself went unwritten.
 */
@Tag("slow")
@Tag("slow:data")
class SyncDeadLetterProfileTest {
    @field:AutoClose
    private val fixture = DatabaseTestFixture.inMemory()

    private val db: AppDatabase by lazy { fixture.database("dead-letter-profile") }

    /**
     * A shelved patch can be put back on the outbox for the profile it belonged to.
     *
     * The restore reads the profile off the shelf row, so there is no choice to make
     * and nothing to get wrong: the patch goes back to the profile it was queued under,
     * and that profile's own push takes it.
     */
    @Test
    fun `a shelved patch goes back on the outbox for the profile it belonged to`() =
        runTest {
            val shelf = db.syncDeadLetterDao()
            val outbox = db.syncOutboxDao()

            shelf.insert(shelvedRow(OWNER, PROFILE))

            val row = assertNotNull(shelf.getAll().firstOrNull())
            assertEquals(PROFILE, row.profileId, "the shelf says which profile the patch came from")

            // The restore: the shelf gives up the row, the outbox takes it back.
            assertEquals(1, shelf.deleteOutbound(row.patchId, row.ownerId), "the shelf gives the patch up")
            outbox.insert(
                SyncOutboxEntity(
                    patchId = row.patchId,
                    ownerId = row.ownerId,
                    profileId = row.profileId,
                    entityId = row.entityId,
                    entityType = row.entityType,
                    payload = row.payload,
                    createdAt = row.createdAt,
                ),
            )

            val pending = outbox.getPending(now = NOW, ownerId = OWNER, profileId = PROFILE)
            assertEquals(
                listOf(row.patchId),
                pending.map { it.patchId },
                "the restored patch is sendable by the profile it belonged to",
            )
        }

    /** A shelved patch, as the shelf holds it. */
    private fun shelvedRow(
        ownerId: String,
        profileId: String,
    ) = SyncDeadLetterEntity(
        patchId = "patch-1",
        ownerId = ownerId,
        profileId = profileId,
        entityId = "entity-1",
        entityType = "task",
        payload = "{\"patch\":true}",
        createdAt = 1L,
        failedAt = 2L,
        attempts = 10,
        lastError = "the server refused it",
    )

    private companion object {
        const val OWNER = "owner-a"
        const val PROFILE = "profile-1"

        /** A moment late enough that no patch is held back by its backoff. */
        const val NOW = 1_000L
    }
}
