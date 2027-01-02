package com.singularity.todo.feature.recap

import com.singularity.todo.feature.recap.data.DataStoreRecapSettingsRepository
import com.singularity.todo.feature.recap.data.RecapActivitySourceImpl
import com.singularity.todo.feature.recap.data.RecapRepositoryImpl
import com.singularity.todo.feature.recap.domain.port.RecapActivitySource
import com.singularity.todo.feature.recap.domain.port.RecapRepository
import com.singularity.todo.feature.recap.domain.port.RecapSettingsRepository
import com.singularity.todo.feature.recap.domain.usecase.CurrentRecapUseCase
import com.singularity.todo.feature.recap.domain.usecase.EnsureRecapsUseCase
import com.singularity.todo.feature.recap.domain.usecase.GenerateRecapUseCase
import com.singularity.todo.feature.recap.presentation.RecapsViewModel
import org.koin.core.module.Module
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module

/**
 * DI for the recaps.
 *
 * The DAOs themselves are bound in the platform modules (they come off
 * `AppDatabase`, which is constructed per-platform); this module binds
 * everything above them, so the recap slice stays self-contained and can be
 * dropped by removing one line from
 * [com.singularity.todo.core.di.domainModule].
 */
fun recapModule(): Module =
    module {
        single<RecapRepository> {
            RecapRepositoryImpl(
                dao = get(),
                currentUser = get(),
            )
        }

        single<RecapActivitySource> {
            RecapActivitySourceImpl(
                dao = get(),
                currentUser = get(),
            )
        }

        // A factory: the repository is a set of preference keys over the
        // already-bound DataStore, so a second instance cannot disagree with
        // the first one.
        factory<RecapSettingsRepository> { DataStoreRecapSettingsRepository(get()) }

        factory {
            GenerateRecapUseCase(
                activity = get(),
                repository = get(),
                clock = get(),
                currentUser = get(),
            )
        }

        factory {
            EnsureRecapsUseCase(
                generate = get(),
                repository = get(),
                clock = get(),
                timeZone = get(),
                currentUser = get(),
            )
        }

        factory {
            CurrentRecapUseCase(
                activity = get(),
                clock = get(),
                timeZone = get(),
                currentUser = get(),
            )
        }

        viewModel {
            RecapsViewModel(
                repository = get(),
                ensureRecaps = get(),
                currentRecap = get(),
                settings = get(),
                currentUser = get(),
                crashReporter = get(),
            )
        }
    }
