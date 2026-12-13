package com.singularity.todo.arch

import java.io.File

/**
 * The boundary the settings feature may not cross, as a rule over the names
 * the feature uses.
 *
 * The rule is kept apart from the test that applies it for two reasons. The
 * test's own class would otherwise carry more members than a test class is
 * meant to, and a rule that has never fired is indistinguishable from one that
 * is not looking — so the rule has to be runnable on its own, over a synthetic
 * name, without the test's subject (the settings feature's real sources) in
 * the picture.
 *
 * A name is read two ways, because a dependency can be written two ways: an
 * import, or a fully qualified name written out where it is used. The first
 * version of this rule read import lines only, and a fully qualified reference
 * walked straight past it — the gate would have held a line that a single
 * keyword could step over. Both are read now.
 *
 * Two scopes, because the host and the rest of its feature are not the same
 * subject:
 *
 * - **The host** ([HOST_FILE]) composes the sections other features own, so it
 *   may name another feature only through that feature's published entry point
 *   ([HOST_ENTRY_POINTS]). The list is exact on purpose: a rename or a new
 *   section trips the gate and forces the change to be made deliberately, in
 *   the same commit that makes it.
 * - **The rest of the feature** may not reach into another feature's
 *   implementation at all: no other feature's ViewModel, state type, event
 *   type, intent type or screen, and no name from another feature's
 *   `viewmodel` or `data` package. A wildcard import is refused outright —
 *   `import com.singularity.todo.feature.tags.*` names a package, and a rule
 *   that reads import lines cannot see what a package contains.
 *
 * The application's routing vocabulary (`com.singularity.todo.feature.nav.`)
 * is not another feature's internals: a destination navigating is the shell's
 * shared language. Neither is another feature's *domain* types (`TaskId`,
 * `NoteId`, `TaskPriority`, the saved agenda views port) — the settings
 * preferences are expressed in them, so they are shared vocabulary. This rule
 * does not claim those are free; it claims they are not its business.
 */
internal object SettingsFeatureBoundary {
    /** The file that composes the settings sections: the host. */
    const val HOST_FILE = "SettingsScreen.kt"

    private const val FEATURE_ROOT = "com.singularity.todo.feature."
    private const val SETTINGS_ROOT = "com.singularity.todo.feature.settings."
    private const val NAV_ROOT = "com.singularity.todo.feature.nav."

