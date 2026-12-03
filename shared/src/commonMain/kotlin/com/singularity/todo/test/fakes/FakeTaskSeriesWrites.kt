package com.singularity.todo.test.fakes

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.tasks.data.normalizedDescription
import com.singularity.todo.feature.tasks.domain.logic.TaskSeriesInvariants
import com.singularity.todo.feature.tasks.domain.logic.TaskSeriesShape
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskSeriesId
import com.singularity.todo.feature.tasks.domain.model.TaskSharedField

/**
 * The series decisions the fake task repository makes inside its write.
 *
 * The production repository reads the members of a series, writes them and
 * repairs the members that disagree with the row it wrote — all inside the one
 * transaction. A fake that skipped any of that would answer "do the members of
 * this series agree?" differently from the real thing, and a test asserting
 * that they agree would prove nothing.
 *
 * It lives in its own class because [FakeTaskRepository] has grown past the
 * size a class may hold, and because these decisions are about a series, not
 * about the repository as a whole.
 */
internal class FakeTaskSeriesWrites(
    private val store: InMemoryStore<Task>,
    private val currentUserId: suspend () -> UserId,
) {
    /**
     * The members of a series as the store holds them.
     *
     * A plain read, not a flow: this one can be made inside a write, and the
     * production repository reads the members of a series the same way.
     */
    suspend fun members(seriesId: TaskSeriesId): List<Task> {
        val uid = currentUserId()
        return store
            .values()
            .filter { it.userId == uid && it.seriesId == seriesId }
            .sortedBy { it.dueDate }
    }

    /**
     * Writes a batch of members as one series write.
     *
     * The batch is aligned to one series id, every member is checked against
     * the rule it carries, and the members that disagree with the row that was
     * written take its shared fields.
     *
     * @param workSource the row whose shared fields the batch must carry — the
     *   same parameter the production writer takes, and for the same reason: a
     *   merge chose its source from the destination series alone, so re-deriving
     *   it from the merged batch would let a joined row become the work. A fake
     *   without the parameter would answer a merge differently from production.
     */
    suspend fun writeBatch(
        tasks: List<Task>,
        workSource: Task? = null,
    ): List<Task> {
        val uid = currentUserId()
        require(TaskSeriesShape.isOneSeriesOrStandalone(tasks)) {
            "A series write carries more than one series id: ${tasks.map { it.seriesId }}"
        }
        val aligned =
            if (workSource != null) {
                // A source is only meaningful for a real series, and it has to be a
                // row of the batch: `isOneSeries` answers true for a batch that
                // carries no series id at all, so it alone would let a caller align
                // unrelated standalone tasks to one of them.
                val seriesId =
                    TaskSeriesShape.seriesIdOf(tasks)
                        ?: throw IllegalArgumentException("A work source was given for a batch that is not a series")
                // Membership is established against the store, not against the
                // `seriesId` a caller put on the object: a caller can copy any row and
                // give it this series' id, and the fake must refuse what production
                // refuses. Two answers are accepted, as production accepts them: a row
                // the store already holds in this series — an occurrence-only edit
                // answers with one row and is aligned to a member it did not name — and
                // a row of the batch itself.
                require(
                    holdsInSeries(seriesId, workSource) ||
                        tasks.any { it.id == workSource.id },
                ) {
                    "The work source ${workSource.id} is not a row of series $seriesId"
                }
                TaskSeriesInvariants.alignedTo(tasks, workSource)
            } else {
                TaskSeriesShape.alignedIfOneSeries(tasks)
            }
        val written =
            aligned.map { item ->
                store[item.id.value]?.takeIf { it.userId == uid }
                    ?: throw IllegalArgumentException("Task not found or not owned: ${item.id.value}")
                // The row that is written has to belong to this user as well. The
                // check above is about the row in the store; this one is about the
                // row the batch hands over — and production refuses that one too
                // (`assertCanWrite` looks at the row being written, not at the row
                // that is stored). A batch that hands over a row owned by somebody
                // else would pass here and fail there.
                requireOwnedByCurrentUser(item, uid)
                TaskSeriesShape.requireRuleLivesInSeries(item)
                // The row is stamped with the current user, the way production
                // stamps it: an anonymous row that is written becomes the current
                // user's row. The description pair is made consistent as well —
                // `writeSeriesBatch` answers `toUpdate.normalizedDescription()`,
                // and a writer that only knows the plain text leaves a stale HTML
                // behind, so a caller reading the answer would get a pair the
                // database does not hold.
                val stamped = item.copy(userId = uid).normalizedDescription()
                store.upsert(stamped)
                stamped
            }
        // The repair and the answer read the *stamped* rows, as production does:
        // `writeSeriesBatch` returns the rows it wrote, not the rows it was handed.
        written.firstOrNull()?.let { realign(it) }
        return written
    }

    /** Whether the store holds [member] in [seriesId] — the fake's membership check. */
    private suspend fun holdsInSeries(
        seriesId: TaskSeriesId,
        member: Task,
    ): Boolean {
        val uid = currentUserId()
        return store
            .values()
            .any { it.userId == uid && it.seriesId == seriesId && it.id == member.id }
    }

    /**
     * The repair around a series write: the members that disagree with the row
     * that was written take its shared fields.
     *
     * Production does this in the repository, so a fake that skipped it would
     * answer "do the members of this series agree?" differently from the real
     * thing — and a test asserting that they agree would prove nothing.
     */
    suspend fun realign(
        source: Task,
        tagsClaimed: Boolean = true,
    ) {
        val seriesId = source.seriesId ?: return
        val uid = currentUserId()
        val members =
            store
                .values()
                .filter { it.userId == uid && it.seriesId == seriesId && it.id != source.id }
        if (members.isEmpty()) return
        val fields: Collection<TaskSharedField> =
            if (tagsClaimed) {
                TaskSharedField.entries
            } else {
                TaskSharedField.entries - TaskSharedField.Tags
            }
        TaskSeriesInvariants.membersToRealign(members, source, fields).forEach { store.upsert(it) }
    }
}
