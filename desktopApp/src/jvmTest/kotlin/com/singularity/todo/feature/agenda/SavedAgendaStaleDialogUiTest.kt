@file:OptIn(ExperimentalTestApi::class)

package com.singularity.todo.feature.agenda

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.agenda.domain.model.SavedAgendaView
import com.singularity.todo.feature.agenda.domain.port.SavedAgendaViewsRepository
import com.singularity.todo.feature.agenda.presentation.nav.PreviewAgendaNavigator
import com.singularity.todo.feature.agenda.presentation.screen.SavedAgendaListScreen
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeSavedAgendaViewsRepository
import com.singularity.todo.test.helpers.ScreenWithOwners
import com.singularity.todo.test.helpers.assertTagDisplayed
import com.singularity.todo.test.helpers.assertTextDisplayed
import com.singularity.todo.test.helpers.assertTextNotExists
import com.singularity.todo.test.helpers.awaitTagGone
import com.singularity.todo.test.helpers.buildDesktopAppKoin
import com.singularity.todo.test.helpers.clickTagFirst
import com.singularity.todo.test.helpers.clickText
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import org.junit.jupiter.api.Tag
import org.koin.compose.KoinIsolatedContext
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The saved agenda list, mounted, with a dialog that comes back from a rebuild.
 *
 * ## What this pins
 *
 * A restored dialog names a view that may be gone — deleted on another device
 * while this one was away. A list that has been read and does not carry the
 * view is an answer, and the dialog closes itself rather than ask a person to
 * delete something that is not there.
 *
 * A list that has not been read is not an answer, and the dialog waits for it.
 * That half is what the second test is about: the same rebuild, with the view
 * still there, and the dialog still on screen. Without it, a dialog that never
 * came back at all would pass the first test.
 *
 * ## What is mounted
 *
 * The screen itself, with the ViewModel it resolves through Koin and the
 * repository behind it — the list is read from there, so the list the dialog
 * is checked against is the one the screen really has.
 */
@Tag("slow")
@Tag("slow:compose")
class SavedAgendaStaleDialogUiTest {
    @Test
    fun `the restored delete dialog closes when the view is gone`() =
        runIsolatedComposeTest {
            val repo = fakeRepo()
            var registry by
                mutableStateOf(SaveableStateRegistry(restoredValues = null, canBeSaved = { true }))
            var mounted by mutableStateOf(true)

            setContent {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                    KoinIsolatedContext(appFor(repo)) {
                        ScreenWithOwners {
                            PreviewAgendaNavigator {
                                if (mounted) {
                                    SavedAgendaListScreen()
                                }
                            }
                        }
                    }
                }
            }
            waitForIdle()

            // A person deletes the view: the dialog asks to confirm.
            assertTagDisplayed(TestTags.savedAgendaCard(VIEW_NAME))
            clickText(OVERFLOW_GLYPH)
            clickTagFirst(TestTags.SAVED_AGENDA_MENU_DELETE)
            assertTagDisplayed(TestTags.Dialog.CONFIRM)

            // What a rebuild hands to the next composition.
            val saved = registry.performSave()
            assertTrue(
                saved.isNotEmpty(),
                "the overlay holder saved nothing — it was downgraded to a plain remember",
            )

            // The composition comes back, and the dialog comes back with it.
            mounted = false
            waitForIdle()
            registry = SaveableStateRegistry(restoredValues = saved, canBeSaved = { true })
            mounted = true
            waitForIdle()
            assertTagDisplayed(TestTags.Dialog.CONFIRM)

            // The view is gone: it was deleted while this composition was away.
            repo.clear()
            waitForIdle()

