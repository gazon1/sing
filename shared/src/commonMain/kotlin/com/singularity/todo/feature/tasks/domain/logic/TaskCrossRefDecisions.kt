package com.singularity.todo.feature.tasks.domain.logic

import com.singularity.todo.feature.tasks.domain.model.Task

/**
 * The rules a generic row update may not break: it may not change the
 * cross-references of the row it writes.
 *
 * ## The cross-references
 *
 * A row carries three things that are not in the row itself:
 *
 * - the **tags** of the work, in the tag cross-ref table;
 * - the **blocking edges** of the work, in the dependency cross-ref table;
 * - the **follow-up edges** of the work, in the same table.
 *
 * They live in tables of their own because they are shared: a tag of a task is
 * a tag of the work, and an edge of a task is an edge between two works. A row
 * that is written as a whole row does not write them — the write path says so
 * in as many words — and a write that carries a different set of them is a
 * write that says something the database is not going to hear.
 *
 * ## The hole this closes
 *
 * The generic updates take a whole `Task`, and the cross-references are part of
 * it. A caller that changed the tags of a row and wrote it back through
 * `update` or `updateWith` got a success and a row with the old tags: the
 * write did not carry the tags, and nothing said so. The caller believes the
 * work was retagged; the work is not.
 *
 * So the generic updates refuse a cross-reference they would not write. The
 * operations that do write them — `setTags`, `setDependencies` — are the ones
 * that may change them.
 *
 * ## Why this lives here
 *
 * Two writers answer these questions: the production repository and the fake
 * the tests run against. A rule checked in one of them and not in the other is
 * a rule the tests do not hold the production code to.
 */
object TaskCrossRefDecisions {
    /**
     * The rule a read-modify-write may not break: the cross-references of the
     * row it writes are the ones the row had.
     *
     * The row is read with its cross-references, and the caller's transform is
     * applied to what was read — so the transform *had* the truth in front of
     * it. A cross-reference that differs from the truth is a change the caller
     * decided, and the generic write is not the operation that carries it.
     *
     * The tags are compared as a set: the same tags in another order are the
     * same tags.
     *
     * @param before the row as the database holds it, with its cross-references.
     * @param after the row the caller wants to write.
     */
    fun requireCrossRefsUnchanged(
        before: Task,
        after: Task,
    ) {
        require(before.tags.toSet() == after.tags.toSet()) {
            "A task update cannot change the tags of ${before.id.value}: " +
                "${before.tags} -> ${after.tags}. " +
                "The tags of a task are changed by setTags."
        }
        require(before.blockedBy == after.blockedBy) {
            "A task update cannot change the blocking edges of ${before.id.value}: " +
                "${before.blockedBy} -> ${after.blockedBy}. " +
                "The dependencies of a task are changed by setDependencies."
        }
        require(before.followsUp == after.followsUp) {
            "A task update cannot change the follow-up edges of ${before.id.value}: " +
                "${before.followsUp} -> ${after.followsUp}. " +
                "The dependencies of a task are changed by setDependencies."
        }
    }

    /**
     * The rule a whole-row write may not break: it may not carry a claim about
     * the cross-references that differs from the truth.
     *
     * A whole-row write is handed a row the caller holds, and the caller may
     * have read that row through a read that does not load the cross-references
     * — a row read that way carries no tags and no edges, and their emptiness
     * says nothing about the work. So an empty field is not a claim: it is the
     * absence of one, and the write leaves the cross-references as they are.
     *
     * A field that carries something is a claim, and a claim that differs from
     * the truth is refused: the write would not carry it, and the caller would
     * believe it did.
     *
     * @param before the row as the database holds it, with its cross-references.
     * @param after the row the caller wants to write.
     */
    fun requireNoCrossRefClaim(
        before: Task,
        after: Task,
    ) {
        require(after.tags.isEmpty() || after.tags.toSet() == before.tags.toSet()) {
            "A task update cannot change the tags of ${before.id.value}: " +
                "${before.tags} -> ${after.tags}. " +
                "The tags of a task are changed by setTags."
        }
        require(after.blockedBy.isEmpty() || after.blockedBy == before.blockedBy) {
            "A task update cannot change the blocking edges of ${before.id.value}: " +
                "${before.blockedBy} -> ${after.blockedBy}. " +
                "The dependencies of a task are changed by setDependencies."
        }
        require(after.followsUp.isEmpty() || after.followsUp == before.followsUp) {
            "A task update cannot change the follow-up edges of ${before.id.value}: " +
                "${before.followsUp} -> ${after.followsUp}. " +
                "The dependencies of a task are changed by setDependencies."
        }
    }
}
