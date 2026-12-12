package com.singularity.todo.feature.tasks.presentation.screen

import com.singularity.todo.core.ui.components.Notification
import com.singularity.todo.core.ui.resourceEnvironmentOf
import com.singularity.todo.feature.checklist.ChecklistItem
import com.singularity.todo.feature.checklist.ChecklistItemId
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.domain.state.TaskDetailUiEvent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.parallel.Isolated
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The undo offer, in the language the screen is drawn in.
 *
 * The offer is a toast on the screen, so it is part of the screen: a screen
 * that says its dates in Russian must offer its way back in Russian too. The
 * words used to be Kotlin strings — "Task deleted", "Undo" — while the count
 * beside them was read from the bundle, so a Russian screen said half its
 * offer in Russian and half in English.
 *
 * The production builder, not a copy of it: the question these tests answer is
 * whether the words the toast shows are the bundle's words in the language the
 * environment names.
 *
 * The process locale is pinned to English for the whole class, so the Russian
 * assertions below can only come from the environment — the shape of the defect
 * this closes.
 *
 * ## Why the class is isolated
 *
 * `Locale.setDefault` is global state. The suite runs classes and methods
 * concurrently, so a test that changes the default locale without saying so
 * would race every other test in the JVM. See `DateCountPluralTest`, which
 * isolates itself for the same reason.
 */
@Tag("fast")
@Isolated
class TaskDetailUndoNotificationTest {
    @Test
    fun `the English environment says the offer in English`() =
        withEnglishProcessLocale {
            val offer = offerOf(TaskDetailUiEvent.UndoDelete(TaskId("t1")), "en")

            assertEquals("Task deleted", offer.notification?.title)
            assertEquals("Undo", offer.notification?.actionLabel)
        }

    @Test
    fun `the Russian environment says the offer in Russian`() =
        withEnglishProcessLocale {
            val offer = offerOf(TaskDetailUiEvent.UndoDelete(TaskId("t1")), "ru")

            assertEquals("Задача удалена", offer.notification?.title)
            assertEquals("Отменить", offer.notification?.actionLabel)
        }

    /**
     * Every offer says what was undone, in the screen's language.
     *
     * The family is one surface: the same toast, in five shapes. If one of
     * them kept its English words, a Russian screen would say five offers in
     * two languages.
     */
    @Test
    fun `every offer is said in the screen's language`() =
        withEnglishProcessLocale {
            assertEquals(
                "Задача архивирована",
                offerOf(TaskDetailUiEvent.UndoArchive(TaskId("t1")), "ru").notification?.title,
            )
            assertEquals(
                "Тег «Дом» удалён",
                offerOf(TaskDetailUiEvent.UndoRemoveTag(TagId("tag1"), "Дом"), "ru").notification?.title,
            )
            assertEquals(
                "Элемент удалён",
                offerOf(TaskDetailUiEvent.UndoDeleteChecklistItem(checklistItem()), "ru").notification?.title,
            )
            assertEquals(
                "Подзадача «Позвонить» удалена",
                offerOf(TaskDetailUiEvent.UndoDeleteSubtask(TaskId("t1"), "Позвонить"), "ru").notification?.title,
            )
            assertEquals(
                "Серия удалена",
                offerOf(TaskDetailUiEvent.UndoDeleteSeries(listOf(TaskId("t1")), dates = 1), "ru")
                    .notification
                    ?.title
                    ?.substringBefore(" · "),
            )
        }

    /** The English family says the same things in English. */
    @Test
    fun `every offer is said in English in an English environment`() =
        withEnglishProcessLocale {
            assertEquals(
                "Task archived",
                offerOf(TaskDetailUiEvent.UndoArchive(TaskId("t1")), "en").notification?.title,
            )
            assertEquals(
                "Tag \"Home\" removed",
                offerOf(TaskDetailUiEvent.UndoRemoveTag(TagId("tag1"), "Home"), "en").notification?.title,
            )
            assertEquals(
                "Item deleted",
                offerOf(TaskDetailUiEvent.UndoDeleteChecklistItem(checklistItem()), "en").notification?.title,
            )
            assertEquals(
                "Subtask \"Call\" deleted",
                offerOf(TaskDetailUiEvent.UndoDeleteSubtask(TaskId("t1"), "Call"), "en").notification?.title,
            )
        }

    /**
     * The count beside the series title takes the forms of the language it is
     * read in — Russian has four, and the boundaries between them are the ones
     * a hand-written rule gets wrong.
     */
    @Test
    fun `the count beside the series title takes the Russian forms`() =
        withEnglishProcessLocale {
            assertEquals("Серия удалена · 1 дата", seriesOffer(1, "ru").notification?.title)
            assertEquals("Серия удалена · 2 даты", seriesOffer(2, "ru").notification?.title)
            assertEquals("Серия удалена · 5 дат", seriesOffer(5, "ru").notification?.title)
            assertEquals("Серия удалена · 21 дата", seriesOffer(21, "ru").notification?.title)
        }

    /** The English count is the English one. */
    @Test
    fun `the count beside the series title takes the English forms`() =
        withEnglishProcessLocale {
            assertEquals("Series deleted · 1 date", seriesOffer(1, "en").notification?.title)
            assertEquals("Series deleted · 2 dates", seriesOffer(2, "en").notification?.title)
            assertEquals("Series deleted · 21 dates", seriesOffer(21, "en").notification?.title)
        }

    /**
     * The offer still does what it did: the way back is the intent the event
     * is undone with, and letting the offer go is the screen's own business.
     */
    @Test
    fun `the offer still undoes what it undid`() =
        withEnglishProcessLocale {
            val offer = offerOf(TaskDetailUiEvent.UndoDeleteSeries(listOf(TaskId("t1")), dates = 2), "ru")

            offer.notification?.onAction?.invoke()
            val expected: List<TaskDetailIntent.Domain> =
                listOf(TaskDetailIntent.Domain.RestoreSeries(listOf(TaskId("t1"))))
            assertEquals(
                expected,
                offer.restored,
            )

            offer.notification?.onDeclined?.invoke()
            assertTrue(offer.declined)
        }

    /** The offer the event means, read in the environment of [language]. */
    private suspend fun offerOf(
        event: TaskDetailUiEvent,
        language: String,
    ): Offer {
        val offer = Offer()
        offer.notification =
            event.toUndoNotification(
                environment = resourceEnvironmentOf(language),
                onRestore = { offer.restored += it },
                onDeclined = { offer.declined = true },
            )
        return offer
    }

    /** The offer of a deleted series, read in the environment of [language]. */
    private suspend fun seriesOffer(
        dates: Int,
        language: String,
    ) = offerOf(TaskDetailUiEvent.UndoDeleteSeries(listOf(TaskId("t1")), dates = dates), language)

    /** A checklist item to delete. */
    private fun checklistItem() =
        ChecklistItem(
            id = ChecklistItemId.fromString("c1"),
            taskId = "t1",
            title = "Step",
        )

    /**
     * The offer the event means, and what it did when it was used.
     *
     * The two answers are recorded rather than ignored: an offer that undoes
     * nothing would still say the right words.
     */
    private class Offer {
        var notification: Notification.Undo? = null
        val restored: MutableList<TaskDetailIntent.Domain> = mutableListOf()
        var declined: Boolean = false
    }

    /** Runs [block] with the process speaking English, and puts the old one back. */
    private fun withEnglishProcessLocale(block: suspend () -> Unit) {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.ENGLISH)
            runTest { block() }
        } finally {
            Locale.setDefault(previous)
        }
    }
}
