package com.singularity.todo.adr.cli

import com.singularity.todo.feature.ai.tools.AdrStorage
import com.singularity.todo.feature.ai.tools.AdrStorage.AdrSummary
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.daysUntil
import kotlinx.datetime.todayIn
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.time.Clock

/**
 * Exit codes. Kept small and named, because the point of a CLI is that a script can
 * branch on the result.
 *
 * [USAGE] exists because of #510: `else -> { usage; exitProcess(0) }` made a typo
 * indistinguishable from success, so `adr updat` in a CI script passed while doing
 * nothing. Usage on stdout with code 0 is not an answer.
 */
object ExitCode {
    const val OK = 0
    const val ERROR = 1
    const val USAGE = 2
}

/**
 * A parsed command line: subcommand, positionals, flags.
 *
 * Flags are recognised anywhere, because `adr read --json 2026-10-05-x` should work
 * as readily as `adr read 2026-10-05-x --json` and an agent writing either form should
 * not be punished for guessing wrong (#524).
 */
data class ParsedArgs(
    val subcommand: String?,
    val positionals: List<String>,
    val json: Boolean,
    val days: Int?,
    val status: String?,
    val reviewBy: String?,
    // `version --check`. Boolean rather than a value flag: there is nothing to
    // compare *against* to put here — the checkout sha is read from git by the
    // command itself, so an argument spelling it would be a second way to be
    // wrong.
    val check: Boolean = false,
) {
    companion object {
        private val VALUE_FLAGS = setOf("--days", "--status", "--review-by")

        fun parse(argv: List<String>): ParsedArgs {
            var json = false
            var check = false
            var days: Int? = null
            var status: String? = null
            var reviewBy: String? = null
            val rest = mutableListOf<String>()

            var i = 0
            while (i < argv.size) {
                val arg = argv[i]
                when {
                    arg == "--json" -> json = true

                    arg == "--check" -> check = true

                    arg == "--days" -> days = argv.getOrNull(i + 1)?.toIntOrNull()

                    arg == "--status" -> status = argv.getOrNull(i + 1)

                    arg == "--review-by" -> reviewBy = argv.getOrNull(i + 1)

                    else -> rest += arg
                }
                // Skip the value of a flag that takes one; otherwise the value
                // would sit in the positional list as a fake slug.
                if (arg in VALUE_FLAGS) i++
                i++
            }

            return ParsedArgs(
                subcommand = rest.firstOrNull(),
                positionals = rest.drop(1),
                json = json,
                days = days,
                status = status,
                reviewBy = reviewBy,
                check = check,
            )
        }
    }
}

/**
 * `singularity-adr` — the ADR command line.
 *
 * Every command returns an exit code instead of terminating the JVM, so the whole
 * surface is testable in-process. Only `main` exits.
 *
 * Every command answers from the corpus itself: there is no Python gate behind the
 * command line any more, so the command line and the corpus cannot disagree about
 * what the corpus says (see `2026-10-10-adr-file-local-rules-live-in-the-writer`).
 */
