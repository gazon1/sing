package com.singularity.todo.arch

/**
 * The dependencies the Settings feature may have on the features it composes.
 *
 * The rule lives here, apart from the test that reads the production sources
 * through it, because a rule that is only a step inside a test is a rule
 * nobody can hold in their head: this object says, in one place, what the
 * Settings host may name in the features it composes — and nothing else says
 * it.
 *
 * ## What the rule reads
 *
 * The contract is about IMPORT directives, and it says so plainly. A fully
 * qualified use written out at the call site —
 * `com.singularity.todo.feature.tags.TagsViewModel()` — carries no import, and
 * walks past this rule. Closing that hole is a compiler's job, not a test's:
 * the durable answer is a Gradle module boundary with the internals marked
 * `internal`, so the fully qualified call does not compile. Until such a
 * boundary exists, this rule holds the line where the dependency is written
 * down — it is NOT a compiler-enforced isolation, and it does not claim to be.
 *
 * See ADR `2026-12-13-the-settings-host-composes-features-through-their-entry-points`.
 */
internal object SettingsDependencyPolicy {
    /**
     * The features the Settings host composes, by the root of their package.
     *
     * A dependency on one of them is a dependency on another feature's code,
     * and only the names below may be used.
     */
    private val COMPOSED_FEATURES: List<String> =
        listOf(
            "com.singularity.todo.feature.backup",
            "com.singularity.todo.feature.tags",
            "com.singularity.todo.feature.profile",
        )

    /**
     * The production entry points the host may name in each composed feature.
     *
     * An entry point is a feature's own published way into the section it
     * owns: it resolves its own ViewModel and brings its own wiring, so the
     * host names the section and nothing behind it. The list is exact on
     * purpose — a rename or a new section trips the gate and forces the change
     * to be made deliberately.
     *
     * Being allowed here does not mean being used: the host may compose only
     * the sections it needs.
     */
    val PRODUCTION_ENTRY_POINTS: Map<String, Set<String>> =
        mapOf(
            "com.singularity.todo.feature.backup" to
                setOf(
                    "com.singularity.todo.feature.backup.BackupSettingsEntry",
                ),
            "com.singularity.todo.feature.tags" to
                setOf(
                    "com.singularity.todo.feature.tags.TagsSettingsEntry",
                    "com.singularity.todo.feature.tags.presentation.TagGroupsSettingsEntry",
                ),
            "com.singularity.todo.feature.profile" to
                setOf(
                    "com.singularity.todo.feature.profile.presentation.AccountSettingsScreen",
                ),
        )

    /**
     * The preview APIs: the shapes a feature publishes so that a preview can
     * draw the section it owns.
     *
     * They are NOT production entry points, and the rule keeps them apart on
     * purpose: a preview API is a way to DRAW a section, not a way to compose
     * one. The production path goes through the entry points above; a preview
     * goes through these.
     */
    val PREVIEW_APIS: Set<String> =
        setOf(
            "com.singularity.todo.feature.profile.presentation.AccountSettingsPreview",
            "com.singularity.todo.feature.tags.presentation.TagGroupsSettingsPreview",
        )

    /** Every name the Settings host may use from a composed feature. */
    val ALLOWED: Set<String> = PRODUCTION_ENTRY_POINTS.values.flatten().toSet() + PREVIEW_APIS

    /**
     * The imports that break the contract.
     *
     * This is the whole rule in one place: the production check and the
     * controls both go through it, so a control proves the rule that runs and
     * not a private predicate beside it.
     */
    fun violationsIn(imports: Iterable<String>): List<String> =
        imports.filter { name -> name.isFromAComposedFeature() && name !in ALLOWED }.distinct()

    /** Whether [name] names something of one of the composed features. */
    private fun String.isFromAComposedFeature(): Boolean =
        COMPOSED_FEATURES.any { root -> this == root || startsWith("$root.") }
}
