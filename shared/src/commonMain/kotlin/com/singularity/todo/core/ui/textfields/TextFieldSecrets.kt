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
 * ## Why the helper is public
 *
 * The only production consumer is the backup dialog, and the module would
 * rather keep the helper to itself. It cannot: the test that proves the
 * contract lives in the desktop shell, which is another module, and `shared`
 * has no Compose UI test capability of its own — giving it one would add a
 * test framework dependency, and [#2264](https://github.com/gazon1/sing/issues/2264)
 * forbids that. So the helper is public, and the desktop test mounts the same
 * field shape the production screen mounts. `shared` is internal to this
 * application, so this is an entry point between the app's own modules and not
 * an API of the product.
 *
 * @return the [TextFieldState] to hand to the secret field.
 */
@Composable
fun rememberSecretTextFieldState(): TextFieldState = remember { TextFieldState() }
