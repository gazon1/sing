package com.singularity.todo.core.ui.rich

import org.junit.jupiter.api.Tag
import java.net.URL
import java.net.URLClassLoader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The toolbar's action lists, read the way a cold process reads them.
 *
 * ## The defect this pins
 *
 * `EditorAction` is a sealed interface with a companion object, and the companion
 * held the toolbar's two lists as *stored* properties. That is a static field of the
 * companion, and the companion is created while the interface is being
 * initialised — which happens while one of the data objects is being initialised
 * too, when that object happens to be the first one the process touches.
 *
 * The stored field then read INSTANCE before it was assigned, and the list held a
 * null where an action belonged: the toolbar offered a null action and crashed on
 * it. The order of the first touch decided whether the toolbar worked, which is
 * exactly the kind of property nobody should have to know, and which the test
 * suite saw as an intermittent failure of `EditorToolbarButtonsTest`.
 *
 * The fix is that the lists are computed (ADR
 * `2026-12-12-the-editor-actions-are-computed-not-stored.md`), so the companion holds
 * no static back edge to the objects it names.
 *
 * ## Why a fresh class loader
 *
 * The cycle is a property of *class initialisation*, and class initialisation
 * happens once per class loader. In the test JVM the classes are already
 * initialised, so the order cannot be replayed in place — the loader that loaded
 * them is asked for a class that is already there, and the initialisation order of
 * the original load stands.
 *
 * So the test loads the classes again, in a loader of its own, and touches the
 * action object *first*. The loader's parent is the platform loader, not the
 * application loader: the application loader already holds an initialised
 * `EditorAction`, and delegating to it would replay nothing. The few classes the
 * editor needs from the application classpath — the Kotlin runtime, and the
 * `Stable` annotation — are handed to the loader as URLs instead.
 *
 * ## What the test reads
 *
 * The lists are the companion's own list-valued members. The test finds them by
 * what they are rather than by the names the Kotlin compiler gave their getters,
 * so a rename in the ABI does not break a test about initialisation order. What
 * the test asserts is the contract: no list holds a null, and the lists hold the
 * same actions the application itself offers.
 */
@Tag("fast")
class EditorActionsInitializationTest {
    @Test
    fun `the action lists are complete when an action object is touched first`() {
        freshLoader().use { loader ->
            // The order that used to break it: an action object is the first thing
            // the process initialises, so the interface and its companion
            // initialise inside that object's own initialisation.
            val actionClass = Class.forName(ACTION_CLASS_NAME, true, loader)

            assertTrue(
                actionClass.classLoader === loader,
                "the action class was delegated to another loader",
            )

            val lists = readActionLists(loader)

            assertTrue(lists.isNotEmpty(), "the companion holds no action list at all")
            lists.forEach { list ->
                assertTrue(list.none { it == null }, "an action list holds a null: $list")
            }

            val cold = lists.flatMap { list -> list }
            val warm = EditorAction.primary + EditorAction.overflow

            assertEquals(
                warm.map { it.javaClass.simpleName }.toSet(),
                cold.mapNotNull { it?.javaClass?.simpleName }.toSet(),
                "the fresh loader produced other actions than the process does",
            )
            assertEquals(warm.size, cold.size, "an action is listed twice, or not at all")
            assertTrue(
                cold.all { it?.javaClass?.classLoader === loader },
                "an action came from another loader",
            )
        }
    }

    /** The lists the freshly loaded companion holds. */
    private fun readActionLists(loader: ClassLoader): List<List<Any?>> {
        val editorAction = loader.loadClass(EDITOR_ACTION_CLASS_NAME)
        val companionField = editorAction.getDeclaredField("Companion")
        companionField.isAccessible = true
        val companion = companionField.get(null)
        val companionClass = editorAction.declaredClasses.first { it.simpleName == "Companion" }

        return companionClass.declaredMethods
            .filter { method -> method.parameterCount == 0 && List::class.java.isAssignableFrom(method.returnType) }
            .map { method ->
                method.isAccessible = true
                @Suppress("UNCHECKED_CAST")
                method.invoke(companion) as List<Any?>
            }
    }

    /**
     * A class loader that sees the editor's classes and the Kotlin runtime, and
     * nothing else from this JVM. The loader is closed when the test is done with
     * it.
     */
    private fun freshLoader(): URLClassLoader {
        val urls = classPathUrls()

        check(urls.isNotEmpty()) { "no class path was found for the fresh loader" }
        return URLClassLoader(urls.toTypedArray(), ClassLoader.getPlatformClassLoader())
    }

    /**
     * The class path the fresh loader is given: the editor's own classes, the
     * Kotlin runtime, and the `@Stable` annotation.
     */
    private fun classPathUrls(): List<URL> =
        listOfNotNull(
            codeSourceOf(EditorAction::class.java),
            codeSourceOf(kotlin.jvm.internal.Intrinsics::class.java),
            codeSourceOf(loadOrNull("androidx.compose.runtime.Stable")),
        )

    private fun loadOrNull(name: String): Class<*>? =
        runCatching { Class.forName(name, false, EditorAction::class.java.classLoader) }.getOrNull()

    private fun codeSourceOf(type: Class<*>?): URL? = type?.protectionDomain?.codeSource?.location

    private companion object {
        const val EDITOR_ACTION_CLASS_NAME = "com.singularity.todo.core.ui.rich.EditorAction"
        const val ACTION_CLASS_NAME = EDITOR_ACTION_CLASS_NAME + "\$H1"
    }
}
