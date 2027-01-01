package com.singularity.todo.integration

import org.slf4j.Logger
import org.slf4j.helpers.NOPLogger
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import org.testcontainers.utility.MountableFile
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.time.Duration
import java.util.UUID

/** The pinned database image initializes the auth and storage schemas. */
internal class SupabasePostgres :
    GenericContainer<SupabasePostgres>(DockerImageName.parse("supabase/postgres:15.8.1.085")) {
    val password: String = UUID.randomUUID().toString()
    val jwtSecret: String = UUID.randomUUID().toString() + UUID.randomUUID()
    val redactor = SecretRedactor(password, jwtSecret)

    init {
        withExposedPorts(PORT)
        withEnv("POSTGRES_USER", SUPERUSER)
        withEnv("POSTGRES_PASSWORD", password)
        withEnv("POSTGRES_DB", DATABASE)
        withEnv("JWT_SECRET", jwtSecret)
        waitingFor(Wait.forSuccessfulCommand(READY)).withStartupTimeout(Duration.ofMinutes(5))
    }

    // Testcontainers prints unfiltered container output on startup failure.
    override fun logger(): Logger = NOPLogger.NOP_LOGGER

    fun jdbcUrl(): String = "jdbc:postgresql://$host:${getMappedPort(PORT)}/$DATABASE?sslmode=disable&connectTimeout=5"

    fun cliUrl(): String = "postgresql://$USER:$password@$host:${getMappedPort(PORT)}/$DATABASE?sslmode=disable"

    fun serviceUrl(role: String): String = "postgresql://$role:$password@$ALIAS:$PORT/$DATABASE"

    fun executeSql(
        script: Path,
        currentSchema: Boolean,
    ) {
        val name = script.fileName.toString()
        try {
            copyFileToContainer(MountableFile.forHostPath(script), "$WORK/$name")
            if (!currentSchema) {
                copyFileToContainer(
                    MountableFile.forHostPath(Migrations.repositoryRoot.resolve(Migrations.MIGRATIONS_DIRECTORY)),
                    "$WORK/${Migrations.MIGRATIONS_DIRECTORY}",
                )
            }
            val result =
                execInContainer(
                    "sh",
                    "-ec",
                    RUN_SQL,
                    "sync-sql",
                    if (currentSchema) "-vmigrated=1" else "-vstandalone=1",
                    "-f",
                    name,
                )
            check(result.exitCode == 0) {
                "psql exited with ${result.exitCode}\n${result.stdout}\n${result.stderr}"
            }
        } catch (failure: Exception) {
            throw IllegalStateException("SQL scenario $name failed", redactor.diagnostic(failure))
        }
    }

    companion object {
        const val USER = "postgres"
        const val SUPERUSER = "supabase_admin"
        const val ALIAS = "sync-db"

        private const val DATABASE = "postgres"
        private const val PORT = 5432
        private const val WORK = "/tmp/sync-sql"
        private const val READY =
            "export PGPASSWORD=\$POSTGRES_PASSWORD PGCONNECT_TIMEOUT=2; " +
                "psql -X -h 127.0.0.1 -U postgres -d postgres -Atc \"select " +
                "to_regclass('storage.buckets') is not null and to_regprocedure('auth.uid()') is not null and " +
                "to_regprocedure('extensions.grant_pg_cron_access()') is not null\" | grep -qx t"
        private const val RUN_SQL =
            "cd /tmp/sync-sql; export PGPASSWORD=\$POSTGRES_PASSWORD; " +
                "export PGOPTIONS='-c statement_timeout=60s -c lock_timeout=20s'; " +
                "exec psql -X -U supabase_admin -d postgres -v ON_ERROR_STOP=1 " +
                "-v \"dblink_connstr=host=/var/run/postgresql dbname=postgres user=supabase_admin " +
                "password=\$POSTGRES_PASSWORD\" \"\$@\""
    }
}

internal fun GenericContainer<*>.startSafely(redactor: SecretRedactor) {
    try {
        start()
    } catch (failure: Exception) {
        val diagnostics =
            try {
                redactor(logs.takeLast(32_768))
            } catch (unavailable: Exception) {
                redactor(unavailable.toString())
            }
        throw IllegalStateException("Could not start $dockerImageName:\n$diagnostics", redactor.diagnostic(failure))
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
class Database internal constructor(private val url: String, private val user: String, private val password: String) {
    internal constructor(container: SupabasePostgres, user: String = SupabasePostgres.USER) :
        this(container.jdbcUrl(), user, container.password)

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
