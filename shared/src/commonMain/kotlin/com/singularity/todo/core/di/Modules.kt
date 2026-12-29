package com.singularity.todo.core.di

import co.touchlab.kermit.Logger
import com.singularity.todo.application.di.applicationModule
import com.singularity.todo.core.appearance.di.appearanceSettingsModule
import com.singularity.todo.core.settings.settingsContributorsModule
import com.singularity.todo.core.work.backgroundWorkModule
import com.singularity.todo.feature.agenda.agendaModule
import com.singularity.todo.feature.ai.di.aiSettingsModule
import com.singularity.todo.feature.calendarSync.di.calendarSyncModule
import com.singularity.todo.feature.genui.di.genuiModule
import com.singularity.todo.feature.nav.deeplink.deepLinkModule
import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.feature.profile.profileModule
import com.singularity.todo.feature.proposals.proposalModule
import com.singularity.todo.feature.recap.recapModule
import com.singularity.todo.feature.search.searchModule
import com.singularity.todo.feature.whatsnew.di.whatsNewModule
import org.koin.core.module.Module
import org.koin.dsl.module

/**
 * Logging module — Koin + Kermit integration.
 */
fun coreLoggingModule(): Module =
    module {
        factory { Logger.withTag("App") }
    }

/**
 * Returns all domain-level bindings as a flat list of KOIN [Module]s.
 *
 * IMPORTANT: each call to this function returns a *list* so that every module
 * is passed directly to `modules()` at the root Koin scope. Using `includes()`
 * inside a `module {}` block creates child scopes whose bindings are NOT visible
 * to sibling modules at the parent level (Koin 4 scope isolation).
 *
 * @param fixedProfileId the profile every process built from this list works as.
 *   Null — the ordinary case — means the process uses the application's stored active
 *   profile. A non-null value means the process was told which profile to serve, and it
 *   must not open the store that holds the active one: the store takes a file lock, and
 *   the application is holding it. The active profile has a file of its own, and a
 *   process told which profile to serve never resolves it at all.
 */
fun domainModule(fixedProfileId: ProfileId? = null): List<Module> =
    buildList {
        add(tasksModule())
        // The one setting the tools read. Bound separately from the tasks module because
        // its answer depends on the mode: the application gets the user's setting, and a
        // process told which profile to serve gets the default without opening the
        // application's store.
        add(tasksSettingsModule(fixedProfileId))
        add(projectsModule())
        add(notesModule())
        add(tagsModule())
        add(searchModule())
        add(calendarModule())
        add(agendaModule())
        add(deepLinkModule())
        add(proposalModule())
        add(recapModule())
        add(calendarSyncModule())
        add(backgroundWorkModule())
        // Profile bindings. Added to this list, NOT included: an included module creates a
        // child scope whose bindings the sibling modules above cannot see. The first attempt
        // at this arrangement included it, and the profile bindings vanished for every module
        // that needed them.
        add(profileModule(fixedProfileId))
        add(coreModule())
        add(syncModule())
        // The two wires the application can sync over, and the choice between
        // them. Added to this list, NOT included: the choice is made per
        // request, and an included module would put the binary wire in a
        // child scope the sync engine could not see.
        add(syncWiresModule())
        // The application-level workflows — the ones that coordinate several
        // features at once. The profile content reset is the first of them: it
        // reaches the tasks, the notes, the projects, the tags, the agenda views
        // and the attachments in one transaction, which is a property of the
        // product and not of any one feature.
        add(applicationModule())
        // The refresh gesture's owner. Added to this list, NOT included: the
        // coordinator is a singleton that every screen's refresh asks, and an
        // included module would put it in a child scope where the sibling
        // modules above could not see it.
        add(refreshModule())
        add(aiChatModule())
        add(aiToolsModule())
        add(genuiModule())
        add(aiSettingsModule())
        add(settingsContributorsModule())
        add(appearanceSettingsModule())
        add(whatsNewModule())
    }

/**
 * AI tools, GenUI, and AI use cases — platform-specific.
 * JVM: the real model transport + all AI tools.
 * Android: stub (AI features disabled).
 */
expect fun aiToolsModule(): Module
