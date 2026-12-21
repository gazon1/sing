@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.singularity.todo.feature.tasks.presentation.screen

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import com.singularity.todo.core.ui.components.Notification
import com.singularity.todo.core.ui.rememberCurrentResourceEnvironment
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.domain.state.TaskDetailUiEvent
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import org.junit.jupiter.api.Tag
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The undo offer follows the language of the screen that shows it.
 *
 * The offer is built when the event arrives, off the composition, and it is
 * read in the environment the screen is in. The screen's collector does not
 * restart when the language changes — a restart would drop an event that
 * arrived in between — so the environment it reads has to be the current one.
 * A value captured when the collector started would say the next offer in the
 * language the screen was in when it started.
 *
 * The harness below is the screen's own arrangement: the production
 * environment source, the production collector shape, and the production
 * builder. What is under test is the chain — the environment the composition is
 * in now, the collector that keeps running, and the words that are read in it.
 */
@Tag("fast")
class UndoOfferLanguageTest {
    /**
     * The offer is said in the language the screen is drawn in.
     */
    @Test
    fun `the offer is said in the language of the screen`() =
        runIsolatedComposeTest {
            val events = Channel<TaskDetailUiEvent>(Channel.BUFFERED)
            val flow = events.receiveAsFlow()
            var offer: Notification.Undo? = null
            setContent { UndoHarness(flow, mutableStateOf(0)) { offer = it } }
            waitForIdle()

            events.send(seriesDeleted(dates = 2))
            waitUntil { offer != null }

            assertEquals("Series deleted · 2 dates", offer?.title)
            assertEquals("Undo", offer?.actionLabel)
        }

    /**
     * The offer follows the language when the language changes under the
     * running screen.
     *
     * The collector is not restarted — the same one, the same screen — and the
     * offer that arrives after the change is said in the new language. The
     * change back is the other half: a screen that follows the language one way
     * only is half fixed.
     */
    @Test
    fun `the offer follows the language when it changes under the running screen`() =
        runIsolatedComposeTest {
            val events = Channel<TaskDetailUiEvent>(Channel.BUFFERED)
            val flow = events.receiveAsFlow()
            val version = mutableStateOf(0)
            var offer: Notification.Undo? = null
            setContent { UndoHarness(flow, version) { offer = it } }
            waitForIdle()

            events.send(seriesDeleted(dates = 2))
            waitUntil { offer != null }
            assertEquals("Series deleted · 2 dates", offer?.title)

            // The language changes under the running screen. The locale is put
            // back in a finally: a failed assertion must not leave the JVM
            // speaking Russian for the tests that follow.
            val original = Locale.getDefault()
            try {
                Locale.setDefault(Locale.forLanguageTag("ru"))
                version.value = 1
                waitForIdle()

                events.send(seriesDeleted(dates = 2))
                waitUntil { offer?.title == "Серия удалена · 2 даты" }

                assertEquals("Серия удалена · 2 даты", offer?.title)
                assertEquals("Отменить", offer?.actionLabel)

                // And back to the language the screen started in.
                Locale.setDefault(Locale.forLanguageTag("en"))
                version.value = 2
                waitForIdle()

                events.send(seriesDeleted(dates = 2))
                waitUntil { offer?.title == "Series deleted · 2 dates" }

                assertEquals("Series deleted · 2 dates", offer?.title)
                assertEquals("Undo", offer?.actionLabel)
            } finally {
                Locale.setDefault(original)
            }
        }

    /** The series deletion the offer is built from. */
    private fun seriesDeleted(dates: Int) =
        TaskDetailUiEvent.UndoDeleteSeries(taskIds = listOf(TaskId("t1")), dates = dates)

    /**
     * The screen's arrangement, in a harness: the production environment, the
     * production collector shape, the production builder.
     *
     * The version is read so that the harness runs again when the test changes
     * the language: the environment is read in the composition, and a
     * composition that does not run again does not see the new locale.
     */
    @Composable
    private fun UndoHarness(
        events: Flow<TaskDetailUiEvent>,
        languageVersion: State<Int>,
        onOffer: (Notification.Undo) -> Unit,
    ) {
        Text(languageVersion.value.toString())

        val environment = rememberCurrentResourceEnvironment()
        val restored = remember { mutableListOf<TaskDetailIntent.Domain>() }
        val declined = remember { mutableStateOf(0) }
        LaunchedEffect(events) {
            events.collect { event ->
                val offer =
                    event.toUndoNotification(
                        environment = environment.value,
                        onRestore = { restored += it },
                        onDeclined = { declined.value++ },
                    )
                if (offer != null) {
                    onOffer(offer)
                }
            }
        }
    }
}
