@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.core.ui

import co.touchlab.kermit.Logger
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.error.Either
import com.singularity.todo.test.helpers.VmScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import com.singularity.todo.test.helpers.testVm as harnessTestVm

/** The draft the closing-write tests write. */
private data class ClosingDraft(val title: String = "", val entity: String = "note")

private sealed interface ClosingIntent : MviIntent

private sealed interface ClosingEvent : MviEvent

/**
 * A draft ViewModel that exposes the closing write — the write a navigation owes
 * before it leaves — and lets a test hold the writer's lock.
 */
private class ClosingDraftVm(
    scope: AutoCloseableCoroutineScope,
    private val autosaveBlock: suspend (ClosingDraft) -> Unit,
    private val persistBlock: suspend (ClosingDraft) -> Either<AppError, Unit>,
) : DraftMviViewModel<ClosingDraft, ClosingIntent, ClosingEvent>(
        initialDraft = ClosingDraft(),
        autosave = autosaveBlock,
        restore = { null },
        logger = Logger.withTag("DraftMviViewModelClosingWriteTest"),
        autosaveDebounceMs = 10L,
        scope = scope,
    ) {
    override fun validate(draft: ClosingDraft): String? = null

    override suspend fun persist(draft: ClosingDraft): Either<AppError, Unit> = persistBlock(draft)

    override fun onIntent(intent: ClosingIntent) { /* no-op for tests */ }

    /**
     * The closing write, as the screen asks for it.
     *
     * The draft is settled when it still holds what was written — the title is the
     * content, and the identity is not: a write clears the flags, and another entity
     * is another entity even when the text is the same.
     */
    suspend fun closeByWriting(): Either<AppError, ClosingDraft> =
        writeNowAndClose { written, live -> written.title == live.title }
}

/**
 * Creates a VM whose lifecycle is owned by runTest's backgroundScope.
 *
 * The scope comes from the shared harness ([harnessTestVm]) with
 * [VmScope.Background]: the autosave collector never ends, so it belongs in the
 * background scope.
 */
private fun TestScope.closingVm(
    autosaveBlock: suspend (ClosingDraft) -> Unit = {},
    persistBlock: suspend (ClosingDraft) -> Either<AppError, Unit> = { Either.Right(Unit) },
): ClosingDraftVm =
    harnessTestVm(
        stateAccessor = { it.stateFlow },
        vmScope = VmScope.Background,
    ) { harnessScope ->
        ClosingDraftVm(
            scope = harnessScope,
            autosaveBlock = autosaveBlock,
            persistBlock = persistBlock,
        )
    }.vm

/**
 * The closing write — the write a navigation owes before it leaves — and the writer
 * state that goes with it.
 *
 * The guarantee under test: **the closing write is the last write.** A write that was
 * queued behind it carries an older snapshot, and writing that after the close would
 * put the older text back into the store — with the editor already gone, nobody would
 * see it happen. The writer therefore closes with the closing write, and a write that
 * comes afterwards is refused instead of landing.
 */
@Tag("fast")
class DraftMviViewModelClosingWriteTest {
    /**
     * An explicit save that comes after the closing write must not write.
     *
     * The save captured its draft before the close, so it carries an older snapshot.
     * The closing write stored the live draft — which holds everything that save
     * captured — and the editor is gone. Writing the captured copy now would put the
     * older text back into the store.
     */
    @Test
    fun `a save that comes after the closing write does not write`() =
        runTest {
            val written = mutableListOf<ClosingDraft>()
            val vm =
                closingVm(
                    persistBlock = { draft ->
                        written += draft
                        Either.Right(Unit)
                    },
                )
            advanceTimeBy(20L)
            runCurrent()

            vm.updateDraft { it.copy(title = "typed") }
            vm.closeByWriting()
            vm.save()
            advanceTimeBy(50L)
            runCurrent()

            assertEquals(
                listOf(ClosingDraft(title = "typed")),
                written.toList(),
                "the closing write is the last write: nothing lands after it",
            )
        }

