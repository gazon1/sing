package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Where the application-level bindings sit in the module list.
 *
 * ## What this pins
 *
 * The profile content reset moved to the application layer, and its binding moved
 * with it. A binding that is *included* rather than *added* is a binding in a child
 * scope: the sibling modules cannot see it, and the definition is missing from
 * every graph that is built the way the app builds it. The list is therefore read
 * here, in the sources, because that is where the mistake is made — a loaded
 * registry holds only the surviving definition.
 *
 * The same rule is why the domain module list adds its modules to a list:
 * `includes()` creates a child scope whose bindings the sibling modules above
 * cannot see. The first attempt at that arrangement included the profile module,
 * and the profile bindings vanished for every module that needed them.
 *
 * The check is deliberately textual and narrow: it looks for the *call* that adds
 * the module to the list, and for the presence of an `includes(` anywhere in the
 * file. A rule that tried to understand Koin's DSL would be a parser of somebody
 * else's language, and the project has one scanner already — this one.
 */
@Tag("fast")
class ApplicationModuleCompositionTest {
    @Test
    fun `the application module is added to the domain module list`() {
        val source = modulesSource()

        assertTrue(
            source.contains("add(applicationModule())"),
            "domainModule() must ADD applicationModule() to its list. A module that is " +
                "included instead lands in a child scope, where the sibling modules " +
                "cannot see it — and the profile content reset, which the E2E suite " +
                "reaches through the debug deep link, would not be in the graph at all.",
        )
        assertEquals(
            1,
            Regex("add\\s*\\(\\s*applicationModule\\s*\\(\\s*\\)\\s*\\)").findAll(source).count(),
            "the application module must be added exactly once — a second add is a " +
                "second copy of the same bindings",
        )
        assertFalse(
            source.contains("includes("),
            "domainModule() must not include() any module: an included module creates a " +
                "child scope whose bindings the sibling modules cannot see. Use list " +
                "composition — add() into the list the function returns.",
        )
    }

    @Test
    fun `the application module itself includes nothing`() {
        val source = applicationModuleSource()

        assertFalse(
            source.contains("includes("),
            "applicationModule() must not include() anything: the same child-scope trap " +
                "applies to the module's own bindings.",
        )
    }

    @Test
    fun `both composition roots load the domain module list into the root scope`() {
        listOf(androidCompositionRoot(), desktopCompositionRoot()).forEach { entry ->
            val name = entry.first
            val source = entry.second
            assertTrue(
                source.contains("domainModule()"),
                name + " must load the domain module list — without it the application " +
                    "layer's bindings are not in the graph.",
            )

            // The call, not the file: `modules(...)` is where the root scope is
            // built, and an `includes(` inside one of those calls is the child
            // scope trap. Reading the whole file instead would fail on an
            // `includes(` that belongs to some other scope in it — or pass on one
            // that is inside the root's own call.
            val calls = modulesCalls(source)
            assertTrue(
                calls.isNotEmpty(),
                name + " must build its root scope with a modules(...) call — there is " +
                    "nothing to check otherwise",
            )
            calls.forEach { call ->
                assertFalse(
                    call.contains("includes("),
                    name + " must not include() a module inside its root scope: an " +
                        "included module creates a child scope whose bindings the sibling " +
                        "modules cannot see. The call was: $call",
                )
            }
            assertTrue(
                calls.any { it.contains("domainModule()") },
                name + " must load the domain module list inside its modules(...) call — " +
                    "without it the application layer's bindings are not in the graph",
            )
        }
    }

    @Test
    fun `the wipe contract names no feature`() {
        val file = SourceScan.file("core/wipe/ContentResetter.kt")
        assertTrue(file.isFile, "the neutral contract must be at " + file.path)

        val source = KotlinText.stripComments(file.readText())

        assertFalse(
            source.contains("import com.singularity.todo.feature"),
            "core/wipe holds the neutral contract and nothing else: an import of a " +
                "feature makes core depend on the product's inventory, which is what " +
                "the move to the application layer was for.",
        )
        assertFalse(
            source.contains(": ContentResetter"),
            "core/wipe declares the contract, not an implementation: the participant " +
                "list is the application's, and so is the code that uses it.",
        )
    }

    @Test
    fun `the reset implementation lives in the application layer`() {
        val implementation =
            SourceScan
                .productionRoots()
                .asSequence()
                .flatMap { it.walkTopDown() }
                .filter { it.isFile && it.name.endsWith(".kt") }
                .filter { it.readText().contains("class ProfileContentResetCoordinator") }
                .toList()

        assertEquals(
            1,
            implementation.size,
            "the reset implementation must exist exactly once",
        )
        val path = implementation.single().path.replace(File.separatorChar, '/')
        assertTrue(
            path.contains("/application/"),
            "the reset implementation must live in the application layer, next to the " +
                "participant list it coordinates: " + path,
        )
    }

    // ─── The sources ───────────────────────────────────────────────────────────

    /**
     * The argument of every `modules(...)` call in the source.
     *
     * The parentheses are matched over the code only: a parenthesis inside a
     * string is text, not structure, and counting it would end the argument in
     * the wrong place.
     */
    private fun modulesCalls(source: String): List<String> {
        val code = KotlinText.stripCode(source)
        val calls = mutableListOf<String>()
        var index = code.indexOf("modules(")
        while (index >= 0) {
            val open = index + "modules".length
            var depth = 0
            var end = -1
            for (i in open until code.length) {
                when (code[i]) {
                    '(' -> {
                        depth++
                    }

                    ')' -> {
                        depth--
                        if (depth == 0) {
                            end = i
                            break
                        }
                    }
                }
            }
            if (end < 0) break
            calls += source.substring(open + 1, end)
            index = code.indexOf("modules(", end)
        }
        return calls
    }

    private fun modulesSource(): String = KotlinText.stripComments(SourceScan.file("core/di/Modules.kt").readText())

    private fun applicationModuleSource(): String =
        KotlinText.stripComments(SourceScan.file("application/di/ApplicationDiModule.kt").readText())

    private fun androidCompositionRoot(): Pair<String, String> {
        val file = File(repoRoot(), "androidApp/src/main/kotlin/com/singularity/todo/SingularityApp.kt")
        assertTrue(file.isFile, "the Android composition root must be at " + file.path)
        return Pair("the Android composition root", KotlinText.stripComments(file.readText()))
    }

    private fun desktopCompositionRoot(): Pair<String, String> {
        val file = File(repoRoot(), "desktopApp/src/main/kotlin/com/singularity/todo/main.kt")
        assertTrue(file.isFile, "the desktop composition root must be at " + file.path)
        return Pair("the desktop composition root", KotlinText.stripComments(file.readText()))
    }

    private fun repoRoot(): File =
        File(
            System.getProperty("commonMain.root")
                ?: error("commonMain.root is not set — see the jvmTest task config"),
        ).parentFile.parentFile.parentFile.parentFile
}
