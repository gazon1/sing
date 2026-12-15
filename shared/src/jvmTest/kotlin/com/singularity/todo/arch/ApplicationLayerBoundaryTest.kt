package com.singularity.todo.arch

import com.lemonappdev.konsist.api.declaration.KoFileDeclaration
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The boundaries the ownership refactoring opened, checked on the sources.
 *
 * ## What this pins
 *
 * Three claims, and each of them is a claim about *where a thing lives*:
 *
 * - the seams that became neutral — `core/wipe`, `core/draft`, `core/repository` —
 *   name no feature. A core file that imports a feature makes that feature part of
 *   core's contract, and every module above it inherits the dependency.
 * - the reset's implementation lives in the application layer, next to the
 *   participant list it coordinates. `core` holds the contract; the application
 *   holds the answer to it.
 * - `core/wipe` holds the contract and no implementation of it.
 *
 * ## What is deliberately NOT checked here
 *
 * The *wiring* — that the application module is added to the module list rather
 * than `includes()`d, and that the binding is visible in the root scope — is a fact
 * about a running graph, and a running graph is what the platform tests build:
 * `ContentResetterGraphTest` and `DraftStoreGraphTest` resolve from the desktop
 * application's own composition root, and `AndroidGraphResolutionTest` resolves
 * from the Android one. A module that was included instead of added would not be
 * in those graphs, and those tests would fail.
 *
 * A previous version of this gate read the module list out of the sources and
 * matched `add(` and `includes(` in the text. That was a second answer to a
 * question the graph already answers, and the two answers drift: the source
 * scan kept a copy of the module list that the application no longer had to
 * match. Reading a Koin module list as text is also a parser of somebody else's
 * language.
 *
 * ## How the sources are read
 *
 * With [CommonMainKonsistScope] — the project's existing Konsist scope over every
 * production module — so that an import in a comment is not an import, and a
 * declaration is a declaration rather than a mention.
 */
@Tag("fast")
class ApplicationLayerBoundaryTest {
    private val scope = CommonMainKonsistScope.scope

    /**
     * The core packages that became neutral: they hold ports and primitives, and
     * a feature import in any of them makes the product's inventory part of core.
     */
    private val neutralCorePackages =
        listOf(
            "core/wipe",
            "core/draft",
            "core/repository",
        )

    @Test
    fun `the neutral core packages import no feature`() {
        val offenders =
            scope.files
                .filter { file -> file.packagePath() in neutralCorePackages }
                .flatMap { file ->
                    file.imports
                        .filter { it.name.startsWith(FEATURE_PACKAGE) }
                        .map { import -> "${file.packagePath()}: ${import.name}" }
                }

        assertTrue(
            offenders.isEmpty(),
            "These core files import a feature. The seams they hold are neutral — a " +
                "core file that names a feature makes that feature part of core's " +
                "contract, and every module above core inherits the dependency:\n" +
                offenders.joinToString("\n") { "  - $it" },
        )
    }

    @Test
    fun `the profile content reset lives in the application layer`() {
        val implementations =
            scope.files
                .flatMap { file -> file.classes() + file.objects() }
                .filter { declaration -> declaration.parents().any { it.name == CONTENT_RESETTER } }

        assertEquals(
            1,
            implementations.size,
            "the reset implementation must exist exactly once: " +
                implementations.joinToString { it.name },
        )

        val path = implementations.single().path.replace('\\', '/')
        assertTrue(
            path.contains("/application/"),
            "the reset implementation must live in the application layer, next to the " +
                "participant list it coordinates — a reusable core primitive does not " +
                "know which features the product has: $path",
        )
    }

    @Test
    fun `core wipe declares the contract and holds no implementation of it`() {
        val contract =
            scope.files.singleOrNull { file ->
                file.packagePath() == "core/wipe" &&
                    file.path.replace('\\', '/').endsWith("/core/wipe/ContentResetter.kt")
            }

        val contractFile = assertNotNull(contract, "core/wipe must hold the ContentResetter contract")

        assertTrue(
            contractFile.interfaces().any { it.name == CONTENT_RESETTER },
            "core/wipe must declare the contract: an interface named ContentResetter",
        )

        assertTrue(
            contractFile.classes().none { declaration -> declaration.parents().any { it.name == CONTENT_RESETTER } },
            "core/wipe must hold no implementation of the contract — the implementation " +
                "belongs to the application layer: " +
                contractFile
                    .classes()
                    .filter { declaration -> declaration.parents().any { it.name == CONTENT_RESETTER } }
                    .joinToString { it.name },
        )
    }

    /**
     * A rule that only ever sees the correct tree proves nothing about the tree it
     * has to catch: the check above would pass if the scan read nothing at all.
     */
    @Test
    fun `the rule sees a feature import when there is one`() {
        val featureImports =
            scope.files
                .flatMap { file -> file.imports.filter { it.name.startsWith(FEATURE_PACKAGE) } }

        assertTrue(
            featureImports.isNotEmpty(),
            "the scan must be able to see a feature import — otherwise the neutral-core " +
                "check above passes for the wrong reason",
        )
    }

    /** The package path of a file, e.g. `core/wipe`. */
    private fun KoFileDeclaration.packagePath(): String {
        val sourcePath = CommonMainKonsistScope.sourcePath(path)
        return sourcePath.substringBeforeLast('/', "").removePrefix("com/singularity/todo/")
    }

    private companion object {
        const val FEATURE_PACKAGE = "com.singularity.todo.feature"
        const val CONTENT_RESETTER = "ContentResetter"
    }
}
