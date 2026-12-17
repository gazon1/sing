package com.singularity.todo.feature.tasks

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.singularity.todo.arch.SourceScan
import com.singularity.todo.core.draft.DataStoreDraftStore
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.core.text.FieldOwnedText
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import com.singularity.todo.feature.tasks.domain.state.DraftAttachment
import com.singularity.todo.feature.tasks.domain.state.DraftChecklistItem
import com.singularity.todo.feature.tasks.domain.state.DueDateOption
import com.singularity.todo.feature.tasks.domain.state.TaskDraft
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * A draft that was written by an older build, read by this one.
 *
 * ## Why a checked-in fixture
 *
 * The draft is the only thing the user typed that survives the app being closed,
 * and the shape of it is a contract with every build that wrote one. A contract
 * that is only asserted against a draft the *current* build produced proves
 * nothing: it says the current shape reads back, which was never in doubt.
 *
 * So the payload that matters is checked in as a file — a draft as it was written
 * before the rich editor, the estimate row, the checklist and the attachments
 * existed — and it is read with the production decoder
 * ([TaskDraft.serializer] over [StableJson]), not with a decoder of the test's
 * own making.
 *
 * ## The policy for a payload that cannot be read
 *
 * A draft that cannot be decoded is **dropped**, and the editor opens empty. It is
 * not an error the user has to read, and it is not a crash: the draft lives in the
 * preferences `DataStore`, outside the database, and a payload that cannot be
 * decoded cannot have reached the database anyway. The policy is stated here and
 * tested below, because a policy nobody can read is a policy nobody keeps.
 */
@Tag("fast")
class TaskDraftPersistenceTest {
    /**
     * The legacy payload reads back with the fields it was written with.
     *
     * The fields that did not exist when the payload was written get their
     * defaults — the draft opens with the text the user typed and nothing else.
     */
    @Test
    fun `the legacy payload reads back with the fields it was written with`() {
        val draft = decode(fixture("task-draft-legacy.json"))

        assertNotNull(draft, "a payload written by an older build must still read")
        assertEquals("Buy milk", draft.title.text, "the title the user typed")
        assertEquals("Two litres, the whole-fat one", draft.description.text, "the description the user typed")
        assertEquals(
            TaskPriority.Medium,
            draft.priority,
            "the priority the user picked",
        )
        assertEquals(
            DueDateOption.Custom(LocalDate(2026, 10, 5), "2026-10-05"),
            draft.dueDate,
            "the date the user picked",
        )
        assertEquals("project-1", draft.projectId, "the project the draft was started in")
        assertEquals(listOf("tag-1"), draft.tagIds, "the tags the draft was started with")
        assertEquals(16711680L, draft.accentColor, "the accent colour the user picked")
        assertEquals(false, draft.isPinned, "the pin state")
    }

    /**
     * The fields the legacy payload does not carry get their defaults.
     *
     * A field that did not exist cannot be in the payload, and a build that reads
     * it must not invent a value for it: the rich text is empty, there are no
     * extra dates, no estimate, no rule, no checklist and no attachments.
     */
    @Test
    fun `the fields the legacy payload does not carry get their defaults`() {
        val draft = decode(fixture("task-draft-legacy.json"))

        assertNotNull(draft, "a payload written by an older build must still read")
        assertEquals("", draft.descriptionHtml.text, "the rich description did not exist yet")
        assertEquals(emptyList(), draft.extraDueDates, "the extra dates did not exist yet")
        assertNull(draft.estimateMinutes, "the estimate did not exist yet")
        assertNull(draft.recurrence, "the repeat rule did not exist yet")
        assertEquals(emptyList(), draft.checklist, "the checklist did not exist yet")
        assertEquals(emptyList(), draft.attachments, "the attachments did not exist yet")
        assertNull(draft.dueTime, "the time of day was not set")
        assertEquals(DueDateOption.None, draft.startDate, "the start date was not set")
        assertEquals(DueDateOption.None, draft.endDate, "the end date was not set")
        assertNull(draft.emoji, "the emoji was not set")
    }

    /**
     * The draft this build writes reads back from the store that holds it.
     *
     * The round trip goes through the real store — the `DataStore`-backed one over
     * a real file — because the shape on the disk is the contract, and a store
     * that keeps the drafts in a map of its own would say nothing about it.
     */
    @Test
    fun `the draft this build writes reads back from the store that holds it`(
        @TempDir dir: File,
    ) = runTest {
        val storeScope = CoroutineScope(SupervisorJob() + testScheduler)
        try {
            val dataStore =
                PreferenceDataStoreFactory.create(scope = storeScope) {
                    File(dir, "drafts.preferences_pb")
                }
            val store = DataStoreDraftStore(dataStore)
            val draft = currentDraft()

            store.save(KEY, draft, TaskDraft.serializer())

            assertEquals(
                draft,
                store.load(KEY, TaskDraft.serializer()),
                "the draft the editor holds must be the draft the store holds",
            )
        } finally {
            storeScope.cancel()
        }
    }

