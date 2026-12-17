package com.singularity.todo.arch

import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClass
import org.junit.jupiter.api.Tag
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The pull's shelf must be wired in the production graph, and required.
 *
 * ## What broke
 *
 * The production DI built its own `PullPhase` and left the shelf out of it,
 * while the shelf parameter was nullable with a default. The pull then had no
 * place to write an event it could not read: the event was dropped, the cursor
 * moved past it, and the remote change was lost with no row to find it by.
 * Every test still passed, because the tests build their own engine with the
 * shelf wired - the wiring that was missing was the production one.
 *
 * ## Why the guard reads the source
 *
 * The production graph is assembled in `SyncDiModule`, in `:shared`, and the
 * module has no unit-test lane that resolves the whole graph (the same reason
 * `E2eOnboardingWiringTest` reads the composition root instead of calling it).
 * So the guard reads the two facts that matter:
 *
 * - the production `PullPhase` is built with a `deadLetterDao` argument;
 * - the parameter is neither nullable nor defaulted, so a caller that forgets
 *   it does not compile.
 *
 * The syntax tree comes from [KotlinPsi] - the compiler's own parser - so a
 * mention in a comment cannot satisfy the guard, and the argument is read as
 * an argument rather than as a word in the file.
 */
@Tag("fast")
class PullPhaseShelfWiringTest {
    @Test
    fun `the production pull phase is built with the shelf`() {
        val source = Files.readString(syncDiModule())
        val file = KotlinPsi.file("SyncDiModule.kt", source)
        val calls =
            PsiTreeUtil
                .collectElementsOfType(file, KtCallExpression::class.java)
                .filter { it.calleeExpression?.text == "PullPhase" }

        assertEquals(
            1,
            calls.size,
            "The production graph must build exactly one PullPhase; more than one " +
                "means one of them is not the one the engine runs.",
        )

        val arguments =
            calls.single().valueArguments.map { argument ->
                argument.getArgumentName()?.asName?.asString() to argument.getArgumentExpression()?.text
            }
        val shelf = arguments.firstOrNull { it.first == "deadLetterDao" }
        assertTrue(
            shelf != null,
            "The production PullPhase must be built with a deadLetterDao argument. " +
                "Without the shelf the pull drops every event it cannot read and moves " +
                "the cursor past it, and the remote change is lost with no row to find " +
                "it by.",
        )
        assertEquals(
            "get()",
            shelf?.second,
            "The shelf must come from the graph, not from a hand-made instance.",
        )
    }

    @Test
    fun `the shelf is a required parameter of the pull phase`() {
        val source = Files.readString(pullPhase())
        val file = KotlinPsi.file("PullPhase.kt", source)
        val phase =
            PsiTreeUtil
                .collectElementsOfType(file, KtClass::class.java)
                .single { it.name == "PullPhase" }
        val parameter =
            phase.primaryConstructorParameters
                .single { it.name == "deadLetterDao" }

        assertFalse(
            parameter.typeReference?.text?.endsWith("?") == true,
            "The shelf must not be nullable: a pull without one has nowhere to write " +
                "an event it cannot read, and the loss would leave no trace.",
        )
        assertNull(
            parameter.defaultValue,
            "The shelf must not have a default: a missing shelf has to be a compile " +
                "error, not a wiring mistake nobody notices.",
        )
    }

    private fun moduleDir(): Path {
        val commonMain =
            System.getProperty("commonMain.root")
                ?: error("commonMain.root system property is not set - see the jvmTest task config")
        return Path
            .of(commonMain)
            .toAbsolutePath()
            .normalize()
            .parent
            ?.parent
            ?.parent
            ?: error("Could not derive the module directory from $commonMain")
    }

    private fun syncDiModule(): Path =
        moduleDir().resolve("src/commonMain/kotlin/com/singularity/todo/core/di/SyncDiModule.kt")

    private fun pullPhase(): Path =
        moduleDir().resolve("src/commonMain/kotlin/com/singularity/todo/core/sync/PullPhase.kt")
}
