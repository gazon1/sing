package com.singularity.todo.integration

import com.singularity.todo.core.process.ProcessTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.file.Path
import java.time.Duration

/** Uses the pinned CLI for reset, upgrade and migration history repair. */
internal class SupabaseCli(
    private val binary: Path,
    private val timeout: Duration = Duration.ofMinutes(10),
    private val secrets: SecretRedactor = SecretRedactor(),
    private val beforeOutputWait: (Thread) -> Unit = {},
) {
    fun reset(
        databaseUrl: String,
        workdir: Path,
    ) {
        execute(listOf("db", "reset", "--no-seed", "--yes"), databaseUrl, workdir).checkSuccess()
    }

    fun migrationUpAllowingFailure(
        databaseUrl: String,
        workdir: Path,
    ): CliResult = execute(listOf("migration", "up", "--include-all"), databaseUrl, workdir)

    fun migrationUp(
        databaseUrl: String,
        workdir: Path,
    ) {
        migrationUpAllowingFailure(databaseUrl, workdir).checkSuccess()
    }

    fun repairReverted(
        databaseUrl: String,
        workdir: Path,
        version: String,
    ) {
        execute(listOf("migration", "repair", "--status", "reverted", version), databaseUrl, workdir).checkSuccess()
    }

    private fun execute(
        arguments: List<String>,
        databaseUrl: String,
        workdir: Path,
    ): CliResult {
        val command =
            listOf(binary.toString()) + arguments + listOf("--db-url", databaseUrl, "--workdir", workdir.toString())
        val redactor = secrets.withDatabaseUrl(databaseUrl)
        val display = redactor(command.joinToString(" "))
        val result =
            try {
                LinuxProcessGroup(mergeError = true, beforeOutputWait = beforeOutputWait).run(command, timeout)
            } catch (failure: Exception) {
                throw when (failure) {
                    is ProcessTimeoutException -> {
                        val limit = failure.timeout
                        IllegalStateException(
                            "the Supabase CLI did not finish within ${describe(limit)} (${limit.toMillis()} ms):\n" +
                                "$display\n${redactor(failure.stdout + failure.stderr)}",
                            redactor.diagnostic(failure),
                        )
                    }

                    is InterruptedException -> {
                        InterruptedException(redactor(failure.message.orEmpty())).apply {
                            stackTrace = failure.stackTrace
                            failure.suppressed.map(redactor::diagnostic).forEach(::addSuppressed)
                        }
                    }

                    else -> {
                        IllegalStateException("could not run Supabase CLI: $display", redactor.diagnostic(failure))
                    }
                }
            }
        return CliResult(
            result.exitCode,
            redactor(result.stdout + result.stderr),
            display,
            result.note?.let(redactor::invoke),
        )
    }

    private fun describe(duration: Duration): String =
        when {
            duration.toMinutes() >= 1 -> "${duration.toMinutes()} minutes"
            duration.toSeconds() >= 1 -> "${duration.toSeconds()} seconds"
            else -> "${duration.toMillis()} milliseconds"
        }
}

class CliResult internal constructor(
    val exitCode: Int,
    val output: String,
    private val command: String,
    private val note: String?,
) {
    internal fun checkSuccess() {
        check(exitCode == 0) { "the Supabase CLI failed with $this" }
    }

    override fun toString(): String = "exit code $exitCode from `$command`\n$output" + note?.let { "\n$it" }.orEmpty()
}

internal class SecretRedactor private constructor(private val values: Set<String>) {
    constructor(vararg secrets: String) : this(secrets.flatMap(::representations).toSet())

    private val ordered = values.filter(String::isNotEmpty).sortedByDescending(String::length)

    operator fun invoke(text: String): String =
        ordered.fold(text) { result, value -> result.replace(value, "[redacted]") }

    fun withDatabaseUrl(url: String): SecretRedactor {
        // URI's parser reports the raw input on failure. Use a diagnostic that cannot expose it.
        val endpoint =
            try {
                URI(url)
            } catch (_: java.net.URISyntaxException) {
                error("Invalid PostgreSQL endpoint for Supabase CLI")
            }
        val password = endpoint.rawUserInfo?.substringAfter(':', "")
        val queryPasswords =
            endpoint.rawQuery.orEmpty().split('&').mapNotNull {
                val (key, value) = it.split('=', limit = 2).let { parts -> parts.first() to parts.getOrNull(1) }
                value?.takeIf { decode(key).equals("password", ignoreCase = true) }
            }
        val credentials = listOfNotNull(password) + queryPasswords
        val urlForms =
            if (endpoint.rawUserInfo != null ||
                queryPasswords.isNotEmpty()
            ) {
                representations(url)
            } else {
                emptyList()
            }
        return SecretRedactor(
            values + urlForms + credentials.flatMap { representations(it) + representations(decode(it)) },
        )
    }

    fun diagnostic(failure: Throwable): Throwable =
        IllegalStateException(invoke(failure.toString()), failure.cause?.let(::diagnostic)).apply {
            stackTrace = failure.stackTrace
            failure.suppressed.map(::diagnostic).forEach(::addSuppressed)
        }

    private companion object {
        fun decode(value: String): String = URLDecoder.decode(value.replace("+", "%2B"), Charsets.UTF_8)

        val percentEscape = Regex("%[0-9A-Fa-f]{2}")

        fun representations(value: String): List<String> {
            val form = URLEncoder.encode(value, Charsets.UTF_8)
            return listOf(value, form, form.replace("+", "%20")).flatMap { encoded ->
                listOf(encoded, percentEscape.replace(encoded) { it.value.lowercase() })
            }
        }
    }
}