    /**
     * An autosave that fires after the closing write must not write.
     *
     * The debounce fires on its own schedule, and the closing write does not cancel
     * it. The autosave it emits carries the draft the editor held — and the editor is
     * gone, so a write now is a write nobody asked for and nobody sees.
     */
    @Test
    fun `an autosave that fires after the closing write does not write`() =
        runTest {
            val written = mutableListOf<ClosingDraft>()
            val vm =
                closingVm(
                    autosaveBlock = { draft -> written += draft },
                    persistBlock = { draft ->
                        written += draft
                        Either.Right(Unit)
                    },
                )
            advanceTimeBy(20L)
            runCurrent()

            vm.updateDraft { it.copy(title = "typed") }
            vm.closeByWriting()
            // The debounce fires after the close — the editor is already gone.
            advanceTimeBy(50L)
            runCurrent()

            assertEquals(
                listOf(ClosingDraft(title = "typed")),
                written.toList(),
                "the closing write is the last write: the debounce does not write after it",
            )
        }

    /**
     * A keystroke that lands while the closing write runs is written too.
     *
     * The editor stays editable while the write runs, so a keystroke in that window is
     * text no store holds — and the screen is about to leave. The closing write
     * therefore repeats until the draft stops changing, and only then closes.
     */
    @Test
    fun `a keystroke during the closing write is written before the writer closes`() =
        runTest {
            val written = mutableListOf<ClosingDraft>()
            var keystroke: (() -> Unit)? = null
            val vm =
                closingVm(
                    persistBlock = { draft ->
                        written += draft
                        // The user types while the write is in flight.
                        keystroke?.invoke()
                        Either.Right(Unit)
                    },
                )
            advanceTimeBy(20L)
            runCurrent()

            vm.updateDraft { it.copy(title = "first") }
            keystroke = { vm.updateDraft { it.copy(title = "second") } }
            vm.closeByWriting()

            assertEquals(
                listOf(ClosingDraft(title = "first"), ClosingDraft(title = "second")),
                written.toList(),
                "the closing write repeats until the draft stops changing",
            )
        }

    /**
     * An autosave that was emitted while the closing write was running does not write
     * after it.
     *
     * This is the queue the closing write has to survive: the debounce fires, the
     * autosave takes the writer's lock — and the closing write queues behind it with
     * an older snapshot. The write that is already running lands first, and the
     * closing write follows it, so the store ends on the text the editor showed. What
     * must not happen is a *third* write: the autosave the debounce emitted, carrying
     * the older snapshot, landing after the closing write and putting the old text
     * back.
     */
    @Test
    fun `an autosave queued behind the closing write does not land after it`() =
        runTest {
            val written = mutableListOf<ClosingDraft>()
            val release = CompletableDeferred<Unit>()
            val vm =
                closingVm(
                    autosaveBlock = { draft -> written += draft },
                    persistBlock = { draft ->
                        written += draft
                        // The write takes a moment, so the debounce fires while it runs.
                        release.await()
                        Either.Right(Unit)
                    },
                )
            advanceTimeBy(20L)
            runCurrent()

            vm.updateDraft { it.copy(title = "typed") }
            // The closing write takes the lock and holds it.
            val closing = backgroundScope.launch { vm.closeByWriting() }
            runCurrent()
            // The debounce fires now: the autosave is emitted and queues behind the
            // closing write.
            advanceTimeBy(50L)
            runCurrent()

            release.complete(Unit)
            advanceTimeBy(50L)
            runCurrent()
            closing.join()

            assertEquals(
                listOf(ClosingDraft(title = "typed")),
                written.toList(),
                "the closing write is the last write: the queued autosave does not land after it",
            )
        }

    /**
     * An autosave that was queued behind the closing write does not land after the
     * editor moved on to another entity.
     *
     * This is the case the seal has to survive across editing sessions: one
     * ViewModel serves more than one session — the note editor's route reuses it for
     * every *new* note — so the closing write of the first session and the writes of
     * the second one share a writer.
     *
     * The autosave the debounce emitted is still waiting for the lock when the
     * editor moves on. It carries an older snapshot of the closed session, and the
     * editor that could have shown what it wrote is gone. It must not land.
     */
    @Test
    fun `an autosave queued behind the closing write does not land after the editor moves on`() =
        runTest {
            val written = mutableListOf<ClosingDraft>()
            val release = CompletableDeferred<Unit>()
            val vm =
                closingVm(
                    autosaveBlock = { draft -> written += draft },
                    persistBlock = { draft ->
                        written += draft
                        // The write takes a moment, so the debounce fires while it runs.
                        release.await()
                        Either.Right(Unit)
                    },
                )
            advanceTimeBy(20L)
            runCurrent()

            vm.updateDraft { it.copy(title = "typed") }
            // The closing write takes the lock and holds it.
            val closing = backgroundScope.launch { vm.closeByWriting() }
            runCurrent()
            // The debounce fires now: the autosave is emitted and queues behind the
            // closing write. It belongs to the session that is closing.
            advanceTimeBy(50L)
            runCurrent()

            // The editor moves on to another entity while the queued write waits.
            vm.open(ClosingDraft(title = "typed", entity = "other"))
            release.complete(Unit)
            advanceTimeBy(50L)
            runCurrent()
            closing.join()

            assertEquals(
                listOf(
                    ClosingDraft(title = "typed", entity = "note"),
                    ClosingDraft(title = "typed", entity = "other"),
                ),
                written.toList(),
                "the queued write of the closed session does not land; the new session writes its own",
            )
        }

