package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A private constructor publishes nothing (#3506).
 *
 * ## The family
 *
 * The rule reads a core package's published API, and a constructor nobody outside the
 * class can call is not published. Two kinds of constructor are private, and one of
 * them says so:
 *
 * - the one that writes the word — 'class CoreHolder private constructor(task: Task)';
 * - the one the language makes private without writing it — the constructor of an enum
 *   class, because an enum is built by its entries.
 *
 * A secondary constructor is private the same way, and it declares no properties, so
 * there is nothing left to publish when it is private.
 *
 * ## What is left, and why
 *
 * A 'val' parameter of a private constructor is a property of the class, and the
 * outside world reads it — 'class CoreHolder private constructor(val task: Task)'
 * publishes 'CoreHolder.task', not the constructor's signature. The constructor
 * publishes nothing; the property publishes itself.
 *
 * These are the shapes the scan reads; the gate that reads the whole tree is
 * [CoreDeclaresNoFeatureModelsTest].
 */
@Tag("fast")
class CorePrivateConstructorTest {
    @Test
    fun `a private constructor publishes nothing`() {
        // 'class CoreHolder private constructor(task: Task)' — nobody outside the class
        // can call that constructor, so the model in its signature is the
        // implementation's own business. A private *secondary* constructor says the
        // same thing.
        val synthetic =
            """
            package com.singularity.todo.core.seed

            import com.singularity.todo.feature.tasks.domain.model.Task

            class CoreHolder private constructor(task: Task)

            class CoreReader {
                private constructor(task: Task)
            }
            """.trimIndent()

        assertEquals(
            emptyList(),
            offendersIn(synthetic),
            "the rule read a private constructor as a published signature — a " +
                "constructor nobody outside can call publishes nothing",
        )
    }

    @Test
    fun `a property a private constructor declares is published API`() {
        // 'class CoreHolder private constructor(val task: Task)' — the constructor is
        // private, but the 'val' parameter is a property of the class, and the outside
        // world reads it.
        val synthetic =
            """
            package com.singularity.todo.core.seed

            import com.singularity.todo.feature.tasks.domain.model.Task

            class CoreHolder private constructor(val task: Task)
            """.trimIndent()

        assertEquals(
            listOf("CoreHolder.task [Task]"),
            offendersIn(synthetic),
            "the rule dropped the property a private constructor declares — the " +
                "constructor is private, the property it declares is not",
        )
    }

    @Test
    fun `an enum constructor publishes nothing`() {
        // 'enum class CoreHolder(task: Task) { A }' — the constructor of an enum
        // class is private by the language: an enum is built by its entries, so
        // nobody outside can call the constructor, whether or not the source writes
        // the word 'private'.
        val synthetic =
            """
            package com.singularity.todo.core.seed

            import com.singularity.todo.feature.tasks.domain.model.Task

            enum class CoreHolder(task: Task) { A }
            """.trimIndent()

        assertEquals(
            emptyList(),
            offendersIn(synthetic),
            "the rule read the constructor of an enum class as a published signature — " +
                "the language makes that constructor private, word or no word",
        )
    }

    @Test
    fun `a property an enum constructor declares is published API`() {
        // 'enum class CoreHolder(val task: Task) { A }' — the constructor is private,
        // but the 'val' parameter is a property of the enum, and the outside world
        // reads it.
        val synthetic =
            """
            package com.singularity.todo.core.seed

            import com.singularity.todo.feature.tasks.domain.model.Task

            enum class CoreHolder(val task: Task) { A }
            """.trimIndent()

        assertEquals(
            listOf("CoreHolder.task [Task]"),
            offendersIn(synthetic),
            "the rule dropped the property an enum constructor declares — the " +
                "constructor is private, the property it declares is not",
        )
    }

    /** The offenders of a synthetic core file, as the rule would report them. */
    private fun offendersIn(text: String): List<String> {
        val source = CoreSource(path = "Synthetic.kt", text = text)
        val scan = coreFeatureModelScan(listOf(source), listOf(source))
        return scan.offendersIn(source).map { it.signature + " [" + it.model + "]" }
    }
}
