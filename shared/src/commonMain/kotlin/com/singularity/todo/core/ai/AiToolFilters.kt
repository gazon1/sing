package com.singularity.todo.core.ai

/**
 * Filters [tools] based on [RemoteConfigSnapshot.mcpToolFlags].
 *
 * Flags are keyed by the tool's name — the same name the tool is registered under, the
 * same name the catalogue declares, and the same name the agent calls. A flag value of
 * `false` means the tool is disabled and is excluded from the returned list. Missing
 * flags are treated as `true` (opt-in per-tool disablement).
 *
 * ## Why the name is read from the tool
 *
 * The key used to be read by reflection, from the tool class's `NAME` constant, and it
 * was read *wrong*: the Kotlin compiler compiles a `const val` in a companion object as
 * a static field of the **containing class**, so the lookup raised
 * `NoSuchFieldException`, the enclosing `catch` turned it into `null`, and a tool with
 * no ID has no flag key — so **no flag ever matched a tool**, in the app and in the MCP
 * server alike (ADR 2026-10-20-the-kill-switch-was-never-applied).
 *
 * The name does not have to be guessed at all. The tool carries the name it is
 * registered under, and the runtime wiring test proves on both platforms that it equals
 * the catalogue's name and the class's `NAME` constant. Reading a name that is already
 * there is one fact with one owner; reading it out of the bytecode is a second copy of
 * it, and the copy was wrong.
 */
fun filterTools(
    tools: List<AppTool>,
    flags: Map<String, Boolean>,
): List<AppTool> =
    tools.filter { tool ->
        // A flag explicitly says false → the tool is disabled.
        // Missing flag = not disabled (default true).
        flags[tool.name] != false
    }
