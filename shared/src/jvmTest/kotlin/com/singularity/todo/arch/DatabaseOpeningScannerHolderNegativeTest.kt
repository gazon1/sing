package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The shapes of a local that open nothing.
 *
 * The other half of the controls of [DatabaseOpeningScannerHolderTest]: a local that
 * holds something else, or that is scoped to a block, is a name that reaches
 * nothing.
 */
@Tag("fast")
class DatabaseOpeningScannerHolderNegativeTest {
    @Test
    fun `the scanner reports nothing that a local in parentheses opens`() {
        // Parentheses are no barrier to a receiver: the receiver is the local, and
        // the local holds a fake.
        val notOpenings =
            listOf(
                "a local in parentheses that holds a fake" to
                    """
                    import com.singularity.todo.core.database.AppDatabaseFactory

                    class Fake {
                        fun build() = Unit
                    }

                    fun open() {
                        val factory = Fake()
                        (factory).build()
                    }
                    """.trimIndent(),
            )

        assertSeesNoOpening(notOpenings)
    }

    @Test
    fun `the scanner reports nothing that a local of an ordinary block opens`() {
        // A local declared inside an ordinary block shadows the import inside the
        // block and nowhere else - so a call of it inside the block is a call on the
        // local, and it opens nothing.
        val notOpenings =
            listOf(
                "a local of a block that shadows an object import, called inside the block" to
                    """
                    import com.singularity.todo.core.database.AppDatabaseFactory

                    class Fake {
                        fun build() = Unit
                    }

                    fun open(condition: Boolean) {
                        if (condition) {
                            val AppDatabaseFactory = Fake()
                            AppDatabaseFactory.build()
                        }
                    }
                    """.trimIndent(),
                "a local of a block that holds a fake, called inside the block" to
                    """
                    import com.singularity.todo.core.database.AppDatabaseFactory

                    class Fake {
                        fun build() = Unit
                    }

                    fun open(condition: Boolean) {
                        if (condition) {
                            val factory = Fake()
                            factory.build()
                        }
                    }
                    """.trimIndent(),
            )

        assertSeesNoOpening(notOpenings)
    }

    /** Nothing here opens a database, so the scanner must report nothing. */
    private fun assertSeesNoOpening(shapes: List<Pair<String, String>>) {
        shapes.forEach { (what, source) ->
            assertTrue(
                DatabaseOpeningScanner.openingsIn(source).isEmpty(),
                "$what opens no database and the scanner reports it anyway — the rule forbids a shape it cannot judge",
            )
        }
    }
}