    /**
     * A payload that is not JSON is dropped, and nothing fails.
     *
     * The policy: the editor opens with an empty draft. The draft is a convenience
     * — the user can type the text again — and a broken one is not worth an error
     * dialog on the way into the editor.
     */
    @Test
    fun `a payload that is not JSON is dropped and nothing fails`(
        @TempDir dir: File,
    ) = runTest {
        val storeScope = CoroutineScope(SupervisorJob() + testScheduler)
        try {
            val dataStore =
                PreferenceDataStoreFactory.create(scope = storeScope) {
                    File(dir, "drafts.preferences_pb")
                }
            val store = DataStoreDraftStore(dataStore)
            dataStore.edit { it[stringPreferencesKey(KEY)] = fixture("task-draft-malformed.json") }

            assertNull(
                store.load(KEY, TaskDraft.serializer()),
                "a payload that cannot be read is dropped, not returned as an empty draft",
            )
        } finally {
            storeScope.cancel()
        }
    }

    /**
     * A payload this build does not understand is dropped as well.
     *
     * The payload carries a priority that no longer exists — a build that knew it
     * wrote it. Reading it as something else would restore a draft the user never
     * wrote, so it is dropped like any other unreadable payload.
     */
    @Test
    fun `a payload this build does not understand is dropped`(
        @TempDir dir: File,
    ) = runTest {
        val storeScope = CoroutineScope(SupervisorJob() + testScheduler)
        try {
            val dataStore =
                PreferenceDataStoreFactory.create(scope = storeScope) {
                    File(dir, "drafts.preferences_pb")
                }
            val store = DataStoreDraftStore(dataStore)
            dataStore.edit { it[stringPreferencesKey(KEY)] = fixture("task-draft-unsupported.json") }

            assertNull(
                store.load(KEY, TaskDraft.serializer()),
                "a payload that names a value this build does not know cannot be restored faithfully",
            )
        } finally {
            storeScope.cancel()
        }
    }

    /**
     * A field this build does not know is ignored, and the draft still reads.
     *
     * The other direction of the same contract: a build that *adds* a field must
     * not make the drafts of the older builds unreadable. The decoder tolerates
     * unknown fields, so an older payload reads and the newer fields get their
     * defaults.
     */
    @Test
    fun `a field this build does not know is ignored and the draft still reads`() {
        val payload =
            """{"title":"Buy milk","description":"","aFieldThisBuildDoesNotKnow":42}"""

        val draft = decode(payload)

        assertNotNull(draft, "a payload with an mortar-unknown field must still read")
        assertEquals("Buy milk", draft.title.text)
    }

    /** The payload as it is checked in. */
    private fun fixture(name: String): String = SourceScan.jvmTestResourcesRoot().resolve("drafts/$name").readText()

    /** The payload read with the production decoder. */
    private fun decode(payload: String): TaskDraft? =
        runCatching { StableJson.decodeFromString(TaskDraft.serializer(), payload) }.getOrNull()

    /** A draft as this build writes it — every field set. */
    private fun currentDraft(): TaskDraft =
        TaskDraft(
            title = FieldOwnedText.empty().seeded("Buy milk"),
            description = FieldOwnedText.empty().seeded("Two litres"),
            descriptionHtml = FieldOwnedText.empty().seeded("<p>Two litres</p>"),
            priority = TaskPriority.High,
            dueDate = DueDateOption.Custom(LocalDate(2026, 10, 5), "2026-10-05"),
            extraDueDates = listOf(LocalDate(2026, 10, 12)),
            dueTime = LocalTime(9, 30),
            accentColor = 16711680,
            emoji = "🥛",
            projectId = "project-1",
            tagIds = listOf("tag-1"),
            isPinned = true,
            estimateMinutes = 45,
            checklist =
                listOf(
                    DraftChecklistItem(
                        id = "item-1",
                        text = "Ask for the receipt",
                        isChecked = false,
                    ),
                ),
            attachments =
                listOf(
                    DraftAttachment(
                        url = "https://example.invalid/list",
                        title = "List",
                    ),
                ),
        )

    private companion object {
        const val KEY = "task_create_draft"
    }
}