    /** A qualified name in code: the characters a Kotlin name is made of. */
    private val QUALIFIED_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)+")

    /**
     * The entry points the host may compose.
     *
     * Each of these is a feature's own published way into the settings section
     * it owns: it resolves its own ViewModel and brings its own wiring, so the
     * host names the section and nothing behind it.
     */
    val HOST_ENTRY_POINTS: Set<String> =
        setOf(
            "com.singularity.todo.feature.backup.BackupSettingsEntry",
            "com.singularity.todo.feature.calendarSync.presentation.CalendarSyncSettingsScreen",
            "com.singularity.todo.feature.profile.presentation.AccountSettingsPreview",
            "com.singularity.todo.feature.profile.presentation.AccountSettingsScreen",
            "com.singularity.todo.feature.sync.presentation.SyncSettingsScreen",
            "com.singularity.todo.feature.tags.TagsSettingsEntry",
            "com.singularity.todo.feature.tags.presentation.TagGroupsSettingsEntry",
            "com.singularity.todo.feature.tags.presentation.TagGroupsSettingsPreview",
        )

    /** The settings feature's production sources. */
    fun sources(): List<File> =
        settingsRoot()
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .toList()

    /** Every import in the settings feature, with the file it came from. */
    fun imports(): List<Pair<File, String>> =
        sources().flatMap { file ->
            file
                .readLines()
                .filter { it.startsWith("import ") }
                .map { file to it.removePrefix("import ").trim() }
        }

    /**
     * Every name the settings feature gives to another feature, with the file
     * it came from — an import and a fully qualified reference alike.
     *
     * A comment is not a dependency, so the lines of a comment are not read:
     * a KDoc link to another feature's type is a pointer in prose, and a rule
     * that read it would make prose a finding.
     */
    fun references(): List<Pair<File, String>> =
        sources().flatMap { file ->
            file.readLines().flatMap { line -> referencesIn(file, line) }
        }

    /** The names one line of the settings feature gives to another feature. */
    fun referencesIn(
        file: File,
        line: String,
    ): List<Pair<File, String>> =
        when {
            line.startsWith("import ") -> {
                listOf(file to importedName(line))
            }

            line.trimStart().startsWith("//") ||
                line.trimStart().startsWith("*") ||
                line.trimStart().startsWith("/*") -> {
                emptyList()
            }

            line.trimStart().startsWith("package ") -> {
                emptyList()
            }

            else -> {
                qualifiedNames(line).map { file to it }
            }
        }

    /**
     * The name an import line brings in.
     *
     * An alias is dropped: `import com.singularity.todo.feature.tags.TagsViewModel
     * as VM` names the ViewModel, and the alias only renames it for the file
     * that imports it. Keeping the alias would hide the very name the rule
     * looks for.
     */
    private fun importedName(line: String): String =
        line
            .removePrefix("import ")
            .trim()
            .removeSuffix(";")
            .substringBefore(" as ")
            .trim()

    /** The fully qualified names a line of code names. */
    private fun qualifiedNames(line: String): List<String> =
        QUALIFIED_NAME
            .findAll(line)
            .map { it.value }
            .filter { it.startsWith(FEATURE_ROOT) }
            .toList()

    /**
     * The host's rule: another feature may be named only through its entry point.
     */
    fun hostOffenders(imports: List<Pair<File, String>>): List<String> =
        imports.mapNotNull { (file, name) ->
            if (!isHost(file)) return@mapNotNull null
            val reason = hostReason(name) ?: return@mapNotNull null
            "${file.name}: $name — $reason"
        }

    /**
     * The rest of the feature's rule: no other feature's implementation at all.
     */
    fun featureOffenders(imports: List<Pair<File, String>>): List<String> =
        imports.mapNotNull { (file, name) ->
            if (isHost(file)) return@mapNotNull null
            val reason = featureReason(name) ?: return@mapNotNull null
            "${file.name}: $name — $reason"
        }

    /** Why the host may not name [name], or null when it may. */
    fun hostReason(name: String): String? =
        when {
            isFeatureWildcard(name) -> "a wildcard import names a package, not an entry point"
            !isForeign(name) -> null
            isRouting(name) -> null
            name in HOST_ENTRY_POINTS -> null
            else -> "the host may name only the entry points it composes"
        }

    /** Why the rest of the feature may not name [name], or null when it may. */
    fun featureReason(name: String): String? =
        when {
            isFeatureWildcard(name) -> "a wildcard import hides what it names"
            !isForeign(name) -> null
            isRouting(name) -> null
            isImplementation(name) -> "it is another feature's implementation"
            else -> null
        }

    /** Another feature's implementation: its ViewModel, its state, its screen. */
    private fun isImplementation(name: String): Boolean {
        val simpleName = name.substringAfterLast('.')
        return simpleName.endsWith("ViewModel") ||
            simpleName.endsWith("UiState") ||
            simpleName.endsWith("UiEvent") ||
            simpleName.endsWith("Intent") ||
            simpleName.endsWith("Screen") ||
            name.split('.').any { it == "viewmodel" || it == "data" }
    }

    /** Is this the host — the file that composes the sections other features own? */
    fun isHost(file: File): Boolean = file.name == HOST_FILE

    /** A name of another feature — the settings feature itself is not foreign. */
    fun isForeign(name: String): Boolean =
        name.startsWith(FEATURE_ROOT) &&
            !name.startsWith(SETTINGS_ROOT) &&
            name != SETTINGS_ROOT.trimEnd('.')

    /** `import com.singularity.todo.feature.tags.*` — a package, not a name. */
    fun isFeatureWildcard(name: String): Boolean = name.startsWith(FEATURE_ROOT) && name.endsWith(".*")

    private fun isRouting(name: String): Boolean = name.startsWith(NAV_ROOT)

    private fun settingsRoot(): File =
        File(
            System.getProperty("commonMain.root")
                ?: error(
                    "commonMain.root system property is not set — " +
                        "see the jvmTest task config in shared/build.gradle.kts",
                ),
            "com/singularity/todo/feature/settings",
        )
}
