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
    fun `an empty argument list does not satisfy the rule`() {
        assertFalse(RoleArgumentScan.isNamedArgument(""))
    }
}
