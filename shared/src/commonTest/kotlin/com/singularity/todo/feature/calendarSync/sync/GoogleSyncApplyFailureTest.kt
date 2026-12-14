package com.singularity.todo.feature.calendarSync.sync

import com.singularity.todo.feature.calendarSync.domain.logic.EventShadow
import com.singularity.todo.feature.calendarSync.domain.logic.EventShadowCodec
import com.singularity.todo.feature.calendarSync.domain.model.EventBoundary
import com.singularity.todo.feature.tasks.domain.model.TaskId
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * What a remote change does when it cannot be written to the task it belongs to.
 *
 * The failure this file exists for is silent. The merge decides that Google's title should
 * become the task's title, the write of that title is refused, and the pass carries on as if
 * it had happened: the shadow moves to the new state, the next pass compares against that
 * state and sees no difference, and the user's rename in Google is gone for good — with no
 * error anywhere and nothing to retry.
 *
 * So the contract these tests pin down is narrow and strict: a change that was not applied
 * is not recorded as applied, the pass says so, and the next pass applies it once the write
 * works again.
 */
@Tag("fast")
class GoogleSyncApplyFailureTest {
    private val h = GoogleSyncPushHarness()

    /** The task says one thing, Google says another, and the shadow says they used to agree. */
    private suspend fun givenATitleChangedInGoogle() {
        h.taskRepo.seed(
            h.task(
                title = "Old title",
                dueDate = LocalDate(2026, 3, 4),
                dueTime = LocalTime(12, 0),
            ),
        )
        h.writeShadow(
            base =
                EventShadow(
                    title = "Old title",
                    startsAt = EventBoundary.Moment(h.noon),
                    endsAt = EventBoundary.Moment(h.onePm),
                ),
        )
    }

    @Test
    fun `a change that could not be written is reported and stays pending`() =
        runTest {
            givenATitleChangedInGoogle()
            h.taskRepo.updateOverride = Result.failure(IllegalStateException("the row is locked"))

            val result =
                h
                    .engineWith(
                        h.remoteEvent(title = "New title", endsAt = EventBoundary.Moment(h.onePm)),
                    ).sync("primary")

            assertEquals(1, result.failed, "a write that was refused must be reported")
            assertEquals(
                "Old title",
                h.taskRepo.get(TaskId("task-1"))?.title,
                "the task keeps the title it had",
            )
            assertEquals(
                "Old title",
                shadowBase().title,
                "a change that was not applied must not be recorded as applied",
            )
        }

    @Test
    fun `the pending change is applied by the next pass`() =
        runTest {
            givenATitleChangedInGoogle()
            h.taskRepo.updateOverride = Result.failure(IllegalStateException("the row is locked"))
            val engine = h.engineWith(h.remoteEvent(title = "New title", endsAt = EventBoundary.Moment(h.onePm)))
            engine.sync("primary")

            // The write works again.
            h.taskRepo.updateOverride = null
            val result = engine.sync("primary")

            assertEquals(0, result.failed)
            assertEquals(1, result.tasksUpdated, "the change the app missed is applied now")
            assertEquals(
                "New title",
                h.taskRepo.get(TaskId("task-1"))?.title,
                "the task finally gets the title Google gave it",
            )
            assertEquals("New title", shadowBase().title, "and the shadow records that they now agree")
        }

    @Test
    fun `a pass after the change was applied writes nothing again`() =
        runTest {
            givenATitleChangedInGoogle()
            val engine = h.engineWith(h.remoteEvent(title = "New title", endsAt = EventBoundary.Moment(h.onePm)))

            engine.sync("primary")
            val result = engine.sync("primary")

            assertEquals(0, result.failed)
            assertEquals(0, result.tasksUpdated, "a settled task is not rewritten")
            assertTrue(h.source.patches.isEmpty(), "a settled task is not written to Google either")
            assertTrue(h.source.inserts.isEmpty())
        }

