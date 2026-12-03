package com.singularity.todo.feature.tasks.domain.usecase

import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.feature.tasks.domain.logic.RecurringSeriesPlanner
import com.singularity.todo.feature.tasks.domain.logic.SeriesMaterialisationPlan
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskSeriesId
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import kotlinx.datetime.LocalDate
import kotlin.time.Clock

/**
 * Fills the window of a recurring series.
 *
 * A rule reaches a row by two doors — the create screen and the task screen — and
 * both materialise the series through this use case, so the two doors cannot drift
 * apart in what they write.
 *
 * ## One transaction, and why the write is two calls
 *
 * The plan may create members **and** detach one (the ceiling rotates a row out, or
 * a re-plan drops an open date). The repository's API does not offer one call that
 * does both:
 *
 * * [TaskRepository.createSeries] upserts, so it can create and update — but it
 *   **refuses** a batch that carries two series ids, and a detached row
 *   (`seriesId = null`) beside a member (`seriesId = <id>`) is exactly such a
 *   batch;
 * * [TaskRepository.updateAll] updates only, and refuses to invent a member.
 *
 * So the write is [TaskRepository.createSeries] for the members and
 * [TaskRepository.update] for each detached row, inside one [UnitOfWork]. Either
 * order is safe: `repo.update` triggers the series realignment, but the row it is
 * handed is the *detached* one, whose series id is null, and the realignment
 * returns at once for such a row.
 */
