package com.singularity.todo.arch

/**
 * Whether a call's argument list names `role` as an argument of the call itself.
 *
 * ## What the rule is protecting
 *
 * The gate that audits the clickables of the audited features asks for one thing:
 * the call must pass a role. A call that does not is a node the screen reader
 * announces as a bare "clickable" — activatable, but silent about what activating
 * it does.
 *
 * ## Why the word alone is not enough
 *
 * The word `role` can appear anywhere inside a call:
 *
 * ```kotlin
 * Modifier.clickable(onClick = { semantics { role = Role.Button } })
 * ```
 *
 * The call passes no role — the `role` there belongs to a `semantics` block nested in
 * a lambda, and the clickable itself is still the bare node the rule is about. A check
 * that only asks whether the argument text *contains* the word passes this call and
 * misses the violation it was written for.
 *
 * So the check asks a narrower question: is there an argument named `role` at the
 * call's own level? The answer is found by walking the argument text and counting the
 * nesting: an identifier counts only where the nesting depth is zero — the call's own
 * arguments — and only when it is followed by `=`.
 *
 * The text handed to this function is expected to be stripped of comments and string
 * literals already (see [KotlinText.stripCode]): a `role` inside a comment or a string
 * is prose, not an argument.
 */
internal object RoleArgumentScan {
    /**
     * Whether [arguments] — the text between a call's parentheses — names `role` as an
     * argument of that call.
     */
    fun isNamedArgument(arguments: String): Boolean {
        var depth = 0
        var index = 0
        while (index < arguments.length) {
            when (val character = arguments[index]) {
                '(', '[', '{' -> {
                    depth++
                }

                ')', ']', '}' -> {
                    depth--
                }

                else -> {
                    if (depth == 0 && character == 'r' && arguments.startsWith(ROLE, index)) {
                        if (isRoleArgument(arguments, index)) return true
                    }
                }
            }
            index++
        }
        return false
    }

    /**
     * Whether the `role` that starts at [index] is a named argument of the call:
     * it stands on its own, and an `=` follows it.
     */
    private fun isRoleArgument(
        arguments: String,
        index: Int,
    ): Boolean {
        if (!standsOnItsOwn(arguments, index)) return false
        var after = index + ROLE.length
        while (after < arguments.length && arguments[after].isWhitespace()) after++
        return after < arguments.length && arguments[after] == '='
    }

    /**
     * Whether the word at [index] stands on its own — it is not the tail of a longer
     * name. `myrrole` and `some.role` are not the argument `role`.
     */
    private fun standsOnItsOwn(
        arguments: String,
        index: Int,
    ): Boolean {
        val before = arguments.getOrNull(index - 1) ?: return true
        return !before.isLetterOrDigit() && before != '_' && before != '.'
    }

    /** The name of the argument the rule asks for. */
    private const val ROLE = "role"
}
