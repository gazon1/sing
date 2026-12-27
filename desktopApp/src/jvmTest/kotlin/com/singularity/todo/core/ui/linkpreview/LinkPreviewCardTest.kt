@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.singularity.todo.core.ui.linkpreview

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import coil3.EventListener
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.ImageResult
import coil3.request.SuccessResult
import com.singularity.todo.core.linkpreview.LinkPreview
import com.singularity.todo.core.linkpreview.LinkPreviewState
import com.singularity.todo.core.linkpreview.LocalPreviewImage
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.test.helpers.assertTagDisplayed
import com.singularity.todo.test.helpers.assertTagNotExists
import com.singularity.todo.test.helpers.assertTextDisplayed
import com.singularity.todo.test.helpers.awaitContentDescriptionDisplayed
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.awaitTagGone
import com.singularity.todo.test.helpers.countNodes
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import com.singularity.todo.test.helpers.unmergedNodeOfTag
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import javax.imageio.ImageIO
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

@Tag("slow")
@Tag("slow:compose")
class LinkPreviewCardTest {
    @TempDir
    lateinit var directory: Path

    private val ready =
        LinkPreviewState.Ready(
            LinkPreview(
                url = "https://example.com/article",
                siteName = "Publisher",
                title = "Article title",
                description = "Article description",
                imageUrl = "https://example.com/cover.png",
                fetchedAt = 0,
            ),
        )

    @Test
    fun `a decoded cover appears and a failed replacement leaves the compact text row`() =
        withCoverResults { results ->
            runIsolatedComposeTest {
                val file = directory.resolve("cover.img")
                val missing = directory.resolve("missing.img")
                val png = BufferedImage(800, 320, BufferedImage.TYPE_INT_RGB)
                check(ImageIO.write(png, "png", file.toFile()))
                val image = LocalPreviewImage(file.toString(), 1)
                val state = mutableStateOf(ready)
                val width = mutableStateOf(320.dp)
                setContent {
                    MaterialTheme {
                        Box(Modifier.width(width.value)) {
                            LinkPreviewCard(state.value, onOpen = {}, onHide = {})
                        }
                    }
                }

                val card = awaitTag(TestTags.LINK_PREVIEW)
                val cover = unmergedNodeOfTag(TestTags.LINK_PREVIEW_IMAGE)
                val compactHeight = card.getUnclippedBoundsInRoot().let { it.bottom - it.top }
                cover.assertDoesNotExist()

                runOnIdle { state.value = ready.copy(image = image) }
                assertIs<SuccessResult>(awaitCoverResult(results, file))
                awaitCover()
                cover.assertHeightIsEqualTo(128.dp)

                runOnIdle { width.value = 800.dp }
                cover.assertHeightIsEqualTo(144.dp)

                file.writeText("invalid image")
                runOnIdle {
                    width.value = 320.dp
                    state.value = ready.copy(image = image.copy(version = 2))
                }
                assertIs<ErrorResult>(awaitCoverResult(results, file))
                cover.assertDoesNotExist()
                card.assertHeightIsEqualTo(compactHeight)

                check(ImageIO.write(png, "png", file.toFile()))
                runOnIdle { state.value = ready.copy(image = image.copy(version = 3)) }
                assertIs<SuccessResult>(awaitCoverResult(results, file))
                awaitCover()
                cover.assertHeightIsEqualTo(128.dp)

                runOnIdle { state.value = ready.copy(image = LocalPreviewImage(missing.toString(), 4)) }
                assertIs<ErrorResult>(awaitCoverResult(results, missing))
                cover.assertDoesNotExist()
                card.assertHeightIsEqualTo(compactHeight)
            }
        }

    private fun DesktopComposeUiTest.awaitCover() {
        waitUntil(timeoutMillis = 5_000) {
            countNodes(TestTags.LINK_PREVIEW_IMAGE, useUnmergedTree = true) == 1
        }
    }

    private fun DesktopComposeUiTest.awaitCoverResult(
        results: ConcurrentLinkedQueue<ImageResult>,
        file: Path,
    ): ImageResult {
        waitUntil(timeoutMillis = 5_000) { results.isNotEmpty() }
        return results.remove().also { assertEquals(file.toString(), it.request.data.toString()) }
    }

    private fun withCoverResults(test: (ConcurrentLinkedQueue<ImageResult>) -> Unit) {
        val results = ConcurrentLinkedQueue<ImageResult>()
        val context = PlatformContext.INSTANCE
        val previous = SingletonImageLoader.get(context)
        val loader =
            ImageLoader
                .Builder(context)
                .eventListener(
                    object : EventListener() {
                        override fun onSuccess(
                            request: ImageRequest,
                            result: SuccessResult,
                        ) {
                            results.add(result)
                        }

                        override fun onError(
                            request: ImageRequest,
                            result: ErrorResult,
                        ) {
                            results.add(result)
                        }
                    },
                ).build()
        SingletonImageLoader.setUnsafe(loader)
        try {
            test(results)
        } finally {
            SingletonImageLoader.setUnsafe(previous)
            loader.shutdown()
        }
    }

    @Test
    fun `loading and hidden states are distinct and hide does not open the link`() =
        runIsolatedComposeTest {
            val state = mutableStateOf<LinkPreviewState>(LinkPreviewState.Loading)
            var opened = 0
            var hidden = 0
            setContent {
                MaterialTheme {
                    LinkPreviewCard(
                        state.value,
                        onOpen = { opened++ },
                        onHide = {
                            hidden++
                            state.value = LinkPreviewState.Hidden
                        },
                    )
                }
            }
            assertTagDisplayed(TestTags.LINK_PREVIEW_LOADING)
            assertTagNotExists(TestTags.LINK_PREVIEW)
            for (empty in listOf(LinkPreviewState.Unavailable, LinkPreviewState.None)) {
                runOnIdle { state.value = empty }
                assertTagNotExists(TestTags.LINK_PREVIEW)
                assertTagNotExists(TestTags.LINK_PREVIEW_LOADING)
            }

            runOnIdle { state.value = ready }
            assertTextDisplayed("Article title")
            unmergedNodeOfTag(TestTags.LINK_PREVIEW_TITLE).performTouchInput { click() }
            awaitContentDescriptionDisplayed("Hide preview")
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)
                .performTouchInput { click() }
            awaitTagGone(TestTags.LINK_PREVIEW)
            assertTagNotExists(TestTags.LINK_PREVIEW_LOADING)
            runOnIdle {
                assertEquals(1, opened)
                assertEquals(1, hidden)
            }
        }
}
