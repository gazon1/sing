package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The overlay codec gate, pointed at sources with a defect written into them.
 *
 * ## Why this exists
 *
 * The gate reads the production tree and reports what it finds there. A rule
 * that is only ever pointed at the tree cannot show that it finds anything at
 * all: a parser that matches nothing reports green, and the tree is the one
 * corpus the rule is allowed to see. The controls in the gate — the scan has
 * found something — answer that only for the tree as it is today.
 *
 * So the same reading is pointed at fixtures here. Each fixture is a small
 * source with one defect in it, and each test says that the defect is found.
 * The well-formed fixture says the opposite: nothing is found in a source
 * that has nothing wrong with it.
 *
 * ## What each fixture is
 *
 * - the codec is missing — a payload-bearing hierarchy the app holds, with no
 *   codec anywhere in the tree;
 * - the codec is the wrong one — the holder passes a codec that does not
 *   serve the hierarchy it holds;
 * - the holder names no hierarchy — the call leaves the type to the compiler,
 *   and the gate cannot check what codec such a call passes;
 * - the payload is a property of the class body — a variant that stores its
 *   payload in the body carries it just as much as one that takes it in the
 *   constructor;
 * - nobody holds the hierarchy — it has a codec and no holder, so nothing
 *   restores it.
 */
@Tag("fast")
class OverlayCodecScanFixtureTest {
    @Test
    fun `the scan finds a payload hierarchy that has no codec`() {
        val sources = listOf(fixture(MISSING_CODEC))

        assertEquals(
            setOf("WidgetDialog"),
            OverlayCodecScan.hierarchiesWithoutCodec(sources),
            "a payload-bearing hierarchy with no codec in the tree is a variant that comes " +
                "back by the name of its class — the scan has to find it",
        )
    }

    @Test
    fun `the scan finds a holder that passes the wrong codec`() {
        val sources = listOf(fixture(WRONG_CODEC))

        assertEquals(
            listOf("WidgetDialog in Fixture.kt"),
            OverlayCodecScan.holdersWithoutTheirCodec(sources),
            "a holder that passes another hierarchy's codec saves the sheet by the name of " +
                "its class — the scan has to find it",
        )
    }

    @Test
    fun `the scan finds a holder call that names no hierarchy`() {
        val sources = listOf(fixture(UNNAMED_HOLDER))

        assertEquals(
            listOf("Fixture.kt"),
            OverlayCodecScan.unnamedHolderCalls(sources),
            "a holder call that names no hierarchy cannot be checked for a codec, so the " +
                "gate refuses it — and the declaration of the factory is not a call",
        )
    }

    @Test
    fun `the scan finds nothing wrong in a well-formed source`() {
        val sources = listOf(fixture(WELL_FORMED))

        assertEquals(
            setOf("WidgetDialog"),
            OverlayCodecScan.payloadCarryingHierarchies(sources),
            "the fixture has to carry the hierarchy the rules are about, or the rules pass " +
                "over nothing",
        )
        assertTrue(
            OverlayCodecScan.hierarchiesWithoutCodec(sources).isEmpty(),
            "the well-formed fixture has a codec for the hierarchy it holds",
        )
        assertTrue(
            OverlayCodecScan.hierarchiesWithoutHolder(sources).isEmpty(),
            "the well-formed fixture holds the hierarchy it carries a payload for",
        )
        assertTrue(
            OverlayCodecScan.holdersWithoutTheirCodec(sources).isEmpty(),
            "the well-formed fixture passes the codec of the hierarchy it holds",
        )
        assertTrue(
            OverlayCodecScan.unnamedHolderCalls(sources).isEmpty(),
            "the well-formed fixture names the hierarchy every holder call holds",
        )
    }

    @Test
    fun `the scan finds a hierarchy whose payload is a property of the class body`() {
        val sources = listOf(fixture(BODY_PROPERTY_PAYLOAD))

        assertEquals(
            setOf("WidgetDialog"),
            OverlayCodecScan.hierarchiesWithoutCodec(sources),
            "a variant that carries its payload in a property of the class body carries it " +
                "just as much as one that takes it in the constructor — the scan has to " +
                "find it",
        )
    }

    @Test
    fun `the scan finds nothing wrong in a source whose payload is a body property`() {
        val sources = listOf(fixture(BODY_PROPERTY_WELL_FORMED))

        assertTrue(
            OverlayCodecScan.hierarchiesWithoutCodec(sources).isEmpty(),
            "the well-formed fixture has a codec for the hierarchy it holds",
        )
        assertTrue(
            OverlayCodecScan.holdersWithoutTheirCodec(sources).isEmpty(),
            "the well-formed fixture passes the codec of the hierarchy it holds",
        )
    }

