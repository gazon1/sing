package com.singularity.todo.application.di

import com.singularity.todo.application.profile.ProfileCleanupRecovery
import com.singularity.todo.application.profile.ProfileContentResetCoordinator
import com.singularity.todo.application.profile.ProfileResetDeps
import com.singularity.todo.core.coroutines.createBackgroundScope
import com.singularity.todo.core.observability.crashReportingFailureHandler
import com.singularity.todo.core.wipe.ContentResetter
import org.koin.core.module.Module
import org.koin.dsl.module

/**
 * The application-level bindings — the workflows that coordinate several features.
 *
 * ## Why this module exists
 *
 * The reset of a profile's content is not a feature's business: it reaches the
 * tasks, the notes, the projects, the tags, the agenda views and the attachments at
 * once, and the order it reaches them in is a property of the product rather than
 * of any one of them. So the workflow lives in the application layer, and its
 * binding lives with it.
 *
 * The module is *added* to the module list, never `includes()`d: an included module
 * creates a child scope, and the bindings in it are not visible to the sibling
 * modules at the parent level.
 */
fun applicationModule(): Module =
    module {
        // ─── Profile content reset ──────────────────────────────────────────────
        // The E2E suite reaches this through the debug deep link, but the list of
        // tables it reaches is production behaviour: it lives in the application
        // layer, and `scripts/ci/check-profile-reset-inventory.py` keeps it, the
        // inventory document and the Room schema in step.
        // The coordinator is bound by its own type as well as by the port: the
        // recovery that finishes an interrupted cleanup needs the concrete class,
        // and there must be only one of them, so that the port and the recovery
        // see the same journal.
        single {
            ProfileContentResetCoordinator(
                deps =
                    ProfileResetDeps(
                        taskRepository = get(),
                        notesRepository = get(),
                        projectsRepository = get(),
                        savedAgendaViewsRepository = get(),
                        tagsRepository = get(),
                        tagGroupRepository = get(),
                        reminderDao = get(),
                        projectReminderDao = get(),
                        timeEntryDao = get(),
                        savedSearchDao = get(),
                        attachmentDao = get(),
                        attachmentCleanupDao = get(),
                        annotationDao = get(),
                        attachmentStorage = get(),
                        proposalDao = get(),
                        proposalItemDao = get(),
                        calendarImportEventDao = get(),
                        calendarSyncTaskMapDao = get(),
                        googleEventShadowDao = get(),
                        recapDao = get(),
                        chatConversationDao = get(),
                        chatMessageDao = get(),
                        // The journal of the work the wipe owes outside the database.
                        profileCleanupObligationDao = get(),
                        // The reset runs in one transaction, so that a failure in the
                        // middle of it leaves the profile whole rather than half
                        // deleted. The repositories' own writes join it.
                        unitOfWork = get(),
                    ),
                draftStore = get(),
                currentUser = get(),
                clock = get(),
            )
        }
        single<ContentResetter> { get<ProfileContentResetCoordinator>() }

        // A process that died between the commit of a profile delete and the work
        // that waited for it left the obligation behind. The recovery picks it up
        // when the entry point starts it.
        single {
            ProfileCleanupRecovery(
                coordinator = get(),
                scope = createBackgroundScope(crashReportingFailureHandler(get())),
            )
        }
    }
