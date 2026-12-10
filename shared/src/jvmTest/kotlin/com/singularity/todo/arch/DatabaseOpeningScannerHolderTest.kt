package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The objects that hold an opening object.
 *
 * The other half of the controls of [DatabaseOpeningScannerTest]: a call that
 * reaches the seam through a local, through a property, through a parameter or
 * through a reference is an opening too - and a local that holds something else
 * is not.
 */
@Tag("fast")
class DatabaseOpeningScannerHolderTest {
    @Test
    fun `the scanner sees an opening through a local that holds the factory`() {
        // A local that holds the factory is the factory for the call that follows.
        assertSeesAnOpening(
            "the factory in a local that holds it in parentheses" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun open(driver: SQLiteDriver, path: String) {
                    val factory = (AppDatabaseFactory)
                    return factory.build(driver, path)
                }
                """.trimIndent(),
            "the factory in a local that holds it by its fully qualified name" to
                """
                fun open(driver: SQLiteDriver, path: String) {
                    val factory = com.singularity.todo.core.database.AppDatabaseFactory
                    return factory.build(driver, path)
                }
                """.trimIndent(),
            "the factory in a local" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun open(driver: SQLiteDriver, path: String) {
                    val factory = AppDatabaseFactory
                    return factory.build(driver, path)
                }
                """.trimIndent(),
            "the factory in a local behind another local" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun open(driver: SQLiteDriver, path: String) {
                    val factory = AppDatabaseFactory
                    val alias = factory
                    return alias.build(driver, path)
                }
                """.trimIndent(),
            "the factory behind a local of an aliased import" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory as Factory

                fun open(driver: SQLiteDriver, path: String) {
                    val factory = Factory
                    return factory.build(driver, path)
                }
                """.trimIndent(),
            "the factory behind a nullable local" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun open(driver: SQLiteDriver, path: String) {
                    val factory: AppDatabaseFactory? = AppDatabaseFactory
                    return factory?.build(driver, path)
                }
                """.trimIndent(),
            "the factory in a local in parentheses" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun open(driver: SQLiteDriver, path: String) {
                    val factory = AppDatabaseFactory
                    (factory).build(driver, path)
                }
                """.trimIndent(),
        )
    }

    @Test
    fun `the scanner sees an opening through a local behind a star import`() {
        // A star import brings the object in as well, so a local that holds it is a
        // local that holds the factory.
        assertSeesAnOpening(
            "the factory in a local behind a star import" to
                """
                import com.singularity.todo.core.database.*

                fun open(driver: SQLiteDriver, path: String) {
                    val factory = AppDatabaseFactory
                    return factory.build(driver, path)
                }
                """.trimIndent(),
            "the factory behind an alias of a local that holds a star-imported factory" to
                """
                import com.singularity.todo.core.database.*

                fun open(driver: SQLiteDriver, path: String) {
                    val factory = AppDatabaseFactory
                    val alias = factory
                    return alias.build(driver, path)
                }
                """.trimIndent(),
        )
    }

    @Test
    fun `the scanner sees an opening through a property or a parameter that holds the factory`() {
        // A property and a parameter hold the factory just as a local does, and a
        // local that shadows an import does not hide the import outside it.
        assertSeesAnOpening(
            "the factory as a parameter" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun open(factory: AppDatabaseFactory, driver: SQLiteDriver, path: String) =
                    factory.build(driver, path)
                """.trimIndent(),
            "the factory in a local that shadows the aliased import" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory as Factory

                fun open(driver: SQLiteDriver, path: String) {
                    val Factory = com.singularity.todo.core.database.AppDatabaseFactory
                    Factory.build(driver, path)
                }
                """.trimIndent(),
            "the factory behind an alias declared before the local that shadows it" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory as Factory

                class Fake {
                    fun build() = Unit
                }

                fun open() {
                    val alias = Factory
                    val Factory = Fake()
                    alias.build()
                }
                """.trimIndent(),
            "the factory in a local in parentheses" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun open(driver: SQLiteDriver, path: String) {
                    val factory = AppDatabaseFactory
                    (factory).build(driver, path)
                }
                """.trimIndent(),
        )
    }

    @Test
    fun `the scanner sees an opening through a property of an ordinary block`() {
        // A property declared inside an ordinary block is scoped to that block: it
        // holds the factory inside the block, and it is not there after it.
        assertSeesAnOpening(
            "the factory in a property declared inside an if block" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun open(condition: Boolean, driver: SQLiteDriver, path: String) {
                    if (condition) {
                        val factory = AppDatabaseFactory
                        factory.build(driver, path)
                    }
                }
                """.trimIndent(),
            "the factory of an import called after a block that shadows it" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                class Fake {
                    fun build() = Unit
                }

                fun open(condition: Boolean, driver: SQLiteDriver, path: String) {
                    if (condition) {
                        val AppDatabaseFactory = Fake()
                        AppDatabaseFactory.build()
                    }
                    AppDatabaseFactory.build(driver, path)
                }
                """.trimIndent(),
        )
    }

    @Test
    fun `the scanner sees an opening through a name a constructor parameter does not hide`() {
        // A constructor parameter is out of scope in the methods of the class, so it
        // does not shadow an import there. The scanner says so in its documentation,
        // and this pins that behaviour.
        assertSeesAnOpening(
            "an aliased import called in a method of a class with a constructor parameter of that name" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory as Factory

                class Fake {
                    fun build() = Unit
                }

                class Holder(Factory: Fake) {
                    fun open(driver: SQLiteDriver, path: String) = Factory.build(driver, path)
                }
                """.trimIndent(),
        )
    }

    @Test
    fun `the scanner sees an opening through a local that holds the factory in an expression`() {
        // The initializer of a local may be an expression and not only a name.
        // The shapes that are read are named in the code, and these are they.
        assertSeesAnOpening(
            "the factory in a local that holds it through run" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun open(driver: SQLiteDriver, path: String) {
                    val factory = run { AppDatabaseFactory }
                    return factory.build(driver, path)
                }
                """.trimIndent(),
            "the factory in a local that holds it through a conditional" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun open(condition: Boolean, driver: SQLiteDriver, path: String) {
                    val factory = if (condition) AppDatabaseFactory else AppDatabaseFactory
                    return factory.build(driver, path)
                }
                """.trimIndent(),
            "the factory in a local that holds it through a when" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun open(condition: Boolean, driver: SQLiteDriver, path: String) {
                    val factory = when (condition) {
                        true -> AppDatabaseFactory
                        else -> AppDatabaseFactory
                    }
                    return factory.build(driver, path)
                }
                """.trimIndent(),
            "the factory in a local that holds it through a qualified let" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun open(driver: SQLiteDriver, path: String) {
                    val factory = AppDatabaseFactory.let { it }
                    return factory.build(driver, path)
                }
                """.trimIndent(),
            "the factory in a local that holds it through run behind a star import" to
                """
                import com.singularity.todo.core.database.*

                fun open(driver: SQLiteDriver, path: String) {
                    val factory = run { AppDatabaseFactory }
                    return factory.build(driver, path)
                }
                """.trimIndent(),
        )
    }

    /**
     * Every spelling of the seam opens a database; a spelling the scanner misses
     * is a way around the rule.
     */
    private fun assertSeesAnOpening(vararg spellings: Pair<String, String>) {
        spellings.forEach { (what, source) ->
            assertTrue(
                DatabaseOpeningScanner.openingsIn(source).isNotEmpty(),
                "$what opens a database and the scanner does not see it — the rule cannot fail there",
            )
        }
    }
}
