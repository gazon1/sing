package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The rule that decides whether a call names a role, case by case.
 *
 * The gate in [ClickableRoleConventionTest] is only as good as this rule: a rule that
 * accepts the word `role` anywhere inside a call passes the calls that are exactly the
 * violations the gate exists for, and the gate then reports green over the tree it
 * was meant to judge.
 */
@Tag("fast")
class RoleArgumentScanTest {
    @Test
    fun `a role argument satisfies the rule`() {
        assertTrue(RoleArgumentScan.isNamedArgument("role = Role.Button"))
    }

    @Test
    fun `a role argument among other arguments satisfies the rule`() {
        assertTrue(RoleArgumentScan.isNamedArgument("onClick = {}, role = Role.Button"))
        assertTrue(RoleArgumentScan.isNamedArgument("role = Role.Checkbox, value = true"))
    }

    @Test
    fun `a call without a role does not satisfy the rule`() {
        assertFalse(RoleArgumentScan.isNamedArgument("onClick = { onClick() }"))
    }

    @Test
    fun `a role inside a nested lambda does not satisfy the rule`() {
        assertFalse(
            RoleArgumentScan.isNamedArgument("onClick = { semantics { role = Role.Button } }"),
        )
        assertFalse(
            RoleArgumentScan.isNamedArgument("onClick = { setText { role = Role.Button } }"),
        )
    }

    @Test
    fun `a role inside a nested call does not satisfy the rule`() {
        assertFalse(RoleArgumentScan.isNamedArgument("onClick = toggleable(role = Role.Button)"))
    }

    @Test
    fun `a word that only looks like a role does not satisfy the rule`() {
        assertFalse(RoleArgumentScan.isNamedArgument("onClick = { roles = Role.Button }"))
        assertFalse(RoleArgumentScan.isNamedArgument("onClick = { myrole = Role.Button }"))
        assertFalse(RoleArgumentScan.isNamedArgument("roleName = Role.Button"))
    }

    @Test
    fun `a role in a comment or in a string does not satisfy the rule`() {
        // The gate reads the source with the comments and the literals blanked out
        // (KotlinText.stripCode), so the words inside them are prose, not arguments.
        val source =
            """
            Modifier.clickable(
                onClick = { open() }, // role = Role.Button
                label = "role = Role.Button",
            )
            """.trimIndent()

        val stripped = KotlinText.stripCode(source)
        val open = stripped.indexOf('(')
        val close = SourceScan.closingParen(stripped, open)
        val arguments = stripped.substring(open + 1, close)

        assertFalse(RoleArgumentScan.isNamedArgument(arguments))
    }

    @Test
    fun `an empty argument list does not satisfy the rule`() {
        assertFalse(RoleArgumentScan.isNamedArgument(""))
    }
}
