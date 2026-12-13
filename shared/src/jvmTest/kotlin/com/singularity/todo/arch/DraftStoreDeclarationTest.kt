package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The draft port is declared once in the production sources.
 *
 * ## Why the sources and not the graph
 *
 * `DraftStoreGraphTest` (in `:desktopApp`) reads the resolution off the application
 * graph: it counts the declarations the modules retain and resolves the port from the
 * built graph. That count cannot see a second declaration *inside* one module — a
 * module holds one mapping per type, so two declarations of the port in the same
 * module collapse into one before anything is loaded, and the graph sees a single
 * declaration either way.
 *
 * The source tree is where that case is visible. A declaration is a `single`, a
 * `factory`, a `scoped` or a `viewModel` of the port, or a `bind` of the port onto
 * some other definition; counting them in the sources counts every one of them,
 * wherever it is written and in whichever module.
 *
 * ## What the count is for
 *
 * The port used to be bound twice — the bare store and the user-scoped wrapper — and
 * Koin resolved the duplicate by overriding the first with the second, silently, so
 * the resolution was a property of the module list rather than of a decision. The two
 * were merged on 2026-11-05 (`#2548`); this rule is the proof that the merge holds.
 *
 * The scan covers the production sources of every module the architecture gates read:
 * `:shared`, `:core-domain`, `:core-database` and `:mvi`. The app shells
 * (`:androidApp`, `:desktopApp`) bind platform ports, not the draft port, and the
 * graph test covers the modules they load.
 */
@Tag("fast")
class DraftStoreDeclarationTest {
    @Test
    fun `the draft port is declared once in the production sources`() {
        val declarations = declarationsOfThePort()

        assertEquals(
            1,
            declarations.size,
            "the draft port must be declared exactly once - a second declaration makes " +
                "the resolution an accident of the order the modules are loaded in: " +
                "${declarations.joinToString()}",
        )
    }

    @Test
    fun `the one declaration of the draft port is the user-scoped wrapper`() {
        val declaration = declarationsOfThePort().single()

        assertEquals(
            "core/di/CoreDiModule.kt",
            declaration.file,
            "the draft port belongs to the core module - the store itself is a core " +
                "primitive and the wrapper is what scopes it to the current identity",
        )
    }

    /**
     * Every declaration of the port, and where it is written.
     *
     * A declaration is a binding call whose type argument is the port, or a `bind`
     * of the port onto a definition built as something else. The comments are
     * stripped first, so a declaration named in a KDoc is not a declaration.
     */
    private fun declarationsOfThePort(): List<Declaration> {
        val pattern =
            Regex(
                """\b(single|factory|scoped|viewModel|prototype)\s*<\s*DraftStore\s*>|""" +
                    """\bbind\s*<\s*DraftStore\s*>""",
            )
        return SourceScan.productionSources
            .filter { source -> pattern.containsMatchIn(source.text) }
            .flatMap { source ->
                val relative =
                    source.file.path.replace(File.separatorChar, '/').let { path ->
                        path.substringAfter("/kotlin/com/singularity/todo/", path)
                    }
                pattern.findAll(source.text).map { match ->
                    Declaration(relative, match.value)
                }
            }.toList()
    }

    /** One declaration of the port, and where it is written. */
    private data class Declaration(val file: String, val call: String)
}
