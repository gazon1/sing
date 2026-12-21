package com.singularity.todo

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.wipe.ContentResetter
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import org.koin.dsl.koinApplication
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertNotNull

/**
 * The profile content reset is reachable from the production graph.
 *
 * ## Why the graph and not the module
 *
 * The reset moved to the application layer, and its binding moved with it: a
 * binding that is added to a child scope is a binding the sibling modules
 * cannot see, and the reset is reached from the debug deep link and from the
 * E2E suite. A module that is registered but unreachable is a reset that never
 * runs, and nothing else in the suite would say so — the unit tests of the
 * coordinator build it by hand.
 *
 * ## The graph is the application's own
 *
 * The modules come from desktopAppModules — the function the launcher calls —
 * so the graph built here is the graph the application builds. A test that
 * assembled its own list of modules would answer a different question, and it
 * would keep answering it after the application changed.
 *
 * The platform module is the production one, rooted at a temporary directory
 * so that nothing touches the developer's home.
 *
 * The Android half of the same claim is made in AndroidGraphResolutionTest,
 * which builds the graph the way application.onCreate does.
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
                modules(desktopAppModules(tempRoot.toFile()))
            }
        try {
            assertNotNull(
                app.koin.get<ContentResetter>(),
                "the content resetter must resolve from the production graph — the " +
                    "debug deep link and the E2E suite reach it by type, and a " +
                    "binding that sits in a scope the graph cannot see is a reset " +
                    "that never runs",
            )
        } finally {
            // The production graph opens a real SQLite file under the temporary
            // directory. The connection outlives the graph unless it is closed,
            // and a live connection writes into the directory after JUnit has
            // tried to delete it — the deletion then fails, and the test fails
            // with a message about a directory it never asked about.
            app.koin.getOrNull<AppDatabase>()?.close()
            app.close()
        }
    }
}
