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
class SupabasePostgres :
    GenericContainer<SupabasePostgres>(DockerImageName.parse(IMAGE)),
    PostgresContainer {
    init {
        withExposedPorts(PORT)
        withEnv("POSTGRES_USER", CONTAINER_USER)
        withEnv("POSTGRES_PASSWORD", PASSWORD)
        withEnv("POSTGRES_DB", DATABASE)
        withEnv("JWT_SECRET", JWT_SECRET)
        // The port is the readiness signal, and the connection is checked by
        // the caller: the image runs an init phase that opens a socket before
        // the database is ready to answer a query, and a socket that is open is
        // not the same fact as a database that answers.
        waitingFor(Wait.forListeningPort()).withStartupTimeout(Duration.ofMinutes(5))
    }

    /** The JDBC URL of the running container. */
    override fun jdbcUrl(): String = "jdbc:postgresql://$host:${getMappedPort(PORT)}/$DATABASE?sslmode=disable"

    /** Everything the container printed — the diagnosis when it fails. */
    override fun diagnostics(): String =
        try {
            logs
        } catch (failure: Exception) {
            "the container's log could not be read: $failure"
        }

    /** The URL the Supabase CLI takes. It speaks PostgreSQL, not JDBC. */
    override fun cliUrl(): String =
        "postgresql://$USER:$PASSWORD@$host:${getMappedPort(PORT)}/$DATABASE?sslmode=disable"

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
