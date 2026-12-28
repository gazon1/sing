package com.singularity.todo.integration

import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.time.Duration

/**
 * The PostgreSQL the migrations are applied to.
 *
 * The image is the one the project's infrastructure pins
 * (`supabase/postgres:15.8.1.085`): the migrations this repository ships run
 * against a Supabase database, so they are checked against a Supabase
 * database and not against a plain `postgres:` image that has no `auth`
 * schema, no `storage` schema and no `auth.uid()`.
 *
 * The image is pinned by tag, and the tag is the whole pin: there is no
 * `latest` here, and there is none in the infrastructure either.
 */
class SupabasePostgres(internal val password: String = PASSWORD, internal val jwtSecret: String = JWT_SECRET) :
    GenericContainer<SupabasePostgres>(DockerImageName.parse(IMAGE)),
    PostgresContainer {
    init {
        withExposedPorts(PORT)
        withEnv("POSTGRES_USER", CONTAINER_USER)
        withEnv("POSTGRES_PASSWORD", password)
        withEnv("POSTGRES_DB", DATABASE)
        withEnv("JWT_SECRET", jwtSecret)
        // The port is the readiness signal, and the connection is checked by
        // the caller: the image runs an init phase that opens a socket before
        // the database is ready to answer a query, and a socket that is open is
        // not the same fact as a database that answers.
        waitingFor(Wait.forListeningPort()).withStartupTimeout(Duration.ofMinutes(5))
    }

    /** The JDBC URL of the running container. */
    override fun jdbcUrl(): String =
        "jdbc:postgresql://$host:${getMappedPort(PORT)}/$DATABASE?sslmode=disable&password=$password"

    /** Everything the container printed — the diagnosis when it fails. */
    override fun diagnostics(): String =
        try {
            logs
        } catch (failure: Exception) {
            "the container's log could not be read: $failure"
        }

    /** The URL the Supabase CLI takes. It speaks PostgreSQL, not JDBC. */
    override fun cliUrl(): String =
        "postgresql://$USER:$password@$host:${getMappedPort(PORT)}/$DATABASE?sslmode=disable"

    /** The JDBC URL of the running container, as its superuser. */
    override fun jdbcUrlAsSuperuser(): String = jdbcUrl()

    override fun start() {
        super.start()
    }

    override fun stop() {
        super.stop()
    }

    /**
     * Whether the container is still running.
     *
     * The name is not the one Testcontainers uses, because the JVM sees
     * `isRunning()` as a method and this class has to implement an
     * interface — a property and a method of the same name would be two
     * different things to the compiler.
     */
    override fun isAlive(): Boolean = isRunning()

    companion object {
        /** The image the project's infrastructure pins. */
        const val IMAGE = "supabase/postgres:15.8.1.085"

        /**
         * The role the image initialises itself with.
         *
         * The image's own init script connects as `supabase_admin`, and it
         * fails to start if that role does not exist — the container exits
         * with code 2 and the reason is in its log. The role the suite
         * connects with afterwards is [USER]; the role the image starts as
         * is a property of the image, not a choice of the suite.
         */
        const val CONTAINER_USER = "supabase_admin"

        const val USER = "postgres"
        const val PASSWORD = "postgres"
        const val DATABASE = "postgres"
        const val JWT_SECRET = "sb-secret"

        /**
         * The superuser of this image.
         *
         * The image creates `supabase_storage_admin` as the owner of
         * `storage.buckets` — and gives it no password, so nobody can connect
         * as it. The superuser, on the other hand, has the password the image
         * was started with, and a superuser may change a table it does not
         * own. So the column is added as [SUPERUSER]: the same effect as the
         * owner would have had, and a connection that can be made.
         */
        const val SUPERUSER = "supabase_admin"

        private const val PORT = 5432
    }
}

/**
 * A connection to the database under test, and the three questions the tests
 * ask of it.
 *
 * The helpers exist so that a test reads as a claim about the schema rather
 * than as JDBC boilerplate: `scalar` for a single value, `rows` for a list,
 * `execute` for a statement that changes something.
 */
