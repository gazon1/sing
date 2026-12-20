@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.singularity.todo.feature.sync.presentation

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.singularity.todo.core.sync.DevicePlatform
import com.singularity.todo.core.sync.LegacyClientObservation
import com.singularity.todo.core.sync.RegisteredSyncDevice
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.test.helpers.assertTagDisplayed
import com.singularity.todo.test.helpers.assertTagNotExists
import com.singularity.todo.test.helpers.assertTagTextEquals
import com.singularity.todo.test.helpers.assertTextDisplayed
import com.singularity.todo.test.helpers.clickTag
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import kotlinx.collections.immutable.persistentListOf
import org.junit.jupiter.api.Tag
import kotlin.test.Test

@Tag("slow")
@Tag("slow:compose")
class DevicesSectionTest {
    private fun device(
        id: String,
        name: String,
        active: Boolean,
        needsUpdate: Boolean,
        version: String = "1.0",
    ) = RegisteredSyncDevice(
        deviceId = id,
        deviceName = name,
        platform = DevicePlatform.Android,
        appVersion = version,
        protocolVersion = 1,
        capabilities = if (needsUpdate) setOf("task") else setOf("task", "profile"),
        missingCapabilities = if (needsUpdate) setOf("profile") else emptySet(),
        needsUpdate = needsUpdate,
        isActive = active,
        lastSeenAt = 1_760_000_000_000L,
        createdAt = 1_760_000_000_000L,
    )

    @Test
    fun `the list shows device data and distinct statuses`() =
        runIsolatedComposeTest(height = 1400) {
            val state =
                DevicesUiState(
                    devices =
                        persistentListOf(
                            device("current", "Laptop", active = true, needsUpdate = false),
                            device("outdated", "Phone", active = true, needsUpdate = true, version = "0.9"),
                            device("inactive", "Tablet", active = false, needsUpdate = false),
                        ),
                )
            setContent {
                MaterialTheme {
                    DevicesSection(state = state, onIntent = {})
                }
            }

            assertTextDisplayed("Devices")
            assertTextDisplayed("Laptop")
            assertTextDisplayed("Phone")
            assertTextDisplayed("Tablet")
            assertTextDisplayed("Android · 0.9")
            assertTagTextEquals(TestTags.Sync.deviceStatus("current"), "Up to date")
            assertTagTextEquals(TestTags.Sync.deviceStatus("outdated"), "Update required")
            assertTagTextEquals(TestTags.Sync.deviceStatus("inactive"), "Inactive")
            assertTagDisplayed(TestTags.Sync.DEVICES_UPDATE_WARNING)
        }

    @Test
    fun `an inactive legacy device does not keep the warning alive`() =
        runIsolatedComposeTest(height = 1200) {
            val state =
                DevicesUiState(
                    devices =
                        persistentListOf(
                            device("inactive-old", "Old tablet", active = false, needsUpdate = true),
                        ),
                )
            setContent {
                MaterialTheme {
                    DevicesSection(state = state, onIntent = {})
                }
            }

            assertTagTextEquals(
                TestTags.Sync.deviceStatus("inactive-old"),
                "Inactive · Update required",
            )
            assertTagNotExists(TestTags.Sync.DEVICES_UPDATE_WARNING)
        }

    @Test
    fun `legacy fallback is separate from registered devices`() =
        runIsolatedComposeTest(height = 1200) {
            val state =
                DevicesUiState(
                    devices = persistentListOf(),
                    legacyObservation = LegacyClientObservation(lastSeenAt = 1_760_000_000_000L),
                )
            setContent {
                MaterialTheme {
                    DevicesSection(state = state, onIntent = {})
                }
            }

            assertTagDisplayed(TestTags.Sync.DEVICES_LEGACY_NOTICE)
            assertTagDisplayed(TestTags.Sync.DEVICES_UPDATE_WARNING)
            assertTextDisplayed(
                "Activity from a device with an older version of the app was detected. Its name and individual status are unavailable.",
            )
        }