    @Test
    fun `the scan finds a hierarchy nobody holds`() {
        val sources = listOf(fixture(NO_HOLDER))

        assertEquals(
            setOf("WidgetDialog"),
            OverlayCodecScan.hierarchiesWithoutHolder(sources),
            "a hierarchy with a codec that no holder holds is a hierarchy nothing " +
                "restores — and the candidates cannot come from the holder calls, or " +
                "this can never be found",
        )
    }

    /** One fixture source: a file name the findings are reported against. */
    private fun fixture(text: String): SourceScan.StrippedSource =
        SourceScan.StrippedSource(File("Fixture.kt"), KotlinText.stripComments(text))

    private companion object {
        /**
         * A hierarchy with a payload, a codec for it, and a holder that passes
         * the codec. Nothing wrong with it.
         */
        const val WELL_FORMED =
            """
            package fixture

            internal object WidgetDialogCodec : OverlayCodec<WidgetDialog> {
                override fun encode(sheet: WidgetDialog): OverlayEncoding = OverlayEncoding.ClassName
            }

            internal sealed class WidgetDialog {
                data class Pick(val id: String) : WidgetDialog()
            }

            @Composable
            private fun WidgetDialogHolder() {
                val overlay = rememberOverlayState<WidgetDialog>(codec = WidgetDialogCodec)
            }
            """

        /** The same, without the codec: the hierarchy is held and has none. */
        const val MISSING_CODEC =
            """
            package fixture

            internal sealed class WidgetDialog {
                data class Pick(val id: String) : WidgetDialog()
            }

            @Composable
            private fun WidgetDialogHolder() {
                val overlay = rememberOverlayState<WidgetDialog>()
            }
            """

        /** The holder passes a codec that does not serve the hierarchy it holds. */
        const val WRONG_CODEC =
            """
            package fixture

            internal object WidgetDialogCodec : OverlayCodec<WidgetDialog> {
                override fun encode(sheet: WidgetDialog): OverlayEncoding = OverlayEncoding.ClassName
            }

            internal sealed class WidgetDialog {
                data class Pick(val id: String) : WidgetDialog()
            }

            @Composable
            private fun WidgetDialogHolder() {
                val overlay = rememberOverlayState<WidgetDialog>(codec = OtherDialogCodec)
            }
            """

        /** The holder names no hierarchy — and the factory's own declaration is not a call. */
        const val UNNAMED_HOLDER =
            """
            package fixture

            internal object WidgetDialogCodec : OverlayCodec<WidgetDialog> {
                override fun encode(sheet: WidgetDialog): OverlayEncoding = OverlayEncoding.ClassName
            }

            internal sealed class WidgetDialog {
                data class Pick(val id: String) : WidgetDialog()
            }

            inline fun <reified S : Any> rememberOverlayState(codec: OverlayCodec<S>? = null): OverlayState<S> = OverlayState()

            @Composable
            private fun WidgetDialogHolder() {
                val overlay = rememberOverlayState()
            }
            """

        /**
         * The payload is a property of the class body, not a parameter of the
         * constructor, and the hierarchy has no codec.
         */
        const val BODY_PROPERTY_PAYLOAD =
            """
            package fixture

            internal sealed class WidgetDialog {
                data class Pick : WidgetDialog() {
                    val id: String = ""
                }
            }

            @Composable
            private fun WidgetDialogHolder() {
                val overlay = rememberOverlayState<WidgetDialog>()
            }
            """

        /** The same, with a codec: the hierarchy is held and has one. */
        const val BODY_PROPERTY_WELL_FORMED =
            """
            package fixture

            internal object WidgetDialogCodec : OverlayCodec<WidgetDialog> {
                override fun encode(sheet: WidgetDialog): OverlayEncoding = OverlayEncoding.ClassName
            }

            internal sealed class WidgetDialog {
                data class Pick : WidgetDialog() {
                    val id: String = ""
                }
            }

            @Composable
            private fun WidgetDialogHolder() {
                val overlay = rememberOverlayState<WidgetDialog>(codec = WidgetDialogCodec)
            }
            """

        /** The hierarchy has a codec, and nobody holds it. */
        const val NO_HOLDER =
            """
            package fixture

            internal object WidgetDialogCodec : OverlayCodec<WidgetDialog> {
                override fun encode(sheet: WidgetDialog): OverlayEncoding = OverlayEncoding.ClassName
            }

            internal sealed class WidgetDialog {
                data class Pick(val id: String) : WidgetDialog()
            }
            """
    }
}
