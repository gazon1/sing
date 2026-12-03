package com.singularity.todo.test.fakes

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.platform.TimeZoneProvider
import com.singularity.todo.core.repository.observeForCurrentUser
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tasks.domain.TaskDomain
import com.singularity.todo.feature.tasks.domain.logic.Blocking
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskFilter
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskSeriesId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.datetime.LocalDate
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock

/**
 * The reads the fake task repository answers.
 *
 * The production repository answers a read from the database, scoped to the
 * current user; the fake answers it from the store, scoped the same way. The
 * scoping is the part that matters: a fake that answered from the whole store
 * would show a test rows of another profile, and the profile-scoped read is
 * what the production code is asked to do.
 *
 * It lives in its own class because [FakeTaskRepository] has grown past the size
 * a class may hold, and because a read is a thing of its own: what the fake
 * answers, and how it scopes the answer.
 */
internal class FakeTaskReads(
    private val store: InMemoryStore<Task>,
    private val currentUser: () -> ProfileAwareCurrentUser,
    private val currentUserId: suspend () -> UserId,
    private val clock: Clock,
    private val timeZone: TimeZoneProvider,
) {
    // The production read is `watchActive`, which excludes archived rows. The fake
    // used to return them, so a test that counted or listed from `observeAll()`
    // passed against a wider set than production returns. The trash is observed
    // through `observeByFilter(Trash)`, not through this read.
    fun observeAll(): Flow<List<Task>> =
        currentUser().observeForCurrentUser { uid ->
            store.state
                .onStart { emit(store.state.value) }
                .map { map ->
                    map.values
                        .filter { it.userId == uid && !it.isTrashed }
                        .toList()
                }
        }

    fun observeArchivableCount(): Flow<Int> =
        currentUser().observeForCurrentUser { uid ->
            store.state
                .onStart { emit(store.state.value) }
                .map { map ->
                    map.values.count { it.userId == uid && it.isCompleted && !it.isTrashed }
                }
        }

    fun observe(id: TaskId): Flow<Task?> =
        currentUser().observeForCurrentUser { uid ->
            store.state
                .onStart { emit(store.state.value) }
                .map { it[id.value]?.takeIf { t -> t.userId == uid } }
        }

    /**
     * The filtered read, with the failure a test asked for.
     *
     * The failure is taken when the list is asked for, not when it is collected:
     * the caller asks for a list per attempt, so the failure belongs to the ask.
     */
    fun observeByFilter(
        filter: TaskFilter,
        failure: Throwable?,
    ): Flow<List<Task>> =
        currentUser().observeForCurrentUser { uid ->
            if (failure != null) {
                flow<List<Task>> { throw failure }
            } else {
                store.state
                    .onStart { emit(store.state.value) }
                    .map { map ->
                        map.values
                            .filter { it.userId == uid }
                            .filter {
                                TaskDomain.matchesFilter(
                                    it,
                                    filter,
                                    kotlin.time.Instant
                                        .fromEpochMilliseconds(
                                            clock
                                                .now()
                                                .toEpochMilliseconds(),
                                        ).toLocalDateTime(timeZone.current())
                                        .date,
                                )
                            }.sortedWith(
                                compareBy({
                                    it.dueDate?.toString()
                                        ?: "\uFFFF"
                                }, { !it.isPinned }),
                            )
                    }
            }
        }

    fun observeByDate(date: LocalDate): Flow<List<Task>> =
        currentUser().observeForCurrentUser { uid ->
            store.state
                .onStart { emit(store.state.value) }
                .map { map ->
                    map.values
                        .filter { it.userId == uid }
                        .filter { !it.isTrashed && !it.someday && it.dueDate == date }
                        .sortedWith(compareBy({ !it.isPinned }))
                }
        }

    fun observeSubtasks(parentId: TaskId): Flow<List<Task>> =
        currentUser().observeForCurrentUser { uid ->
            store.state
                .onStart { emit(store.state.value) }
                .map { map ->
                    map.values
                        .filter { it.parentTaskId == parentId && it.userId == uid && it.archivedAt == null }
                        .sortedWith(compareBy<Task> { it.sortOrder }.thenBy { it.createdAt })
                }
        }

    /**
     * The members of a series as the store holds them.
     *
     * A plain read, not a flow: this one can be made inside a write, and the
     * production repository reads the members of a series the same way.
     */
    fun observeSeries(seriesId: TaskSeriesId): Flow<List<Task>> =
        currentUser().observeForCurrentUser { uid ->
            store.state
                .onStart { emit(store.state.value) }
                .map { map ->
                    map.values
                        .filter { it.userId == uid && it.seriesId == seriesId }
                        .sortedBy { it.dueDate }
                }
        }

    fun getTagIds(taskId: TaskId): Flow<List<TagId>> =
        currentUser().observeForCurrentUser { uid ->
            store.state.map { list ->
                list[taskId.value]?.takeIf { it.userId == uid }?.tags
                    ?: emptyList()
            }
        }

    suspend fun get(id: TaskId): Task? {
        val uid = currentUserId()
        return store[id.value]?.takeIf { it.userId == uid }
    }

    suspend fun exists(id: TaskId): Boolean {
        val uid = currentUserId()
        return store[id.value]?.userId == uid
    }

    /**
     * The legacy repeating rows: rows that carry a rule and no series.
     *
     * The launch repair is gated by a per-profile marker, and the point of the
     * gate is that a repaired profile runs no query at all. Counting the reads is
     * the only way a test can tell "the gate worked" from "the query ran and found
     * nothing".
     */
    suspend fun legacyRecurringTasks(): List<Task> {
        val uid = currentUserId()
        return store
            .values()
            .filter { it.userId == uid && !it.isTrashed && it.recurrence != null && it.seriesId == null }
            .sortedBy { it.dueDate }
    }

    suspend fun blockedTaskIds(taskIds: Collection<TaskId>): Set<TaskId> {
        if (taskIds.isEmpty()) return emptySet()
        val blockers = Blocking.activeBlockersByTask(store.values())
        return taskIds.filter { blockers.containsKey(it) }.toSet()
    }

    suspend fun openBlockersOf(taskId: TaskId): List<Task> {
        val uid = currentUserId()
        val task = store[taskId.value]?.takeIf { it.userId == uid } ?: return emptyList()
        return Blocking.activeBlockers(task, store.values().filter { it.userId == uid })
    }
}
