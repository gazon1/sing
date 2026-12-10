package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The shapes that open nothing.
 *
 * The other half of the controls of [DatabaseOpeningScannerTest]: a shape the
 * scanner cannot judge is a shape the rule must not forbid. A gate that reports a
 * file for a name in a comment, an import nobody calls or an alias nobody uses is
 * a gate nobody keeps.
 */
@Tag("fast")
class DatabaseOpeningScannerNegativeTest {
    @Test
    fun `the scanner reports nothing that opens nothing`() {
        // The other half of the control: a name in a comment is not a call, an
        // import that is never called opens nothing, the factory's list of
        // migrations is a read and not an opening.
        val notOpenings =
            listOf(
                "a name in a comment" to
                    """
                    /**
                     * The test opens a database with createSqlDriver().
                     */
                    fun open() = Unit
                    """.trimIndent(),
                "an import that is never called" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    fun open() = Unit
                    """.trimIndent(),
                "the factory's list of migrations" to
                    """
                    import com.singularity.todo.core.database.AppDatabaseFactory

                    fun migrations() = AppDatabaseFactory.manualMigrations
                    """.trimIndent(),
            )

        assertSeesNoOpening(notOpenings)
    }

    @Test
    fun `the scanner reports nothing that a helper of the same name opens`() {
        // A helper of the same name is the file's own function and not the seam, and
        // it shadows the seam only where it stands.
        val notOpenings =
            listOf(
                "a helper of the same name" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    private fun createSqlDriver(): FakeDriver = FakeDriver()

                    fun open() = createSqlDriver()
                    """.trimIndent(),
                "a reference nobody calls" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    val opener = ::createSqlDriver
                    """.trimIndent(),
                "an unqualified reference to a name that is not the member" to
                    """
                    import com.singularity.todo.core.database.AppDatabaseFactory

                    fun AppDatabaseFactory.openLater() = ::build
                    """.trimIndent(),
                "a helper of a nested class, called where it stands" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    class Helper {
                        fun createSqlDriver(): FakeDriver = FakeDriver()

                        fun open() = createSqlDriver()
                    }
                    """.trimIndent(),
                "a local that holds the factory and never calls it" to
                    """
                    import com.singularity.todo.core.database.AppDatabaseFactory

                    fun open() {
                        val factory = AppDatabaseFactory
                        return Unit
                    }
                    """.trimIndent(),
                "a local behind another local that holds the factory, and never calls it" to
                    """
                    import com.singularity.todo.core.database.AppDatabaseFactory

                    fun open() {
                        val factory = AppDatabaseFactory
                        val alias = factory
                        return Unit
                    }
                    """.trimIndent(),
                "a local of the same name as the seam" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    fun open() {
                        val createSqlDriver = { FakeDriver() }
                        createSqlDriver()
                    }
                    """.trimIndent(),
                "a helper declared inside a lambda, called inside it" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    fun open() {
                        run {
                            fun createSqlDriver(): FakeDriver = FakeDriver()
                            createSqlDriver()
                        }
                    }
                    """.trimIndent(),
            )

        assertSeesNoOpening(notOpenings)
    }

    @Test
    fun `the scanner reports nothing that an outer helper in scope opens`() {
        // A member of a class shadows the seam where it stands. A plain nested
        // class does not capture the instance of the class it is nested in, so the
        // member does not shadow the seam there - but an inner class and a local
        // class of a member function do capture it, and there the member is the
        // name the call reaches.
        val notOpenings =
            listOf(
                "a helper of an inner class, called where it stands" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    class Outer {
                        fun createSqlDriver(): FakeDriver = FakeDriver()

                        inner class Inner {
                            fun open() = createSqlDriver()
                        }
                    }
                    """.trimIndent(),
                "a helper of an outer class, called by a qualified name" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    class Outer {
                        fun createSqlDriver(): FakeDriver = FakeDriver()

                        inner class Inner {
                            fun open() = this@Outer.createSqlDriver()
                        }
                    }
                    """.trimIndent(),
                "a helper of an outer class, called by a local class of its member" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    class Outer {
                        fun createSqlDriver(): FakeDriver = FakeDriver()

                        fun open() {
                            class Local {
                                fun open() = createSqlDriver()
                            }
                        }
                    }
                    """.trimIndent(),
                "a reference that stands alone in a lambda" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    fun open() {
                        run {
                            ::createSqlDriver
                            Unit
                        }
                    }
                    """.trimIndent(),
            )

        assertSeesNoOpening(notOpenings)
    }

