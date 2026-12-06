package com.singularity.todo.core.ui.textfields

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

/**
 * The state of a field that holds a secret.
 *
 * A secret is not a field like the others: [androidx.compose.foundation.text.input.rememberTextFieldState]
 * remembers the state with `rememberSaveable`, which writes the text into the saved-instance-state
 * bundle — and the platform writes that bundle to disk. A password that survives a rotation
 * is a password that is kept, which is the opposite of what a password field promises.
 *
 * This state is remembered with [remember] and nothing else: the text lives in the
 * composition, and when the composition is thrown away the text is gone with it.
 *
 * @return the [TextFieldState] to hand to the secret field.
 */
@Composable
fun rememberSecretTextFieldState(): TextFieldState = remember { TextFieldState() }