    /**
     * A closing write that failed leaves the writer open.
     *
     * The close is a request, and the request seals the writer so that the writes
     * queued behind it cannot land afterwards. But a **failed** write stored nothing:
     * the editor stays open, the text the user still sees is in nobody's store, and the
     * autosave that would store it has to be allowed to run. A seal that outlived the
     * failure would refuse that autosave for the rest of the editor's life — the edits
     * would be lost one debounce at a time, which is the very defect #2724 is about.
     */
    @Test
    fun `a failed closing write leaves the writer open`() =
        runTest {
            val autosaved = mutableListOf<ClosingDraft>()
            val persisted = mutableListOf<ClosingDraft>()
            val vm =
                closingVm(
                    autosaveBlock = { draft -> autosaved += draft },
                    persistBlock = { draft ->
                        persisted += draft
                        Either.Left(AppError.Persistence("boom", code = "test.write_failed"))
                    },
                )
            advanceTimeBy(20L)
            runCurrent()

            vm.updateDraft { it.copy(title = "typed") }
            val outcome = vm.closeByWriting()
            // The editor stays open: the write failed and the user still sees the text.
            assertTrue(outcome is Either.Left, "the failed write is reported to the caller")
            assertEquals(
                listOf(ClosingDraft(title = "typed")),
                persisted.toList(),
                "the closing write was attempted once",
            )

            // The autosave of the text the user still sees has to reach the store.
            advanceTimeBy(50L)
            runCurrent()

            assertEquals(
                listOf(ClosingDraft(title = "typed")),
                autosaved.toList(),
                "the writer is still open after a failed close: the autosave stores the text",
            )
        }

    /**
     * A stale autosave of a LATER session must not land after the closing write.
     *
     * The closing write seals the session it was requested for. The editor can move on
     * to another entity while that write runs — one ViewModel serves more than one
     * editing session — and the draft the closing write reads then belongs to the newer
     * session, which is **not** sealed. The closing write stores that draft, so the
     * store holds the newer text; a write that is queued behind the closing write and
     * carries an OLDER snapshot of it would pass the session check and put the older
     * text back into the store.
     *
     * The revision is what keeps that write out: a write may land only when it carries
     * a snapshot that is newer than the one the closing write stored.
     */
    @Test
    fun `a stale autosave of a later session does not land after the closing write`() =
        runTest {
            val autosaved = mutableListOf<ClosingDraft>()
            val persisted = mutableListOf<ClosingDraft>()
            val release = CompletableDeferred<Unit>()
            val vm =
                closingVm(
                    autosaveBlock = { draft -> autosaved += draft },
                    persistBlock = { draft ->
                        persisted += draft
                        // The write takes a moment, so the debounce fires while it runs.
                        release.await()
                        Either.Right(Unit)
                    },
                )
            advanceTimeBy(20L)
            runCurrent()

            vm.updateDraft { it.copy(title = "typed") }
            // The closing write takes the lock and holds it.
            val closing = backgroundScope.launch { vm.closeByWriting() }
            runCurrent()

            // The editor moves on to another entity while the closing write waits.
            vm.open(ClosingDraft(title = "typed", entity = "other"))
            // The debounce fires and its autosave queues behind the closing write: it
            // carries the older snapshot of the newer session.
            advanceTimeBy(50L)
            runCurrent()
            // The user types in the newer session while the closing write is still running.
            vm.updateDraft { it.copy(title = "newer") }

            release.complete(Unit)
            advanceTimeBy(50L)
            runCurrent()
            closing.join()

            assertEquals(
                listOf(
                    ClosingDraft(title = "typed", entity = "note"),
                    ClosingDraft(title = "newer", entity = "other"),
                ),
                persisted.toList(),
                "the closing write stores the newest text of the session it writes",
            )
            assertTrue(
                autosaved.none { it == ClosingDraft(title = "typed", entity = "other") },
                "the stale autosave of the newer session does not land: $autosaved",
            )
        }

