package com.singularity.todo.integration

import com.singularity.todo.core.process.ProcessTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.file.Path
import java.time.Duration
import java.util.IdentityHashMap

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
        val prefix = listOf(binary.toString()) + arguments + "--db-url"
        val workDirectory = listOf("--workdir", workdir.toString())
        val command = prefix + databaseUrl + workDirectory
        val redactor = secrets.withDatabaseUrl(databaseUrl)
        val display = redactor((prefix + "[redacted]" + workDirectory).joinToString(" "))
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
                        Thread.currentThread().interrupt()
                        redactor.diagnostic(failure)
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

    private val pattern =
        values
            .filter(String::isNotEmpty)
            .sortedByDescending(String::length)
            .joinToString("|", transform = ::matchingPercentEscapes)
            .takeIf(String::isNotEmpty)
            ?.let(::Regex)

    operator fun invoke(text: String): String = pattern?.replace(text) { "[redacted]" } ?: text

    fun withDatabaseUrl(url: String): SecretRedactor {
        // URI's parser reports the raw input on failure. Use a diagnostic that cannot expose it.
        val endpoint =
            try {
                URI(url)
            } catch (_: java.net.URISyntaxException) {
                error("Invalid PostgreSQL endpoint for Supabase CLI")
            }
        checkNotNull(endpoint.host) { "Invalid PostgreSQL endpoint for Supabase CLI" }
        val password = endpoint.rawUserInfo?.substringAfter(':', "")
        val queryPasswords =
            endpoint.rawQuery.orEmpty().split('&').mapNotNull { parameter ->
                parameter.substringAfter('=', "").takeIf {
                    decodeForm(parameter.substringBefore('=')).equals("password", ignoreCase = true)
                }
            }
        val rawCredentials = listOfNotNull(password) + queryPasswords
        val urlForms = listOf(url, decodeUrl(url), decodeForm(url))
        val credentials = rawCredentials + rawCredentials.map(::decodeUrl) + queryPasswords.map(::decodeForm)
        return SecretRedactor(values + (urlForms + credentials).flatMap(::representations))
    }

    fun diagnostic(failure: Throwable): Throwable {
        val copies = IdentityHashMap<Throwable, Throwable>()

        fun copy(error: Throwable): Throwable {
            copies[error]?.let { return it }
            val sanitized =
                if (error is InterruptedException) {
                    InterruptedException(error.message?.let(::invoke))
                } else {
                    IllegalStateException(invoke(error.toString()))
                }
            copies[error] = sanitized
            sanitized.stackTrace = error.stackTrace
            error.cause?.let { sanitized.initCause(copy(it)) }
            error.suppressed.forEach { sanitized.addSuppressed(copy(it)) }
            return sanitized
        }

        return copy(failure)
    }

    private companion object {
        fun decodeUrl(value: String): String = decodeForm(value.replace("+", "%2B"))

        fun decodeForm(value: String): String = URLDecoder.decode(value, Charsets.UTF_8)

        fun representations(value: String): List<String> {
            val form = URLEncoder.encode(value, Charsets.UTF_8)
            return listOf(value, form, form.replace("+", "%20"))
        }

        val percentEscape = Regex("%[0-9A-Fa-f]{2}")

        fun matchingPercentEscapes(value: String): String =
            buildString {
                var position = 0
                for (escape in percentEscape.findAll(value)) {
                    append(Regex.escape(value.substring(position, escape.range.first)))
                    append("(?i:").append(escape.value).append(")")
                    position = escape.range.last + 1
                }
                append(Regex.escape(value.substring(position)))
            }
    }
}
