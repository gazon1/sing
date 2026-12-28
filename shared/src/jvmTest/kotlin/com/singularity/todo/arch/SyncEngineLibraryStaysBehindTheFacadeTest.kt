package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The published engine's vocabulary stays behind the app's facade.
 *
 * ## The failure this exists to prevent
 *
 * The published Sync Engine is a library the application does not own: its types
 * change when the library changes, and they say nothing about this application. The
 * moment a feature imports one of them, the coupling leaves the sync screen and
 * spreads - into a repository, into a ViewModel's state, into a feature's public API.
 * After that the library's version is a dependency of the product, and a bump of it
 * is a change of the product rather than of the protocol.
 *
 * So the app puts a face in front of the engine (`SingSyncFacade`) and the face is
 * the only thing feature code may talk to. That is a promise in a KDoc, and a promise
 * in a KDoc is not a rule: the import that breaks it compiles perfectly.
 *
 * ## The three rules
 *
 * - **the library is named in one package.** `io.github.gazon1.syncengine` may be
 *   named only from `com.singularity.todo.core.sync.engine` - the adapters, the
 *   composition and the facade. Everything else in the app is the app's own.
 * - **the orchestration is held by two files.** The library's engine package is the
 *   engine's own machinery: only the composition root may put it together, and only
 *   the facade may translate its answers. A third file that holds it is a second
 *   runtime, or a second vocabulary.
 * - **a feature reaches the engine package through the facade.** Feature code may
 *   name `SingSyncFacade`, the outcome it answers with and the summary it reports
 *   with, and nothing else of that package.
 * - **the engine is never published.** No production file hands the library's engine
 *   out as the result of a function: the engine is a detail of the composition root
 *   and the facade is the app's face of it. A published engine is a second door into
 *   the published library's vocabulary.
 *
 * ## What this does not cover
 *
 * The rules read the sources, not the types: they see an import, not a use of an
 * inferred type. A file that receives a library type as an argument without naming
 * it is not caught here. What is caught is the thing that actually happens - the
 * import - and the import is how the coupling starts.
 */
@Tag("fast")
class SyncEngineLibraryStaysBehindTheFacadeTest {
    @Test
    fun `the published library is named only inside the engine package`() {
        val offenders = namesTheLibraryOutsideTheEnginePackage(productionFiles())

        assertEquals(
            emptyList(),
            offenders,
            "these production files name $LIBRARY_PACKAGE outside $ENGINE_PACKAGE_PATH: " +
                "${offenders.joinToString()}. The published engine is a library the app does " +
                "not own; the moment its types leave the engine package, its version becomes " +
                "a dependency of the product. Answer through SingSyncFacade instead.",
        )
    }

    @Test
    fun `the library's orchestration is held by the composition and the facade`() {
        val offenders =
            productionFiles()
                .filter { it.code.contains(LIBRARY_ENGINE_PACKAGE) }
                .filterNot { it.path.endsWith(COMPOSITION_FILE) || it.path.endsWith(FACADE_FILE) }
                .map { it.path }

        assertEquals(
            emptyList(),
            offenders,
            "these production files hold the library's own machinery: ${offenders.joinToString()}. " +
                "Only $COMPOSITION_FILE may put the engine together and only $FACADE_FILE may " +
                "translate its answers. A third holder is a second runtime or a second " +
                "vocabulary.",
        )
    }

    @Test
    fun `a feature reaches the engine package through the facade and nothing else`() {
        val offenders = featureFilesReachingPastTheFacade(productionFiles())

        assertEquals(
            emptyList(),
            offenders,
            "these feature files name something of $ENGINE_PACKAGE_PATH other than the facade " +
                "and its outcome: " +
                "${offenders.joinToString()}. The facade is the app's face of the published " +
                "engine; a feature that names the engine package has learned the library's " +
                "vocabulary.",
        )
    }

    @Test
    fun `the rule catches a feature that names the engine package`() {
        // Positive control: a rule that has never fired is indistinguishable from a
        // rule that is not looking.
        val offender =
            SourceFile(
                path = "feature/tasks/Sneaky.kt",
                code =
                    """
                    package com.singularity.todo.feature.tasks

                    import com.singularity.todo.core.sync.engine.SyncEngineComposition

                    class Sneaky
                    """.trimIndent(),
            )

        val caught = featureFilesReachingPastTheFacade(listOf(offender))

        assertEquals(1, caught.size, "the rule must still catch a feature that names the engine package")
    }

    @Test
    fun `the rule lets a feature name the facade`() {
        // The other control: a rule that catches everything is as useless as a rule
        // that catches nothing. The facade is the one thing a feature may name.
        val allowed =
            SourceFile(
                path = "feature/tasks/Fine.kt",
                code =
                    """
                    package com.singularity.todo.feature.tasks

                    import com.singularity.todo.core.sync.engine.SingSyncFacade
                    import com.singularity.todo.core.sync.engine.SingSyncOutcome
                    import com.singularity.todo.core.sync.engine.SingPushSummary

                    class Fine
                    """.trimIndent(),
            )

        assertEquals(emptyList(), featureFilesReachingPastTheFacade(listOf(allowed)))
    }

