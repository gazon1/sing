package com.singularity.todo.test.fakes

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tags.domain.model.TagEditActor
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId

/**
 * The tag decisions the fake task repository makes inside its write.
 *
 * The production repository reads the tag set of a task, computes the delta and
 * writes the new set in one transaction, so the delta is computed from the set
 * the task carries now. A fake that computed it outside the write would answer
 * "what does the task carry after this edit?" differently from the real thing.
 *
 * It lives in its own class because [FakeTaskRepository] has grown past the size
 * a class may hold, and because these decisions are about tags, not about the
 * repository as a whole.
 */
internal class FakeTaskTagWrites(
    private val store: InMemoryStore<Task>,
    private val seriesWrites: FakeTaskSeriesWrites,
    private val currentUserId: suspend () -> UserId,
) {
    /**
     * Writes the task's tag set, the way the production repository does.
     *
     * The set is read here, inside the write, so the delta is computed from the
     * set the task carries now. [wanted] says what the set should become: a
     * replacement states its own, a delta is computed from the current one. The
     * suppression bookkeeping follows the actor — a user edit records what it took
     * off and clears what it put on, and an AI proposal never puts back a tag the
     * user took off.
     *
     * A task that is not there is a failure, the way it is in production: the
     * fake used to report success and write nothing, so a test could not tell a
     * refused write from a silent one.
     *
     * @return whether the set changed. A write that changes nothing is not a claim.
     */
    suspend fun applyTagSet(
        taskId: TaskId,
        actor: TagEditActor,
        wanted: (Set<TagId>) -> Set<TagId>,
    ): Boolean {
        val uid = currentUserId()
        val task =
            store[taskId.value]?.takeIf { it.userId == uid }
                ?: error("Task $taskId not found")
        val current = task.tags.toSet()
        val suppressed = task.aiSuppressedTagIds.toMutableSet()
        val requested = wanted(current)
        val effective =
            if (actor == TagEditActor.AiProposal) {
                requested.filterNot { it in suppressed }.toSet()
            } else {
                requested
            }
        val removed = current - effective
        val added = effective - current
        if (removed.isEmpty() && added.isEmpty()) return false
        if (actor == TagEditActor.User) {
            suppressed.addAll(removed)
            suppressed.removeAll(added)
        }
        val updated = task.copy(tags = effective.toList(), aiSuppressedTagIds = suppressed)
        store.upsert(updated)
        // The tags are a shared field of a series: the row whose tags were just
        // changed says what the work is tagged with, and the others follow it.
        seriesWrites.realign(updated)
        return true
    }
}