    @Test
    fun `the scanner reports nothing that a local shadows the import of an object`() {
        // A local of the name of an import shadows that import where it stands: the
        // receiver of the call is the local, so the call is a call on the local - and
        // it opens nothing unless the local holds the opening object.
        val notOpenings =
            listOf(
                "a local that shadows an aliased object import" to
                    """
                    import com.singularity.todo.core.database.AppDatabaseFactory as Factory

                    class Fake {
                        fun build() = Unit
                    }

                    fun open() {
                        val Factory = Fake()
                        Factory.build()
                    }
                    """.trimIndent(),
                "a local that shadows an ordinary object import" to
                    """
                    import com.singularity.todo.core.database.AppDatabaseFactory

                    class Fake {
                        fun build() = Unit
                    }

                    fun open() {
                        val AppDatabaseFactory = Fake()
                        AppDatabaseFactory.build()
                    }
                    """.trimIndent(),
                "a local that shadows an object of a star import" to
                    """
                    import com.singularity.todo.core.database.*

                    class Fake {
                        fun build() = Unit
                    }

                    fun open() {
                        val AppDatabaseFactory = Fake()
                        AppDatabaseFactory.build()
                    }
                    """.trimIndent(),
                "a qualified reference whose receiver a local shadows" to
                    """
                    import com.singularity.todo.core.database.AppDatabaseFactory

                    class Fake {
                        fun build(): Unit = Unit
                    }

                    fun open() {
                        val AppDatabaseFactory = Fake()
                        AppDatabaseFactory::build
                    }
                    """.trimIndent(),
            )

        assertSeesNoOpening(notOpenings)
    }

    @Test
    fun `the scanner reports nothing that an alias of a shadowing local opens`() {
        // The alias of a local that shadows an import is a local too: it holds the
        // local, not the imported object, so it opens nothing.
        val notOpenings =
            listOf(
                "an alias of a local that shadows an aliased import" to
                    """
                    import com.singularity.todo.core.database.AppDatabaseFactory as Factory

                    class Fake {
                        fun build() = Unit
                    }

                    fun open() {
                        val Factory = Fake()
                        val alias = Factory
                        alias.build()
                    }
                    """.trimIndent(),
                "an alias of a local that shadows an aliased import, in an enclosing scope" to
                    """
                    import com.singularity.todo.core.database.AppDatabaseFactory as Factory

                    class Fake {
                        fun build() = Unit
                    }

                    fun open() {
                        val Factory = Fake()
                        run {
                            val alias = Factory
                            alias.build()
                        }
                    }
                    """.trimIndent(),
            )

        assertSeesNoOpening(notOpenings)
    }

