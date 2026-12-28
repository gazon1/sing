package com.singularity.todo.core.adk

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.singularity.todo.core.ai.AppTool
import com.singularity.todo.core.di.coreLoggingModule
import com.singularity.todo.core.di.domainModule
import com.singularity.todo.core.di.platformModule
import com.singularity.todo.core.security.SecureStoragePort
import com.singularity.todo.feature.ai.McpToolCatalog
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
import kotlin.test.assertNotNull

// No `fast`/`slow` tag: this is a JUnit4 class under the Vintage engine, and
// Jupiter's `@Tag` does not reach it — a tag here would read as "this can be
// selected" and select nothing. `testAndroidHostTest` is exempt from the tag
// filter for exactly that reason (shared/build.gradle.kts:519-543).

/**
 * The toolbox the in-app ADK agent is given on Android.
 *
 * ## What this lane owns
 *
 * The Android DI list of the tools is a separate file from the JVM one, so the Android
 * wiring is checked on its own: a tool wired on one platform and forgotten on the other is
 * invisible to any check that reads only one of them.
 *
 * The catalogue is the app's own and lives in `commonMain`, so it is the same list on both
 * platforms. The JVM half of the comparison is `AdkToolSurfaceParityTest` in `jvmTest`:
 * each platform's wiring is compared with the same catalogue, and the two surfaces are
 * therefore equal to each other.
 *
 * ## The one binding that is replaced
 *
 * [SecureStoragePort] is bound to `EncryptedSharedPreferences`, which needs the
 * `AndroidKeyStore` provider — a provider that does not exist off a device. The tool list
 * is a single Koin definition, so *one* tool that needs secure storage makes the whole
 * list unresolvable, and the test would report "the toolbox cannot be created" instead of
 * what it is for. So the storage is replaced by a fake and nothing else is: the list of
 * tools is still the production list, built by the production module.
 *
 * ## What this lane does not own
 *
 * The behaviour of the tools. What a tool does is proved in the JVM lane, where the tools
 * are driven; what the catalogue says about them is proved by the catalogue's own tests.
 */
@RunWith(RobolectricTestRunner::class)
class AdkToolSetWiringTest {
    @Test
    fun `the Android wiring assembles the surface the catalogue declares`() =
        runTest {
            withWiredTools { tools ->
                val wired = tools.map { it.name }.sorted()
                val declared = McpToolCatalog.catalog.map { it.name }.sorted()

                assertEquals(
                    declared,
                    wired,
                    "the tools wired into the agent on Android and the tools the catalogue " +
                        "declares disagree",
                )
                assertEquals(
                    wired.size,
                    wired.distinct().size,
                    "two wired tools answer to the same name; the second one wins silently",
                )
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
