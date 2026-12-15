@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.singularity.todo.feature.agenda.presentation

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import com.singularity.todo.feature.agenda.domain.model.Section
import com.singularity.todo.feature.agenda.domain.model.Selector
import com.singularity.todo.feature.agenda.domain.selector.SelectorTemplateKind
import com.singularity.todo.feature.agenda.presentation.components.SectionEditorCard
import com.singularity.todo.feature.agenda.presentation.copy.selectorTemplateLabel
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.test.helpers.assertNodeDisplayed
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import org.junit.jupiter.api.Tag
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The saved-agenda editor says what it offers in the app's language.
 *
 * The section types and the description of a rule used to be English sentences
 * the domain held, so a Russian editor listed its section types in English and
 * described the rules it held in English. The domain says what a template *is*;
 * the bundle says what it is called. This test renders the words the editor
 * actually draws and says what a reader sees in each language.
 */
@Tag("fast")
class SelectorCopyTest {
    /** Every section type the editor offers has a name, and the name is the bundle's. */
    @Test
    fun `every section type is named in English`() =
        runIsolatedComposeTest {
            setContent { TemplateLabels() }

            assertNamesExist(
                "Active tasks",
                "Completed tasks",
                "Due today",
                "Overdue",
                "No date",
                "This week",
                "Next week",
                "In progress",
                "Next up",
                "No state",
                "Blocked",
                "Follow-ups",
                "By tag",
                "By project",
                "By priority",
                "By status",
                "By text pattern",
                "By date range",
            )
        }

    /** The same types, in the other language the app ships. */
    @Test
    fun `every section type is named in Russian`() =
        runIsolatedComposeTest(locale = Locale.forLanguageTag("ru")) {
            setContent { TemplateLabels() }

            assertNamesExist(
                "Активные задачи",
                "Завершённые задачи",
                "На сегодня",
                "Просроченные",
                "Без даты",
                "На этой неделе",
                "На следующей неделе",
                "В работе",
                "Следующие",
                "Без состояния",
                "Заблокированные",
                "Последующие задачи",
                "По тегу",
                "По проекту",
                "По приоритету",
                "По статусу",
                "По текстовому шаблону",
                "По диапазону дат",
            )
        }

    /**
     * A section that is already in the view describes itself in the app's
     * language too - the count stays the count, but the words around it are
     * translated.
     */
    @Test
    fun `an existing section describes itself in Russian`() =
        runIsolatedComposeTest(locale = Locale.forLanguageTag("ru")) {
            setContent { TagSectionCard() }

            assertNodeDisplayed(hasText("Любой тег: 1"), "the localized description of the section")
        }

    /** The name of a section is saved data; the description next to it is not. */
    @Test
    fun `an existing section keeps its saved name`() =
        runIsolatedComposeTest(locale = Locale.forLanguageTag("ru")) {
            setContent { TagSectionCard() }

            assertNodeDisplayed(hasText("Any tag: 1", substring = true), "the saved name of the section")
        }

    /** Every kind the domain knows, drawn at once. */
    @Composable
    private fun TemplateLabels() {
        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            SelectorTemplateKind.entries.forEach { kind ->
                Text(text = selectorTemplateLabel(kind))
            }
        }
    }

    /** A section whose rule is one tag, named the way a saved view names it. */
    @Composable
    private fun TagSectionCard() {
        SectionEditorCard(
            section =
                Section(
                    name = "Any tag: 1",
                    selector = Selector.Tags(setOf(TagId.fromString("tag-work"))),
                ),
            index = 0,
            canMoveUp = false,
            canMoveDown = false,
            onMoveUp = {},
            onMoveDown = {},
            onDelete = {},
        )
    }

    /** Asserts that every one of [names] is drawn on the screen. */
    private fun DesktopComposeUiTest.assertNamesExist(vararg names: String) {
        names.forEach { name ->
            val found = onAllNodesWithText(name).fetchSemanticsNodes().isNotEmpty()
            assertTrue(found, "the name '$name' is not on the screen")
        }
    }
}