    /**
     * An edit that lands after the closing write settled is refused.
     *
     * The screen leaves when the navigation event is *delivered*, and the event is
     * queued: the editor is still on screen in the window between the settle and the
     * pop. A keystroke there carries a revision the seal refuses to write — the
     * session is closed, so no write of it can land. Accepting the edit would leave
     * the draft describing text that no store holds, and the keystroke would be lost
     * exactly like the one #2724 is about.
     *
     * So the draft stops accepting changes once its writer settled: it keeps what was
     * written, and nothing carries the late text to the store.
     */
    @Test
    fun `an edit after the closing write settled is refused`() =
        runTest {
            val written = mutableListOf<ClosingDraft>()
            val vm =
                closingVm(
                    persistBlock = { draft ->
                        written += draft
                        Either.Right(Unit)
                    },
                )
            advanceTimeBy(20L)
            runCurrent()

            vm.updateDraft { it.copy(title = "typed") }
            vm.closeByWriting()

            // The screen has not popped yet: the navigation event is queued, not
            // delivered. The user types in that window.
            vm.updateDraft { it.copy(title = "typed after the settle") }
            advanceTimeBy(50L)
            runCurrent()

            assertEquals(
                listOf(ClosingDraft(title = "typed")),
                written.toList(),
                "the late edit is not written: the writer is closed",
            )
            assertEquals(
                ClosingDraft(title = "typed"),
                vm.stateFlow.value.draft,
                "the draft keeps what was written: it does not describe text no store holds",
            )
        }

    /**
     * A failed closing write does not roll the committed revision back.
     *
     * The closing write repeats until the draft stops changing, so it can commit one
     * repetition and fail on the next: the editor stays open, and the writer has to
     * stay open too — the autosave of the text the user still sees has to be allowed
     * to run.
     *
     * But the revisions the closing write ALREADY committed are in the store, and the
     * write that is queued behind it carries an older snapshot. If the revision
     * watermark went back to where it was before the close, that queued write would
     * pass the check and put the older text back — over the text the closing write
     * had just committed.
     */
    @Test
    fun `a failed closing write does not roll the committed revision back`() =
        runTest {
            val autosaved = mutableListOf<ClosingDraft>()
            val persisted = mutableListOf<ClosingDraft>()
            val release = CompletableDeferred<Unit>()
            var keystroke: (() -> Unit)? = null
            var attempts = 0
            val vm =
                closingVm(
                    autosaveBlock = { draft -> autosaved += draft },
                    persistBlock = { draft ->
                        attempts++
                        when (attempts) {
                            // The first repetition takes a moment, so the debounce fires
                            // while it runs and its autosave queues behind the closing write.
                            1 -> {
                                release.await()
                                persisted += draft
                                Either.Right(Unit)
                            }

                            // The second repetition commits the newer text, and the user
                            // types again while it runs.
                            2 -> {
                                keystroke?.invoke()
                                persisted += draft
                                Either.Right(Unit)
                            }

                            // The third repetition fails: the editor stays open.
                            else -> {
                                Either.Left(AppError.Persistence("boom", code = "test.write_failed"))
                            }
                        }
                    },
                )
            advanceTimeBy(20L)
            runCurrent()

            vm.updateDraft { it.copy(title = "typed") }
            // The closing write takes the lock and holds it.
            val closing = backgroundScope.launch { vm.closeByWriting() }
            runCurrent()

            // The debounce fires now: the autosave queues behind the closing write and
            // carries the older snapshot.
            advanceTimeBy(50L)
            runCurrent()
            // The user types while the closing write is in flight.
            vm.updateDraft { it.copy(title = "newer") }
            keystroke = { vm.updateDraft { it.copy(title = "newest") } }

            release.complete(Unit)
            advanceTimeBy(50L)
            runCurrent()
            closing.join()

            assertEquals(
                listOf(ClosingDraft(title = "typed"), ClosingDraft(title = "newer")),
                persisted.toList(),
                "the closing write committed two repetitions; the third one failed",
            )
            assertTrue(
                autosaved.none { it == ClosingDraft(title = "typed") },
                "the queued autosave of the older snapshot does not land over the committed text: $autosaved",
            )
        }
}
