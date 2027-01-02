package com.singularity.todo.core.ui.focus

import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performClick
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The declaration of the keyboard's owner.
 *
 * A field says that it owns the keyboard while it holds the focus, and the
 * desktop keyboard asks before it acts. The declaration is made on the
 * modifier of the field, and the field is a Material text field: the
 * declaration has to reach the node that holds the focus, or every field of
 * the app that is not the task screen loses the keys it should have kept.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("slow")
@Tag("slow:compose")
class KeyboardOwnerDeclarationTest {
    @Test
    @DisplayName("a material text field that says it owns the keyboard owns it")
    fun a_material_text_field_that_says_it_owns_the_keyboard_owns_it() =
        runIsolatedComposeTest {
            val holder = KeyboardOwnerHolder()

            setContent {
                CompositionLocalProvider(LocalKeyboardOwnerHolder provides holder) {
                    OutlinedTextField(
                        value = "",
                        onValueChange = {},
                        modifier = Modifier.keyboardOwnedByTextEntry(),
                    )
                }
            }

            onAllNodes(hasSetTextAction())[0].performClick()
            waitForIdle()

            assertTrue(
                holder.hasOwner,
                "the field did not say that it owns the keyboard: the declaration on the " +
                    "modifier of a material text field does not reach the node that holds the focus",
            )
        }
}