    @Test
    fun `no production file publishes the engine`() {
        val offenders =
            productionFiles()
                .filter { it.code.contains(LIBRARY_ENGINE_PACKAGE) }
                .filter { file -> ENGINE_RETURNING_FUNCTION.containsMatchIn(file.code) }
                .map { it.path }

        assertEquals(
            emptyList(),
            offenders,
            "these production files publish the library's engine: ${offenders.joinToString()}. " +
                "The engine is a detail of the composition root; the facade is the app's " +
                "face of it, and a published engine is a second door into a library the " +
                "app does not own.",
        )
    }

    @Test
    fun `the rule catches a file that publishes the engine`() {
        // Positive control: a rule that has never fired is indistinguishable from a
        // rule that is not looking.
        val offender =
            SourceFile(
                path = "core/sync/engine/Sneaky.kt",
                code =
                    """
                    package com.singularity.todo.core.sync.engine

                    import io.github.gazon1.syncengine.engine.SyncEngine

                    class Sneaky {
                        fun engine(): SyncEngine = TODO()
                    }
                    """.trimIndent(),
            )

        val caught =
            listOf(offender)
                .filter { it.code.contains(LIBRARY_ENGINE_PACKAGE) }
                .filter { file -> ENGINE_RETURNING_FUNCTION.containsMatchIn(file.code) }

        assertEquals(1, caught.size, "the rule must still catch a file that publishes the engine")
    }

    /** The files that name the library and are not in the engine package. */
    private fun namesTheLibraryOutsideTheEnginePackage(files: List<SourceFile>): List<String> =
        files
            .filter { it.code.contains(LIBRARY_PACKAGE) }
            .filterNot { it.path.startsWith(ENGINE_PACKAGE_PATH) }
            .map { it.path }

    /** The feature files that name something of the engine package but the facade. */
    private fun featureFilesReachingPastTheFacade(files: List<SourceFile>): List<String> =
        files
            .filter { it.path.startsWith(FEATURE_PACKAGE_PATH) }
            .filter { file ->
                ENGINE_PACKAGE_SYMBOL.findAll(file.code).any { it.groupValues[1] !in FACADE_SYMBOLS }
            }.map { it.path }

    /** Every production Kotlin file, with its comments removed. */
    private fun productionFiles(): List<SourceFile> =
        SourceScan
            .productionRoots()
            .flatMap { root ->
                root
                    .walkTopDown()
                    .filter { it.isFile && it.extension == "kt" }
                    .map { file ->
                        SourceFile(
                            path = file.relativeTo(root).invariantSeparatorsPath,
                            code = file.readText().withoutComments(),
                        )
                    }
            }.toList()

    /** A production file, and the code in it. */
    private data class SourceFile(val path: String, val code: String)

    /** The source without its comments: a rule about dependencies is about code. */
    private fun String.withoutComments(): String = replace(BLOCK_COMMENT, "").replace(LINE_COMMENT, "")

    private companion object {
        /** The package the published library's types live in. */
        const val LIBRARY_PACKAGE: String = "io.github.gazon1.syncengine"

        /** The package of the library that holds the engine's own machinery. */
        const val LIBRARY_ENGINE_PACKAGE: String = "io.github.gazon1.syncengine.engine"

        /** The app's package that may hold the library's types. */
        const val ENGINE_PACKAGE_PATH: String = "core/sync/engine/"

        /** The app's feature packages. */
        const val FEATURE_PACKAGE_PATH: String = "feature/"

        /** The symbols of the engine package a feature may name. */
        val FACADE_SYMBOLS: Set<String> = setOf("SingSyncFacade", "SingSyncOutcome", "SingPushSummary")

        /** The file that puts the engine together. */
        const val COMPOSITION_FILE: String = "core/sync/engine/SyncEngineComposition.kt"

        /** The file that translates the engine's answers. */
        const val FACADE_FILE: String = "core/sync/engine/SingSyncFacade.kt"

        /** A symbol of the engine package, with its name. */
        val ENGINE_PACKAGE_SYMBOL: Regex = Regex("""com\.singularity\.todo\.core\.sync\.engine\.(\w+)""")

        /** A block comment. */
        val BLOCK_COMMENT: Regex = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL)

        /** A line comment. */
        val LINE_COMMENT: Regex = Regex("""//[^\n]*""")

        /** A function that hands the library's engine out. */
        val ENGINE_RETURNING_FUNCTION: Regex = Regex("""fun\s+\w+\s*\([^)]*\)\s*:\s*SyncEngine\b""")
    }
}
