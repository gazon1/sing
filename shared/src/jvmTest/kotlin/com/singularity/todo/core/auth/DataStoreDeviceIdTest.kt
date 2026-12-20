package com.singularity.todo.core.auth

import com.singularity.todo.core.ids.IdGenerator
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@Tag("fast")
class DataStoreDeviceIdTest {
    private class SequentialIds : IdGenerator {
        private var n = 0

        override fun next(): String = "generated-${n++}"
    }

    @Test
    fun `the stable device id survives a new process and is not regenerated per call`() =
        runTest {
            val preferences = newPreferencesStore()
            val firstProcess = DataStoreSessionStore(preferences, SequentialIds())
            val stable = firstProcess.getOrInitStableDeviceId()

            assertEquals(stable, firstProcess.getOrInitStableDeviceId())

            val secondProcess = DataStoreSessionStore(preferences, SequentialIds())
            assertEquals(
                stable,
                secondProcess.getOrInitStableDeviceId(),
                "a restart or app update must read the persisted installation id, not mint another",
            )
            assertTrue(secondProcess.getOrInitDeviceId().startsWith("$stable:"))
            assertNotEquals(
                firstProcess.getOrInitDeviceId(),
                secondProcess.getOrInitDeviceId(),
                "the HLC node id still carries a per-process suffix while the registry id stays stable",
            )
        }
}
