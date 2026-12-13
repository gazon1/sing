package com.singularity.todo

import com.singularity.todo.core.di.coreLoggingModule
import com.singularity.todo.core.di.domainModule
import com.singularity.todo.core.di.jvmPlatformModule
import com.singularity.todo.core.draft.DraftStore
import com.singularity.todo.core.draft.UserScopedDraftStore
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import org.koin.core.annotation.KoinInternalApi
import org.koin.core.definition.BeanDefinition
import org.koin.core.module.Module
import org.koin.dsl.koinApplication
import java.io.File
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * Which [DraftStore] the application's graph hands out.
 *
 * ## Why the graph itself is the evidence
 *
 * Two bindings of the same port used to exist — the bare `DataStoreDraftStore` and the
 * user-scoped wrapper — and Koin resolved the duplicate by overriding the first with
 * the second, silently. The wrapper was therefore never built, a draft written by one
 * user was restored by the next one, and nothing said so: both bindings compiled, both
 * were "the draft store", and the order of the module list decided which one won.
 * The two were merged on 2026-11-05 (`#2548`); what was missing was the proof that
 * the merge holds, and that is what this test is.
 *
 * Reading the bindings does not settle it — the order does, and the order is a property
 * of the graph, not of a file. So the graph is built here, the same way the application
 * builds it, and the answer is read off it: the declarations the modules retain are
 * counted, and the port is resolved from the built graph.
 *
 * ## The composition is the production one
 *
 * The modules are the desktop application's own, in the application's own order — the
 * platform module, the logging module, the domain modules (`main.kt` composes them
 * that way, and the order is what decides a duplicate). The platform module is the
 * production one, not a test double: it is built against a temporary application root
 * so that nothing touches the developer's home.
 *
 * The application adds two modules on top of these — the release gate and the ACP
 * bridge — and neither binds the draft port, so the port's resolution is the same with
 * or without them.
 *
 * ## The one thing the graph cannot see
 *
 * A second declaration of the port *inside* one module: a module holds one mapping per
 * type, so two declarations of the port in the same module collapse into one before
 * anything is loaded. The sources are what say there is one —
 * `DraftStoreDeclarationTest` in `:shared` counts the declarations in the source tree.
 */
@Tag("fast")
class DraftStoreGraphTest {
    @Test
    fun `the graph holds exactly one draft binding`(
        @TempDir tempRoot: Path,
    ) {
        val declarations = draftStoreDeclarations(tempRoot.toFile())

        assertEquals(
            1,
            declarations.size,
            "the graph must hold one binding for the draft port — two of them make " +
                "the resolution an accident of the module order",
        )
        assertNull(
            declarations.single().qualifier,
            "the draft port must be bound unqualified — a qualified binding would not " +
                "be the one the callers resolve",
        )
    }

    @Test
    fun `the draft port resolves to the user-scoped store`(
        @TempDir tempRoot: Path,
    ) {
        withGraph(tempRoot.toFile()) { koin ->
            assertIs<UserScopedDraftStore>(
                koin.get<DraftStore>(),
                "the resolved store must be the user-scoped wrapper — the bare store " +
                    "shares its DataStore with the app's settings and scopes no draft " +
                    "to the user who wrote it",
            )
        }
    }

    /**
     * The application graph, built the way the application builds it.
     *
     * The module set is computed at runtime, so the compile-time graph check cannot see
     * it — the same accepted tradeoff `DomainGraphResolutionTest` takes. The runtime
     * validation is what replaces it here.
     */
    private fun withGraph(
        applicationRoot: File,
        assertion: (org.koin.core.Koin) -> Unit,
    ) {
        val app =
            koinApplication {
                @Suppress("KoinCompilationForInternal")
                modules(appModules(applicationRoot))
            }
        try {
            assertion(app.koin)
        } finally {
            app.close()
        }
    }
}

/**
 * The application modules, in the order the application registers them.
 *
 * The same list in the same order as the composition root builds it — the graph
 * is the thing under test, and a graph built from another list would answer a
 * different question.
 */
private fun appModules(applicationRoot: File): List<Module> =
    listOf(jvmPlatformModule(applicationRoot), coreLoggingModule()) + domainModule()

/**
 * The declarations of the draft port, counted where they are made.
 *
 * The registry of a loaded graph holds only the *surviving* definition: Koin
 * replaces a duplicate silently, so a second unqualified binding of the port
 * would leave the registry with one entry and the count would not see it. The
 * modules know their own declarations before anything is loaded, so that is
 * where the count is taken. A declaration made under another type and bound to
 * the port with `bind<DraftStore>()` counts as well - it is a declaration of
 * the port, whatever the definition was built as.
 *
 * A duplicate inside one module is beyond this count — a module holds one mapping
 * per type — and `DraftStoreDeclarationTest` in `:shared` is what counts the
 * declarations in the sources.
 */
@OptIn(KoinInternalApi::class)
private fun draftStoreDeclarations(applicationRoot: File): List<BeanDefinition<*>> =
    appModules(applicationRoot)
        .flatMap { module -> module.mappings.values.map { it.beanDefinition } }
        .filter { definition ->
            definition.primaryType == DraftStore::class ||
                DraftStore::class in definition.secondaryTypes
        }
