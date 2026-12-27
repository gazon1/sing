package com.singularity.todo.feature.flows.tasks

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import com.singularity.todo.core.linkpreview.FetchKind
import com.singularity.todo.core.linkpreview.FetchedPage
import com.singularity.todo.core.linkpreview.PageSource
import com.singularity.todo.core.linkpreview.PreviewFetchException
import com.singularity.todo.core.platform.todayAt
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.tasks.domain.model.TaskDocument
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.helpers.assertTagDisplayed
import com.singularity.todo.test.helpers.assertTagNotExists
import com.singularity.todo.test.helpers.assertTextDisplayed
import com.singularity.todo.test.helpers.assertTextNotExists
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.awaitTagGone
import com.singularity.todo.test.helpers.clickScreenBack
import com.singularity.todo.test.helpers.clickTag
import com.singularity.todo.test.helpers.runDesktopAppTest
import com.singularity.todo.test.helpers.tapTab
import com.singularity.todo.test.helpers.tasks
import com.singularity.todo.test.helpers.typeIntoTag
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.koin.core.Koin
import org.koin.dsl.module
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

/**
 * The link preview on the Task Detail, on the production graph.
 *
 * ## What this file is for
 *
 * The feature is wired in three places that no single test can see at once: the Koin
 * graph builds a [com.singularity.todo.core.linkpreview.LinkPreviewRepository], the
 * coordinator hands it to the detail as a nullable dependency, and the editor draws the
 * card under the hero. Each part has its own test, and each of them would still pass
 * with the *next* part missing: a repository that is bound but never injected draws
 * nothing, and a card that is drawn but never fetched shows an empty one.
 *
 * So this file mounts the **production app** — the same `App()` the desktop app runs,
 * with the production `domainModule()` — and replaces exactly one binding: the
 * [PageSource], the port that talks to the network. Everything else — the repository,
 * the cache, the coordinator, the slot, the card — is the production code, reached
 * through the production graph. That is the point of the file: it is the only place
 * where "the wiring works" is a statement about the app rather than about a part of it.
 *
 * ## What is not claimed here
 *
 * * The network is not exercised. The fetcher's own rules (scheme, public address,
 *   size, media type, redirect target) are its own file's business, and a test that
 *   reached the internet would be a test whose result depends on someone else's
 *   server.
 * * The *address* stays clickable when the card is absent. That is a property of the
 *   title row, proven in isolation by
 *   `TaskDetailTitleAndCompletionTest`; proving it here would mean letting a desktop
 *   test tap a link into the platform's browser handler, which is the app leaving the
 *   test rather than the test observing the app.
 * * `TaskLinkPreviewSlotTest` drives a draft edit racing with an answer. This flow
 *   checks that a real editor change cancels the obsolete request.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("slow")
@Tag("slow:compose")
class TaskDetailLinkPreviewFlowTest {
    /** The only binding this file replaces: the port that would reach the network. */
    private val source = FakePageSource()

    @Test
    @DisplayName("a web address in the title shows the page it points at")
    fun a_web_address_in_the_title_shows_the_page_it_points_at() =
        runDesktopAppTest(
            clock = TEST_CLOCK,
            checkA11y = true,
            overrides = module { single<PageSource> { source } },
        ) { koin ->
            openTask(koin, WEB_TASK)

            // The card is drawn under the hero, with the page's own title and the
            // publisher's own name for itself.
            assertTagDisplayed(TestTags.LINK_PREVIEW)
            assertTextDisplayed(FIRST_PAGE_TITLE)
            assertTextDisplayed(SITE_NAME)

            // The page was fetched through the production repository, once.
            assertEquals(listOf(FIRST_URL), source.requested)
        }

    @Test
    @DisplayName("task detail renders title and description links and deduplicates across fields")
    fun task_detail_renders_title_and_description_links() =
        runDesktopAppTest(
            clock = TEST_CLOCK,
            checkA11y = true,
            overrides = module { single<PageSource> { source } },
        ) { koin ->
            openTask(
                koin,
                WEB_TASK,
                """<p><a href="$FIRST_URL#same">Duplicate</a> <a href="$SECOND_URL">Description link</a></p>""",
            )

            assertTextDisplayed(FIRST_PAGE_TITLE)
            assertTextDisplayed(SECOND_PAGE_TITLE)
            assertEquals(listOf(FIRST_URL, SECOND_URL).sorted(), source.requested.sorted())
        }

    @Test
    @DisplayName("the card is still there when the title becomes a field")
    fun the_card_is_still_there_when_the_title_becomes_a_field() =
        runDesktopAppTest(
            clock = TEST_CLOCK,
            checkA11y = true,
            overrides = module { single<PageSource> { source } },
        ) { koin ->
            openTask(koin, WEB_TASK)
            assertTagDisplayed(TestTags.LINK_PREVIEW)

            // The title turns into a field when it is tapped; the preview is mounted
            // under the hero in both states, so the card does not blink out of the
            // screen the user is editing in.
            //
            // The tap goes through the node's own click action rather than through a
            // touch at its centre: the title holds a link, and a touch there would
            // open the address instead of editing the title.
            enterTitleEdit(WEB_TASK)
            assertTagDisplayed(TestTags.LINK_PREVIEW)
            assertTextDisplayed(FIRST_PAGE_TITLE)
        }

    @Test
    @DisplayName("an address the app owns is left alone")
    fun an_address_the_app_owns_is_left_alone() =
        runDesktopAppTest(
            clock = TEST_CLOCK,
            checkA11y = true,
            overrides = module { single<PageSource> { source } },
        ) { koin ->
            openTask(koin, INTERNAL_TASK)

            // An internal address is not a page: nothing is fetched for it, and the
            // card has nothing to draw. Structural, not a race — the address never
            // reaches the repository, so no answer can arrive later.
            assertTagNotExists(TestTags.LINK_PREVIEW)
            assertEquals(emptyList(), source.requested)

            // A title with no address at all is the same case with nothing to fetch.
            clickScreenBack()
            openTask(koin, PLAIN_TASK)
            assertTagNotExists(TestTags.LINK_PREVIEW)
            assertEquals(emptyList(), source.requested)
        }

    @Test
    @DisplayName("a page that cannot be read leaves the address in the title")
    fun a_page_that_cannot_be_read_leaves_the_address_in_the_title() =
        runDesktopAppTest(
            clock = TEST_CLOCK,
            checkA11y = true,
            overrides = module { single<PageSource> { source } },
        ) { koin ->
            openTask(koin, BROKEN_TASK)

            // The fetch was attempted — the failure is the page's, not the wiring's.
            waitUntil(timeoutMillis = TIMEOUT_MS) { source.requested.contains(BROKEN_URL) }

            // A page that would not load draws no card, and the address in the title
            // stays: the title is the user's own text, and the preview is an addition
            // to it, never a replacement.
            assertTagNotExists(TestTags.LINK_PREVIEW)
            assertTextDisplayed(BROKEN_TASK)
        }

    @Test
    @DisplayName("a dismissed preview stays dismissed when the task is opened again")
    fun a_dismissed_preview_stays_dismissed_when_the_task_is_opened_again() =
        runDesktopAppTest(
            clock = TEST_CLOCK,
            checkA11y = true,
            overrides = module { single<PageSource> { source } },
        ) { koin ->
            openTask(koin, WEB_TASK)
            assertTagDisplayed(TestTags.LINK_PREVIEW)

            clickTag(TestTags.LINK_PREVIEW_HIDE)
            awaitTagGone(TestTags.LINK_PREVIEW)

            // Reopening asks again, and the dismissal is the user's answer: the card
            // does not come back on its own, and the page is not fetched a second time.
            clickScreenBack()
            openTask(koin, WEB_TASK)
            assertTagNotExists(TestTags.LINK_PREVIEW)
            assertEquals(listOf(FIRST_URL), source.requested)
        }

    @Test
    @DisplayName("a request for a removed title link is cancelled")
    fun a_request_for_a_removed_title_link_is_cancelled() =
        runDesktopAppTest(
            clock = TEST_CLOCK,
            checkA11y = true,
            overrides = module { single<PageSource> { source } },
        ) { koin ->
            // The first page is held on the wire, so the answer can arrive after the
            // title has moved on to another address.
            source.hold(FIRST_URL)
            openTask(koin, WEB_TASK)
            waitUntil(timeoutMillis = TIMEOUT_MS) { source.requested.contains(FIRST_URL) }

            enterTitleEdit(WEB_TASK)
            typeIntoTag(TestTags.TASK_EDITOR_TITLE_INPUT, SECOND_URL)
            waitUntil(timeoutMillis = TIMEOUT_MS) { source.requested.contains(SECOND_URL) }

            // Editing the title cancels the obsolete request.
            waitUntil(timeoutMillis = TIMEOUT_MS) { source.cancelled.contains(FIRST_URL) }
            waitForIdle()

            // The card is about the address in the title now: the second page's.
            assertTagDisplayed(TestTags.LINK_PREVIEW)
            assertTextDisplayed(SECOND_PAGE_TITLE)
            assertTextNotExists(FIRST_PAGE_TITLE)
        }

    @Test
    @DisplayName("closing Task Detail cancels its preview before another task opens")
    fun closing_task_detail_cancels_its_preview_before_another_task_opens() =
        runDesktopAppTest(
            clock = TEST_CLOCK,
            checkA11y = true,
            overrides = module { single<PageSource> { source } },
        ) { koin ->
            source.hold(FIRST_URL)
            openTask(koin, WEB_TASK)
            waitUntil(timeoutMillis = TIMEOUT_MS) { source.requested.contains(FIRST_URL) }
            clickScreenBack()
            waitUntil(timeoutMillis = TIMEOUT_MS) { source.cancelled.contains(FIRST_URL) }

            openTask(koin, "Read $SECOND_URL")
            assertTextDisplayed(SECOND_PAGE_TITLE)
            assertTextNotExists(FIRST_PAGE_TITLE)
            assertEquals(listOf(FIRST_URL, SECOND_URL), source.requested)
        }

    /**
     * Puts the title into its edit mode.
     *
     * The click goes through the node's own action rather than through a touch at its
     * centre: the title carries a link, and a touch on the link opens the address
     * instead of editing the title. Writing the title back afterwards is what proves
     * the title is a field now — typing into a line of text is not a thing.
     */
    private fun androidx.compose.ui.test.DesktopComposeUiTest.enterTitleEdit(title: String) {
        awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT)
            .performSemanticsAction(SemanticsActions.OnClick)
        typeIntoTag(TestTags.TASK_EDITOR_TITLE_INPUT, title)
    }

    /**
     * Seeds [title] and opens its detail.
     *
     * The detail is opened from the agenda row, so the screen under test is measured
     * from one that has arrived rather than one still loading.
     */
    private suspend fun androidx.compose.ui.test.DesktopComposeUiTest.openTask(
        koin: Koin,
        title: String,
        descriptionHtml: String? = null,
    ) {
        val id = requireNotNull(tasks(koin).given(due = TODAY, title = title).lastTaskId)
        if (descriptionHtml != null) {
            val repository = koin.get<TaskRepository>()
            val task = requireNotNull(repository.get(id))
            repository.upsert(TaskDocument(task.copy(descriptionHtml = descriptionHtml), tags = null, blockedBy = null))
        }
        tapTab("Today")
        awaitTag(TestTags.taskItem(title)).performClick()
        awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT)
    }

    private companion object {
        val TEST_ZONE: TimeZone = TimeZone.UTC

        /** Midday UTC on a Saturday, so no timezone that can reach this test empties Today. */
        val TEST_CLOCK = FakeClock(Instant.parse("2026-03-14T12:00:00Z"))
        val TODAY: LocalDate = todayAt(TEST_CLOCK, TEST_ZONE)

        const val TIMEOUT_MS = 5_000L

        const val FIRST_URL = "https://example.com/first"
        const val SECOND_URL = "https://example.com/second"
        const val BROKEN_URL = "https://example.com/missing"

        const val FIRST_PAGE_TITLE = "First page title"
        const val SECOND_PAGE_TITLE = "Second page title"
        const val SITE_NAME = "Example Site"

        /** Distinct titles, so one test's fixture cannot be the other's row. */
        const val WEB_TASK = "Read $FIRST_URL"
        const val INTERNAL_TASK = "Open task://abc123"
        const val PLAIN_TASK = "Plain task without an address"
        const val BROKEN_TASK = "Read $BROKEN_URL"
    }
}

