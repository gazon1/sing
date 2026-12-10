package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The scanner sees what the rule forbids, and only that.
 *
 * The rule itself lives in [DatabaseTestFixtureHasOneOwnerTest]; this file pins what
 * the scanner behind it resolves. A scanner that knew one spelling of a seam would be
 * bypassed by the next one, and a scanner that reported a shape it cannot judge would
 * forbid legitimate code — so every spelling has a control here, and so has every
 * shape that opens nothing.
 */
@Tag("fast")
class DatabaseOpeningScannerTest {
    @Test
    fun `the scanner sees an opening under every spelling of a function seam`() {
        // The positive control for the scanner itself: a scanner that knew one
        // spelling would be bypassed by the next one.
        assertSeesAnOpening(
            "the driver seam" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                fun open() = createSqlDriver()
                """.trimIndent(),
            "the driver seam under an alias" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver as driver

                fun open() = driver()
                """.trimIndent(),
            "the driver seam fully qualified" to
                """
                fun open() = com.singularity.todo.core.database.contract.createSqlDriver()
                """.trimIndent(),
            "the driver seam through a star import" to
                """
                import com.singularity.todo.core.database.contract.*

                fun open() = createSqlDriver()
                """.trimIndent(),
            "the driver seam in the file's own package" to
                """
                package com.singularity.todo.core.database.contract

                fun open() = createSqlDriver()
                """.trimIndent(),
            "the in-memory seam" to
                """
                import com.singularity.todo.core.database.buildInMemoryAppDatabase

                fun open(driver: SQLiteDriver) = buildInMemoryAppDatabase(driver)
                """.trimIndent(),
            "the in-memory seam under an alias" to
                """
                import com.singularity.todo.core.database.buildInMemoryAppDatabase as inMemory

                fun open(driver: SQLiteDriver) = inMemory(driver)
                """.trimIndent(),
            "the in-memory seam fully qualified" to
                """
                fun open(driver: SQLiteDriver) = com.singularity.todo.core.database.buildInMemoryAppDatabase(driver)
                """.trimIndent(),
            "the in-memory seam through a star import" to
                """
                import com.singularity.todo.core.database.*

                fun open(driver: SQLiteDriver) = buildInMemoryAppDatabase(driver)
                """.trimIndent(),
            "the seam called above a local of the same name" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                fun open() {
                    createSqlDriver()
                    val createSqlDriver = { FakeDriver() }
                }
                """.trimIndent(),
        )
    }

    @Test
    fun `the scanner sees an opening under every spelling of an object seam`() {
        assertSeesAnOpening(
            "the factory" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun open(driver: SQLiteDriver, path: String) = AppDatabaseFactory.build(driver, path)
                """.trimIndent(),
            "the factory in its own package" to
                """
                package com.singularity.todo.core.database

                fun open(driver: SQLiteDriver, path: String) = AppDatabaseFactory.build(driver, path)
                """.trimIndent(),
            "the factory under an alias" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory as Factory

                fun open(driver: SQLiteDriver, path: String) = Factory.build(driver, path)
                """.trimIndent(),
            "Room's builder" to
                """
                import androidx.room3.Room

                fun open(context: Context) = Room.databaseBuilder<AppDatabase>(context, "tasks.db").build()
                """.trimIndent(),
            "Room's builder under an alias" to
                """
                import androidx.room3.Room as DatabaseRoom

                fun open(context: Context) = DatabaseRoom.databaseBuilder<AppDatabase>(context, "tasks.db").build()
                """.trimIndent(),
            "Room's in-memory builder" to
                """
                import androidx.room3.Room

                fun open(context: Context) = Room.inMemoryDatabaseBuilder<AppDatabase>(context).build()
                """.trimIndent(),
            "Room's builder fully qualified" to
                """
                fun open(context: Context) = androidx.room3.Room.databaseBuilder<AppDatabase>(context, "tasks.db").build()
                """.trimIndent(),
            "Room's in-memory builder fully qualified" to
                """
                fun open(context: Context) = androidx.room3.Room.inMemoryDatabaseBuilder<AppDatabase>(context).build()
                """.trimIndent(),
        )
    }

    @Test
    fun `the scanner sees an opening through an imported member and through a holder`() {
        assertSeesAnOpening(
            "the factory's member imported on its own" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory.build as openDatabase

                fun open(driver: SQLiteDriver, path: String) = openDatabase(driver, path)
                """.trimIndent(),
            "the factory's member imported on its own, under its own name" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory.build

                fun open(driver: SQLiteDriver, path: String) = build(driver, path)
                """.trimIndent(),
            "the factory's members through a star import" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory.*

                fun open(driver: SQLiteDriver, path: String) = build(driver, path)
                """.trimIndent(),
            "the factory through a star import of its package" to
                """
                import com.singularity.todo.core.database.*

                fun open(driver: SQLiteDriver, path: String) = AppDatabaseFactory.build(driver, path)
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
        )
    }

    @Test
    fun `the scanner sees an opening through a local in parentheses`() {
        assertSeesAnOpening(
            "the factory in a local in parentheses" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun open(driver: SQLiteDriver, path: String) {
                    val factory = (AppDatabaseFactory)
                    return factory.build(driver, path)
                }
                """.trimIndent(),
            "the factory in a local behind a local in parentheses" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun open(driver: SQLiteDriver, path: String) {
                    val factory = (AppDatabaseFactory)
                    val alias = (factory)
                    return alias.build(driver, path)
                }
                """.trimIndent(),
        )
    }

    @Test
    fun `the scanner sees the seam beside a helper of the same name in a nested class`() {
        assertSeesAnOpening(
            "the seam beside a nested helper of the same name" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                class Helper {
                    fun createSqlDriver(): FakeDriver = FakeDriver()
                }

                fun open() = createSqlDriver()
                """.trimIndent(),
            "the seam beside a helper of the same name in a nested class of a class" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                class Outer {
                    class Helper {
                        fun createSqlDriver(): FakeDriver = FakeDriver()
                    }

                    fun open() = createSqlDriver()
                }
                """.trimIndent(),
        )
    }

    @Test
    fun `the scanner sees an opening through an extension receiver`() {
        assertSeesAnOpening(
            "the factory through an extension receiver" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun AppDatabaseFactory.openForTest(driver: SQLiteDriver, path: String) = this.build(driver, path)
                """.trimIndent(),
            "the factory through an implicit extension receiver" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun AppDatabaseFactory.openForTest(driver: SQLiteDriver, path: String) = build(driver, path)
                """.trimIndent(),
        )
    }

    @Test
    fun `the scanner sees the seam after a helper declared inside a lambda`() {
        // The helper shadows the seam inside the lambda it is declared in, and only
        // there: the call outside the lambda is still the seam.
        assertSeesAnOpening(
            "the seam after a helper declared inside a lambda" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                fun open() {
                    run {
                        fun createSqlDriver(): FakeDriver = FakeDriver()
                        createSqlDriver()
                    }
                    createSqlDriver()
                }
                """.trimIndent(),
        )
    }