class MaterializeRecurringSeriesUseCase(
    private val repo: TaskRepository,
    private val unitOfWork: UnitOfWork,
    private val clock: Clock,
) {
    /**
     * Fills [seriesId]'s window from [anchor], and returns the plan that was
     * written.
     *
     * ## Where the plan is made
     *
     * The plan is made from the members **inside** the transaction that writes it,
     * and the write happens in that same transaction. A plan made from a snapshot
     * is a plan another writer has already replaced: the series carries a rule the
     * plan never saw, and the plan writes the occurrences of the rule it did see.
     *
     * A caller that already holds the members — the series write that changed the
     * rule and wrote the members in its own transaction — passes them in, and no
     * read happens at all.
     *
     * ## Where the plan's inputs come from
     *
     * The plan is built from the row the database holds at the moment of the write,
     * not from the caller's copy of it. The caller's [template] was read before the
     * write, and another writer may have changed the rule or the shared fields
     * since; a plan built from that copy writes the occurrences of a rule the
     * series no longer carries. The persisted row is the plan's template, and the
     * rule it carries is the rule the plan uses.
     *
     * A [rule] that does not match the persisted one is a stale input and is
     * refused: the write fails and the transaction rolls back, rather than the
     * series carrying one rule and the dates of another.
     *
     * A [template] that is not among the members is refused as well: the plan is
     * made from the persisted row, and a template the series does not hold is a
     * row that left it.
     *
     * @param template the row the new occurrences are built from — its shared
     *   fields are the work's. It must carry [seriesId].
     * @param rule the rule every member carries.
     * @param anchor the date the window is applied from.
     * @param members the members to plan from, when the caller holds them.
     * @return the plan written, or a failure. An empty plan writes nothing.
     */
    suspend operator fun invoke(
        template: Task,
        rule: RecurrenceSpec,
        anchor: LocalDate,
        members: List<Task>? = null,
    ): Result<SeriesMaterialisationPlan> =
        runCatchingCancellable {
            val seriesId =
                template.seriesId
                    ?: throw IllegalArgumentException(
                        "A recurring series is materialised around a row with a series id",
                    )
            val now = clock.now()
            unitOfWork.write {
                // The members are read here, inside the transaction that writes them:
                // the plan is made from the series as it stands at the moment of the
                // write, not from a snapshot another writer has already replaced.
                val current = members ?: repo.seriesMembers(seriesId)
                // The row the plan is built from is the row the database holds *now*.
                // The caller's template was read before the write, so its rule and its
                // shared fields are the ones that writer saw; another writer may have
                // changed them since. The plan must be built from the persisted row.
                //
                // A template that is not among the members is refused: it is a row that
                // is not part of this series any more, and planning a window around it
                // would give the series occurrences of a row it does not hold.
                val source =
                    current.firstOrNull { it.id == template.id }
                        ?: throw IllegalStateException(
                            "The row ${template.id} is not a member of the series ${seriesId.value}",
                        )
                val persistedRule =
                    source.recurrence
                        ?: throw IllegalStateException(
                            "The series ${seriesId.value} carries no rule to materialise from",
                        )
                if (persistedRule != rule) {
                    // The rule the caller holds is not the rule the series carries:
                    // it changed between the read and this write. The plan would be
                    // the occurrences of a rule the series no longer has.
                    throw IllegalStateException(
                        "The rule of the series ${seriesId.value} changed while it was being materialised",
                    )
                }
                val plan =
                    RecurringSeriesPlanner.plan(
                        template = source,
                        rule = persistedRule,
                        anchor = anchor,
                        members = current,
                        now = now,
                    )
                if (!plan.isEmpty) {
                    val batch = plan.toCreate + plan.toMove
                    if (batch.isNotEmpty()) {
                        repo.createSeries(batch).getOrThrow()
                    }
                    // The rows that leave the series are written on their own: they carry
                    // no series id, and a batch that mixed them with the members would be
                    // the two-series-ids write `createSeries` refuses.
                    plan.toDetach.forEach { detached ->
                        repo.update(detached).getOrThrow()
                    }
                }
                plan
            }
        }

    /**
     * Creates a recurring series around a task that stands alone — the rule was
     * just set on it, and the task becomes the current occurrence.
     *
     * The anchor is the task's due date while it is still open — for every base,
     * including "from completion", because a completion date does not exist yet and
     * the due date is the best estimate available.
     *
     * ## Where the row is read
     *
     * The row is read **inside** the transaction that writes it, and the row that
     * is written is the one the database holds at that moment. A snapshot taken
     * before the transaction is a snapshot another writer has already replaced:
     * the write puts back the older copy, and the other writer's change is gone.
     *
     * The same read decides whether the row may become a series at all. A row that
     * already carries a series id is another writer's series, and two series
     * around one row are two stories about one piece of work — so the second one
     * is refused here, inside the transaction, rather than by the caller before it.
     *
     * @param task the row the rule was set on. It must carry the rule and no series.
     * @param rule the rule.
     * @param today used as the anchor only when the task carries no due date.
     * @return the series id, or a failure.
     */
    suspend fun startSeries(
        task: Task,
        rule: RecurrenceSpec,
        today: LocalDate,
    ): Result<TaskSeriesId> =
        runCatchingCancellable {
            val seriesId = TaskSeriesId.generate()
            // The row and its window land together: the materialisation nests into
            // this transaction, so a failure leaves no series of one behind.
            unitOfWork.write {
                // The row is read inside the transaction that writes it, so the
                // decision is made on the row as the database holds it *now*. A row
                // another writer has changed in the meantime becomes a series as it
                // is, not as the caller last saw it.
                val current =
                    repo
                        .updateWith(task.id) { row ->
                            // A row that already carries a series id is another writer's
                            // series: the row is not turned into a second one.
                            if (row.seriesId != null) {
                                throw IllegalStateException(
                                    "Task ${task.id} is already in a series: ${row.seriesId}",
                                )
                            }
                            row.copy(seriesId = seriesId, recurrence = rule, updatedAt = clock.now())
                        }.getOrThrow()
                // The materialisation is planned from the row that was written, not
                // from the caller's copy of it: the plan belongs to the row the
                // database holds.
                invoke(template = current, rule = rule, anchor = current.dueDate ?: today).getOrThrow()
            }
            seriesId
        }
}
