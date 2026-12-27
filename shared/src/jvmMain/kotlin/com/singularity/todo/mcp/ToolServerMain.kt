package com.singularity.todo.mcp

import co.touchlab.kermit.Logger
import com.singularity.todo.core.log.RedactingLogWriter
import com.singularity.todo.core.log.StderrLogWriter
import com.singularity.todo.core.mcp.McpServerCommandProvider
import com.singularity.todo.core.work.BackgroundWorkScheduler
import com.singularity.todo.core.work.installBackgroundSchedulerShutdownHook
import io.ktor.utils.io.asSink
import io.ktor.utils.io.asSource
import io.ktor.utils.io.jvm.javaio.toByteReadChannel
import io.ktor.utils.io.streams.asByteWriteChannel
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.StdioServerTransport
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.io.buffered
import org.koin.core.context.GlobalContext
import java.io.OutputStreamWriter
import kotlin.system.exitProcess

// The process entry point: the JVM has to stay alive until the client closes standard
// input, and a scope that is launched and forgotten would be torn down with the
// `main` frame. `runBlocking` is the one place a blocking bridge belongs.

/**
 * The MCP tool server, as a function rather than an entry point.
 *
 * ## Why the server is a function and not a `main`
 *
 * The server has to run in two places, and they must be the *same* server:
 *
 * - as the standalone `:mcp-server` application, for editors that speak MCP to it;
 * - as the desktop application's own `--mcp-server` mode, which is what an external
 *   agent is handed as its tool access.
 *
 * Two copies of the server would be two toolsets that drift, and the drift would only
 * show up as "the agent cannot see the tool the documentation promises". So the server
 * lives here, in the shared JVM runtime, and the module that ships it standalone is a
 * launcher over this function.
 *
 * ## The lifecycle
 *
 * (io.modelcontextprotocol:kotlin-sdk 0.15.0):
 *   - [Server.createSession] is a suspend function that only wires the session and returns;
 *     it does NOT block the JVM.
 *   - The MCP protocol loop runs on three internal coroutines (reader / processor / writer)
 *     rooted in an internally-created SupervisorScope.
 *   - Without an outer `runBlocking { done.join() }` primitive, the call returns and the JVM
 *     tears down the session coroutines before a single JSON-RPC frame is read.
 *
 *   External Agent ──MCP/stdio──► the tool server's JVM process
 *                                       │
 *                                       ├─ the launcher starts Koin { platformModule() + domainModule() }
 *                                       ├─ ToolRegistrar(server, tools).registerAll()
 *                                       ├─ Server.createSession(transport)
 *                                       └─ runBlocking { done.join() } — holds JVM up
 *                                          until the client closes stdin (EOF).
 *
 * All diagnostic logging uses kermit and goes to standard error; stdout is reserved
 * for JSON-RPC frames.
 *
 * ## What this function is, and what it is not
 *
 * Five things, and nothing else: it points the log at standard error, it takes the
 * protocol channel, it reads the arguments, it starts the server, and it serves. The
 * start-up itself lives in [startToolServer] and comes back as a [ToolServerStartup] — a
 * server that is ready, or a refusal that carries the code the client is told and the
 * code the process leaves with.
 *
 * The refusals used to be `exitProcess` calls in the middle of the start-up, so that
 * "what does the server do when it cannot start?" could only be answered by reading
 * the whole sequence.
 */
@Suppress("NoRunBlocking") // the process entry point: the JVM stays up until the client leaves
fun runToolServer(
    args: Array<String>,
    koinStartup: ToolServerKoinStartup,
    inspectorHostCompiledIn: Boolean,
) {
    if (isScreenInspectorCli(args)) {
        val code = runScreenInspectorCliHost(args, koinStartup, inspectorHostCompiledIn)
        if (code != 0) exitProcess(code)
        return
    }
    runBlocking {
        // Standard output is the protocol channel and nothing else: from here on, every
        // print in this process — this application's log, a library's start-up banner —
        // goes to standard error. See [ProtocolStdout] for why a client that parses
        // standard output strictly would otherwise lose the tool access entirely.
        // The logger is pointed at standard error before anything can be logged, so the
        // server's own log lines never depend on the redirect that follows. See
        // [StderrLogWriter] for why the two are kept apart.
        installStderrLogging()
        val protocolOut = ProtocolStdout.reserve()

        val selection =
            try {
                parseProfileSelection(args)
            } catch (e: IllegalArgumentException) {
                writeJsonRpcError(protocolOut, -32002, e.message ?: "Invalid profile arguments.")
                exitProcess(EXIT_USAGE)
            }

        val inspectorHostEnabled = inspectorHostOptIn(args, inspectorHostCompiledIn)
        when (val startup = startToolServer(selection, koinStartup, inspectorHostEnabled)) {
            is ToolServerStartup.Refused -> {
                // The refusal is a value, not an exit buried in the middle of a sequence:
                // the client is told why on the protocol channel, and the process leaves
                // with the code the refusal names.
                writeJsonRpcError(protocolOut, startup.code, startup.message)
                exitProcess(startup.exitCode)
            }

            is ToolServerStartup.Ready -> {
                // The server runs over the same database as the desktop application, and
                // the background scheduler holds the durable backend's ownership lease on
                // it. The lease is released by closing the scheduler, and the close is
                // part of the shutdown of the process — so it is installed here, in the
                // shared runtime, where both launchers reach it: the desktop's own
                // server mode and the standalone server jar.
                //
                // The launcher owns the graph, so the scheduler is resolved from the
                // global context; a graph without one simply has no lease to release.
                val scheduler =
                    runCatching { GlobalContext.get() }
                        .getOrNull()
                        ?.getOrNull<BackgroundWorkScheduler>()
                if (scheduler != null) {
                    installBackgroundSchedulerShutdownHook(scheduler)
                }
                serve(startup.server, startup.sessionContext, protocolOut)
            }
        }
    }
}

