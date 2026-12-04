package com.singularity.todo.feature.flows.calendar

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.test.helpers.clickContentDescriptionScrolled
import com.singularity.todo.test.helpers.clickSettingsTab
import com.singularity.todo.test.helpers.clickTag
import com.singularity.todo.test.helpers.clickTagScrolled
import com.singularity.todo.test.helpers.openDrawer
import com.singularity.todo.test.helpers.runDesktopAppTest
import com.singularity.todo.test.helpers.scrollToTag
import com.singularity.todo.test.helpers.typeIntoTag
import org.junit.jupiter.api.Tag
import kotlin.test.Test

/**
 * The Google Cloud client id, from the field to the save.
 *
 * The client id field is *bridged*: the field pushes its text upstream
 * asynchronously, and the ViewModel holds it as a draft. The save writes the draft,
 * so a save that runs before the last push writes the text from before it — the id
 * the user pasted is the id that is stored, or it is the id as it stood a beat
 * earlier. The screen flushes the field before it saves, and this test is what says
 * that the flush happens before the write rather than after it.
 *
 * The observable is the panel itself: while no client id is configured, the Google
 * section says so, and the sentence disappears once the ViewModel holds a configured
 * id. A save that wrote an empty draft would leave the sentence where it is.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("slow")
@Tag("slow:compose")
class CalendarSyncClientIdFlushTest {
    @Test
    fun the_client_id_reaches_the_view_model_before_the_save() =
        runDesktopAppTest {
            openDrawer()
            clickContentDescriptionScrolled("Settings")
            clickSettingsTab("Calendar")
            // The client id belongs to the Google half; the system half says it
            // cannot work on this platform.
            clickTag(TestTags.CalendarSync.providerSegment("Google Calendar"))

            scrollToTag(TestTags.CalendarSync.GOOGLE_CLIENT_ID_INPUT)
            typeIntoTag(TestTags.CalendarSync.GOOGLE_CLIENT_ID_INPUT, "client-id-123")
            clickTagScrolled(TestTags.CalendarSync.GOOGLE_CLIENT_ID_SAVE)

            waitUntil(
                timeoutMillis = 5_000,
                conditionDescription = "the configured client id reaches the ViewModel",
            ) {
                onAllNodesWithText(NO_CLIENT_ID_WARNING).fetchSemanticsNodes().isEmpty()
            }
        }

    private companion object {
        /** What the Google section says while no client id is configured. */
        const val NO_CLIENT_ID_WARNING =
            "Add your Google Cloud client id above and save it to connect an account."
    }
}
