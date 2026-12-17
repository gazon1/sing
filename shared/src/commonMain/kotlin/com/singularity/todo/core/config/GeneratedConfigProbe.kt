package com.singularity.todo.core.config

import com.singularity.todo.core.config.AppConfig.Defaults

/**
 * The proof that the Pkl-generated configuration is reachable from `commonMain`.
 *
 * The generated Kotlin is plain Kotlin — no Android- or JVM-only types — so this
 * one file compiles for the Android target and for the JVM Desktop one. That is
 * the whole claim of #3665, and this file is what makes the claim checkable: a
 * Pkl module that produced a JVM-only type breaks this compilation on both
 * targets instead of on one of them.
 *
 * It reads a value out of the generated type rather than carrying one. The
 * generated API is a *shape*; the values are a separate question, and the ADR
 * `2026-12-16-the-pkl-app-config-boundary` is where that question is answered.
 */
object GeneratedConfigProbe {
    /** The name of the theme the configuration asks for. */
    fun themeName(defaults: Defaults): String = defaults.theme.value
}
