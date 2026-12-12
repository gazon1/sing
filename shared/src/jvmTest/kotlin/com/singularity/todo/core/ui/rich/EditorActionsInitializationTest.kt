package com.singularity.todo.core.ui.rich

import org.junit.jupiter.api.Tag
import java.net.URL
import java.net.URLClassLoader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The toolbar's action lists, read the way the process reads them.
 *
 * ## The defect this pins
 *
 * `EditorAction` is a sealed interface with a companion object, and the companion
 * held the toolbar's two lists as *stored* properties. That is a static field of
 * the companion, and the companion is created while the interface is being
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
 */
@Tag("fast")
class EditorActionsInitializationTest {
    @Test
    fun `the action lists are complete when an action object is touched first`() {
        val loader = freshLoader()

        // The order that used to break it: an action object is the first thing the
        // process initialises, so the interface and its companion initialise inside
        // that object's own initialisation.
        val h1 = Class.forName(ACTION_CLASS_NAME, true, loader)
        assertNotNull(h1, "the action object did not load")

        val primary = readList(loader, "getPrimary")
        val overflow = readList(loader, "getOverflow")

        assertEquals(3, primary.size, "the bar lost actions: $primary")
        assertEquals(13, overflow.size, "the overflow lost actions: $overflow")
        assertTrue(
            primary.none { it == null } && overflow.none { it == null },
            "an action list holds a null: primary=$primary overflow=$overflow",
        )
    }

    @Test
    fun `the loader is a fresh one, and the objects come from it`() {
        // Without this, the test could pass on the application loader's already
        // initialised classes — that is, without testing the order at all.
        val loader = freshLoader()
        assertTrue(
            loader !== EditorAction::class.java.classLoader,
            "the test reused the application class loader",
        )

        val action = Class.forName(ACTION_CLASS_NAME, true, loader)
        assertTrue(
            action.classLoader === loader,
            "the action class was delegated to another loader",
        )
    }

    /** The actions the bar shows, read from the companion of the freshly loaded class. */
    private fun readList(
        loader: ClassLoader,
        getter: String,
    ): List<Any?> {
        val editorAction = loader.loadClass(EDITOR_ACTION_CLASS_NAME)
        val companionField = editorAction.getDeclaredField("Companion")
        companionField.isAccessible = true
        val companion = companionField.get(null)
        val companionClass = editorAction.declaredClasses.first { it.simpleName == "Companion" }
        val method = companionClass.getDeclaredMethod(getter)
        method.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return method.invoke(companion) as List<Any?>
    }

    /**
     * A class loader that sees the editor's classes and the Kotlin runtime, and
     * nothing else from this JVM.
     */
    private fun freshLoader(): ClassLoader {
        val urls = mutableListOf<URL>()
        listOf(
            EditorAction::class.java,
            kotlin.jvm.internal.Intrinsics::class.java,
        ).forEach { type ->
            codeSourceOf(type)?.let { urls.add(it) }
        }
        // The `@Stable` annotation on the interface: the class file names it, and a
        // loader that cannot find it would fail for the wrong reason.
        codeSourceOf(loadOrNull("androidx.compose.runtime.Stable"))?.let { urls.add(it) }

        check(urls.isNotEmpty()) { "no class path was found for the fresh loader" }
        return URLClassLoader(urls.toTypedArray(), ClassLoader.getPlatformClassLoader())
    }

    private fun loadOrNull(name: String): Class<*>? =
        runCatching { Class.forName(name, false, EditorAction::class.java.classLoader) }.getOrNull()

    private fun codeSourceOf(type: Class<*>?): URL? = type?.protectionDomain?.codeSource?.location

    private companion object {
        const val EDITOR_ACTION_CLASS_NAME = "com.singularity.todo.core.ui.rich.EditorAction"
        const val ACTION_CLASS_NAME = EDITOR_ACTION_CLASS_NAME + "\$H1"
    }
}
