package com.singularity.todo.update

import android.content.Context
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.observability.crashReportingFailureHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.module

/**
 * The qualifier of the scope the update check runs in.
 *
 * A qualifier, and not a bare `CoroutineScope` binding: `platformModule()`
 * already binds `CoroutineScope` — the background scope of the notifier and
 * the pomodoro timer — and a second unqualified binding of the same type
 * *replaces* it (Koin allows an override by default, silently). The
 * platform's background work would then run on the main thread. Two scopes,
 * two meanings, two names.
 */
private val UpdateScopeQualifier = named("update_scope")

/**
 * The update path's bindings.
 *
 * [sideloadUpdateUrl] is the page a build that Play did not install falls
 * back to. It is null for a Play-distributed build, which keeps Play-only
 * behaviour.
 *
 * ## The ports are bound as the ports
 *
 * The gate asks for [PlayUpdateClient], [UpdateStorePort], [DirectUrlStore],
 * [UpdateCooldown], [InstallSourcePort] and [CrashReportingPort]; a binding
 * that registered only the concrete class would leave the port unresolvable,
 * and the failure would be a `NoDefinitionFoundException` at the first resume
 * — on the user's device.
 * The Android graph is assembled from a runtime-computed module list, so the
 * `koin-compiler-plugin` cannot see it (KOIN-W003); `UpdateDiGraphTest`
 * resolves it instead.
 */
fun updateDiModule(sideloadUpdateUrl: String?): Module =
    module {
        // AppUpdateManager — only needed for Google Play
        single { AppUpdateManagerFactory.create(get<Context>()) }

        // The scope the update check runs in. It is the main thread, because
        // Play's update flow has to be started from there, and it outlives the
        // Activity: a check that is still in flight when the Activity goes
        // away must not be cancelled by it — the next resume picks it up.
        //
        // This is the composition point: the dispatcher is chosen here and
        // nowhere else, which is what the `NoDirectDispatchers` rule asks for.
        @Suppress("NoDirectDispatchers")
        single(qualifier = UpdateScopeQualifier) {
            CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + crashReportingFailureHandler(get()))
        }

        // Shared preferences for cooldown tracking
        single { AppUpdatePrefs.create(get()) }
        single<UpdateCooldown> { get<AppUpdatePrefs>() }

        // Update store implementations
        single { PlayCoreUpdateClient(PlayCoreOperationsImpl(get())) }
        single<PlayUpdateClient> { get<PlayCoreUpdateClient>() }
        single { RuStoreUpdateStore(get()) }
        single<UpdateStorePort> { get<RuStoreUpdateStore>() }
        single { DirectUrlUpdateStore(get()) }
        single<DirectUrlStore> { get<DirectUrlUpdateStore>() }

        // Where this build was installed from. The gate asks the package
        // manager, not the configuration, when it has to decide whether a
        // failed Play check is worth a warning.
        single { PackageInstallSource(get()) }
        single<InstallSourcePort> { get<PackageInstallSource>() }

        // Coordinator
        single {
            AppUpdateGate(
                playClient = get(),
                ruStore = get(),
                directUrlStore = get(),
                remoteConfigPort = get(),
                cooldown = get(),
                installSource = get(),
                crashReporter = get(),
                scope = get(qualifier = UpdateScopeQualifier),
                sideloadUpdateUrl = sideloadUpdateUrl,
            )
        }
    }
