package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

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

    /**
     * The rule itself, and the tree it reads.
     *
     * The rule is "exactly one declaration". A rule that only counts has no way
     * of saying what a violation looks like, and a rule whose violation cannot
     * be produced is a rule that has never been seen to fire. So the violation is
     * a value here — the same function the production test reads the tree with —
     * and the controls below produce it.
     */
    @Test
    fun `the rule reports a violation when the port is declared twice`() {
        val violations =
            violationsIn(
                listOf(
                    source(
                        "synthetic/CoreDiModule.kt",
                        """
                        package com.singularity.todo.core.draft

                        fun coreDraftModule() = module {
                            single<DraftStore> { DataStoreDraftStore(get()) }
                            single<DraftStore> { UserScopedDraftStore(get(), get()) }
                        }
                        """.trimIndent(),
                    ),
                ),
            )

        assertEquals(
            1,
            violations.size,
            "the rule must report a violation when the port is declared twice — a rule " +
                "that cannot fail is a rule that has stopped working",
        )
        assertTrue(
            violations.single().contains("2"),
            "the violation must say how many declarations it found: ${violations.single()}",
        )
    }

    @Test
    fun `the rule reports no violation for a single declaration`() {
        val violations =
            violationsIn(
                listOf(
                    source(
                        "synthetic/CoreDiModule.kt",
                        """
                        package com.singularity.todo.core.draft

                        fun coreDraftModule() = module {
                            single<DraftStore> { UserScopedDraftStore(get(), get()) }
                        }
                        """.trimIndent(),
                    ),
                ),
            )

        assertTrue(
            violations.isEmpty(),
            "one declaration is not a violation: ${violations.joinToString()}",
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
        assertTrue(
            declaration.line.contains("UserScopedDraftStore"),
            "the one declaration must bind the user-scoped wrapper — the bare store would " +
                "let a caller write a draft into another identity's namespace: ${declaration.line}",
        )
    }

    // ─── The controls ──────────────────────────────────────────────────────────
    //
    // A rule that has never been seen to fire is a rule that has stopped working.
    // The two rules above read the tree, so they cannot be shown to fail without
    // editing the tree — and a tree edit that the rule catches is a tree edit that
    // has to be undone afterwards. So the counting is a function of the text and of
    // nothing else, and the controls below feed it a source with two declarations
    // in it and say what it finds.

    @Test
    fun `a second declaration inside one module is found`() {
        val module =
            """
            package com.singularity.todo.core.draft

            fun coreDraftModule() = module {
                single<DraftStore> { DataStoreDraftStore(get()) }
                single<DraftStore> { UserScopedDraftStore(get(), get()) }
            }
            """.trimIndent()

        assertEquals(
            2,
            declarationsIn(module).size,
            "two declarations of the port in one module must both be found - a module " +
                "holds one mapping per type, so the graph cannot see the second one",
        )
    }

    @Test
    fun `a bind of the port is a declaration of it`() {
        val module =
            """
            package com.singularity.todo.core.draft

            fun coreDraftModule() = module {
                single { DataStoreDraftStore(get()) } bind<DraftStore>()
            }
            """.trimIndent()

        assertEquals(
            1,
            declarationsIn(module).size,
            "a bind of the port onto another definition is a declaration of the port",
        )
    }

    @Test
    fun `a qualified type argument is a declaration of the port`() {
        val module =
            """
            package com.singularity.todo.core.draft

            fun coreDraftModule() = module {
                single<com.singularity.todo.core.draft.DraftStore> { DataStoreDraftStore(get()) }
            }
            """.trimIndent()

        assertEquals(
            1,
            declarationsIn(module).size,
            "the port written out in full is the port written short",
        )
    }

    @Test
    fun `the port named in a comment is not a declaration`() {
        val module =
            """
            package com.singularity.todo.core.draft

            fun coreDraftModule() = module {
                // single<DraftStore> used to live here, next to the bare store.
                single { DataStoreDraftStore(get()) }
            }
            """.trimIndent()

        assertTrue(
            declarationsIn(module).isEmpty(),
            "a declaration named in a comment is prose, not a declaration - the " +
                "comment must not be counted, or the rule counts the history",
        )
    }

    @Test
    fun `a type whose name merely ends in the port's name is not the port`() {
        val module =
            """
            package com.singularity.todo.core.draft

            fun coreDraftModule() = module {
                single<LegacyDraftStore> { LegacyDraftStore() }
            }
            """.trimIndent()

        assertTrue(
            declarationsIn(module).isEmpty(),
            "another type that ends in the port's name is another type - the " +
                "qualification has to be dotted for the rule to mean the port",
        )
    }

    /**
     * Every declaration of the port, and where it is written.
     *
     * A declaration is a binding call whose type argument is the port, or a `bind`
     * of the port onto some other definition; counting them in the sources counts
     * every one of them, wherever it is written and in whichever module.
     */
    private fun declarationsOfThePort(): List<Declaration> = declarationsIn(SourceScan.productionSources)

    /**
     * Every declaration of the port in the given sources, and where it is written.
     */
    private fun declarationsIn(sources: List<SourceScan.StrippedSource>): List<Declaration> =
        sources
            .filter { source -> DECLARATION.containsMatchIn(source.text) }
            .flatMap { source ->
                val relative =
                    source.file.path.replace(File.separatorChar, '/').let { path ->
                        path.substringAfter("/kotlin/com/singularity/todo/", path)
                    }
                DECLARATION.findAll(source.text).map { match ->
                    Declaration(relative, match.value, lineAt(source.text, match.range.first))
                }
            }.toList()

    /** The source line the character at [index] sits on. */
    private fun lineAt(
        source: String,
        index: Int,
    ): String {
        val start = source.lastIndexOf('\n', index).let { if (it < 0) 0 else it + 1 }
        val end = source.indexOf('\n', index).let { if (it < 0) source.length else it }
        return source.substring(start, end).trim()
    }

    /**
     * The violations of the rule over the given sources.
     *
     * Empty when the port is declared exactly once. One entry otherwise — the
     * rule is about the count, so a tree with three declarations is one
     * violation, not two.
     */
    private fun violationsIn(sources: List<SourceScan.StrippedSource>): List<String> {
        val declarations = declarationsIn(sources)
        return if (declarations.size == 1) {
            emptyList()
        } else {
            listOf(
                "the draft port is declared ${declarations.size} times: " +
                    declarations.joinToString { "${it.file} (${it.call})" },
            )
        }
    }

    /** A source that is not on disk — the controls feed the rule a text. */
    private fun source(
        path: String,
        text: String,
    ): SourceScan.StrippedSource = SourceScan.StrippedSource(File(path), KotlinText.stripComments(text))

    /**
     * The declarations of the port in one piece of source.
     *
     * The comments are stripped first, exactly as the tree scan strips them: a
     * declaration named in a KDoc is prose.
     */
    private fun declarationsIn(source: String): List<String> =
        DECLARATION.findAll(KotlinText.stripComments(source)).map { it.value }.toList()

    /**
     * A declaration of the port.
     *
     * A binding call whose type argument is the port, or a `bind` of the port onto
     * a definition built as something else. The type argument may be qualified —
     * `single<com.singularity.todo.core.draft.DraftStore>` is the same declaration
     * written out — and the qualification must be dotted, so a type whose name
     * merely ends in `DraftStore` is not mistaken for the port.
     */
    private companion object {
        private val DECLARATION =
            Regex(
                """\b(single|factory|scoped|viewModel|prototype)\s*<\s*(?:[\w]+\.)*DraftStore\s*>|""" +
                    """\bbind\s*<\s*(?:[\w]+\.)*DraftStore\s*>""",
            )
    }

    /** One declaration of the port, and where it is written. */
    private data class Declaration(val file: String, val call: String, val line: String)
}
