package com.singularity.todo.arch

import com.lemonappdev.konsist.api.Konsist
import com.lemonappdev.konsist.api.container.KoScope
import com.lemonappdev.konsist.api.declaration.KoFileDeclaration
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * No core package depends on a feature package (#3506).
 *
 * ## The rule
 *
 * A file in a `com.singularity.todo.core.*` package must not depend on a package under
 * `com.singularity.todo.feature.*` — neither by an import, nor by a fully qualified name
 * written in the code.
 *
 * The rule is about **packages**, not about names. The rule before it named four models
 * (`Task`, `Note`, `Project`, `Tag`) and read the syntax tree to find them; a package that
 * published a fifth model walked past it, and so did a model reached through an import
 * alias or a typealias. A package rule has no list of names to keep up to date: a new
 * feature package, a renamed model and a model that arrives in a new shape are all covered
 * by the same sentence, because the sentence is about where the type lives.
 *
 * A dependency is a *package* reference, so a type that merely shares a simple name with a
 * feature type is not a dependency: `com.singularity.todo.core.other.Task` is a core type,
 * and the rule leaves it alone.
 *
 * ## What is neutral, and what is debt
 *
 * The neutral vocabulary of the core libraries stays neutral: `TextMatchQuery`,
 * `TextMatchRange`, `SearchColumn`, `FreeTextRule`, `TextMatchPlan` and `SearchMode` live in
 * `:core-domain`'s `com.singularity.todo.core.search`, and the FTS DAO and the shared text
 * renderer speak them. A core package may depend on those — they are the core's own words.
 *
 * The application's feature packages are a different matter. A core package that reaches
 * into them owns the feature's questions, and the epic that owns that debt is #3510. The
 * packages that owe it are named in [DEBT_PACKAGES]; every other core package is neutral,
 * and a dependency on a feature package is a finding.
 *
 * ## What the rule reads
 *
 * The rule reads every source set of the three modules where the application meets the core:
 * `commonMain`, `jvmMain`, `androidMain` and `jvmAndroidMain` of `:shared`, `commonMain` of
 * `:core-domain`, and `commonMain`, `jvmMain` and `androidMain` of `:core-database`. A core
 * package may just as well live in a platform source set as in the common one, and a rule
 * that read only the common one would report green over half of the core.
 *
 * The files and their imports come from Konsist — the library the other architecture gates
 * read the tree with. Konsist reads an import the way the compiler does: an aliased import
 * (`import ...model.Task as WorkItem`) and a star import (`import ...model.*`) name the
 * same package as the plain one. The fully qualified names are found in the code of the
 * file, with the comments and the literals blanked out by [KotlinText]: a mention in a
 * KDoc, in a comment or in a string is prose, not a dependency.
 *
 * ## The controls
 *
 * A rule that has never fired is indistinguishable from a rule that is not looking, so the
 * rule is exercised on synthetic sources: a dependency written as an import, one written as
 * a fully qualified name, a mention in a comment and in a string, and a dependency on the
 * neutral vocabulary of `:core-domain` — which is allowed.
 */
@Tag("fast")
class CoreDoesNotDependOnFeatureTest {
    @Test
    fun `no core package depends on a feature package`() {
        val violations = scan().violations

        if (violations.isNotEmpty()) {
            fail(
                "A core package depends on a feature package:\n" +
                    violations.joinToString("\n") { "  - " + it.report() } +
                    "\n\nThe vocabulary of a feature belongs to the feature. A core package that " +
                    "speaks it owns the feature's questions — move the contract to the feature " +
                    "that owns it (#3506), or move the core package into the core libraries (#3510).",
            )
        }
    }

    @Test
    fun `the rule sees a dependency written as an import`() {
        val source =
            """
            package com.singularity.todo.core.search

            import com.singularity.todo.feature.tasks.domain.model.Task

            interface SearchTextIndex {
                fun observeTasks(): List<Task>
            }
            """.trimIndent()

        assertEquals(
            listOf("com.singularity.todo.feature.tasks.domain.model"),
            forbiddenBy(source, imports = listOf("com.singularity.todo.feature.tasks.domain.model.Task")),
            "the rule did not read the import — a core package that imports a feature package " +
                "depends on it, and the rule above is vacuous without that",
        )
    }

    @Test
    fun `the rule sees a dependency written as a fully qualified name`() {
        // The same dependency, written out in full and with no import at all.
        val source =
            """
            package com.singularity.todo.core.search

            interface SearchTextIndex {
                fun observeTasks(): List<com.singularity.todo.feature.tasks.domain.model.Task>
            }
            """.trimIndent()

        assertEquals(
            listOf("com.singularity.todo.feature.tasks.domain.model"),
            forbiddenBy(source, imports = emptyList()),
            "the rule read only the imports — a fully qualified name is a dependency too, and a " +
                "rule that stopped at the import list walked past this one",
        )
    }

    @Test
    fun `the rule does not read a mention in a comment, in a doc or in a string`() {
        val source =
            """
            package com.singularity.todo.core.search

            /**
             * The index answers in the feature's words — see
             * [com.singularity.todo.feature.tasks.domain.model.Task].
             */
            interface SearchTextIndex {
                // A mention of com.singularity.todo.feature.notes.Note in a comment.
                fun observeTasks(): String = "com.singularity.todo.feature.notes.Note"
            }
            """.trimIndent()

        assertEquals(
            emptyList(),
            forbiddenBy(source, imports = emptyList()),
            "the rule read prose as a dependency — a name in a comment, in a KDoc or in a string " +
                "is not a reference the compiler resolves",
        )
    }

    @Test
    fun `a core package may depend on the neutral vocabulary of the core library`() {
        // The neutral vocabulary stays neutral: it lives in :core-domain, under the core's own
        // package, and the FTS DAO and the shared text renderer speak it.
        val source =
            """
            package com.singularity.todo.core.search

            import com.singularity.todo.core.search.TextMatchQuery

            interface SearchTextIndex {
                fun observeTasks(query: TextMatchQuery): String
            }
            """.trimIndent()

        assertEquals(
            emptyList(),
            forbiddenBy(source, imports = listOf("com.singularity.todo.core.search.TextMatchQuery")),
            "the rule forbade the neutral vocabulary of :core-domain — those types are the " +
                "core's own words, and the rule is about the features' packages",
        )
    }

    @Test
    fun `the debt list names exactly the core packages that owe it`() {
        val scan = scan()
        val silent = DEBT_PACKAGES.filterNot { it in scan.debtPackages }.sorted()
        val unlisted = scan.debtPackages.filterNot { it in DEBT_PACKAGES }.sorted()

        assertTrue(
            silent.isEmpty() && unlisted.isEmpty(),
            "the debt list and the tree disagree.\n" +
                "Named as debt, but nothing is owed: " + silent.joinToString() + ".\n" +
                "Owe a debt, but not named: " + unlisted.joinToString() + ".\n" +
                "An entry goes when the package is decoupled; a new debt is named here, with " +
                "the issue that owns it (#3510).",
        )
    }

    @Test
    fun `the rule reads a core file at all`() {
        assertTrue(
            scan().coreFiles.isNotEmpty(),
            "the rule found no core file to read — the roots the build declares are not where " +
                "this test expects them, and a rule over nothing reports green",
        )
    }

    @Test
    fun `the rule reads every source set it names`() {
        // A root the build does not hand over is a root the rule silently skips: the rule
        // reports green over less code, and nobody notices.
        val missing = ROOTS.mapNotNull { root -> root.property.takeIf { System.getProperty(it) == null } }

        assertTrue(
            missing.isEmpty(),
            "the build did not hand over these source roots, so the rule skipped them: " +
                missing.joinToString() + ". Declare them in shared/build.gradle.kts.",
        )
    }

    // ── the scan ──────────────────────────────────────────────────────────────────

    /** The scan over the tree: the core files, and the dependencies the rule forbids. */
    private fun scan(): Scan = Scan(scope)

    /**
     * The rule as a pure function of a core file's references.
     *
     * The controls run it over synthetic sources, so the rule is exercised without a tree:
     * a rule that only ever runs over the repository is a rule whose breakage nobody notices
     * until it finds a violation.
     */
    private fun forbiddenBy(
        source: String,
        imports: List<String>,
    ): List<String> {
        val references =
            imports + FEATURE_REFERENCE.findAll(KotlinText.stripCode(source)).map { it.value }.toList()
        val knownPackages =
            (imports.map { it.substringBeforeLast('.') } + references.map { it.substringBeforeLast('.') }).toSet()

        return forbiddenFeaturePackages(CORE_PACKAGE, references, knownPackages)
    }

    /**
     * The scan over the Konsist scope: the core files, the packages that owe the debt, and
     * the dependencies the rule forbids.
     */
    private class Scan(scope: KoScope) {
        private val files = scope.files

        /** The core files — the ones the rule judges. */
        val coreFiles: List<KoFileDeclaration> =
            files.filter { packageOf(it.path).startsWith(CORE_PACKAGE_PREFIX) }

        /** Every package the tree knows. */
        private val knownPackages: Set<String> = files.map { packageOf(it.path) }.toSet()

        /** The core packages that depend on a feature package — the debt, named or not. */
        val debtPackages: Set<String> =
            coreFiles
                .filter { file -> featureDependencies(referencesOf(file), knownPackages).isNotEmpty() }
                .map { file -> packageOf(file.path) }
                .toSet()

        /** The dependencies the rule forbids, one finding per file and feature package. */
        val violations: List<Violation> =
            coreFiles
                .flatMap { file ->
                    forbiddenFeaturePackages(packageOf(file.path), referencesOf(file), knownPackages)
                        .map { featurePackage ->
                            Violation(describe(file.path), packageOf(file.path), featurePackage)
                        }
                }.sortedBy { it.path }

        /** The references a file holds: its imports and the names it writes out in full. */
        private fun referencesOf(file: KoFileDeclaration): List<String> =
            file.imports.map { it.name } +
                FEATURE_REFERENCE.findAll(KotlinText.stripCode(file.text)).map { it.value }.toList()
    }

    /** A dependency the rule forbids. */
    private data class Violation(val path: String, val packageName: String, val featurePackage: String) {
        /** The line the failure message shows. */
        fun report(): String = "$path: $packageName depends on $featurePackage"
    }

    companion object {
        /** The prefix of a core package. */
        private const val CORE_PACKAGE_PREFIX = "com.singularity.todo.core."

        /** The prefix of a feature package. */
        private const val FEATURE_PACKAGE_PREFIX = "com.singularity.todo.feature."

        /** The core package the synthetic sources of the controls live in. */
        private const val CORE_PACKAGE = "com.singularity.todo.core.search"

        /**
         * A feature package written out in full — in an import or in the code.
         *
         * The name is read to the end of the identifier, and the package is the part before
         * the last dot: a reference names a package and a type, and the rule is about the
         * package.
         */
        private val FEATURE_REFERENCE =
            Regex("com\\.singularity\\.todo\\.feature\\.[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)*")

        /**
         * The core packages whose reach into the application's features is known debt.
         *
         * Each entry is a *package*: the rule is about packages, and an entry that named a
         * class would be a rule about names again. Epic #3510 owns the debt — it is the epic
         * that decouples the core from the features' domain models — and an entry goes when
         * the package is decoupled, not when it grows quiet.
         *
         * - `core/di` — the composition root binds the features' own modules.
         * - `core/backup` — the exporter and the importer speak the features' rows.
         * - `core/sync` — the synchronizer reads the features' documents.
         * - `core/seed` — the seed writes the features' rows.
         * - `core/wipe` — the wipe erases the features' rows.
         * - `core/settings` — the settings contributors are the features' own.
         * - `core/database` — the entity-to-model mapping of the database tier.
         * - `core/repository` — the shared repositories are profile-aware.
         * - `core/attachments` and `core/attachments/annotation` — the attachment ports carry
         *   a task id, and the annotation says which.
         * - `core/auth` — the auth guard names the login screen.
         * - `core/draft` — the draft store is profile-aware.
         * - `core/mcp` — the MCP tools are the features' tools.
         * - `core/notifications` — the reminder delivery is the features'.
         * - `core/security` — the secure storage is profile-aware.
         * - `core/tree` — the cascade walks the task and project trees (#3509).
         * - `core/work` — the background work is the features'.
         */
        private val DEBT_PACKAGES =
            setOf(
                "com.singularity.todo.core.attachments",
                "com.singularity.todo.core.attachments.annotation",
                "com.singularity.todo.core.auth",
                "com.singularity.todo.core.backup",
                "com.singularity.todo.core.database",
                "com.singularity.todo.core.di",
                "com.singularity.todo.core.draft",
                "com.singularity.todo.core.mcp",
                "com.singularity.todo.core.notifications",
                "com.singularity.todo.core.repository",
                "com.singularity.todo.core.security",
                "com.singularity.todo.core.seed",
                "com.singularity.todo.core.settings",
                "com.singularity.todo.core.sync",
                "com.singularity.todo.core.tree",
                "com.singularity.todo.core.wipe",
                "com.singularity.todo.core.work",
            )

        /**
         * A source root the rule reads: the module it belongs to, and the system property
         * the build hands that root over under.
         *
         * The property is named, not derived: the build says where each tree is, and a tree
         * the build does not name is a tree the rule cannot see.
         */
        private data class Root(val module: String, val property: String)

        /**
         * Every root the rule reads: the three modules where the application meets the core,
         * and every source set of each.
         */
        private val ROOTS =
            listOf(
                Root("shared", "commonMain.root"),
                Root("shared", "jvmMain.root"),
                Root("shared", "androidMain.root"),
                Root("shared", "jvmAndroidMain.root"),
                Root("core-domain", "coreDomain.root"),
                Root("core-database", "coreDatabase.root"),
                Root("core-database", "coreDatabaseJvmMain.root"),
                Root("core-database", "coreDatabaseAndroidMain.root"),
            )

        /** The one Konsist scope over the whole tree, built once per JVM. */
        private val scope: KoScope by lazy {
            ROOTS
                .map { root -> Konsist.scopeFromExternalDirectory(rootPath(root)) }
                .reduce { all, next -> all + next }
        }

        /** The absolute path of a root, as the build handed it over. */
        private fun rootPath(root: Root): String =
            System.getProperty(root.property)
                ?: error("${root.property} system property is not set — see the jvmTest task config")

        /**
         * The package of a file, read from the path.
         *
         * The directory layout mirrors the packages, so the path says what the package is —
         * and the path is the same for every module, which a package read from the sources
         * would not be.
         */
        private fun packageOf(path: String): String =
            path
                .substringAfterLast("/kotlin/")
                .substringBeforeLast('/', "")
                .replace('/', '.')

        /** The path a finding shows: the module, the source set and the path inside it. */
        private fun describe(path: String): String {
            val afterSrc = path.substringAfterLast("/src/")
            val sourceSet = afterSrc.substringBefore('/')
            return "${moduleOf(path)}/$sourceSet/${path.substringAfterLast("/kotlin/")}"
        }

        /** The module a file belongs to, read from the path the build handed over. */
        private fun moduleOf(path: String): String = path.substringBeforeLast("/src/").substringAfterLast('/')

        /**
         * The feature packages the file at [packageName] depends on that the rule forbids.
         *
         * The rule is one function, and the controls run it as the scan runs it: a control
         * that exercises a copy of the rule proves that the copy works.
         */
        private fun forbiddenFeaturePackages(
            packageName: String,
            references: List<String>,
            knownPackages: Set<String>,
        ): List<String> =
            if (!packageName.startsWith(CORE_PACKAGE_PREFIX) || packageName in DEBT_PACKAGES) {
                emptyList()
            } else {
                featureDependencies(references, knownPackages)
            }

        /**
         * The feature packages the references hold that the rule forbids.
         *
         * A reference is resolved to the package it names: the longest package the tree knows
         * that the reference starts with. A reference that names no known package belongs to a
         * library, and the rule leaves it alone.
         */
        private fun featureDependencies(
            references: List<String>,
            knownPackages: Set<String>,
        ): List<String> =
            references
                .mapNotNull { reference -> packageOf(reference, knownPackages) }
                .filter { it.startsWith(FEATURE_PACKAGE_PREFIX) }
                .distinct()
                .sorted()

        /** The package a reference names, or null when it names none the tree knows. */
        private fun packageOf(
            reference: String,
            knownPackages: Set<String>,
        ): String? =
            knownPackages
                .filter { reference == it || reference.startsWith(it + ".") }
                .maxByOrNull { it.length }
    }
}
