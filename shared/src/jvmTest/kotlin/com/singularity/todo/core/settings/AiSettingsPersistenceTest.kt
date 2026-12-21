package com.singularity.todo.core.settings

import com.singularity.todo.core.auth.newPreferencesStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The generated default is a FALLBACK, and a fallback never rewrites what the
 * user has chosen.
 *
 * The default of the model lives in the Pkl configuration and is compiled into
 * the application. A user who picked a model has picked it against the default
 * that was current then — and an upgrade that changes the default must not
 * turn that choice into the new default, and must not write anything at all.
 *
 * The second assertion is the one that matters: a read that writes would make
 * the change of a default a migration of the store, and a migration is a
 * schema change that nobody asked for.
 */
@Tag("fast")
class AiSettingsPersistenceTest {
    @Test
    fun `a persisted model survives a change of the default`() =
        runTest {
            val store = newPreferencesStore()
            val repository = DataStoreSettingsRepository(store)
            repository.setAiModel("gpt-4o")

            assertEquals("gpt-4o", repository.aiModel.first())
            assertEquals(
                "gpt-4o",
                store.data.first()[DataStoreSettingsRepository.AI_MODEL],
                "the persisted model was rewritten — the default is a fallback, not a migration",
            )
        }

    @Test
    fun `reading the default writes nothing`() =
        runTest {
            val store = newPreferencesStore()
            val repository = DataStoreSettingsRepository(store)

            assertEquals(SettingsDefaults.Ai.MODEL, repository.aiModel.first())
            assertNull(
                store.data.first()[DataStoreSettingsRepository.AI_MODEL],
                "reading the default wrote the default into the store — a read that writes is " +
                    "a migration of the settings",
            )
        }
}
