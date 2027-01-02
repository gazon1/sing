package com.singularity.todo.feature.proposals.data

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.proposals.domain.logic.ProposalBuilder
import com.singularity.todo.feature.proposals.domain.model.ProposalItemKind
import com.singularity.todo.feature.proposals.domain.model.ProposalSource
import com.singularity.todo.feature.proposals.domain.model.ProposedTask
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeUnitOfWork
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The write of a proposal, and what it answers when the same proposal is written again.
 *
 * ## What is under test
 *
 * The proposal write is the one write of the app that a caller may replay: a run that
 * failed after the write may write the same proposal again, and a store that failed to
 * answer may be asked again. The repository's answer is that the same proposal written
 * twice holds one set of changes: a change that is already there -- the proposal and the
 * fingerprint of the change -- is skipped rather than written a second time.
 *
 * This is the guarantee the replay of a write rests on, and it is the repository's: the
 * workflow keeps no memory of what it wrote, and the memory of the store is what makes a
 * repeated write harmless.
 *
 * ## Two writers at the same time
 *
 * The check that skips a change that is already there is a read followed by a write, so
 * two writers may both pass it. What holds the data then is the table itself: the unique
 * index on `(proposal_id, fingerprint)` refuses the second row. The loser is told, and the
 * store holds one row per change. The double of the store refuses a clashing row the same
 * way, so the test sees what the database does.
 *
 * ## What this does not prove
 *
 * That two *runs* of an operation write one proposal. They do not: each run names its own
 * proposal, and two runs are two proposals the user decides about. What is claimed here is
 * about the same proposal written twice, and about nothing else.
 */
@Tag("fast")
class ProposalRepositorySaveTest {
    private val clock = FakeClock()

    private val userId = UserId("test-user")

    private val proposals = RecordingProposalDao()

    private val items = RecordingItemDao()

    private val repository =
        ProposalRepositoryImpl(
            dao = proposals,
            items = items,
            clock = clock,
            currentUser = FakeProfileAwareCurrentUser(),
            unitOfWork = FakeUnitOfWork(),
        )

    @Test
    fun `the proposal is written with its changes`() =
        runTest {
            val result = repository.save(proposal)

            assertTrue(result.isSuccess, "the write landed: ${result.exceptionOrNull()?.message}")
            assertEquals(1, proposals.rows.size, "the proposal is in the store")
            assertEquals(2, items.rows.size, "one row per change")
        }

    @Test
    fun `the same proposal written twice does not duplicate its changes`() =
        runTest {
            repository.save(proposal)
            val result = repository.save(proposal)

            assertTrue(result.isSuccess, "the second write landed: ${result.exceptionOrNull()?.message}")
            assertEquals(2, items.rows.size, "the changes are not written a second time")
            assertEquals(2, items.writes, "the store was asked to write each change once")
        }

    @Test
    fun `the same proposal written twice at the same time does not duplicate its changes`() =
        runTest {
            val results =
                coroutineScope {
                    val first = async { repository.save(proposal) }
                    val second = async { repository.save(proposal) }
                    listOf(first.await(), second.await())
                }

            // The two writers race: one of them sees the changes of the other and writes
            // nothing, or both pass the check and the unique index of the table refuses the
            // second one. Either way the store holds one row per change -- the loser is
            // told, the data is not duplicated.
            assertTrue(results.any { it.isSuccess }, "a write landed: ${results.map { it.exceptionOrNull()?.message }}")
            assertEquals(1, proposals.rows.size, "the proposal is one row")
            assertEquals(2, items.rows.size, "the changes are written once, whoever asked")
        }

    /** A proposal of two changes, built by the domain's own builder. */
    private val proposal =
        ProposalBuilder
            .multiForTarget(
                items =
                    listOf("Buy milk", "Buy bread").map { title ->
                        ProposalBuilder.item(
                            kind =
                                ProposalItemKind.CreateTask(
                                    ProposedTask(
                                        title = title,
                                        description = null,
                                        projectId = null,
                                        parentTaskId = null,
                                        tagIds = emptyList(),
                                    ),
                                ),
                            targetId = title,
                        )
                    },
                targetId = "task-1",
                userId = userId,
                source = ProposalSource.Agent,
                clock = clock,
            ).first

    /** The proposals of the store, as the rows it holds them. */
    private class RecordingProposalDao : ProposalDao {
        val rows = mutableMapOf<String, AiProposalEntity>()

        override suspend fun upsertProposal(entity: AiProposalEntity) {
            rows[entity.id] = entity
        }

        override suspend fun getProposal(id: String): AiProposalEntity? = rows[id]

        override fun watchProposal(id: String): Flow<AiProposalEntity?> = flowOf(rows[id])

        override fun watchProposalsForTarget(
            targetId: String,
            targetKind: String,
            userId: String,
        ): Flow<List<AiProposalEntity>> = flowOf(emptyList())

        override fun watchWaitingProposals(userId: String): Flow<List<AiProposalEntity>> = flowOf(emptyList())

        override suspend fun updateProposalStatus(
            id: String,
            status: String,
            updatedAt: Long,
            userId: String,
        ): Int = 0

        override suspend fun deleteAllForUser(userId: String): Int = 0
    }

    /** The changes of the store, as the rows it holds them. */
    private class RecordingItemDao : ProposalItemDao {
        val rows = mutableMapOf<String, ProposalItemEntity>()

        /** How many times the store was asked to write a change. */
        var writes: Int = 0

        override suspend fun upsertItem(entity: ProposalItemEntity) {
            writes++
            // The table declares the unique index on (proposal_id, fingerprint), and the
            // store refuses a row that clashes with it. The double refuses it the same
            // way, so a test about a repeated write sees what the database would do.
            val clash =
                rows.values.any {
                    it.proposalId == entity.proposalId &&
                        it.fingerprint == entity.fingerprint &&
                        it.id != entity.id
                }
            if (clash) {
                error(
                    "UNIQUE constraint failed: ai_proposal_item.proposal_id, ai_proposal_item.fingerprint",
                )
            }
            rows[entity.id] = entity
        }

        override suspend fun getItem(id: String): ProposalItemEntity? = rows[id]

        override fun watchItemsForProposal(proposalId: String): Flow<List<ProposalItemEntity>> = flowOf(emptyList())

        override suspend fun getItemsForProposal(proposalId: String): List<ProposalItemEntity> =
            rows.values.filter { it.proposalId == proposalId }

        override suspend fun countItemsWithFingerprint(
            proposalId: String,
            fingerprint: String,
        ): Int = rows.values.count { it.proposalId == proposalId && it.fingerprint == fingerprint }

        override suspend fun claimItem(
            userId: String,
            id: String,
            status: String,
            expectedStatus: String,
            decidedAt: Long,
            actor: String,
            reason: String?,
        ): Int = 0

        override suspend fun retractPendingItems(
            proposalId: String,
            userId: String,
        ): Int = 0

        override suspend fun releaseClaim(
            userId: String,
            id: String,
            actor: String,
        ): Int = 0

        override suspend fun updatePendingItem(
            userId: String,
            id: String,
            kindJson: String,
            humanSummary: String,
            fingerprint: String,
        ): Int = 0

        override suspend fun rejectedFingerprints(
            userId: String,
            limit: Int,
        ): List<String> = emptyList()

        override suspend fun deleteAllForUser(userId: String): Int = 0
    }
}
