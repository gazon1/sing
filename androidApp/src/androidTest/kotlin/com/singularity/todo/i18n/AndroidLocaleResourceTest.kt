package com.singularity.todo.i18n

import android.content.res.Configuration
import android.os.LocaleList
import androidx.activity.ComponentActivity
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.singularity.todo.core.ui.BundleGreetingLocalizer
import com.singularity.todo.core.ui.Greeting
import com.singularity.todo.core.ui.components.DateLabels
import com.singularity.todo.core.ui.components.Notification
import com.singularity.todo.core.ui.components.rememberDateLabels
import com.singularity.todo.core.ui.rememberAppResourceEnvironment
import com.singularity.todo.feature.notes.presentation.screen.NoteDeleteConfirmationSheet
import com.singularity.todo.feature.profile.presentation.ProfileColorSwatches
import com.singularity.todo.feature.tasks.domain.state.TaskDetailUiEvent
import com.singularity.todo.feature.tasks.presentation.screen.toUndoNotification
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import org.jetbrains.compose.resources.ResourceEnvironment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

/**
 * The words the app says, resolved by the phone.
 *
 * The bundle is read through the platform: on Android the strings live in the
 * app's assets and the language is the one the resource environment names. A
 * desktop test cannot say what the phone resolves — it reads the same bundle
 * through a different reader — so the phone says it here.
 *
 * The language is changed the way the platform changes it: the device's locale
 * list is set and the resources configuration is updated to match it, because
 * that is where the app's resource environment comes from. Setting the JVM's
 * default locale alone would leave the phone's own configuration in the old
 * language, and a test that only did that would be testing a mechanism the app
 * does not use.
 */
