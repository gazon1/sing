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
 * The two lists the toolbar offers: `EditorAction.primary` and
 * `EditorAction.overflow`. They are read through reflection because a test
 * cannot name a type from another class loader — that is the one thing reflection
 * is used for here, and nothing else: the companion's shape is not explored, and
 * the lists are read by the names of the two properties the toolbar uses.
 *
 * What the test asserts is the contract: every action the toolbar offers is
 * there, no list holds a null, and no list holds an action twice.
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

            val primary = readActions(loader, PRIMARY_GETTER)
            val overflow = readActions(loader, OVERFLOW_GETTER)

            listOf("primary" to primary, "overflow" to overflow).forEach { (name, actions) ->
                assertTrue(actions.isNotEmpty(), "the $name list is empty")
                assertTrue(actions.none { it == null }, "the $name list holds a null")
                assertEquals(
                    actions.size,
                    actions.distinct().size,
                    "the $name list holds an action twice",
                )
            }

            // Every action the toolbar offers is there. The actions are checked by
            // what they are — an instance of the action's own class, taken from the
            // very loader that was initialised in the order that used to break it.
            //
            // The vocabulary is written down rather than read out of the companion:
            // a test that read the lists by their types would pass whatever the
            // lists happened to hold, and one that compared the cold lists with
            // the warm ones by their class names would break on a rename.
            val expected =
                listOf(
                    "Bold" to primary,
                    "Italic" to primary,
                    "Underline" to primary,
                    "H1" to overflow,
                    "H2" to overflow,
                    "H3" to overflow,
                    "Strike" to overflow,
                    "Code" to overflow,
                    "Bullet" to overflow,
                    "Ordered" to overflow,
                    "AlignLeft" to overflow,
                    "AlignCenter" to overflow,
                    "AlignRight" to overflow,
                    "ExternalLink" to overflow,
                    "InternalLink" to overflow,
                    "RemoveLink" to overflow,
                )
            expected.forEach { (name, list) ->
                val actionType = Class.forName("$EDITOR_ACTION_CLASS_NAME\$$name", true, loader)
                assertTrue(
                    list.any { actionType.isInstance(it) },
                    "the $name action is missing from the list the cold loader holds",
                )
            }

            // The two lists are two places for the toolbar's actions, not one:
            // an action in both is offered twice.
            assertTrue(
                primary.intersect(overflow.toSet()).isEmpty(),
                "an action is offered both on the bar and in the overflow menu",
            )

            // Every action came from the loader that was initialised cold.
            assertTrue(
                (primary + overflow).all { it?.javaClass?.classLoader === loader },
                "an action came from another loader",
            )
        }
    }

    /**
     * The actions of one of the companion's lists, read across the loader boundary.
     *
     * @param getter the name of the property's getter — the one way to reach a
     *   list that belongs to another class loader.
     */
    private fun readActions(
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

        /** The getter of the list the bar itself shows. */
        const val PRIMARY_GETTER = "getPrimary"

        /** The getter of the list behind the overflow trigger. */
        const val OVERFLOW_GETTER = "getOverflow"
    }
}