            // The list has been read and does not carry the view. The dialog
            // closes itself rather than ask a person to delete nothing.
            awaitTagGone(TestTags.Dialog.CONFIRM)
        }

    /**
     * The same rebuild, with the view still there.
     *
     * This is the control for the test above: it says the dialog does come
     * back, so the one that closes is a dialog that closed on purpose and not
     * a dialog that never arrived.
     */
    @Test
    fun `the restored delete dialog stays while the view is there`() =
        runIsolatedComposeTest {
            val repo = fakeRepo()
            var registry by
                mutableStateOf(SaveableStateRegistry(restoredValues = null, canBeSaved = { true }))
            var mounted by mutableStateOf(true)

            setContent {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                    KoinIsolatedContext(appFor(repo)) {
                        ScreenWithOwners {
                            PreviewAgendaNavigator {
                                if (mounted) {
                                    SavedAgendaListScreen()
                                }
                            }
                        }
                    }
                }
            }
            waitForIdle()

            assertTagDisplayed(TestTags.savedAgendaCard(VIEW_NAME))
            clickText(OVERFLOW_GLYPH)
            clickTagFirst(TestTags.SAVED_AGENDA_MENU_DELETE)
            assertTagDisplayed(TestTags.Dialog.CONFIRM)

            val saved = registry.performSave()
            assertTrue(
                saved.isNotEmpty(),
                "the overlay holder saved nothing — it was downgraded to a plain remember",
            )

            // The composition comes back, and the view is still there.
            mounted = false
            waitForIdle()
            registry = SaveableStateRegistry(restoredValues = saved, canBeSaved = { true })
            mounted = true
            waitForIdle()

            // The dialog is back, and the view it names is on the list, so it
            // stays: a person still has something to confirm.
            assertTagDisplayed(TestTags.Dialog.CONFIRM)
        }

    /** The graph the screen resolves its ViewModel and its list from. */
    private fun appFor(repo: FakeSavedAgendaViewsRepository) =
        buildDesktopAppKoin(
            overrides =
                module {
                    single<SavedAgendaViewsRepository> { repo }
                },
        )

    /**
     * The repository the screen reads its list from, with one saved view in it.
     *
     * The view belongs to the user the fake reads its list for, so the screen
     * really sees the row the test talks about.
     */
    private fun fakeRepo(): FakeSavedAgendaViewsRepository {
        val currentUser = FakeProfileAwareCurrentUser()
        val repo = FakeSavedAgendaViewsRepository(currentUser = currentUser)
        repo.upsertSync(viewNamed(VIEW_NAME, currentUser.scopedUserId.value))
        return repo
    }

    /** The saved view the list carries, under the name it is given. */
    private fun viewNamed(
        name: String,
        userId: UserId = UserId("test-user"),
    ): SavedAgendaView =
        SavedAgendaView(
            id = SavedAgendaViewId("view-1"),
            userId = userId,
            name = name,
            sectionsJson = "{}",
            createdAt = Instant.fromEpochSeconds(0),
            updatedAt = Instant.fromEpochSeconds(0),
        )

    /**
     * The restored delete dialog names the view as the list names it now.
     *
     * The view may have been renamed while this composition was away — on
     * another device, or by the person themselves. The dialog asks about the
     * view that is there, so it takes the name from the list; the name that was
     * saved with the dialog is the fallback for a list that has not been read
     * yet, and not the answer for a list that has.
     */
    @Test
    fun `the restored delete dialog names the view as the list names it now`() =
        runIsolatedComposeTest {
            val repo = fakeRepo()
            var registry by
                mutableStateOf(SaveableStateRegistry(restoredValues = null, canBeSaved = { true }))
            var mounted by mutableStateOf(true)

            setContent {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                    KoinIsolatedContext(appFor(repo)) {
                        ScreenWithOwners {
                            PreviewAgendaNavigator {
                                if (mounted) {
                                    SavedAgendaListScreen()
                                }
                            }
                        }
                    }
                }
            }
            waitForIdle()

            assertTagDisplayed(TestTags.savedAgendaCard(VIEW_NAME))
            clickText(OVERFLOW_GLYPH)
            clickTagFirst(TestTags.SAVED_AGENDA_MENU_DELETE)
            assertTagDisplayed(TestTags.Dialog.CONFIRM)

            val saved = registry.performSave()
            assertTrue(
                saved.isNotEmpty(),
                "the overlay holder saved nothing — it was downgraded to a plain remember",
            )

            // The view is renamed while this composition is away.
            mounted = false
            waitForIdle()
            repo.upsertSync(viewNamed(RENAMED_NAME))
            registry = SaveableStateRegistry(restoredValues = saved, canBeSaved = { true })
            mounted = true
            waitForIdle()

            // The dialog asks about the view that is there, so it names it as
            // the list names it now — the name it was saved with is stale.
            assertTextDisplayed("\"$RENAMED_NAME\" will be permanently removed. This cannot be undone.")
            assertTextNotExists(VIEW_NAME)
        }

    private companion object {
        const val VIEW_NAME = "Weekly Review"

        /** The name the view is given while the composition is away. */
        const val RENAMED_NAME = "Renamed While Away"

        /** The glyph the card's overflow menu is drawn as. */
        const val OVERFLOW_GLYPH = "⋮"
    }
}
