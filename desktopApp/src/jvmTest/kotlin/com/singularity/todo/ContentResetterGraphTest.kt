package com.singularity.todo

import com.singularity.todo.core.di.coreLoggingModule
import com.singularity.todo.core.di.domainModule
import com.singularity.todo.core.di.jvmPlatformModule
import com.singularity.todo.core.wipe.ContentResetter
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import org.koin.core.module.Module
import org.koin.dsl.koinApplication
import java.io.File
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertNotNull

/**
 * The profile content reset is reachable from the production graph.
 *
 * ## Why the graph and not the module
 *
 * The reset moved to the application layer, and its binding moved with it: a
 * binding that is added to a child scope is a binding the sibling modules cannot
 * see, and the reset is reached from the debug deep link and from the E2E suite.
 * A module that is registered but unreachable is a reset that never runs, and
 * nothing else in the suite would say so — the unit tests of the coordinator
 * build it by hand.
 *
 * So the graph is built here, the way the desktop application builds it, and the
 * port is resolved from it. The modules are the application's own, in the
 * application's own order; the platform module is the production one, rooted at a
 * temporary directory so that nothing touches the developer's home.
 *
 * The Android half of the same claim is made in
 * `AndroidGraphResolutionTest`, which builds the graph the way
 * `application`.onCreate does.
 */
@Tag("fast")
class ContentResetterGraphTest {
    @Test
    fun `the content resetter resolves from the desktop production graph`(
        @TempDir tempRoot: Path,
    ) {
        val app =
            koinApplication {
                @Suppress("KoinCompilationForInternal")
                modules(appModules(tempRoot.toFile()))
            }
        try {
            assertNotNull(
                app.koin.get<ContentResetter>(),
                "the content resetter must resolve from the production graph — the debug " +
                    "deep link and the E2E suite reach it by type, and a binding that " +
                    "sits in a scope the graph cannot see is a reset that never runs",
            )
        } finally {
            app.close()
        }
    }
}

/**
 * The application modules, in the order the application registers them.
 *
 * The same list in the same order as the composition root builds it — the graph is
 * the thing under test, and a graph built from another list would answer a
 * different question.
 */
private fun appModules(applicationRoot: File): List<Module> =
    listOf(jvmPlatformModule(applicationRoot), coreLoggingModule()) + domainModule()