class AdrCli(
    private val storage: AdrStorage,
    private val out: Appendable,
    private val err: Appendable,
    private val repoRoot: String = ".",
) {
    private val json =
        Json {
            prettyPrint = true
            encodeDefaults = true
        }

    fun run(argv: List<String>): Int {
        val args = ParsedArgs.parse(argv)
        return when (args.subcommand) {
            null -> {
                usage(ExitCode.USAGE)
            }

            "new" -> {
                new(args)
            }

            "list" -> {
                list(args)
            }

            "list-open" -> {
                listOpen(args)
            }

            "read" -> {
                read(args)
            }

            "search" -> {
                search(args)
            }

            "update" -> {
                update(args)
            }

            "stale" -> {
                stale(args)
            }

            "version" -> {
                version(args)
            }

            "help", "--help", "-h" -> {
                usage(ExitCode.OK)
            }

            else -> {
                err.appendLine("adr: unknown subcommand '${args.subcommand}'")
                usage(ExitCode.USAGE)
            }
        }
    }

    private fun usage(code: Int): Int {
        out.appendLine("Usage: singularity-adr <command> [args] [--json]")
        out.appendLine()
        // Rendered from [AdrSurface], not written out here. The command list and the
        // "ADR tools" block in the agent skills are two views of one list; keeping a
        // third copy in a string literal is how `write_adr` came to promise an update
        // path in the skill that no longer existed in the tool (#526).
        AdrSurface.usageLines().forEach { out.appendLine(it) }
        out.appendLine()
        out.appendLine("Global flags:")
        AdrSurface.globalFlags.forEach { flag ->
            out.appendLine("  ${flag.flag.padEnd(16)}${flag.summary}")
        }
        return code
    }

    private fun new(args: ParsedArgs): Int {
        if (args.positionals.size < 2) {
            err.appendLine("adr new: needs <slug> <title> [tag ...]")
            return ExitCode.USAGE
        }
        return guarded {
            val slug = args.positionals[0]
            val title = args.positionals[1]
            val path = storage.writeAdr(slug, title, args.positionals.drop(2), "")
            if (args.json) emit(WriteResult(slug, path, title)) else out.appendLine("Created: $path")
        }
    }

    private fun list(args: ParsedArgs): Int =
        guarded {
            val entries = storage.listAdrs()
            if (args.json) {
                emit(ListResult(entries))
            } else if (entries.isEmpty()) {
                out.appendLine("No ADRs found.")
            } else {
                entries.forEach { out.appendLine("${it.slug}  ${it.date}  ${it.title}") }
            }
        }

    private fun listOpen(args: ParsedArgs): Int =
        guarded {
            val entries = storage.listOpenDeferred()
            if (args.json) {
                emit(ListResult(entries))
            } else if (entries.isEmpty()) {
                out.appendLine("No open deferred entries.")
            } else {
                entries.forEach { out.appendLine("${it.slug}  ${it.date}  ${it.title}") }
            }
        }

    /**
     * `adr search <query>`.
     *
     * The same search the `search_decisions` MCP tool performs, over the same corpus
     * rules — one implementation, two front doors. The JSON output is the *same
     * envelope*, so a script that reads the CLI and an agent that reads the tool parse
     * one shape rather than two that look alike.
     *
     * The three answers stay apart: a blank query is a usage error, an empty result is
     * "nothing matched", and `available = false` is "there was no corpus to search".
     */
    private fun search(args: ParsedArgs): Int {
        val query = args.positionals.joinToString(" ").trim()
        if (query.isEmpty()) {
            err.appendLine("adr search: needs a query")
            return ExitCode.USAGE
        }
        val envelope =
            try {
                storage.search.searchDecisions(query)
            } catch (e: CliFailure) {
                err.appendLine("adr: ${e.message}")
                return ExitCode.ERROR
            } catch (e: IllegalArgumentException) {
                err.appendLine("adr: ${e.message}")
                return ExitCode.ERROR
            }
        // The three answers stay apart, and each has its own exit code: a usage error is
        // not a failure of the corpus, and an empty result is not a failure of anything.
        return when {
            args.json -> {
                emit(envelope)
                ExitCode.OK
            }

            envelope.error != null -> {
                err.appendLine("adr search: ${envelope.error}")
                ExitCode.USAGE
            }

            !envelope.available -> {
                err.appendLine("adr search: the corpus was not searched")
                envelope.warnings.forEach { err.appendLine("  $it") }
                ExitCode.ERROR
            }

            envelope.hits.isEmpty() -> {
                out.appendLine("No decision matches '$query'.")
                ExitCode.OK
            }

            else -> {
                envelope.hits.forEach { hit ->
                    out.appendLine("${hit.slug}  ${hit.date}  ${hit.status}  ${hit.title}")
                }
                ExitCode.OK
            }
        }
    }

    private fun read(args: ParsedArgs): Int {
        val slug =
            args.positionals.firstOrNull()
                ?: run {
                    err.appendLine("adr read: needs <slug>")
                    return ExitCode.USAGE
                }
        return guarded {
            val adr = storage.readAdr(slug) ?: throw CliFailure("ADR not found: $slug")
            if (args.json) {
                emit(ReadResult(adr.slug, adr.title, adr.date, adr.tags, adr.body, adr.path, adr.status))
            } else {
                out.appendLine("# ${adr.title}")
                out.appendLine("date: ${adr.date}")
                out.appendLine("status: ${adr.status}")
                out.appendLine("tags: ${adr.tags}")
                out.appendLine()
                out.appendLine(adr.body)
            }
        }
    }

    /**
     * `adr update <slug> <status> [supersededBy]`.
     *
     * The target is positional because it is a value, not a switch — `--by` reads like
     * a boolean, and the third argument is the one people get wrong under time pressure.
     */
    private fun update(args: ParsedArgs): Int {
        val slug = args.positionals.firstOrNull()
        val status = args.positionals.getOrNull(1)
        if (slug == null || status == null) {
            err.appendLine("adr update: needs <slug> <status> [supersededBy]")
            err.appendLine("  status is one of: accepted, deferred, superseded, open")
            return ExitCode.USAGE
        }
        return guarded {
            val by = args.positionals.getOrNull(2)
            val path = storage.updateAdr(slug, status, by, args.reviewBy)
            if (args.json) {
                emit(UpdateResult(slug, status, by, args.reviewBy, path))
            } else {
                out.appendLine("Updated: $slug -> $status")
                args.reviewBy?.let { out.appendLine("Review by: $it") }
                out.appendLine("Path: $path")
            }
        }
    }

    /**
     * `adr stale` — the decisions that have been open past the review threshold (#521).
     *
     * Shares the corpus traversal and the threshold of the review policy instead of
     * re-deriving them. The one thing this adds is the *age*, because a rule that
     * reports only the failure is a rule you learn about fifteen minutes too late.
     */
    private fun stale(args: ParsedArgs): Int {
        val days = args.days ?: DEFAULT_STALE_DAYS
        val wanted = args.status ?: DEFAULT_STALE_STATUS
        return guarded {
            val today = Clock.System.todayIn(TimeZone.currentSystemDefault())
            val entries =
                storage
                    .listAdrs()
                    .filter { it.status.equals(wanted, ignoreCase = true) }
                    .mapNotNull { entry ->
                        val date =
                            runCatching { LocalDate.parse(entry.date) }.getOrNull()
                                ?: return@mapNotNull null
                        val age = today.daysUntil(date).let { -it }
                        if (age >= days) StaleEntry(entry.slug, entry.date, age) else null
                    }.sortedByDescending { it.ageDays }

            if (args.json) {
                emit(StaleResult(days, wanted, entries))
            } else if (entries.isEmpty()) {
                out.appendLine("No '$wanted' decision is older than $days days.")
            } else {
                out.appendLine("${entries.size} '$wanted' decision(s) will fail the gate at ${days}d:")
                entries.forEach { out.appendLine("  ${it.slug}  ${it.date}  ${it.ageDays}d") }
            }
        }
    }

    // ─── plumbing ────────────────────────────────────────────────────────────

    /**
     * Which build this is — the question every other answer depends on.
     *
     * Without it, `adr stale` is a claim about the ADR corpus made by a binary
     * of unknown origin: correct rules, possibly from last week. `--check` is the
     * part meant for scripts and hooks, and it exits non-zero when the binary
     * and the checkout disagree.
     *
     * The checkout sha comes from git, not from an argument. A caller who
     * supplied it could pass a sha that agrees with the binary and learn
     * nothing, which is worse than having no check at all.
     */
    private fun version(args: ParsedArgs): Int {
        val checkout =
            ProcessBuilder("git", "rev-parse", "--short=12", "HEAD")
                .directory(java.io.File(repoRoot))
                .redirectErrorStream(true)
                .start()
                .let { process ->
                    val stdout = process.inputStream.bufferedReader().readText()
                    process.waitFor() to stdout.trim()
                }
        val headSha = if (checkout.first == 0) checkout.second else AdrProvenance.UNKNOWN

        if (!args.check) {
            if (args.json) {
                emit(VersionResult(AdrProvenance.gitSha, AdrProvenance.gitDirty, headSha))
            } else {
                out.appendLine("built from: ${AdrProvenance.gitSha} (${AdrProvenance.gitDirty})")
                out.appendLine("checkout:  $headSha")
            }
            return ExitCode.OK
        }

        // An unknown build compared with an unknown checkout is not a mismatch.
        // Both sides failing to answer is the only state where "these agree" is
        // the truthful answer, and refusing here would fail every build made
        // without git — a supported build, per AdrProvenance's contract.
        if (AdrProvenance.isKnown && !AdrProvenance.matches(headSha)) {
            err.appendLine(
                "adr: binary was built from ${AdrProvenance.gitSha}, checkout is at $headSha — " +
                    "rebuild with 'just adr' (or ./gradlew :adr-cli:installDist)",
            )
            return ExitCode.ERROR
        }
        if (args.json) {
            emit(VersionResult(AdrProvenance.gitSha, AdrProvenance.gitDirty, headSha))
        } else {
            out.appendLine("ok: binary matches checkout ($headSha)")
        }
        return ExitCode.OK
    }

    /**
     * Business errors arrive from [AdrStorage] as exceptions — the same contract the
     * MCP tools get. Here they become a message and an exit code, because a CLI that
     * prints a stack trace for "that ADR already exists" is not a CLI.
     */
    private inline fun guarded(block: () -> Unit): Int =
        try {
            block()
            ExitCode.OK
        } catch (e: CliFailure) {
            err.appendLine("adr: ${e.message}")
            ExitCode.ERROR
        } catch (e: IllegalArgumentException) {
            err.appendLine("adr: ${e.message}")
            ExitCode.ERROR
        } catch (e: IllegalStateException) {
            err.appendLine("adr: ${e.message}")
            ExitCode.ERROR
        }

    private inline fun <reified T> emit(value: T) {
        out.appendLine(json.encodeToString(value))
    }

    private companion object {
        const val DEFAULT_STALE_DAYS = 30
        const val DEFAULT_STALE_STATUS = "open"
    }
}

internal class CliFailure(message: String) : RuntimeException(message)

// ─── The `--json` contract ───────────────────────────────────────────────────
//
// These shapes are a public API: an agent parses them, so a renamed field is a
// breaking change. Each is declared once, here, rather than assembled at a call site.
// `AdrSummary` is shared with the MCP tools on purpose — one row shape, one contract.

@Serializable
data class ListResult(val adrs: List<AdrSummary>)

/** `singularity-adr version --json`. Both shas are 12 chars or `unknown`. */
@Serializable
data class VersionResult(val builtFrom: String, val gitDirty: String, val checkout: String)

@Serializable
data class WriteResult(val slug: String, val path: String, val title: String)

@Serializable
data class UpdateResult(
    val slug: String,
    val status: String,
    val supersededBy: String?,
    val reviewBy: String?,
    val path: String,
)

@Serializable
data class ReadResult(
    val slug: String,
    val title: String,
    val date: String,
    val tags: List<String>,
    val body: String,
    val path: String,
    val status: String,
)

@Serializable
data class StaleResult(val days: Int, val status: String, val entries: List<StaleEntry>)

@Serializable
data class StaleEntry(val slug: String, val date: String, val ageDays: Int)

