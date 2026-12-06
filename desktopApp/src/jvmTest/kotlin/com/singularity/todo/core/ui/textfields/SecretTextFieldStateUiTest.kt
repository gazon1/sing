@file:OptIn(ExperimentalTestApi::class)

package com.singularity.todo.core.ui.textfields

import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextInput
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.jupiter.api.Tag as JunitTag

/**
 * A field that holds a secret is not written into the saved state.
 *
 * ## Why this is a test and not a comment
 *
 * [rememberTextFieldState] is a rememberSaveable: the text of the field goes into the
 * saved-instance-state bundle, and the platform writes that bundle to disk. For an
 * ordinary field that is a convenience — the half-written sentence is still there
 * after a rotation. For a password field it is a promise broken: the backup dialog
 * says the password is not kept, and a password in the bundle is a password on disk.
 *
 * So the property is checked the way the platform sees it: the state is saved, the
 * composition is rebuilt from what was saved, and the field is asked what it holds.
 *
 * ## The other half of the test
 *
 * The second test does the same thing with an ordinary field and expects the text to
 * come back. Without it the first test would pass for any field at all — including a
 * field that simply refuses to remember anything.
 */
@JunitTag("slow")
@JunitTag("slow:compose")
class SecretTextFieldStateUiTest {
    private val secret = "correct horse battery staple"

    @Test
    fun `a secret field is not written into the saved state`() =
        runIsolatedComposeTest {
            var registry by
                mutableStateOf(SaveableStateRegistry(restoredValues = null, canBeSaved = { true }))
            var mounted by mutableStateOf(true)

            setContent {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                    if (mounted) {
                        OutlinedTextField(
                            state = rememberSecretTextFieldState(),
                            modifier = Modifier.testTag(SECRET_FIELD),
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithTag(SECRET_FIELD).performTextInput(secret)
            waitForIdle()

            // The field holds the secret while it is open: the text is in the
            // composition, and it is gone only when the composition goes.
            assertEquals(secret, editableTextOf(SECRET_FIELD), "the field never took the text")

            // What a rotation hands to the next composition.
            val saved = registry.performSave()

            // The composition is rebuilt from what was saved.
            mounted = false
            waitForIdle()
            registry = SaveableStateRegistry(restoredValues = saved, canBeSaved = { true })
            mounted = true
            waitForIdle()

            assertEquals(
                "",
                editableTextOf(SECRET_FIELD),
                "the secret came back — the password survived the rebuild, and the bundle it rides in goes to disk",
            )
        }

    @Test
    fun `an ordinary field does come back`() =
        runIsolatedComposeTest {
            var registry by
                mutableStateOf(SaveableStateRegistry(restoredValues = null, canBeSaved = { true }))
            var mounted by mutableStateOf(true)

            setContent {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                    if (mounted) {
                        OutlinedTextField(
                            state = rememberTextFieldState(),
                            modifier = Modifier.testTag(SECRET_FIELD),
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithTag(SECRET_FIELD).performTextInput(secret)
            waitForIdle()

            val saved = registry.performSave()

            mounted = false
            waitForIdle()
            registry = SaveableStateRegistry(restoredValues = saved, canBeSaved = { true })
            mounted = true
            waitForIdle()

            assertEquals(
                secret,
                editableTextOf(SECRET_FIELD),
                "the ordinary field lost its text — the harness would not have caught a secret leaking",
            )
        }

    /** The text the field holds, as the platform reports it to the user. */
    private fun DesktopComposeUiTest.editableTextOf(tag: String): String =
        onNodeWithTag(tag)
            .fetchSemanticsNode()
            .config
            .getOrNull(SemanticsProperties.EditableText)
            ?.text
            .orEmpty()

    private companion object {
        const val SECRET_FIELD = "secret_field"
    }
}