    @Test
    fun `the scanner reports nothing that a parameter shadows an import`() {
        // A parameter shadows an import in the body of the function it belongs to,
        // like a local does.
        val notOpenings =
            listOf(
                "a parameter that shadows an aliased object import" to
                    """
                    import com.singularity.todo.core.database.AppDatabaseFactory as Factory

                    class Fake {
                        fun build() = Unit
                    }

                    fun open(Factory: Fake) {
                        Factory.build()
                    }
                    """.trimIndent(),
                "a parameter that shadows an ordinary object import" to
                    """
                    import com.singularity.todo.core.database.AppDatabaseFactory

                    class Fake {
                        fun build() = Unit
                    }

                    fun open(AppDatabaseFactory: Fake) {
                        AppDatabaseFactory.build()
                    }
                    """.trimIndent(),
                "a lambda parameter that shadows an aliased object import" to
                    """
                    import com.singularity.todo.core.database.AppDatabaseFactory as Factory

                    class Fake {
                        fun build() = Unit
                    }

                    fun open() {
                        listOf(Unit).forEach { Factory: Fake ->
                            Factory.build()
                        }
                    }
                    """.trimIndent(),
                "a parameter that shadows an imported function" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    fun open(createSqlDriver: FakeDriver) {
                        createSqlDriver()
                    }
                    """.trimIndent(),
            )

        assertSeesNoOpening(notOpenings)
    }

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
    fun `the scanner reports nothing that a helper of an ordinary block opens`() {
        // A declaration inside an ordinary block - the body of an `if`, a branch of
        // a `when`, a `try` - is scoped to that block: it shadows the seam inside the
        // block and nowhere else.
        val notOpenings =
            listOf(
                "a helper of an if block, called inside it" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    fun open(condition: Boolean) {
                        if (condition) {
                            fun createSqlDriver(): FakeDriver = FakeDriver()
                            createSqlDriver()
                        }
                    }
                    """.trimIndent(),
                "a helper of a when branch, called inside it" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    fun open(value: Int) {
                        when (value) {
                            1 -> {
                                fun createSqlDriver(): FakeDriver = FakeDriver()
                                createSqlDriver()
                            }

                            else -> Unit
                        }
                    }
                    """.trimIndent(),
                "a helper of a try block, called inside it" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    fun open() {
                        try {
                            fun createSqlDriver(): FakeDriver = FakeDriver()
                            createSqlDriver()
                        } catch (failure: Exception) {
                            Unit
                        }
                    }
                    """.trimIndent(),
            )

        assertSeesNoOpening(notOpenings)
    }

    @Test
    fun `the scanner reports nothing that an alias chain nobody calls opens`() {
        // A name under which a reference sits is an alias: the reference opens only
        // when that alias opens in turn, so a chain nobody calls opens nothing. A
        // name that is only read and dropped lets nothing leave either - unless it
        // is the value of a **lambda**, for a lambda hands its last expression to
        // whoever holds it. A block-bodied function returns `Unit`, so the last
        // statement of one is dropped there too.
        assertSeesNoOpening(
            listOf(
                "a reference under an alias chain nobody calls" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    val opener = ::createSqlDriver
                    val alias = opener
                    """.trimIndent(),
                "a reference under an alias that is read and dropped in a lambda" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    fun open() {
                        val opener = ::createSqlDriver
                        consume {
                            val alias = opener
                            alias
                            Unit
                        }
                    }
                    """.trimIndent(),
                "a reference under an alias that is read and dropped in a function" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    fun open() {
                        val opener = ::createSqlDriver
                        val alias = opener
                        alias
                    }
                    """.trimIndent(),
                "a reference that is read and dropped in a function" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    fun open() {
                        ::createSqlDriver
                    }
                    """.trimIndent(),
                "a reference that is read and dropped in a function, before another statement" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    fun open() {
                        val opener = ::createSqlDriver
                        opener
                        Unit
                    }
                    """.trimIndent(),
            ),
        )
    }

    @Test
    fun `the scanner reports nothing that another name hides`() {
        // A name is a name: a nearer declaration of it is another name, and a
        // reference in the body of a lambda somebody is handed stays in the file.
        val notOpenings =
            listOf(
                "a reference under a name a nearer declaration shadows" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    val opener = ::createSqlDriver

                    fun unrelated() {
                        val opener = { Unit }
                        opener()
                    }
                    """.trimIndent(),
                "a reference that sits in the body of a lambda somebody is handed" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    fun open() {
                        consume {
                            ::createSqlDriver
                            Unit
                        }
                    }
                    """.trimIndent(),
            )

        assertSeesNoOpening(notOpenings)
    }

    @Test
    fun `the scanner reports nothing that stays in the file`() {
        // A reference that stays in the file opens nothing: it is not returned, not
        // handed to a call, and not bound to a name somebody uses.
        val notOpenings =
            listOf(
                "an unused reference inside a block-bodied function" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    fun open() {
                        val opener = ::createSqlDriver
                        Unit
                    }
                    """.trimIndent(),
                "a reference that is not the last expression of a block" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    fun open() {
                        ::createSqlDriver
                        Unit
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
