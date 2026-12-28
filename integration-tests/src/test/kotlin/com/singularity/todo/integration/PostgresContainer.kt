package com.singularity.todo.integration

/**
 * The PostgreSQL the migrations are applied to, as the environment uses it.
 *
 * The interface exists for one reason: the environment's cleanup has to be able
 * to FAIL, and a test has to be able to watch what happens when it does —
 * whether the container is stopped anyway, whether the failure is reported
 * or swallowed. A test cannot make the removal of a directory fail on
 * demand, and it cannot ask a Docker daemon to fail on demand either.
 *
 * So the environment talks to this interface, and the container the project runs
 * — the pinned Supabase image, started by Testcontainers — is one
 * implementation of it.
 */
interface PostgresContainer {
    /** The runtime password for the roles used by the migration harness. */
    val password: String

    /** Starts the container and waits until it answers. */
    fun start()

    /** Stops the container. */
    fun stop()

    /** The JDBC endpoint of the running container. */
    fun jdbcUrl(): String

    /** The URL the Supabase CLI takes. It speaks PostgreSQL, not JDBC. */
    fun cliUrl(): String

    /** Everything the container printed — the diagnosis when it fails. */
    fun diagnostics(): String

    /** Whether the container is still running. */
    fun isAlive(): Boolean
}
