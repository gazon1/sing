package com.singularity.todo.feature.tasks.domain.usecase

import com.singularity.todo.feature.tasks.domain.logic.TaskSeriesInvariants
import com.singularity.todo.feature.tasks.domain.logic.TaskSeriesKinds
import com.singularity.todo.feature.tasks.domain.logic.TaskSeriesShape
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskSeriesId
import com.singularity.todo.feature.tasks.domain.port.TaskRepository

/**
 * Makes two series one series.
 *
 * ## Why this exists
 *
 * Two series that are the same work happen all the time: the work was written
 * down twice, or it was written down as two things before it was noticed. The
 * person who notices it is looking at one of the rows, and the only thing they
 * can do about it today is to edit both series by hand.
 *
 * So the two become one. The series the person is looking at keeps its
 * identity — its id and the fields that describe the work — and the rows of
 * the other series join it, taking the shared fields of the one they joined.
 * The dates stay what they were: the point of a series is that one work has
 * several dates, and merging two of them gives the work more dates, not fewer.
 *
 * ## Which story wins
 *
 * The series of the row the person is on. They are looking at it, so it is the
 * one they recognise, and a merge that silently renamed the work under them
 * would be the opposite of helpful. The rows that join take its shared fields
 * — that is what makes the merged series say one thing about the work.
 *
 * Which *row* of that series says what the work is is not the caller's choice,
 * but it is this use case's: the members of the destination may already disagree
 * about it, and [TaskSeriesShape.sourceOf] resolves them to one row. That row is
 * chosen from the destination *before* the merge and handed to the write
 * (`writeSeriesBatch(tasks, workSource)`) rather than re-discovered from the
 * merged batch — a joined occurrence can carry the latest `updatedAt`, and that
 * is occurrence metadata, not the work. So the answer is built from the same row
 * the write is told to use, and the merged series says what the destination's own
 * source row said.
 */
class MergeTaskSeriesUseCase(private val repo: TaskRepository) {
    /**
     * Merges the series [otherSeriesId] into [seriesId].
     *
     * Both series are read and written in one transaction: the join is made on
     * the series as they stand at the moment of the write, and a refusal takes
     * the whole write with it.
     *
     * @return every member of the merged series, or a failure. Merging a series
     *   with itself is a mistake in the caller: the result would be the same
     *   series, written twice.
     */
    suspend operator fun invoke(
        seriesId: TaskSeriesId,
        otherSeriesId: TaskSeriesId,
    ): Result<List<Task>> =
        repo.mergeSeries(seriesId, otherSeriesId) { members, others ->
            refuseSelfMerge(seriesId, otherSeriesId)
            refuseEmptySeries(seriesId, otherSeriesId, members, others)

            // A series has one kind, and a join must not mix them. Joining a recurring
            // series with a series of picked dates would leave the result holding a
            // rule and hand-picked dates; joining two recurring series with different
            // rules would leave the members disagreeing about the work (FR-050).
            TaskSeriesKinds.joinRefusal(members, others)?.let { throw IllegalArgumentException(it) }

            // One source row says what the work is, and it is the row the write path
            // would choose as well (`TaskSeriesShape.sourceOf`) — a destination whose
            // members already disagree about the work is resolved to that row rather
            // than written back as it stands, because a series that says two things
            // about the work has no subject for "the work of this series".
            //
            // The rows that join take the shared fields of that source; every row keeps
            // everything that belongs to the occurrence it is.
            val source = TaskSeriesShape.sourceOf(members) ?: members.first()
            TaskSeriesInvariants.alignedTo(members + others.map { it.copy(seriesId = seriesId) }, source)
        }

    /**
     * The reason [seriesId] and [otherSeriesId] may not be joined, or `null`.
     *
     * The reasons are checked before any write: a join of two series of different
     * kinds, of two recurring series with different rules, of a series with itself
     * or of a series that is not there are all mistakes in the caller, and none of
     * them may leave a write behind.
     */
    private fun refuseSelfMerge(
        seriesId: TaskSeriesId,
        otherSeriesId: TaskSeriesId,
    ) {
        if (seriesId == otherSeriesId) {
            throw IllegalArgumentException("A series is not merged with itself: $seriesId")
        }
    }

    /** A series that is not there cannot be merged with anything. */
    private fun refuseEmptySeries(
        seriesId: TaskSeriesId,
        otherSeriesId: TaskSeriesId,
        members: List<Task>,
        others: List<Task>,
    ) {
        if (members.isEmpty()) throw IllegalStateException("Series $seriesId has no members")
        if (others.isEmpty()) throw IllegalStateException("Series $otherSeriesId has no members")
    }
}
