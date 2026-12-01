package com.singularity.todo.feature.projects.presentation.viewmodel

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The write the project detail's disposal asks for — it outlives the screen that asked for it.
 *
 * ## Why the write has an owner of its own
 *
 * The draft is flushed by the disposal that destroys the screen. The ViewModel that owns
 * the write is destroyed by that same disposal, and a write on the ViewModel's scope is a
 * child of it — so the write would be cancelled by the very disposal that asked for it
 * (#3298). The edit would be thrown away by the pop that was supposed to keep it.
 *
 * So the write belongs to the writer, and the writer's scope belongs to the application:
 * the write lands whether or not the screen is still there.
 *
 * ## Why this writer is a narrowly scoped singleton
 *
 * It is the only long-lived thing the project detail's draft knows about, bound in the
 * projects DI module next to the use case it drives. A default in the ViewModel's
 * constructor would build a writer here that nothing owns and nobody cancels, and the
 * ownership of that scope would be invisible at every other place that constructs the
 * ViewModel.
 *
 * ## What this writer does not do
 *
 * It does not order the writes. The task detail's writer does — a flush that is delayed
 * must not land after the newer edit of a detail that was opened in the meantime — and
 * the project detail does not have that queue. Its writes are serialised by the
 * ViewModel's own mutation mutex instead, which orders the writes of one ViewModel but
 * not the writes of a screen that was reopened while the flush was still in flight. See
 * the decision record for what that costs.
 */
class ProjectDetailDraftWriter(
    /** The scope the flush writes on. It belongs to the writer, and it is never cancelled. */
    private val scope: CoroutineScope,
) {
    /**
     * Starts [block] on the writer's own scope.
     *
     * The write is *started* here and *lands* wherever the writer's scope takes it: the
     * flush does not block, and the navigation does not wait for it.
     */
    fun write(block: suspend () -> Unit): Job = scope.launch { block() }
}