    @Test
    fun `deleting a device asks for confirmation`() =
        runIsolatedComposeTest(height = 1400) {
            var state by
                mutableStateOf(
                    DevicesUiState(
                        devices =
                            persistentListOf(
                                device("phone", "Phone", active = true, needsUpdate = true),
                            ),
                    ),
                )
            val intents = mutableListOf<SyncIntent>()
            setContent {
                MaterialTheme {
                    DevicesSection(
                        state = state,
                        onIntent = { intent ->
                            intents += intent
                            when (intent) {
                                is SyncIntent.RequestDeviceDeletion -> {
                                    state =
                                        state.copy(
                                            pendingDeletion =
                                                state.devices.firstOrNull { it.deviceId == intent.deviceId },
                                        )
                                }

                                SyncIntent.CancelDeviceDeletion -> {
                                    state = state.copy(pendingDeletion = null)
                                }

                                is SyncIntent.SetAutoSync,
                                is SyncIntent.SetInterval,
                                SyncIntent.AcknowledgeError,
                                SyncIntent.TestConnection,
                                SyncIntent.RefreshDevices,
                                SyncIntent.ConfirmDeviceDeletion,
                                SyncIntent.SyncNow,
                                -> {}
                            }
                        },
                    )
                }
            }

            assertTextDisplayed(
                "Removing a device deletes only its entry in this device list. Tasks, notes, profiles, attachments and sync history are not deleted; this is not a sign-out from the account and does not revoke the authorization session of the device. A device that keeps syncing while still signed in can appear again on its next heartbeat.",
            )
            clickTag(TestTags.Sync.deviceDelete("phone"))
            assertTextDisplayed("Remove device?")
            assertTextDisplayed(
                "Remove Phone from the device list of this account? Only the registry entry is deleted; tasks, notes, profiles, attachments and sync history stay intact. This is not a sign-out from the account and does not revoke the authorization session of the device.",
            )
            clickTag(TestTags.Dialog.DISMISS)
            assertTagNotExists(TestTags.Sync.DEVICES_ERROR)

            clickTag(TestTags.Sync.deviceDelete("phone"))
            clickTag(TestTags.Dialog.CONFIRM)
            check(intents.any { it is SyncIntent.ConfirmDeviceDeletion })
        }

    @Test
    fun `a load error is shown beside the other sync settings`() =
        runIsolatedComposeTest(height = 1600) {
            val state =
                SyncState(
                    devices =
                        DevicesUiState(
                            errorMessage = "registry down",
                            isStale = true,
                        ),
                )
            setContent {
                MaterialTheme {
                    SyncSettingsContent(state = state, onIntent = {})
                }
            }

            assertTagDisplayed(TestTags.Sync.DEVICES_ERROR)
            assertTagDisplayed(TestTags.Sync.DEVICES_STALE_NOTICE)
            assertTagDisplayed(TestTags.Sync.DEVICES_RETRY)
            assertTagDisplayed(TestTags.Sync.SYNC_NOW_ROW)
            assertTagDisplayed(TestTags.Sync.INTERVAL_ROW)
        }

    @Test
    fun `warning disappears when the device capabilities update`() =
        runIsolatedComposeTest(height = 1200) {
            var state by
                mutableStateOf(
                    DevicesUiState(
                        devices =
                            persistentListOf(
                                device("phone", "Phone", active = true, needsUpdate = true),
                            ),
                    ),
                )
            setContent {
                MaterialTheme {
                    DevicesSection(state = state, onIntent = {})
                }
            }

            assertTagDisplayed(TestTags.Sync.DEVICES_UPDATE_WARNING)
            state =
                state.copy(
                    devices =
                        persistentListOf(
                            device("phone", "Phone", active = true, needsUpdate = false),
                        ),
                )
            waitForIdle()
            assertTagNotExists(TestTags.Sync.DEVICES_UPDATE_WARNING)
            assertTagTextEquals(TestTags.Sync.deviceStatus("phone"), "Up to date")
        }
}
