package com.singularity.todo.core.sync

import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse

/**
 * The shape of the app's push summary, and the count it does not carry.
 *
 * ## Why a test pins an absence
 *
 * The engine's summary has a field for the claims that were released without a
 * settlement: `releasedClaims`. In engine v1.0.0 that field is not a measurement —
 * every construction site sets it to zero, including the paths that lose the scope
 * and release the claims in the `finally` of the lease-guarded run. The engine's API
 * cannot express "not measured" either: the field is a non-null `Int`.
 *
 * So a count of released claims in the app's own summary would be a number the
 * library does not report, presented as one the app measured. That is the same lie
 * the pull summary used to tell with its conflict count: a field that can only ever
 * hold zero reads as a measurement and stops anyone from looking for the count that
 * would make it move.
 *
 * The app therefore carries no such count today, and this test says so. The minimal
 * change is on the library's side — a nullable `releasedClaims` (null meaning "not
 * measured") or a count that is true — and only then can the app carry an unknown
 * value of its own, as a **nullable** field. When that happens this test changes
 * with it, and the reason is written down here.
 *
 * ## Why a scanner and not Konsist
 *
 * The same precedent as `ApplyOutcomeArmsTest`: the declaration is read from the
 * source, because the question is about the shape of the declaration and not about a
 * behaviour that could be observed at runtime.
 */
@Tag("fast")
class PushSummaryShapeTest {
    companion object {
        /** Injected by the jvmTest task config in `shared/build.gradle.kts`. */
        private val commonMainRoot: String =
            System.getProperty("commonMain.root")
                ?: error(
                    "commonMain.root system property is not set — " +
                        "see the jvmTest task config in shared/build.gradle.kts",
                )

        private val syncEngineSource: String =
            File(
                commonMainRoot,
                "com/singularity/todo/core/sync/SyncEngine.kt",
            ).readText()

        /** Constructor parameters of a declaration, read by balancing parentheses. */
        private fun parametersOf(declaration: String): String {
            val open = syncEngineSource.indexOf(declaration)
            require(open >= 0) { "$declaration is not in SyncEngine.kt — did it move?" }
            val from = syncEngineSource.indexOf('(', open)
            require(from >= 0) { "$declaration has no parameter list" }
            var depth = 0
            var i = from
            while (i < syncEngineSource.length) {
                when (syncEngineSource[i]) {
                    '(' -> {
                        depth++
                    }

                    ')' -> {
                        depth--
                        if (depth == 0) return syncEngineSource.substring(from + 1, i)
                    }
                }
                i++
            }
            error("$declaration's parameter list is not closed in SyncEngine.kt")
        }

        /** Constructor parameters of the push summary, in declaration order. */
        private val summaryProperties: List<String> =
            Regex("""val\s+(\w+)\s*:""")
                .findAll(parametersOf("data class PushSummary("))
                .map { it.groupValues[1] }
                .toList()
                .sorted()
    }

    @Test
    fun `the push summary carries no count of released claims`() {
        assertFalse(
            "releasedClaims" in summaryProperties,
            "PushSummary.releasedClaims is back, and it can only ever be zero: the engine " +
                "v1.0.0 does not measure it — every construction site of its summary sets " +
                "the field to zero, including the paths that release the claims without " +
                "counting them. A number the library cannot report reads as a measurement. " +
                "If the engine's contract now says 'not measured' — a nullable field — then " +
                "this one may be nullable too, and this test has to say why it changed.",
        )
    }
}
