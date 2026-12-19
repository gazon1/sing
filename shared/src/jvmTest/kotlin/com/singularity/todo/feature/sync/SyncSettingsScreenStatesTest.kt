package com.singularity.todo.feature.sync

import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.sync.SyncEngineStatus
import com.singularity.todo.feature.sync.presentation.label
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Tag("fast")
class SyncSettingsScreenStatesTest {
    @Test
    fun `the settings status labels distinguish unsent work from network and server errors`() {
        val labels =
            listOf(
                SyncEngineStatus.NoConnection.label(),
                SyncEngineStatus.ChangeRejected.label(),
                SyncEngineStatus.Pending.label(),
                SyncEngineStatus.Failure(AppError.Persistence("database error")).label(),
                SyncEngineStatus.Idle.label(),
            )
        assertEquals(listOf("Offline", "Changes not accepted", "Changes waiting to sync", "Error", "Idle"), labels)
        assertFalse(SyncEngineStatus.ChangeRejected.isSuccess())
        assertFalse(SyncEngineStatus.Pending.isSuccess())
        assertFalse(SyncEngineStatus.NoConnection.isSuccess())
        assertTrue(SyncEngineStatus.Idle.isSuccess())
    }
}
