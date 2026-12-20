package com.singularity.todo.detekt

import com.intellij.psi.PsiErrorElement
import com.intellij.psi.util.PsiTreeUtil
import dev.detekt.test.FakeLanguageVersionSettings
import dev.detekt.test.TestConfig
import dev.detekt.test.utils.compileContentForTest
import org.jetbrains.kotlin.config.ExplicitApiMode
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SmallTouchTargetRuleTest {
    private fun findings(
        code: String,
        path: String = "Fixture.kt",
    ) = compileContentForTest(code, Path.of(path)).let { file ->
        assertNull(PsiTreeUtil.findChildOfType(file, PsiErrorElement::class.java), "Cannot parse $path")
        SmallTouchTargetRule(TestConfig()).visitFile(file, FakeLanguageVersionSettings(ExplicitApiMode.STRICT))
    }

    @Test
    fun `each size modifier and interactive modifier obey the threshold`() {
        for (size in listOf("size", "width", "height", "requiredSize", "requiredWidth", "requiredHeight")) {
            for (interactive in listOf("clickable", "combinedClickable", "toggleable", "selectable")) {
                for ((dp, count) in listOf(40 to 1, 48 to 0, 52 to 0)) {
                    assertEquals(count, findings("val node = Modifier.$size($dp.dp).$interactive { action() }").size)
                }
            }
        }
    }

    @Test
    fun `the pilot retains the single positional decimal dp literal scope`() {
        for (argument in listOf("iconSize", "size = 40.dp", "40.dp, 40.dp", "40.sp", "ICON_SIZE.dp", "40f.dp")) {
            assertEquals(0, findings("val node = Modifier.size($argument).clickable {} ").size, argument)
        }
        assertEquals(1, findings("val node = Modifier.size(47.5.dp).clickable {} ").size)
        assertEquals(0, findings("val node = Modifier.size(48.0.dp).clickable {} ").size)
    }

    @Test
    fun `expansion protects only later constraints in the same chain`() {
        assertEquals(1, findings("val node = Modifier.width(24.dp).touchTarget().height(32.dp).clickable {} ").size)
        assertEquals(2, findings("val node = Modifier.width(24.dp).height(32.dp).clickable {} ").size)
        assertEquals(
            0,
            findings("val node = Modifier.minimumInteractiveComponentSize().size(24.dp).clickable {} ").size,
        )
        assertEquals(0, findings("val node = Modifier.touchTarget().size(24.dp).clickable {} ").size)
    }

    @Test
    fun `comments and unrelated chains cannot create or suppress findings`() {
        assertEquals(0, findings("val node = Modifier.size(40.dp) // .clickable {}").size)
        assertEquals(1, findings("val node = Modifier.size(40.dp).clickable { Modifier.touchTarget() }").size)
        assertEquals(1, findings("fun probe() { Modifier.touchTarget(); Modifier.size(40.dp).clickable {} }").size)
        assertEquals(0, findings("fun probe() { Modifier.size(40.dp); Modifier.clickable {} }").size)
    }

    @Test
    fun `parentheses and safe calls preserve chain membership`() {
        assertEquals(1, findings("val node = (Modifier.size(40.dp)).clickable {} ").size)
        assertEquals(1, findings("val node = Modifier?.size(40.dp)?.clickable {} ").size)
        assertEquals(1, findings("val node = (Modifier.size(40.dp).clickable {}).height(48.dp)").size)
        assertEquals(0, findings("val node = (Modifier.touchTarget().size(40.dp)).clickable {} ").size)
    }

    @Test
    fun `multiline calls are read as a single chain`() {
        assertEquals(
            1,
            findings(
                """
            val node = Modifier
                .size(40.dp)
                .clickable(
                    onClick = { action() },
                )
                .height(48.dp)
        """,
            ).size,
        )
        assertEquals(
            1,
            findings(
                """
            val node = Modifier
                .size(
                    40.dp,
                )
                .clickable { action() }
        """,
            ).size,
        )
    }

    @Test
    @EnabledIfSystemProperty(named = "touchTargetPilotCorpus", matches = ".+")
    fun `pilot findings match the legacy corpus and reviewed fixture differences`() {
        val corpus = Path.of(System.getProperty("touchTargetPilotCorpus"))
        val expected = Files.readAllLines(corpus.resolve("expected.tsv")).sorted()
        val actual =
            Files.walk(corpus).use { paths ->
                paths
                    .filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }
                    .toList()
                    .flatMap { path ->
                        val source = Files.readString(path)
                        val relative = corpus.relativize(path).toString().replace('\\', '/')
                        findings(source, relative).map { finding ->
                            val modifier = finding.message.substringBefore("(")
                            val dp = finding.message.substringAfter("(").substringBefore("dp)")
                            "$relative\t${finding.entity.location.source.line}\t$modifier\t$dp"
                        }
                    }.sorted()
            }
        assertEquals(expected, actual)
    }
}