@RunWith(AndroidJUnit4::class)
@Suppress("NoRunBlocking") // Instrumented test: the resource API reads are suspend APIs.
class AndroidLocaleResourceTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    /** The date the assertions name — a Saturday in September 2026. */
    private val saturday = LocalDate(2026, 9, 5)

    /**
     * The version of the screen.
     *
     * It is read where the words are read, so writing it makes the composition
     * run again — which is what a screen does when the phone's configuration
     * changes under it.
     */
    private val version = mutableStateOf(0)

    /** The environment the composition is in. */
    private var environment: ResourceEnvironment? = null

    /** The date labels the composition read. */
    private var labels: DateLabels? = null

    /**
     * The greeting is said in the language of the environment it is read in.
     *
     * The greeting is the one sentence the app says, so it is the one place a
     * mismatch between the screen and the words would show. The production
     * localizer reads the bundle; the environment names the language.
     */
    @Test
    fun the_greeting_is_said_in_english_and_russian() {
        startScreen()

        inPhoneLanguage("en-US") {
            assertEquals("Good morning", greeting())
        }

        inPhoneLanguage("ru-RU") {
            assertEquals("Доброе утро", greeting())
        }
    }

    /**
     * The count is pluralised by the bundle, in the language of the environment.
     *
     * Russian says "3 даты" and English says "3 dates", and the rule that
     * decides which of those a count takes belongs to the bundle. The offer is
     * built by the production builder, so this is the notification the user
     * sees — title, count and button — and not a string read beside it.
     */
    @Test
    fun the_count_is_pluralised_in_english_and_russian() {
        startScreen()

        inPhoneLanguage("en-US") {
            val english = undoOffer()
            assertEquals("Series deleted · 3 dates", english?.title)
            assertEquals("Undo", english?.actionLabel)
        }

        inPhoneLanguage("ru-RU") {
            val russian = undoOffer()
            assertEquals("Серия удалена · 3 даты", russian?.title)
            assertEquals("Отменить", russian?.actionLabel)
        }
    }

    /**
     * The dates a screen draws are said in the language the phone is in.
     *
     * This is the composition's own path: the screen reads the month names and
     * the date patterns where it draws them, in the environment the composition
     * is in. The phone's language is changed here, and the screen that is
     * already running follows it — a screen that kept the language it was
     * started in would be the defect this test exists for.
     */
    @Test
    fun the_dates_are_said_in_the_phone_s_language() {
        startScreen()

        inPhoneLanguage("en-US") {
            compose.waitUntil(timeoutMillis = LOAD_TIMEOUT_MILLIS) {
                labels?.dueDate(saturday) == "Sat, 05 Sep 2026"
            }
            assertEquals("Sat, 05 Sep 2026", labels?.dueDate(saturday))
        }

        inPhoneLanguage("ru-RU") {
            compose.waitUntil(timeoutMillis = LOAD_TIMEOUT_MILLIS) {
                labels?.dueDate(saturday) == "Сб, 05 сен 2026"
            }
            assertEquals("Сб, 05 сен 2026", labels?.dueDate(saturday))
        }
    }

    /**
     * The colour a profile wears is named in the phone's language.
     *
     * A colour swatch carries no text, so its name is the only thing a screen
     * reader can announce. The names used to be English words written in the
     * theme object, so a Russian phone said "Цвет Blue" - half in one
     * language, half in the other. The words are the bundle's now, and the
     * phone reads them through its own resource environment.
     */
    @Test
    fun the_colour_names_are_said_in_the_phone_s_language() {
        startSwatches()

        inPhoneLanguage("en-US") {
            compose.onNodeWithContentDescription("Colour Blue").assertExists()
        }

        inPhoneLanguage("ru-RU") {
            compose.onNodeWithContentDescription("Цвет Синий").assertExists()
        }
    }

    /**
     * The warning that a deletion cannot be taken back is in the phone's
     * language too - the same sentence every destructive confirmation says.
     */
    @Test
    fun the_delete_warning_is_said_in_the_phone_s_language() {
        startDeleteDialog()

        inPhoneLanguage("en-US") {
            compose.onNodeWithText("This action cannot be undone.").assertExists()
        }

        inPhoneLanguage("ru-RU") {
            compose.onNodeWithText("Это действие нельзя отменить.").assertExists()
        }
    }

    /**
     * The colour swatches, drawn where the words are read.
     *
     * The version is read inside the `key`, so a change of the phone's
     * configuration makes the swatches read their words again - in the
     * environment that is in force now, not the one they were in before.
     */
    private fun startSwatches() {
        compose.setContent {
            key(version.value) {
                ProfileColorSwatches(selectedIndex = 7, onSelect = {})
            }
        }
        compose.waitForIdle()
    }

    /** The delete confirmation, drawn where the words are read. */
    private fun startDeleteDialog() {
        compose.setContent {
            key(version.value) {
                NoteDeleteConfirmationSheet(onConfirm = {}, onDismiss = {})
            }
        }
        compose.waitForIdle()
    }

    /**
     * The screen the assertions are about.
     *
     * The words are read where the screen draws them, so the screen is what the
     * test reads them from. The version is read inside the `key`, so a change
     * of the phone's configuration makes the screen read its words again — in
     * the environment that is in force now, not the one it was in before.
     */
    private fun startScreen() {
        compose.setContent {
            key(version.value) {
                environment = rememberAppResourceEnvironment()
                labels = rememberDateLabels()
            }
        }
        compose.waitForIdle()
    }

    /**
     * The phone's language, changed the way the platform changes it.
     *
     * The locale list is the device's own list of languages, and the
     * configuration is the one the resources are read in; the app's resource
     * environment follows them. Both are put back in a `finally`: a failed
     * assertion must not leave the phone speaking Russian for the tests that
     * follow.
     *
     * The screen runs again under the new configuration before the body is
     * called — the words a screen shows are read where it draws them, so a
     * screen that did not run again would still be showing the old language.
     */
    @Suppress("DEPRECATION") // The platform's own way to change a process's resource configuration.
    private fun inPhoneLanguage(
        tag: String,
        body: () -> Unit,
    ) {
        val resources = compose.activity.resources
        val savedConfiguration = Configuration(resources.configuration)
        val savedMetrics = resources.displayMetrics
        val savedLocaleList = LocaleList.getDefault()
        val savedLocale = Locale.getDefault()
        try {
            val localeList = LocaleList.forLanguageTags(tag)
            val configuration = Configuration(resources.configuration).apply { setLocales(localeList) }
            resources.updateConfiguration(configuration, savedMetrics)
            LocaleList.setDefault(localeList)
            Locale.setDefault(localeList[0])

            // The platform took it. Without this the assertions below would be
            // about a phone that is still in the old language, and the test
            // would pass for the wrong reason.
            val current = LocaleList.getDefault()
            assertTrue("the device has no locale list", current.isEmpty.not())
            assertEquals(localeList[0].language, current[0].language)
            assertEquals(localeList[0].language, resources.configuration.locales[0].language)
            assertEquals(localeList[0].language, Locale.getDefault().language)

            compose.runOnIdle { version.value += 1 }
            compose.waitForIdle()

            body()
        } finally {
            resources.updateConfiguration(savedConfiguration, savedMetrics)
            LocaleList.setDefault(savedLocaleList)
            Locale.setDefault(savedLocale)
        }
    }

    /** The greeting, said in the environment the screen is in. */
    private fun greeting(): String =
        runBlocking {
            BundleGreetingLocalizer.localize(Greeting.Morning, currentEnvironment())
        }

    /** The undo offer the screen shows, built by the production builder. */
    private fun undoOffer(): Notification.Undo? =
        runBlocking {
            TaskDetailUiEvent
                .UndoDeleteSeries(taskIds = emptyList(), dates = 3)
                .toUndoNotification(
                    environment = currentEnvironment(),
                    onRestore = {},
                    onDeclined = {},
                )
        }

    /** The environment the screen read; the screen has read one by now. */
    private fun currentEnvironment(): ResourceEnvironment =
        requireNotNull(environment) { "the screen read no resource environment" }

    private companion object {
        /** How long the bundle may take to be read on a device. */
        const val LOAD_TIMEOUT_MILLIS = 10_000L
    }
}