class Database(
    private val url: String,
    private val user: String = SupabasePostgres.USER,
    private val password: String = SupabasePostgres.PASSWORD,
) {
    fun connect(): Connection = DriverManager.getConnection(url, user, password)

    /** Runs the block with a connection, and closes it afterwards — always. */
    fun <T> withConnection(block: (Connection) -> T): T = connect().use(block)

    /**
     * Runs the block in a transaction, and rolls the transaction back.
     *
     * The rollback happens whether the block succeeded or failed: a check that
     * puts objects into the database and takes them back leaves the database
     * as it was, and a check that failed leaves nothing of itself behind
     * either. The failure of the block is the one that is reported — the
     * failure of the rollback is attached to it rather than replacing it.
     *
     * The transaction is the reason the checks that ask the server about the
     * policies can share one database: the objects of a check are the objects
     * of that check, and the check after it sees the database as it was.
     */
    fun <T> inRolledBackTransaction(block: (Connection) -> T): T =
        withConnection { connection ->
            connection.autoCommit = false
            val outcome =
                try {
                    Result.success(block(connection))
                } catch (thrown: Throwable) {
                    Result.failure(thrown)
                }
            val rollback = runCatching { connection.rollback() }.exceptionOrNull()
            val failure = outcome.exceptionOrNull()
            if (failure != null) {
                rollback?.let { failure.addSuppressed(it) }
                throw failure
            }
            rollback?.let { throw it }
            outcome.getOrThrow()
        }

    /** The first column of the first row, or null when there is no row. */
    fun scalar(sql: String): String? = query(sql) { rows -> if (rows.next()) rows.getString(1) else null }

    /** The first column of the first row, as a number. */
    fun scalarLong(sql: String): Long = scalar(sql)?.toLong() ?: error("the query returned no value: $sql")

    /** Every row, as a list of string arrays. */
    fun rows(sql: String): List<Array<String?>> =
        query(sql) { rows ->
            val collected = mutableListOf<Array<String?>>()
            while (rows.next()) {
                collected += Array(rows.metaData.columnCount) { index -> rows.getString(index + 1) }
            }
            collected
        }

    /** Runs a statement that changes something. */
    fun execute(sql: String) {
        withConnection { connection -> connection.createStatement().use { it.execute(sql) } }
    }

    private fun <T> query(
        sql: String,
        block: (ResultSet) -> T,
    ): T =
        withConnection { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use(block)
            }
        }
}

/**
 * The role the policies of the bucket are attached to.
 *
 * The policies of `storage.objects` are the policies of a SIGNED-IN user,
 * and a check that asks the server about them has to ask as that role: the
 * role the connection acts as is the role the row level security of the
 * table is enforced for.
 */
internal const val SIGNED_IN_ROLE = "authenticated"

/**
 * Makes the connection act as a signed-in user with this id.
 *
 * Supabase does not keep the caller in a column of the row: it keeps the
 * caller in the REQUEST, and the server reads it back through `auth.uid()`.
 * The setting the pinned image reads is `request.jwt.claim.sub`, and the
 * whole JWT context is set beside it, because a newer image reads that one
 * instead.
 *
 * The role is set for the TRANSACTION only: the suite's own connection must
 * not be able to act as a user by accident, and a user must not be able to
 * act as the suite.
 */
internal fun Connection.assumeSignedInUser(userId: String) {
    createStatement().use { statement ->
        statement.execute("set local role $SIGNED_IN_ROLE")
    }
    prepareStatement("select set_config('request.jwt.claim.sub', ?, true)").use { statement ->
        statement.setString(1, userId)
        statement.execute()
    }
    prepareStatement("select set_config('request.jwt.claims', ?, true)").use { statement ->
        statement.setString(1, """{"sub":"$userId","role":"$SIGNED_IN_ROLE"}""")
        statement.execute()
    }
}

/** The first column of the first row of a query, or null when there is no row. */
internal fun Connection.firstValue(sql: String): String? =
    createStatement().use { statement ->
        statement.executeQuery(sql).use { rows ->
            if (rows.next()) rows.getString(1) else null
        }
    }

/** How many rows a query returned. */
internal fun Connection.countOf(sql: String): Long =
    firstValue(sql)?.toLong() ?: error("the query returned no value: $sql")

/** How many rows a statement changed. */
internal fun Connection.updateCount(sql: String): Int =
    createStatement().use { statement -> statement.executeUpdate(sql) }
