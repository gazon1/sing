package com.singularity.todo.core.adk

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.singularity.todo.core.ai.AppTool
import com.singularity.todo.core.di.coreLoggingModule
import com.singularity.todo.core.di.domainModule
import com.singularity.todo.core.di.platformModule
import com.singularity.todo.core.security.SecureStoragePort
import com.singularity.todo.feature.ai.McpToolCatalog
import com.singularity.todo.feature.ai.WriteBehavior
import com.singularity.todo.feature.gate.gateModule
import com.singularity.todo.test.fakes.FakeSecureStorage
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

// No `fast`/`slow` tag: this is a JUnit4 class under the Vintage engine, and
// Jupiter's `@Tag` does not reach it — a tag here would read as "this can be
// selected" and select nothing. `testAndroidHostTest` is exempt from the tag
// filter for exactly that reason (shared/build.gradle.kts:519-543).

/**
 * The Android toolbox the in-app ADK agent is given is the toolbox the catalogue declares.
 *
 * ## The JVM half of this check
 *
 * `AdkToolSurfaceParityTest` in `jvmTest`, and the two halves are separate for a reason:
 * the catalogue and the Koin list are two files, one per platform, and a tool wired on one
 * and forgotten on the other is invisible to any check that reads only one of them.
 *
 * ## The one binding that is replaced
 *
 * [SecureStoragePort] is bound to `EncryptedSharedPreferences`, which needs the
 * `AndroidKeyStore` provider — a provider that does not exist off a device. The tool list
 * is a single Koin definition, so *one* tool that needs secure storage makes the whole
 * list unresolvable, and the test would report "the toolbox cannot be created" instead of
 * what it is for. So the storage is replaced by a fake and nothing else is: the list of
 * tools is still the production list, built by the production module.
 */
@RunWith(RobolectricTestRunner::class)
class AdkToolSetWiringTest {
    @Test
    fun `the tools the agent is given are the tools the catalogue declares`() =
        runTest {
            withWiredTools { tools ->
                val wired = tools.map { it.name }.sorted()
                val declared = McpToolCatalog.catalog.map { it.name }.sorted()

                assertEquals(
                    declared,
                    wired,
                    "the tools wired into the agent and the tools the catalogue declares disagree",
                )
                assertEquals(
                    wired.size,
                    wired.distinct().size,
                    "two wired tools answer to the same name; the second one wins silently",
                )
            }
        }

    @Test
    fun `the agent's toolset is the wired toolbox`() =
        runTest {
            withWiredTools { tools ->
                val toolSet = AdkToolSet(tools) { emptyMap() }

                val offered = toolSet.getTools(null).map { it.name }.sorted()

                assertEquals(
                    tools.map { it.name }.sorted(),
                    offered,
                    "the ADK toolset offers a different toolbox than the app wires on Android",
                )
            }
        }

    /**
     * The app wires the implementation the catalogue declares.
     *
     * A name is a label: it says nothing about what a tool does. A wiring that answered a
     * name with another class would keep every name-based check green, so the wiring is
     * compared with the catalogue by class -- the class is the reference, and the catalogue
     * holds it.
     */
    @Test
    fun `every wired tool is the implementation the catalogue declares`() =
        runTest {
            withWiredTools { tools ->
                for (tool in tools) {
                    val entry =
                        assertNotNull(
                            McpToolCatalog.byName(tool.name),
                            "${tool.name} is wired but the catalogue does not declare it",
                        )
                    assertEquals(
                        entry.toolClass,
                        tool::class,
                        "the app wires a different implementation of ${tool.name} than the " +
                            "catalogue declares. The catalogue names the class on purpose: a " +
                            "name in a string would be a second copy of a fact that could drift.",
                    )
                }
            }
        }

    @Test
    fun `a tool whose switch is off is not in the agent's toolbox`() =
        runTest {
            withWiredTools { tools ->
                val name = tools.first().name
                val toolSet = AdkToolSet(tools) { mapOf(name to false) }

                val offered = toolSet.getTools(null).map { it.name }

                assertFalse(offered.contains(name), "$name is switched off and is still in the toolbox")
                assertEquals(tools.size - 1, offered.size, "switching one tool off changed the toolbox by more")
            }
        }

    @Test
    fun `every tool that writes is classified, and every exception says why`() =
        runTest {
            withWiredTools { tools ->
                val declared = McpToolCatalog.catalog.associateBy { it.name }

                for (tool in tools) {
                    val entry = declared[tool.name]
                    assertNotNull(entry, "${tool.name} is wired but not declared")
                    if (entry.writeBehavior == WriteBehavior.DIRECT_WRITE_EXCEPTION) {
                        assertTrue(
                            !entry.exceptionReason.isNullOrBlank(),
                            "${tool.name} writes directly and says nothing about why",
                        )
                    } else {
                        assertTrue(
                            entry.exceptionReason == null,
                            "${tool.name} is ${entry.writeBehavior} and still carries an exception reason",
                        )
                    }
                }
            }
        }

    /** The wired list, resolved from the app's own graph. */
    private suspend fun withWiredTools(block: suspend (List<AppTool>) -> Unit) {
        val app =
            koinApplication {
                androidContext(ApplicationProvider.getApplicationContext<Context>())
                allowOverride(true)
                @Suppress("KoinCompilationForInternal")
                modules(
                    listOf(platformModule(), coreLoggingModule()) +
                        domainModule() +
                        listOf(
                            gateModule("https://github.com/singularity-todo/singularity/releases"),
                            module { single<SecureStoragePort> { FakeSecureStorage() } },
                        ),
                )
            }
        try {
            block(app.koin.get())
        } finally {
            app.close()
        }
    }
}
