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
 * The pull's shadow must be wired in the production graph, and required.
 *
 * ## What broke
 *
 * The production DI built its own `PullPhase` and left the shadow out of it,
 * while the shadow parameter was nullable with a default. The pull then had no
 * base to diff the next push against: the first push of a row this device never
 * pushed sent the whole row as if the server were empty, and a lost-race revert
 * restored the shadow's stale document instead of the server's current one.
 * Every test still passed, because the tests build their own phase with the
 * shadow wired - the wiring that was missing was the production one (#2241).
 *
 * ## Why the guard reads the source
 *
 * The production graph is assembled in `SyncDiModule`, in `:shared`, and the
 * module has no unit-test lane that resolves the whole graph. So the guard reads
 * the two facts that matter:
 *
 * - the production `PullPhase` is built with a `shadowDao` argument;
 * - the parameter is neither nullable nor defaulted, so a caller that forgets
 *   it does not compile.
 *
 * The syntax tree comes from [KotlinPsi] - the compiler's own parser - so a
 * mention in a comment cannot satisfy the guard, and the argument is read as an
 * argument rather than as a word in the file.
 *
 * The companion behaviour is proved by `SyncEngineProductionPullShadowTest`,
 * which drives the production composition path itself: this guard says the wire
 * is there, and that test says what the wire buys.
 */
@Tag("fast")
class PullPhaseShadowWiringTest {
    @Test
    fun `the production pull phase is built with the shadow`() {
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
        val shadow = arguments.firstOrNull { it.first == "shadowDao" }
        assertTrue(
            shadow != null,
            "The production PullPhase must be built with a shadowDao argument. " +
                "Without the shadow the pull leaves the shadow stale: the next push " +
                "diffs against a base the server has already moved past, and a " +
                "lost-race revert restores a document the server has replaced.",
        )
        assertEquals(
            "get()",
            shadow.second,
            "The shadow must come from the graph, not from a hand-made instance.",
        )
    }

    @Test
    fun `the shadow is a required parameter of the pull phase`() {
        val source = Files.readString(pullPhase())
        val file = KotlinPsi.file("PullPhase.kt", source)
        val phase =
            PsiTreeUtil
                .collectElementsOfType(file, KtClass::class.java)
                .single { it.name == "PullPhase" }
        val parameter =
            phase.primaryConstructorParameters
                .single { it.name == "shadowDao" }

        assertFalse(
            parameter.typeReference?.text?.endsWith("?") == true,
            "The shadow must not be nullable: a pull without one has no base to " +
                "diff the next push against, and the loss would leave no trace.",
        )
        assertNull(
            parameter.defaultValue,
            "The shadow must not have a default: a missing shadow has to be a " +
                "compile error, not a wiring mistake nobody notices.",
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
