package com.singularity.todo.mcp

import com.singularity.todo.core.work.installBackgroundSchedulerShutdownHook
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin

/**
 * The standalone tool server's entry point.
 *
 * The server itself lives in the shared JVM runtime — `runToolServer` in
 * `com.singularity.todo.mcp.ToolServerMain` — because the desktop application runs the
 * same server for an external agent, and two servers would be two toolsets that drift.
 *
 * This module is what remains of the server as a *product*: a self-contained jar that
 * an editor can spawn and speak MCP to.
 *
 * ```
 * ./gradlew :mcp-server:run --args="--profile=ai-agent"
 * ```
 *
 * The argument contract is in `specs/014-acp-client-agent-activity/contracts/tool-server-cli.md`:
 * `--profile-id` works against a profile given on the command line and never opens the
 * stored active-profile state; `--profile` keeps its legacy label meaning and is
 * deprecated.
 */
fun main(args: Array<String>): Unit =
    runToolServer(
        args,
        KoinStartup,
        inspectorHostCompiledIn = InspectorHostBuildConfig.INSPECTOR_HOST_ENABLED,
    )

/**
 * The composition root of the standalone server.
 *
 * It lives in the launcher rather than in the shared library: the server runs in two
 * processes, and each one starts its own container. The binding set is shared through
 * [toolServerModules], so the two launchers cannot drift into two different graphs.
 */
private val KoinStartup =
    ToolServerKoinStartup { fixedProfileId ->
        startKoin {
            modules(toolServerModules(fixedProfileId))
        }
        // The background scheduler holds the durable backend's ownership lease on the
        // application's database, and the lease is released when the scheduler is closed.
        // The hook runs on the way out of the process, whatever ended it.
        installBackgroundSchedulerShutdownHook(GlobalContext.get().get())
    }