/**
 * The pages this test serves, in place of the network.
 *
 * A page is served from [pages]; an address that is not there fails the way a page
 * that would not load fails. [hold] keeps an address on the wire so a test can
 * observe cancellation when the title moves on.
 */
private class FakePageSource : PageSource {
    /** Every address that was asked for, in order. */
    val requested = CopyOnWriteArrayList<String>()

    val cancelled = CopyOnWriteArrayList<String>()

    private val gates = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    override suspend fun fetch(
        url: String,
        maxBytes: Int,
        kind: FetchKind,
    ): FetchedPage {
        requested += url
        try {
            gates[url]?.await()
        } finally {
            if (!currentCoroutineContext().isActive) cancelled += url
        }
        val html = pages[url] ?: throw PreviewFetchException("no page for $url")
        return FetchedPage(
            finalUrl = url,
            bytes = html.encodeToByteArray(),
            contentType = "text/html",
        )
    }

    /** Keeps [url] on the wire until its caller cancels. */
    fun hold(url: String) {
        gates[url] = CompletableDeferred()
    }

    private val pages =
        mapOf(
            "https://example.com/first" to
                """
                <html><head>
                <title>First page title</title>
                <meta property="og:site_name" content="Example Site" />
                </head><body></body></html>
                """.trimIndent(),
            "https://example.com/second" to
                """
                <html><head>
                <title>Second page title</title>
                </head><body></body></html>
                """.trimIndent(),
        )
}
