package com.singularity.todo

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.singularity.todo.core.draft.DraftStore
import com.singularity.todo.core.repository.CurrentUserContext
import com.singularity.todo.core.text.FieldOwnedText
import com.singularity.todo.feature.profile.Profile
import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.feature.profile.domain.port.ProfileRepository
import com.singularity.todo.feature.tasks.domain.model.TaskDraftKeys
import com.singularity.todo.feature.tasks.domain.state.TaskDraft
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import org.koin.core.Koin
import org.koin.dsl.koinApplication
import java.io.File
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * The draft store the application actually hands out.
 *
 * ## What is asked here
 *
 * The port used to be bound twice — the bare DataStore-backed store and the
 * user-scoped wrapper — and Koin resolved the duplicate by overriding the
 * first with the second, silently. The wrapper was therefore never built, a
 * draft written by one profile was restored by the next one, and nothing
 * said so: both bindings compiled, both were "the draft store", and the order
 * of the module list decided which one won.
 *
 * So this test asks the only question a user of the app can ask: what does
 * the store the application resolves actually do?
 *
 * - a draft lands in the namespace of the identity that wrote it, so the
 *   store the app got is the scoped one and not the bare one;
 * - a draft of one profile is not restored in another, and switching the
 *   profile moves the namespace;
 * - clearing the editor's drafts does not take the settings with them — the
 *   drafts share a file with the app's preferences.
 *
 * ## The graph is the production one
 *
 * The modules are the desktop application's own, in the application's own
 * order: desktopAppModules is what the launcher calls, so a graph built here
 * is the graph the application builds. The only difference is the root the
 * platform module is given — a temporary directory, so nothing touches the
 * developer's home.
 */
@Tag("fast")
class DraftStoreGraphTest {
    @Test
    @Suppress("NoRunBlocking") // JVM test: the draft store is a suspend API.
    fun `the application hands out a draft store scoped to the current identity`(
        @TempDir tempRoot: Path,
    ) = runBlocking {
        withGraph(tempRoot.toFile()) { koin ->
            val store = koin.get<DraftStore>()
            val identity =
                koin
                    .get<CurrentUserContext>()
                    .scopedUserId.value.value

            store.save(EDITOR_KEY, draft(), TaskDraft.serializer())

            val keys =
                koin
                    .get<DataStore<Preferences>>()
                    .data
                    .first()
                    .asMap()
                    .keys
                    .map { it.name }

            assertTrue(
                keys.contains("$identity:$EDITOR_KEY"),
                "the draft must be stored under the identity that wrote it — the app " +
                    "got $keys, and the draft is nowhere in the identity's namespace",
            )
            assertFalse(
                keys.contains(EDITOR_KEY),
                "the draft must not be stored under its bare name — that is what the " +
                    "un-scoped store does, and it is the store whose namespace every " +
                    "profile shares: $keys",
            )
        }
    }

    @Test
    @Suppress("NoRunBlocking") // JVM test: the draft store is a suspend API.
    fun `a draft of one profile is not restored in another`(
        @TempDir tempRoot: Path,
    ) = runBlocking {
        withGraph(tempRoot.toFile()) { koin ->
            val store = koin.get<DraftStore>()
            val identity = koin.get<CurrentUserContext>()
            val profiles = koin.get<ProfileRepository>()

            val before = identity.scopedUserId.value.value
            store.save(EDITOR_KEY, draft(), TaskDraft.serializer())
            assertEquals(
                "mine",
                store.load(EDITOR_KEY, TaskDraft.serializer())?.title?.text,
                "the draft must be readable before the profile switch — a draft that " +
                    "was never written proves nothing about the switch",
            )

            val work = ProfileId("work")
            // The default profile is seeded the way the application seeds it, so
            // the switch back has a profile to switch to.
            profiles.ensureDefaults()
            profiles
                .create(
                    Profile(
                        id = work,
                        name = "Work",
                        emoji = "W",
                        colorIdx = 1,
                        isDefault = false,
                        createdAt = Instant.fromEpochMilliseconds(0),
                        updatedAt = Instant.fromEpochMilliseconds(0),
                    ),
                ).getOrThrow()
            profiles.switchTo(work).getOrThrow()

            withTimeout(10.seconds) {
                identity.scopedUserId.first { it.value != before }
            }

            assertNull(
                store.load(EDITOR_KEY, TaskDraft.serializer()),
                "a draft of one profile must not be restored in another — the profile " +
                    "is part of the identity, and the identity is what keeps them apart",
            )

            profiles.switchTo(ProfileId.default).getOrThrow()
            withTimeout(10.seconds) {
                identity.scopedUserId.first { it.value == before }
            }

            assertNotNull(
                store.load(EDITOR_KEY, TaskDraft.serializer()),
                "the draft of a profile is still there when that profile comes back — " +
                    "the switch moved the namespace, it did not delete anything",
            )
        }
    }

