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
 * - a draft is found again by the profile that wrote it, and is not found by
 *   another one — that is what the app's store being the *scoped* one looks
 *   like from the outside;
 * - switching the profile moves the draft with the profile: the other profile
 *   does not see it, and the profile it belongs to sees it again;
 * - clearing the editor's drafts does not take the settings with them — the
 *   drafts share a file with the app's preferences.
 *
 * Nothing here asks *how* a draft is stored: the keys a store happens to use
 * are the store's own business, and a test that pins them breaks when the
 * storage changes without the app's behaviour changing. What is asked is what
 * the app does with the drafts it can reach.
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
    /**
     * The store the application hands out is the scoped one.
     *
     * The proof is behavioural on purpose. The bare DataStore-backed store
     * shares one namespace between everybody, so a draft written under one
     * profile would be restored under another. The app's store does not do
     * that — and the round trip before the switch is what tells "scoped" from
     * "broken": a store that returned nothing at all would satisfy an
     * isolation assertion on its own.
     */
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

            // The wait is on the state the contract names, not on a delay: the
            // scoped identity is allowed to lag the switch by a dispatch, and the
            // timeout is only there so a broken graph fails instead of hanging.
            withTimeout(30.seconds) {
                identity.scopedUserId.first { it.value != before }
            }

            assertNull(
                store.load(EDITOR_KEY, TaskDraft.serializer()),
                "a draft of one profile must not be restored in another — the profile " +
                    "is part of the identity, and the identity is what keeps them apart",
            )

            profiles.switchTo(ProfileId.default).getOrThrow()
            withTimeout(30.seconds) {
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

            // A draft under every key the editor restores from: a clear that
            // reaches one of them and not the others leaves the user with a
            // draft the editor still restores after a reset.
            EDITOR_KEYS.forEach { key ->
                store.save(key, draft(), TaskDraft.serializer())
            }
            preferences.edit { it[UNRELATED_SETTING] = "37" }

            TaskDraftKeys.EDITOR_RESTORE_PREFIXES.forEach { prefix ->
                store.clearPrefix(prefix)
            }

            EDITOR_KEYS.forEach { key ->
                assertNull(
                    store.load(key, TaskDraft.serializer()),
                    "the draft at $key must be gone after the editor's prefixes are cleared",
                )
            }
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
