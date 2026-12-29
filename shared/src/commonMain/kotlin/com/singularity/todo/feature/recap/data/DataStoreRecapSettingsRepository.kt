package com.singularity.todo.feature.recap.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.singularity.todo.core.settings.BaseSettingsRepository
import com.singularity.todo.core.settings.SettingsNamespace
import com.singularity.todo.feature.recap.domain.model.RecapPeriod
import com.singularity.todo.feature.recap.domain.port.RecapSettingsRepository

/**
 * The DataStore-backed [RecapSettingsRepository].
 *
 * The period is a preference of the user, not a preference of the profile: it
 * says how the recaps are read, and the same person reads them the same way in
 * every profile on the device.
 */
class DataStoreRecapSettingsRepository(dataStore: DataStore<Preferences>) :
    BaseSettingsRepository(dataStore),
    RecapSettingsRepository {
    private val periodPref =
        enumPref(
            name = nsKey(SettingsNamespace.RECAP, "period"),
            default = RecapPeriod.Week,
            entries = RecapPeriod.entries,
        )

    override val period = periodPref.flow

    override suspend fun setPeriod(period: RecapPeriod) {
        periodPref.set(period)
    }
}