    @Test
    fun `a change that could not be applied is delivered again`() =
        runTest {
            givenATitleChangedInGoogle()
            h.taskRepo.updateOverride = Result.failure(IllegalStateException("the row is locked"))
            val engine =
                h.engineWithIncrementalSource(
                    TOKEN,
                    h.remoteEvent(title = "New title", endsAt = EventBoundary.Moment(h.onePm)),
                )

            val first = engine.sync("primary")

            assertEquals(1, first.failed, "the refused write must be reported")
            assertEquals(
                null,
                cursor(),
                "the cursor must not move past a change that was not applied",
            )

            // The write works again. The cursor never moved, so Google delivers the same
            // change once more — which is the whole point of not moving it.
            h.taskRepo.updateOverride = null
            val second = engine.sync("primary")

            assertEquals(0, second.failed)
            assertEquals(
                "New title",
                h.taskRepo.get(TaskId("task-1"))?.title,
                "the change the app missed is applied now",
            )
            assertEquals(TOKEN, cursor(), "and the cursor moves once the change is applied")

            val third = engine.sync("primary")

            assertEquals(0, third.tasksUpdated, "a settled task is not rewritten")
            assertEquals(
                "New title",
                h.taskRepo.get(TaskId("task-1"))?.title,
                "and it keeps the title it has",
            )
        }

    @Test
    fun `a failure leaves the cursor where it was`() =
        runTest {
            givenATitleChangedInGoogle()
            h
                .engineWithIncrementalSource(
                    TOKEN,
                    h.remoteEvent(title = "New title", endsAt = EventBoundary.Moment(h.onePm)),
                ).sync("primary")
            assertEquals(TOKEN, cursor(), "the first pass moved the cursor")

            // Google's next change cannot be written into the task.
            h.taskRepo.updateOverride = Result.failure(IllegalStateException("the row is locked"))
            val failed =
                h
                    .engineWithIncrementalSource(
                        "token-2",
                        h.remoteEvent(title = "Newer title", endsAt = EventBoundary.Moment(h.onePm)),
                    ).sync("primary")

            assertEquals(1, failed.failed)
            assertEquals(
                TOKEN,
                cursor(),
                "the cursor must stay where it was, so the change is delivered again",
            )
        }

    @Test
    fun `a change nobody could write stays pending`() =
        runTest {
            // The engine's record-only mode: there is no applier, so nothing can write
            // Google's title into the task. The change has then *not* been applied — and a
            // shadow that recorded it as applied would take it out of the next window for
            // good, with the task still carrying the old title.
            givenATitleChangedInGoogle()
            val engine =
                h.engineWithIncrementalSource(
                    TOKEN,
                    h.remoteEvent(title = "New title", endsAt = EventBoundary.Moment(h.onePm)),
                    withApplier = false,
                )

            val first = engine.sync("primary")

            assertEquals(1, first.failed, "a change that was not applied must be reported")
            assertEquals(
                "Old title",
                h.taskRepo.get(TaskId("task-1"))?.title,
                "the task keeps the title it had",
            )
            assertEquals(
                "Old title",
                shadowBase().title,
                "the shadow must not claim the change was applied",
            )
            assertEquals(
                null,
                cursor(),
                "the cursor must not move past a change that is still waiting",
            )

            // An applier is wired in. The cursor never moved, so Google delivers the same
            // change once more — and now it has somewhere to go.
            val withApplier =
                h.engineWithIncrementalSource(
                    TOKEN,
                    h.remoteEvent(title = "New title", endsAt = EventBoundary.Moment(h.onePm)),
                )

            val second = withApplier.sync("primary")

            assertEquals(0, second.failed)
            assertEquals(
                "New title",
                h.taskRepo.get(TaskId("task-1"))?.title,
                "the change that had nowhere to go is applied now",
            )
            assertEquals(TOKEN, cursor(), "and the cursor moves once the change is applied")

            val third = withApplier.sync("primary")

            assertEquals(0, third.tasksUpdated, "a settled task is not rewritten")
            assertTrue(
                h.source.patches.isEmpty(),
                "and the settled event is not written to Google either",
            )
        }

    /** The cursor the engine stored for the calendar under test. */
    private suspend fun cursor(): String? =
        h.db
            .calendarSyncStateDao()
            .get(h.userId.value, "google", "primary")
            ?.nextSyncToken

    /** The ancestor the shadow holds for the event — what the next merge compares against. */
    private suspend fun shadowBase(): EventShadow {
        val row = h.db.googleEventShadowDao().get(h.userId.value, "primary", "evt-1")
        assertNotNull(row, "the shadow must survive the pass")
        return EventShadowCodec.decodeOrEmpty(row.baseJson)
    }
}
