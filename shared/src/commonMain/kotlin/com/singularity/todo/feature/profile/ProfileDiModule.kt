package com.singularity.todo.feature.profile

import com.singularity.todo.core.auth.AuthRepository
import com.singularity.todo.core.auth.CurrentUser
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.coroutines.createBackgroundScope
import com.singularity.todo.core.database.ProfileDao
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.observability.crashReportingFailureHandler
import com.singularity.todo.core.repository.CurrentUserContext
import com.singularity.todo.core.sync.AccountLifecycleSync
import com.singularity.todo.core.sync.PatchRetryPolicy
import com.singularity.todo.core.sync.ProfileLifecycleApi
import com.singularity.todo.core.sync.ProfileLifecycleOutboxDao
import com.singularity.todo.core.sync.ProfileLifecycleStateDao
import com.singularity.todo.core.sync.ProfileTombstoneDao
import com.singularity.todo.core.sync.SyncDeadLetterDao
import com.singularity.todo.core.sync.SyncOutboxDao
import com.singularity.todo.core.sync.SyncShadowDao
import com.singularity.todo.core.wipe.ContentResetter
import com.singularity.todo.feature.profile.domain.port.ProfileRepository
import com.singularity.todo.feature.profile.presentation.AccountSettingsViewModel
import com.singularity.todo.feature.profile.presentation.ChangePasswordViewModel
import org.koin.core.module.Module
import org.koin.core.module.dsl.viewModel
import org.koin.core.qualifier.named
import org.koin.core.scope.Scope
import org.koin.dsl.module
import kotlin.time.Clock

/**
 * The profile bindings.
 *
 * ## Why the profile is a parameter of the module
 *
 * A process may be told which profile to work as — the tool server is, when it is started
 * for an external agent — and a process that was told must not open the store that holds
 * the application's active profile. The store takes a file lock, and the application is
 * holding it, so opening it from a second process turns a side-by-side arrangement into a
 * fight over a lock.
 *
 * Making the profile a parameter of the module is what allows that: the ordinary
 * application passes nothing and gets the stored profile, and a process that was told a
 * profile passes it and never asks for the store.
 *
 * ## Why it is ADDED to the module list and never `includes()`d
 *
 * An included module creates a child scope, and the bindings in a child scope are not
 * visible to the sibling modules at the parent level. The first attempt at this
 * arrangement included it, and the profile bindings disappeared for every module that
 * needed them. A module added to the list lands at the root scope, which is where
 * everything else is.
 *
 * @param fixedProfileId the profile this process works as, or null to use the stored one.
 */
fun profileModule(fixedProfileId: ProfileId? = null): Module =
    module {
        single<ProfileRepository> { profileRepository(fixedProfileId) }
        single<ProfileLifecycleJournal> { profileLifecycleJournal() }
        single<AccountLifecycleSync> { accountLifecycleSync() }
        single<ProfileAwareCurrentUser> {
            ProfileAwareCurrentUser(
                get<CurrentUser>(),
                get<ProfileRepository>(),
                createBackgroundScope(crashReportingFailureHandler(get<CrashReportingPort>())),
            )
        }
        // The neutral port the generic repository contract speaks. Bound explicitly,
        // so `core` can ask for the ambient identity without naming this feature's
        // implementation — and so the binding is a decision rather than a lookup
        // that happens to find the only `CurrentUserContext` in the graph.
        single<CurrentUserContext> { get<ProfileAwareCurrentUser>() }
        factory { ProfileBootstrapper(get()) }
        // Explicit lambda (not viewModelOf(::AccountSettingsViewModel)): Koin's reflective
        // constructor resolution does NOT apply Kotlin default arguments. The constructor
        // has defaults for crashReporter and scope, and viewModelOf fails to resolve them
        // because reportingScope(get()) cannot be called reflectively. The explicit lambda
        // applies Kotlin defaults at the call site. See #662.
        //
        // Only `crashReporter` is passed, and it is passed by name. `scope` is left to
        // its own default, `reportingScope(crashReporter)` — passing a scope resolved
        // independently is what `NoDivergentScopeAndReporter` is about, and the two
        // custom rules together ask for exactly this shape: a named reporter, no
        // separately-chosen scope.
        viewModel {
            AccountSettingsViewModel(
                profileRepository = get(),
                crashReporter = get(),
            )
        }
        // Same issue as above: ChangePasswordViewModel has defaults for crashReporter and scope.
        viewModel {
            ChangePasswordViewModel(
                authRepository = get(),
                crashReporter = get(),
            )
        }
    }

private fun Scope.profileRepository(fixedProfileId: ProfileId?): ProfileRepositoryImpl {
    val collaborators =
        ProfileRepositoryCollaborators(
            contentResetterProvider = { get<ContentResetter>() },
            currentUserProvider = { get<ProfileAwareCurrentUser>() },
            syncOutboxDaoProvider = { get<SyncOutboxDao>() },
            unitOfWorkProvider = { getOrNull<UnitOfWork>() },
            currentAccountIdProvider = {
                (get<AuthRepository>().currentSession.value as? Session.SignedIn)?.userId?.value
            },
            lifecycleJournalProvider = { get<ProfileLifecycleJournal>() },
        )
    return ProfileRepositoryImpl(
        profileDao = get<ProfileDao>(),
        // A process that was told which profile to work as has no business with the
        // stored active profile: the store takes a file lock, and the application is
        // holding it. The store is resolved only on the other branch, so a fixed-profile
        // process never constructs it at all.
        profileStateStore = if (fixedProfileId == null) get(named("profile_state")) else null,
        // The file the active profile used to live in, read once to move the key out of it.
        legacyProfileStateStore = if (fixedProfileId == null) get(named("user_settings")) else null,
        clock = get<Clock>(),
        scope = createBackgroundScope(crashReportingFailureHandler(get<CrashReportingPort>())),
        fixedProfileId = fixedProfileId,
        collaborators = collaborators,
    )
}

private fun Scope.profileLifecycleJournal(): ProfileLifecycleJournal =
    ProfileLifecycleJournalImpl(
        outboxDao = get(),
        tombstoneDao = get(),
        idGenerator = get(),
        clock = get(),
    )

private fun Scope.accountLifecycleSync(): AccountLifecycleSync =
    ProfileLifecycleSync(
        authRepository = get(),
        api = get<ProfileLifecycleApi>(),
        stores =
            ProfileLifecycleStores(
                outboxDao = get<ProfileLifecycleOutboxDao>(),
                stateDao = get<ProfileLifecycleStateDao>(),
                tombstoneDao = get<ProfileTombstoneDao>(),
                profileDao = get<ProfileDao>(),
                syncOutboxDao = get<SyncOutboxDao>(),
                deadLetterDao = get<SyncDeadLetterDao>(),
                shadowDao = get<SyncShadowDao>(),
            ),
        profileRepository = get(),
        journal = get(),
        unitOfWork = get(),
        runtime =
            ProfileLifecycleRuntime(
                idGenerator = get(),
                retryPolicy = get<PatchRetryPolicy>(),
                clock = get(),
            ),
        resetterProvider = { get<ContentResetter>() },
    )