    @Test
    @Suppress("NoRunBlocking") // JVM test: the draft store is a suspend API.
    fun `clearing the editor drafts leaves the app's other preferences alone`(
        @TempDir tempRoot: Path,
    ) = runBlocking {
        withGraph(tempRoot.toFile()) { koin ->
            val store = koin.get<DraftStore>()
            val preferences = koin.get<DataStore<Preferences>>()

            store.save(EDITOR_KEY, draft(), TaskDraft.serializer())
            preferences.edit { it[UNRELATED_SETTING] = "37" }

            TaskDraftKeys.EDITOR_RESTORE_PREFIXES.forEach { prefix ->
                store.clearPrefix(prefix)
            }

            assertNull(
                store.load(EDITOR_KEY, TaskDraft.serializer()),
                "the editor's draft must be gone after the editor's prefixes are cleared",
            )
            assertEquals(
                "37",
                preferences.data.first()[UNRELATED_SETTING],
                "the drafts share a file with the app's settings — clearing them by " +
                    "name must not take the settings with them",
            )
        }
    }

    @Test
    fun `every editor draft key is covered by the cleanup list`() {
        val uncovered =
            EDITOR_KEYS.filter { key ->
                TaskDraftKeys.EDITOR_RESTORE_PREFIXES.none { prefix -> key.startsWith(prefix) }
            }

        assertTrue(
            uncovered.isEmpty(),
            "the editor restores drafts from $uncovered, and the cleanup list does " +
                "not reach them — a draft the editor still restores after a reset is " +
                "a draft the user thought was gone",
        )
    }

    /**
     * The cleanup list names the editor's drafts and nothing else.
     *
     * The other direction: a prefix the editor does not write under is a prefix
     * whose clear reaches whatever else lives in the file — and what else lives
     * there is the app's own settings.
     */
    @Test
    fun `the cleanup list names the editor's drafts and nothing else`() {
        val foreign =
            TaskDraftKeys.EDITOR_RESTORE_PREFIXES.filter { prefix ->
                EDITOR_KEYS.none { key -> key == prefix || key.startsWith(prefix) }
            }

        assertTrue(
            foreign.isEmpty(),
            "the cleanup list names $foreign, which is not a namespace the editor " +
                "writes under — a clear that reaches it reaches whatever else lives " +
                "in the file, and the app's settings live there too",
        )
    }

    // ─── The application graph ──────────────────────────────────────────────────

    /**
     * The application graph, built the way the application builds it.
     *
     * The module set is computed at runtime, so the compile-time graph check
     * cannot see it — the same accepted tradeoff DomainGraphResolutionTest takes.
     * The runtime validation is what replaces it here.
     */
    private suspend fun withGraph(
        applicationRoot: File,
        assertion: suspend (Koin) -> Unit,
    ) {
        val app =
            koinApplication {
                @Suppress("KoinCompilationForInternal")
                modules(desktopAppModules(applicationRoot))
            }
        try {
            assertion(app.koin)
        } finally {
            app.close()
        }
    }

    private companion object {
        /** The editor's own draft key — the one the create editor reads and writes. */
        const val EDITOR_KEY = TaskDraftKeys.TASK_CREATE

        /** A setting of the app's own, standing in for the preferences beside the drafts. */
        val UNRELATED_SETTING = stringPreferencesKey("staleness_threshold_days")

        /** Every draft key the editor restores from, as the app names them. */
        val EDITOR_KEYS =
            listOf(
                TaskDraftKeys.TASK_CREATE,
                TaskDraftKeys.CALENDAR_MULTI_DATE,
                TaskDraftKeys.AGENDA_MULTI_DATE,
                TaskDraftKeys.agendaSection("inbox"),
            )
    }

    /** A draft with just enough content to be written and read back. */
    private fun draft(): TaskDraft = TaskDraft(title = FieldOwnedText.empty().seeded("mine"))
}
