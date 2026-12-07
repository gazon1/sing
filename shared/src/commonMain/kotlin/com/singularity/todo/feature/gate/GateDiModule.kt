package com.singularity.todo.feature.gate

import com.singularity.todo.core.config.RemoteConfigPort
import com.singularity.todo.core.version.appVersion
import com.singularity.todo.feature.gate.presentation.viewmodel.AppVersionGateViewModel
import org.koin.core.module.Module
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module

/**
 * DI module for [AppVersionGateViewModel].
 *
 * Each platform provides its own [updateUrl] when calling [gateModule]:
 * - Android: `https://github.com/gazon1/sing/releases`
 * - Desktop: `https://github.com/gazon1/sing/releases`
 *
 * Screen composables use [org.koin.compose.viewmodel.koinViewModel] without parameters
 * (Koin resolves all three constructor arguments via `get()`).
 * The [scope][AppVersionGateViewModel] defaults to [AutoCloseableCoroutineScope].
 */
fun gateModule(updateUrl: String): Module =
    module {
        viewModel {
            AppVersionGateViewModel(
                remoteConfigPort = get<RemoteConfigPort>(),
                appVersion = appVersion(),
                updateUrl = updateUrl,
                crashReporter = get(),
            )
        }
    }
