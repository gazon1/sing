package com.singularity.todo.core.database

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.singularity.todo.core.appearance.AppearanceSettingsRepository
import com.singularity.todo.core.appearance.DataStoreAppearanceSettingsRepository
import com.singularity.todo.core.settings.ThemeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import org.koin.core.context.GlobalContext
import java.io.File

/**
 * The user's own settings on the device — the file the app writes, and the
 * production repository over it.
 *
 * The file is `filesDir/user_settings.preferences_pb`, the one the app writes on
 * a device. The app under test holds that file open for as long as it runs, so it
 * is the only store that may write it — DataStore allows one store of one file
 * per process, and the app is in this process. A read therefore does not come
 * from that store: a store that was already open can answer from memory, and a
 * lost file would then look like a kept one. The bytes are copied byte for byte
 * into a file of the test's own and read there, by a store that was not there
 * before the upgrade.
 */
internal object DeviceUserSettings {
    /** The app's own appearance settings — the production repository over the production file. */
    fun appearance(): AppearanceSettingsRepository = GlobalContext.get().get<AppearanceSettingsRepository>()

    /** The settings file of the app, in the app's own files directory. */
    fun file(context: Context): File = context.filesDir.resolve("user_settings.preferences_pb")

    /**
     * The theme the settings file holds, read through the production repository
     * in a store that was not there before the upgrade.
     */
    suspend fun readThemeMode(context: Context): ThemeMode {
        val copy = File(context.filesDir, "settings-readback.preferences_pb")
        try {
            if (file(context).exists()) {
                file(context).copyTo(copy, overwrite = true)
            }
            // No dispatcher of its own: the scope runs on the default one, which is
            // enough for a store that reads one small file.
            val scope = CoroutineScope(SupervisorJob())
            try {
                val store = PreferenceDataStoreFactory.create(scope = scope, produceFile = { copy })
                return DataStoreAppearanceSettingsRepository(store).themeMode.first()
            } finally {
                scope.cancel()
                scope.coroutineContext[Job]?.join()
            }
        } finally {
            copy.delete()
        }
    }
}
