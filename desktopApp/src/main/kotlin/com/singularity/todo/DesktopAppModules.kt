package com.singularity.todo

import com.singularity.todo.core.di.coreLoggingModule
import com.singularity.todo.core.di.domainModule
import com.singularity.todo.core.di.jvmPlatformModule
import com.singularity.todo.core.di.resolveApplicationRoot
import com.singularity.todo.feature.ai.acp.di.acpModule
import com.singularity.todo.feature.gate.gateModule
import org.koin.core.module.Module
import java.io.File

/** Where the desktop application looks for its releases. */
const val RELEASES_URL = "https://github.com/gazon1/sing/releases"

/**
 * The desktop application's Koin modules — its composition root.
 *
 * ## Why the composition is a function
 *
 * The module list is a fact about the application: which bindings exist, and in
 * which order they are loaded. A list that is written twice — once in the
 * launcher and once in a test — is two answers to the same question, and the
 * two drift: the test then proves something about a graph the application does
 * not build. The failure mode is not a red test, it is a green one that says
 * nothing about the application.
 *
 * So the launcher and the tests call the same function. The graph a test builds
 * is the graph the application builds, with one exception: the root the
 * platform module is given. Production passes the user's home; a test passes a
 * temporary directory, so the same bindings — the database, the DataStore
 * files, the backups, the attachments — resolve without touching anything on
 * the developer's machine.
 *
 * The order is the application's own and it matters: the modules are added to
 * the root scope as a list, never `includes()`d, because an included module
 * creates a child scope whose bindings the sibling modules cannot see.
 *
 * @param applicationRoot the directory the platform module roots its files at.
 *   The user's home in production; a temporary directory in a test.
 * @param releasesUrl where the release gate looks for updates.
 * @param inspectorHostEnabled whether the ACP bridge may host the screen inspector.
 */
fun desktopAppModules(
    applicationRoot: File = resolveApplicationRoot(),
    releasesUrl: String = RELEASES_URL,
    inspectorHostEnabled: Boolean = DesktopInspectorHostBuildConfig.INSPECTOR_HOST_ENABLED,
): List<Module> =
    listOf(jvmPlatformModule(applicationRoot), coreLoggingModule()) +
        domainModule() +
        listOf(
            gateModule(releasesUrl),
            acpModule(inspectorHostOptIn = inspectorHostEnabled),
        )
