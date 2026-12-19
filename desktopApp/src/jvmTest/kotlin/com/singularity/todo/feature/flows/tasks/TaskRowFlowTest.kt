package com.singularity.todo.feature.flows.tasks

import androidx.compose.ui.test.ExperimentalTestApi
import com.singularity.todo.core.sync.DocType
import com.singularity.todo.core.sync.PendingSyncDocumentKey
import com.singularity.todo.core.sync.PendingSyncSnapshot
import com.singularity.todo.core.sync.SyncRepository
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeSyncRepository
import com.singularity.todo.test.helpers.assertContentDescriptionDisplayed
import com.singularity.todo.test.helpers.assertContentDescriptionNotDisplayed
import com.singularity.todo.test.helpers.assertCurrentTab
import com.singularity.todo.test.helpers.assertTagDisplayed
import com.singularity.todo.test.helpers.awaitCheckboxChecked
import com.singularity.todo.test.helpers.clickCheckbox
import com.singularity.todo.test.helpers.countNodes
import com.singularity.todo.test.helpers.runDesktopAppTest
import com.singularity.todo.test.helpers.tapTab
import com.singularity.todo.test.helpers.tasks
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Tag
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

/**
 * Desktop mirror of `Maestro/flows/tasks/toggle-task-complete.yaml` and the
 * row-rendering half of `agenda/01-smart-lists.yaml`.
 *
 * Fixtures are seeded through the repository rather than created by the flow, so
 * a failure here localises to the row interaction rather than to the editor's
 * save path — which is its own flow ([CreateTaskFlowTest]).
 *
 * ## Why every fixture here carries a due date
 *
 * Not an accident, and no longer a limitation. An *undated* fixture is the one
 * thing the Inbox and Today presets disagree on, which made it the canary for a bug
 * that is now fixed and separately regression-tested: every NavEntry resolved the
 * same ViewModelStoreOwner, so the tabs shared one `AgendaViewModel` and none of them
 * evaluated its own definition. Asserting on due-today fixtures alone could never have
 * caught it — every preset defines a "Today" section, so a stale ViewModel still
 * passes. See [AgendaTabDefinitionFlowTest] for the undated and tomorrow-dated cases,
 * which only a correctly-scoped ViewModel satisfies.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("slow")
@Tag("slow:compose")
class TaskRowFlowTest {
    @Test
    fun a_pending_task_is_marked_in_the_agenda_until_it_is_synced() {
        val sync = FakeSyncRepository()
        runDesktopAppTest(clock = CLOCK, overrides = module { single<SyncRepository> { sync } }) { koin ->
            val robot = tasks(koin).given(due = today, title = "Waiting task").assertInAgenda("Waiting task")
            val key = PendingSyncDocumentKey(DocType.Task.key, checkNotNull(robot.lastTaskId).value)
            sync.setPendingSync(PendingSyncSnapshot(setOf(key), hasPending = true))
            assertContentDescriptionDisplayed("Waiting to sync")
            sync.setPendingSync(PendingSyncSnapshot())
            assertContentDescriptionNotDisplayed("Waiting to sync")
        }
    }

    @Test
    fun a_task_due_today_is_listed_under_todays_section() =
        runDesktopAppTest(clock = CLOCK, checkA11y = true) { koin ->
            assertCurrentTab("Today")

            tasks(koin)
                .given(due = today, title = "Buy milk")
                .assertInAgenda("Buy milk")

            assertTagDisplayed(TestTags.agendaSection("Today"))
        }

    /**
     * The tabs are disjoint: a task due today is in the Today tab and *not* in
     * the Inbox one.
     *
     * It used to be in both — the Inbox preset held every dated task as well —
     * so the two tabs showed the same row under different headers.
     */
    @Test
    fun a_task_due_today_is_not_in_the_inbox_agenda() =
        runDesktopAppTest(clock = CLOCK, checkA11y = true) { koin ->
            tasks(koin).given(due = today, title = "Buy milk")

            tapTab("Inbox")

            assertEquals(
                0,
                countNodes(TestTags.taskItem("Buy milk")),
                "a dated task belongs to the Today tab — the Inbox tab holds the undated ones",
            )
        }

    @Test
    fun toggling_the_checkbox_reports_the_task_completed() =
        runDesktopAppTest(
            clock = CLOCK,
            checkA11y = true,
        ) { koin ->
            tasks(koin).given(due = today)

            assertTagDisplayed(TestTags.taskCheckbox("Buy milk"))
            clickCheckbox(TestTags.taskCheckbox("Buy milk"))

            // Asserting the toggled semantics makes this a state assertion rather than
            // a click-counting smoke test.
            awaitCheckboxChecked(TestTags.taskCheckbox("Buy milk"))
        }

    private companion object {
        /** Mid-month, so no assertion in this file straddles a boundary. */
        val FIXED_NOW: Instant = Instant.parse("2026-09-16T10:00:00Z")
        val CLOCK: FakeClock = FakeClock(FIXED_NOW)
        val today: LocalDate = LocalDate(2026, 9, 16)
    }
}