private fun isScreenInspectorCli(args: Array<String>): Boolean =
    args.firstOrNull() == "agent" || args.firstOrNull() == "screen-inspector" ||
        args.any { it == "--agent" || it == "--screen-inspector" }

private fun stripScreenInspectorCliArgs(args: Array<String>): List<String> =
    args.toList().filterNot { it == "--agent" || it == "--screen-inspector" }.let { list ->
        if (list.firstOrNull() == "agent" || list.firstOrNull() == "screen-inspector") list.drop(1) else list
    }

/**
 * Serves the client until it closes standard input.
 *
 * ## Why the process stays up
 *
 * The session is created and the call returns; the protocol loop runs on the SDK's own
 * coroutines. Without something that waits for the session to close, the JVM would
 * tear those coroutines down before a single JSON-RPC frame is read. So the wait
 * belongs here, and only here.
 */
private suspend fun serve(
    server: Server,
    sessionContext: SessionContextHolder,
    protocolOut: ProtocolStdout,
) {
    val transport =
        StdioServerTransport(
            input =
                System.`in`
                    .toByteReadChannel()
                    .asSource()
                    .buffered(),
            output = protocolOut.asByteWriteChannel().asSink().buffered(),
        )

    val session = server.createSession(transport)
    // The session is known immediately; the client's name is not — it arrives with the
    // `initialize` request, which the client sends after this point. The holder reads it
    // when a call is made, which is the only moment it is worth having.
    sessionContext.session = session
    val done = Job()
    session.onClose { done.complete() }
    done.join()
}

// ─── JSON-RPC error response for startup failures ─────────────────────────────

/**
 * Runs the agent CLI with standard output reserved for its JSON result.
 *
 * The CLI's standard output is what an agent parses, and two things used to reach it ahead
 * of the result: the application's own log (Kermit's platform writer prints to standard
 * output until something points it elsewhere) and a third-party banner. Both landed on
 * `agent open` in front of the JSON, so a `… | jq` pipe failed on every command that
 * started Koin. This is the same guard the MCP server's protocol channel has, applied to
 * the CLI's result channel.
 *
 * Extracted from [runToolServer] so a test can assert the routing without forking a JVM:
 * [installStderrLogging] points the log at standard error, [ProtocolStdout.reserve] takes
 * standard output and moves stray prints there, and the reserved stream is handed to the
 * CLI as its result sink.
 *
 * @return the CLI's exit code.
 */
fun runScreenInspectorCliHost(
    args: Array<String>,
    koinStartup: ToolServerKoinStartup,
    inspectorHostCompiledIn: Boolean,
): Int {
    installStderrLogging()
    val resultOut = ProtocolStdout.reserve()
    val cliArgs = stripScreenInspectorCliArgs(args)
    return com.singularity.todo.mcp.introspection.ScreenInspectorCli
        .run(cliArgs, koinStartup, inspectorHostCompiledIn, resultOut.asPrintStream())
}

/**
 * Points the logger at standard error.
 *
 * The protocol owns standard output, so the log cannot go there. Saying so here —
 * rather than letting a global redirect carry the log there as a side effect — is
 * what makes "the protocol owns standard output" a contract the code keeps rather
 * than an arrangement it happens to have.
 */
private fun installStderrLogging() {
    Logger.setLogWriters(RedactingLogWriter(StderrLogWriter()))
}

/**
 * Writes a JSON-RPC 2.0 error response to stdout for early startup failures
 * (before the MCP protocol loop begins). This lets the connecting agent
 * receive a structured error instead of silence.
 *
 * The body is built by the serialiser, so a message containing a quote or a newline is
 * still a valid protocol message. The message itself is **neutral**: the internal
 * detail of the failure goes to the log, because the caller is not the party that can
 * act on it and a file path is not a thing an agent needs to be told.
 */
private fun writeJsonRpcError(
    protocolOut: ProtocolStdout,
    code: Int,
    message: String,
) {
    val stream = protocolOut.asPrintStream()
    OutputStreamWriter(stream, Charsets.UTF_8).use { it.write(jsonRpcError(code, message) + "\n") }
}

/**
 * The explicit opt-in that lets the local screen-inspection host run in this process.
 *
 * Two things have to be true, and neither defaults on: the build compiled the host capability in
 * ([inspectorHostCompiledIn]), and this process asked for it with the flag. A release build is
 * compiled with the capability out, so no argument can turn it on there; a process in a
 * development build that did not pass the flag starts no host either.
 *
 * The caller owns the build decision — the Gradle property is a build input, not a JVM property a
 * user can flip at launch — and hands the resolved value to the start-up.
 */
internal fun inspectorHostOptIn(
    args: Array<String>,
    inspectorHostCompiledIn: Boolean,
): Boolean = inspectorHostCompiledIn && args.any { it == McpServerCommandProvider.INSPECTOR_HOST_FLAG }