    @Test
    fun `the scanner sees the seam beside a helper declared in another method`() {
        // The helper is local to the method that declares it: the other method of
        // the same class still calls the seam.
        assertSeesAnOpening(
            "the seam beside a helper declared in another method" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                class Helper {
                    fun withHelper() {
                        fun createSqlDriver(): FakeDriver = FakeDriver()
                        createSqlDriver()
                    }

                    fun open() = createSqlDriver()
                }
                """.trimIndent(),
        )
    }

    @Test
    fun `the scanner sees an opening in a reference that is handed away`() {
        // Whether the receiver of `run(...)` calls the reference is not visible in
        // this file, so a reference that leaves the file is an opening.
        assertSeesAnOpening(
            "a reference handed to a call" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                fun open() = run(::createSqlDriver)
                """.trimIndent(),
            "a reference handed to a call in parentheses" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                fun open() = run(((::createSqlDriver)))
                """.trimIndent(),
            "a reference that is the receiver of a call" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                fun open() = (::createSqlDriver).invoke()
                """.trimIndent(),
            "a reference under a name somebody uses" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                fun open() {
                    val opener = ::createSqlDriver
                    return opener()
                }
                """.trimIndent(),
            "a reference a function returns" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                fun open() = ::createSqlDriver
                """.trimIndent(),
            "a reference a function returns in a block" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                fun open(): FakeDriver {
                    return ::createSqlDriver
                }
                """.trimIndent(),
            "a reference to a member of the extension receiver" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun AppDatabaseFactory.openLater() = this::build
                """.trimIndent(),
            "a reference to a member of an imported object" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun open() = AppDatabaseFactory::build
                """.trimIndent(),
            "a reference to an imported member" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory.build

                fun open() = ::build
                """.trimIndent(),
            "a reference to a member of a fully qualified object" to
                """
                fun open() = com.singularity.todo.core.database.AppDatabaseFactory::build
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

    /** Nothing here opens a database, so the scanner must report nothing. */
    private fun assertSeesNoOpening(shapes: List<Pair<String, String>>) {
        shapes.forEach { (what, source) ->
            assertTrue(
                DatabaseOpeningScanner.openingsIn(source).isEmpty(),
                "$what opens no database and the scanner reports it anyway — the rule forbids a shape it cannot judge",
            )
        }
    }

    @Test
    fun `the scanner sees an opening under an alias somebody uses`() {
        // A name under which the reference sits is an alias: the reference opens
        // only when that alias opens in turn.
        assertSeesAnOpening(
            "a reference under an alias that somebody calls" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                fun open() {
                    val opener = ::createSqlDriver
                    val alias = opener
                    return alias()
                }
                """.trimIndent(),
            "a reference under an alias that somebody hands on" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                fun open() {
                    val opener = ::createSqlDriver
                    val alias = opener
                    return run(alias)
                }
                """.trimIndent(),
        )
    }

    @Test
    fun `the scanner reports nothing that an alias chain nobody calls opens`() {
        // A name under which a reference sits is an alias: the reference opens only
        // when that alias opens in turn, so a chain nobody calls opens nothing. A
        // name that is only read and dropped lets nothing leave either.
        assertSeesNoOpening(
            listOf(
                "a reference under an alias chain nobody calls" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    val opener = ::createSqlDriver
                    val alias = opener
                    """.trimIndent(),
                "a reference under an alias that is only read and dropped" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    fun open() {
                        val opener = ::createSqlDriver
                        val alias = opener
                        alias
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
}
