@file:OptIn(ExperimentalTestApi::class)

package com.singularity.todo.feature.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performTextInput
import com.singularity.todo.core.backup.BackupRepository
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.nav.LocalAppNavigator
import com.singularity.todo.feature.nav.NavCallbacks
import com.singularity.todo.feature.notes.domain.port.NotesRepository
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tags.TagsRepository
import com.singularity.todo.feature.tags.domain.model.TagGroup
import com.singularity.todo.feature.tags.domain.model.TagGroupId
import com.singularity.todo.feature.tags.domain.port.TagGroupRepository
import com.singularity.todo.test.fakes.FakeBackupRepository
import com.singularity.todo.test.fakes.FakeNotesRepository
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeTagGroupRepository
import com.singularity.todo.test.fakes.FakeTagsRepository
import com.singularity.todo.test.fakes.TestUsers
import com.singularity.todo.test.helpers.assertTextDisplayed
import com.singularity.todo.test.helpers.buildDesktopAppKoin
import com.singularity.todo.test.helpers.clickContentDescriptionScrolled
import com.singularity.todo.test.helpers.clickSettingsTab
import com.singularity.todo.test.helpers.clickTag
import com.singularity.todo.test.helpers.clickText
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import org.junit.jupiter.api.Tag
import org.koin.compose.KoinIsolatedContext
import org.koin.core.module.Module
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.time.Instant

private typealias DomainTag = com.singularity.todo.feature.tags.Tag

/** The user the seeded fixtures belong to — the fakes scope every row by it. */
private val USER_ID = TestUsers.DEFAULT

private val EPOCH = Instant.fromEpochMilliseconds(0)

/**
 * The three entry points, seen the way the settings host sees them.
 *
 * Each feature publishes an entry point into the Settings destination and
 * keeps its own ViewModel and wiring behind it (ADR
 * `2026-12-13-the-settings-host-composes-features-through-their-entry-points`).
 * The preview proves that a *substituted* section draws without a graph; it
 * says nothing about the production path, where the host composes the real
 * entry point and the real entry point resolves its own ViewModel.
 *
 * That path is what this test drives. The production [SettingsScreen] is
 * mounted on a test Koin graph, the user picks a section in the rail, and the
 * section's own screen answers: the backup screen's own buttons, the tags
 * list with its own add dialog, the tag groups list with its own delete
 * confirmation. What is checked is what the user sees after the press — not
 * which ViewModel was resolved, not how many nodes the tree has, and not the
 * order of any internal call.
 *
 * The gap this closes is a wiring that works on its own and stops working
 * through the host: an entry point that resolves its ViewModel from a scope
 * the host does not provide, or a host that never composes the entry point at
 * all. Both pass a per-feature test and fail here.
 *
 * The graph is per-test and holds fakes only: no database, no file system, no
 * network, no clock the test reads. The fixtures are seeded by hand, so what
 * the screen shows is what the test put there.
 */
@Tag("slow")
@Tag("slow:compose")
class SettingsEntryPointsIntegrationTest {
    @Test
    fun `the user reaches every feature section through the settings host`() =
        runIsolatedComposeTest(width = 1024, height = 1400) {
            val currentUser = FakeProfileAwareCurrentUser()
            setContent {
                // The shell provides the navigator to every screen it draws, and
                // the tags section draws the quick capture of a note, which
                // opens the note it wrote through it. The host under test is
                // mounted on its own, so the navigator is provided here the way
                // the shell provides it.
                CompositionLocalProvider(
                    LocalAppNavigator provides
                        NavCallbacks(
                            navigate = {},
                            goBack = {},
                            close = {},
                        ),
                ) {
                    KoinIsolatedContext(buildDesktopAppKoin(overrides = featureFakes(currentUser))) {
                        SettingsScreen()
                    }
                }
            }

            // ── Backup ───────────────────────────────────────────────────────
            // The host composes the backup feature's entry point, and the
            // backup screen draws: its own title, its own empty list, its own
            // controls. The action is the user's — asking the device to back
            // itself up opens the feature's own confirmation, which the user
            // dismisses. Nothing here reaches the file system: the dialog is
            // opened and closed, never confirmed.
            clickSettingsTab(SettingsTab.Backup.name)
            assertTextDisplayed("Backup & Restore")
            assertTextDisplayed("No backups yet")
            clickText("Let this device back up on its own")
            assertTextDisplayed("Back up on its own")
            clickText("Cancel")

            // ── Tags ─────────────────────────────────────────────────────────
            // The tags entry point brings its own list: the seeded tag is on
            // the card, and the add dialog the user opens writes a new tag
            // that the list then shows.
            clickSettingsTab(SettingsTab.Tags.name)
            assertTextDisplayed("Errands")
            clickTag(TestTags.TAGS_FAB)
            assertTextDisplayed("New Tag")
            // The tag dialog's name field, not the quick capture's field that
            // the tags section draws above the list: both take text, and the
            // dialog's field is the one the tag is written through.
            onNode(hasSetTextAction() and hasTestTag(TestTags.QUICK_NOTE_CAPTURE_INPUT).not())
                .performTextInput("Groceries")
            clickText("Create")
            assertTextDisplayed("Groceries")

            // ── Tag groups ───────────────────────────────────────────────────
            // The tag groups entry point brings its own list, and the delete
            // the user confirms takes the group off it: the list is empty
            // again, which is what the empty state says.
            clickSettingsTab(SettingsTab.TagGroups.name)
            assertTextDisplayed(":Errands:")
            clickContentDescriptionScrolled("Delete tag group")
            assertTextDisplayed("Delete tag group?")
            clickText("Delete")
            assertTextDisplayed("No tag groups yet")

            // ── The host survives the switching ──────────────────────────────
            // The sections are still there after the round trip: the tags the
            // user created are still on the list, and the host is still a
            // settings screen.
            clickSettingsTab(SettingsTab.Tags.name)
            assertTextDisplayed("Groceries")
            assertTextDisplayed("Settings")
        }

    /**
     * The graph the three features answer from: their repositories are
     * fakes, and the seeded rows belong to the user the fakes scope by.
     */
    private fun featureFakes(currentUser: ProfileAwareCurrentUser): Module =
        module {
            single<ProfileAwareCurrentUser> { currentUser }
            single<TagsRepository> {
                FakeTagsRepository(currentUser = currentUser).apply {
                    seed(
                        DomainTag(
                            id = TagId("tag-errands"),
                            name = "Errands",
                            color = 0xFFE91E63.toInt(),
                            createdAt = EPOCH,
                            updatedAt = EPOCH,
                            userId = USER_ID,
                        ),
                    )
                }
            }
            single<TagGroupRepository> {
                FakeTagGroupRepository(currentUser).apply {
                    seed(
                        TagGroup(
                            id = TagGroupId("group-errands"),
                            name = "Errands",
                            color = 0xFF4CAF50.toInt(),
                            createdAt = EPOCH,
                            updatedAt = EPOCH,
                            userId = USER_ID,
                        ),
                    )
                }
            }
            single<BackupRepository> { FakeBackupRepository() }
            // The quick capture of a note draws on the notes list's own
            // repository; the graph answers it with the fake, so the test
            // writes no note and touches no database.
            single<NotesRepository> { FakeNotesRepository(currentUser = currentUser) }
        }
}
