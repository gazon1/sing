package com.singularity.todo.core.ui.textfields

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.singularity.todo.core.text.OwnedText
import com.singularity.todo.core.text.StaticText
import com.singularity.todo.test.helpers.assertTagTextEquals
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.clearTag
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The state-based text field and the string a ViewModel keeps, side by side.
 *
 * The migration moved every text field in the app to the state-based API, and this
 * is the seam that made it possible: the field owns its text, the ViewModel owns a
 * `String`, and a bridge keeps the two in agreement. The bridge is where a
 * keystroke can be lost or a value can be duplicated, so its contract is pinned
 * here rather than only in the screens that use it.
 *
 * These are the directions the contract has to hold in:
 *
 * 1. The field shows what the user typed.
 * 2. A value the upstream rewrote from the outside reaches the field.
 * 3. The field shows the value the upstream started with — a field that started
 *    empty and pushed its emptiness upstream would wipe what was loaded.
 * 4. A value the user cleared reaches the upstream.
 * 5. The value the field pushed is not written back to it.
 * 6. An upstream that clears its value clears the field — the direction the chat
 *    screen needs when it empties its input after a message is sent. That case is
 *    covered here rather than on the chat screen itself: sending a message in the
 *    desktop harness starts a real model call, and the Compose clock never goes
 *    idle while that call is in flight.
 * 7. An upstream that lags behind does not overwrite the field.
 * 8. The edit observer fires on edits, and not on the field's seed.
 * 9. An anchored field follows the value it is anchored to.
 * 10. An upstream that *owns* the value rewrites it even when the value is one the
 *     field produced — the case a static upstream cannot express.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("slow")
@Tag("slow:compose")
class TextFieldStateBridgeUiTest {
    @Test
    fun the_field_shows_what_the_user_typed() =
        runIsolatedComposeTest {
            setContent { BridgeField(Upstream()) }

            awaitTag(FIELD).performTextInput("Buy milk")

            assertTagTextEquals(FIELD, "Buy milk")
        }

    @Test
    fun the_field_shows_the_value_the_upstream_rewrote() =
        runIsolatedComposeTest {
            val upstream = Upstream(initial = "first")
            setContent { BridgeField(upstream) }

            assertTagTextEquals(FIELD, "first")
            upstream.rewrite("second")
            waitForIdle()

            assertTagTextEquals(FIELD, "second")
        }

    @Test
    fun the_field_starts_with_the_value_the_upstream_already_holds() =
        runIsolatedComposeTest {
            val upstream = Upstream(initial = "loaded title")
            setContent { BridgeField(upstream) }

            // The upstream must not be wiped: the field's first emission is its seed, and
            // an empty field that pushed that emptiness upstream would clear a value the
            // ViewModel had already loaded.
            assertTagTextEquals(FIELD, "loaded title")
            assert(upstream.value == "loaded title") {
                "the upstream must still hold the value it started with, got: ${upstream.value}"
            }
        }

    @Test
    fun clearing_the_field_reaches_the_upstream() =
        runIsolatedComposeTest {
            val upstream = Upstream(initial = "Buy milk")
            setContent { BridgeField(upstream) }

            clearTag(FIELD)
            waitForIdle()

            assertTagTextEquals(FIELD, "")
            assert(upstream.value == "") {
                "a cleared field must reach the upstream, got: ${upstream.value}"
            }
        }

    @Test
    fun the_upstream_is_not_written_back_the_value_the_field_pushed() =
        runIsolatedComposeTest {
            val upstream = Upstream()
            setContent { BridgeField(upstream) }

            awaitTag(FIELD).performTextInput("abc")
            waitForIdle()

            // The upstream echoing the field's own value back is the case the pull guard
            // exists for. It must not re-enter the field: a re-entry moves the cursor to
            // the end of the text, and a field whose cursor jumps while the user types is
            // a field that eats the next keystroke.
            assert(upstream.pushes == 1) {
                "the field's own value must not be pushed back a second time, pushes: ${upstream.pushes}"
            }
            assertTagTextEquals(FIELD, "abc")
        }

    @Test
    fun an_upstream_that_clears_its_value_clears_the_field() =
        runIsolatedComposeTest {
            val upstream = Upstream(initial = "What is on my agenda?")
            setContent { BridgeField(upstream) }

            assertTagTextEquals(FIELD, "What is on my agenda?")

            // This is what the chat screen does when a message is sent: the ViewModel
            // clears its copy of the input, and the field has to show the cleared value.
            // A field that kept the old text would let the user send the same message
            // twice by accident — and, in the other direction, a field that ignored the
            // upstream would keep showing text the app no longer holds.
            upstream.rewrite("")
            waitForIdle()

            assertTagTextEquals(FIELD, "")
        }

    @Test
    fun an_upstream_that_lags_behind_does_not_overwrite_the_field() =
        runIsolatedComposeTest {
            val upstream = Upstream(echoPushes = false)
            setContent { BridgeField(upstream) }

            awaitTag(FIELD).performTextInput("abc")
            waitForIdle()
            awaitTag(FIELD).performTextReplacement("a")
            waitForIdle()
            assertTagTextEquals(FIELD, "a")

            // The upstream is still behind: neither edit has reached it yet, and it now
            // hands back "abc", a value the field pushed a moment ago and no longer holds.
            // Applying it would undo the user's latest edit with a value the app already
            // moved past.
            upstream.rewrite("abc")
            waitForIdle()

            assertTagTextEquals(FIELD, "a")
        }

    @Test
    fun the_edit_observer_fires_on_edits_and_not_on_the_seed() =
        runIsolatedComposeTest {
            val edits = mutableListOf<String>()
            setContent { ObservedField { edits += "edit" } }

            // The seed is not an edit: a screen that cleared its error on the seed would
            // clear an error the user has not touched yet.
            waitForIdle()
            assert(edits.isEmpty()) { "the field's seed must not count as an edit, got: $edits" }

            awaitTag(FIELD).performTextInput("x")
            waitForIdle()

            assert(edits.isNotEmpty()) { "an edit must be reported, got: $edits" }
        }

    @Test
    fun an_anchored_field_follows_the_value_it_is_anchored_to() =
        runIsolatedComposeTest {
            var value by mutableStateOf("first")
            setContent { AnchoredField(value) }

            assertTagTextEquals(FIELD, "first")

            // The anchored value changes under the field — a reloaded provider, a changed
            // setting — and the field has to show the new value.
            value = "second"
            waitForIdle()

            assertTagTextEquals(FIELD, "second")
        }

    @Test
    fun the_last_edit_reaches_the_upstream_when_the_field_leaves_the_composition() =
        runIsolatedComposeTest {
            val upstream = Upstream()
            var visible by mutableStateOf(true)
            setContent {
                if (visible) {
                    BridgeField(upstream)
                }
            }

            awaitTag(FIELD).performTextInput("Buy milk")
            // The field leaves the composition. The push is asynchronous — it lands on
            // the next frame — so the bridge flushes the pending edit on the way out.
            visible = false
            waitForIdle()

            assert(upstream.value == "Buy milk") {
                "the last edit must reach the upstream even though the field is gone, " +
                    "got: ${upstream.value}"
            }
        }

    @Test
    fun a_discarded_draft_is_not_resurrected_when_the_field_leaves_the_composition() =
        runIsolatedComposeTest {
            val upstream = Upstream()
            var visible by mutableStateOf(true)
            setContent {
                if (visible) {
                    BridgeField(upstream)
                }
            }

            awaitTag(FIELD).performTextInput("Buy milk")
            waitForIdle()

            // The upstream discards the draft from the outside — a cancelled dialog, a
            // reset form — and the field leaves in the same pass. The text on screen is
            // the text that was thrown away, and the flush must not push it back.
            upstream.rewrite("")
            visible = false
            waitForIdle()

            assert(upstream.value == "") {
                "a discarded draft must not come back, got: ${upstream.value}"
            }
        }

    @Test
    fun an_owned_upstream_rewrites_a_value_the_field_produced() =
        runIsolatedComposeTest {
            val upstream = OwnedUpstream()
            setContent { OwnedBridgeField(upstream) }

            awaitTag(FIELD).performTextInput("abc")
            waitForIdle()
            awaitTag(FIELD).performTextReplacement("a")
            waitForIdle()
            assertTagTextEquals(FIELD, "a")

            // The upstream replaces the field's text with "abc" — a value the field
            // produced a moment ago and no longer holds. From the field's side that is
            // indistinguishable from a lagging upstream, and the static guard drops it
            // (see the test above). The owned source carries the count of the
            // replacements, so the guard is lifted and the rewrite lands.
            upstream.rewrite("abc")
            waitForIdle()

            assertTagTextEquals(FIELD, "abc")
        }

    /**
     * The screen that writes the draft asks for the push instead of waiting for it.
     *
     * The bridge's own push is observed, so it lands a beat after the keystroke. A
     * screen that writes the draft in the same frame as the keystroke — the note
     * editor, on the way out — would write the text from *before* that keystroke
     * unless it asks for the push to happen now (#2724).
     */
    @Test
    fun the_flush_pushes_the_text_the_field_holds() =
        runIsolatedComposeTest {
            val upstream = OwnedUpstream()
            val flush = TextFieldFlush()
            setContent { OwnedBridgeField(upstream, flush = flush) }

            awaitTag(FIELD).performTextInput("Buy milk")
            flush.flush()

            assert(upstream.value == "Buy milk") {
                "the flush must push what the field holds, got: ${upstream.value}"
            }
        }

    /**
     * The flush of a screen that writes through a static source — the task-create
     * editor's save, the chat's send.
     *
     * The static upstream never rewrites, so the flush has one job: push the text the
     * field holds. Type inside the debounce window, ask for the push, and the upstream
     * has to hold the last text.
     */
    @Test
    fun the_flush_pushes_the_text_the_field_holds_on_a_static_source() =
        runIsolatedComposeTest {
            val upstream = Upstream()
            val flush = TextFieldFlush()
            setContent { BridgeField(upstream, tag = STATIC_FIELD, flush = flush) }

            awaitTag(STATIC_FIELD).performTextInput("Buy milk")
            flush.flush()

            assert(upstream.value == "Buy milk") {
                "the flush must push what the field holds on a static source, got: ${upstream.value}"
            }
        }

    @Test
    fun a_flush_on_the_way_out_delivers_the_value_once() =
        runIsolatedComposeTest {
            val upstream = OwnedUpstream()
            val flush = TextFieldFlush()
            var visible by mutableStateOf(true)
            setContent {
                if (visible) {
                    OwnedBridgeField(upstream, flush = flush)
                    // The owner flushes in its own disposal, registered after the field
                    // — the same ordering the hero uses. The bridge also flushes on the
                    // field's disposal. The value must reach the upstream once.
                    DisposableEffect(Unit) {
                        onDispose { flush.flush() }
                    }
                }
            }

            awaitTag(FIELD).performTextInput("a")
            waitForIdle()
            awaitTag(FIELD).performTextInput("b")
            visible = false
            waitForIdle()

            assert(upstream.value == "ab") {
                "the last value must reach the upstream, got: ${upstream.value}"
            }
            assert(upstream.pushes == 2) {
                "each edit is delivered once; the double disposal must not add a third, pushes: ${upstream.pushes}"
            }
        }

    @Test
    fun the_flush_does_not_push_a_value_the_upstream_already_holds() =
        runIsolatedComposeTest {
            val upstream = OwnedUpstream()
            val flush = TextFieldFlush()
            setContent { OwnedBridgeField(upstream, flush = flush) }

            awaitTag(FIELD).performTextInput("Buy milk")
            waitForIdle()
            val pushesAfterTheEdit = upstream.pushes

            flush.flush()

            assert(upstream.pushes == pushesAfterTheEdit) {
                "a flush must not push what the upstream already holds, pushes: ${upstream.pushes}"
            }
        }

    /**
     * The flush must not push a value the upstream cleared from the outside.
     *
     * The window is the one between the upstream's write and the bridge's own effect:
     * the upstream holds the new value, the field still shows the old text, and the
     * screen writes what the field holds. A flush that pushed the field's text would
     * hand the upstream back the value it threw away — and a ViewModel that takes the
     * write would keep it.
     */
    @Test
    fun a_flush_does_not_push_a_cleared_static_upstream() =
        runIsolatedComposeTest {
            val upstream = Upstream(initial = "abc")
            val flush = TextFieldFlush()
            setContent {
                // The screen writes what the field holds as soon as the upstream's value
                // changes. The effect sits outside the bridge, so it runs before the
                // bridge's own effect has taken the new value — the window the race is in.
                val value = upstream.value
                LaunchedEffect(value) { flush.flush() }
                BridgeField(upstream, tag = STATIC_FIELD, flush = flush)
            }

            waitForIdle()
            upstream.rewrite("")
            waitForIdle()

            assert(upstream.writes.none { it == "abc" }) {
                "the text the upstream cleared must not be pushed back to it, writes: ${upstream.writes}"
            }
        }

    @Test
    fun a_rewrite_that_lands_on_a_value_the_field_produced_reaches_the_field_only_for_an_owned_source() =
        runIsolatedComposeTest {
            // The same rewrite, on two fields, against two kinds of upstream.
            //
            // This is the invisible half of the seed lie. The visible half was the
            // seed that carried the field's own value; this is the owner that keeps
            // a stale mirror of the field — a plain String, or an intent that carries
            // the field's value — and sends it back as a rewrite. The rewrite lands on
            // a value the field produced a moment ago, and from the field's side that
            // is indistinguishable from a lagging upstream.
            //
            // For an owned source the rewrite is declared, so it lands. For a static
            // source it is dropped — and the owner is not told, which is exactly why
            // the static shape is a promise and not a convenience.
            // The static upstream lags: it has not acknowledged either push, so the value
            // it eventually hands back is an in-flight echo, not a rewrite.
            val static = Upstream(echoPushes = false)
            val owned = OwnedUpstream()
            setContent {
                Column {
                    BridgeField(static, tag = STATIC_FIELD)
                    OwnedBridgeField(owned, tag = OWNED_FIELD)
                }
            }

            awaitTag(STATIC_FIELD).performTextInput("abc")
            waitForIdle()
            awaitTag(STATIC_FIELD).performTextReplacement("a")
            waitForIdle()
            awaitTag(OWNED_FIELD).performTextInput("abc")
            waitForIdle()
            awaitTag(OWNED_FIELD).performTextReplacement("a")
            waitForIdle()

            // The owner rewrites the field to a value the field produced.
            static.rewrite("abc")
            owned.rewrite("abc")
            waitForIdle()

            assertTagTextEquals(STATIC_FIELD, "a")
            assertTagTextEquals(OWNED_FIELD, "abc")
        }

    /**
     * The upstream a bridge talks to: a plain string plus a counter of the writes
     * the field made to it. The string is snapshot state, so a rewrite from the
     * outside recomposes the field the way a ViewModel rewrite does.
     */
    private class Upstream(initial: String = "", private val echoPushes: Boolean = true) {
        var value: String by mutableStateOf(initial)

        var pushes: Int = 0

        /** The texts the field wrote to this upstream, in order. */
        val writes: MutableList<String> = mutableListOf()

        /**
         * The value as the field's source.
         *
         * The upstream only loads the value or clears it, so it never replaces the field's text
         * with one the field produced — the static shape is the honest one here, and there is no
         * counter to keep.
         */
        val source: StaticText get() = StaticText(value)

        /** The field's own write. A lagging upstream records it without acknowledging it. */
        fun push(text: String) {
            pushes++
            writes += text
            if (echoPushes) value = text
        }

        /** Replaces the value from the outside, the way a ViewModel rewrite does. */
        fun rewrite(text: String) {
            value = text
        }
    }

    /**
     * An upstream that *owns* the value: it may replace the field's text with anything,
     * including a value the field produced, and it counts the replacements.
     *
     * The count moves only for a replacement from the outside. The field's own push is
     * the upstream taking the value, not the upstream rewriting it — the same rule the
     * app's drafts follow.
     */
    private class OwnedUpstream(initial: String = "") {
        var value: String by mutableStateOf(initial)

        var revision: Long by mutableStateOf(0L)

        /** How many times the field wrote to this upstream. */
        var pushes: Int = 0
            private set

        /** The value as the field's source; the count of the replacements travels with it. */
        val source: OwnedText get() = OwnedText(value, revision)

        /** The field's own write: the upstream takes the value, and the count does not move. */
        fun push(text: String) {
            pushes++
            value = text
        }

        /** A replacement from the outside: the count moves, so the bridge knows it is a rewrite. */
        fun rewrite(text: String) {
            value = text
            revision += 1
        }
    }

    /** A field bound to [upstream] through the shared bridge helper. */
    @Composable
    private fun BridgeField(
        upstream: Upstream,
        tag: String = FIELD,
        flush: TextFieldFlush? = null,
    ) {
        val state =
            rememberBridgedTextFieldState(
                source = upstream.source,
                onTextChanged = upstream::push,
                flush = flush,
            )
        OutlinedTextField(
            state = state,
            modifier = Modifier.testTag(tag),
        )
    }

    /** A field bound to an [OwnedUpstream] through the shared bridge helper. */
    @Composable
    private fun OwnedBridgeField(
        upstream: OwnedUpstream,
        tag: String = FIELD,
        flush: TextFieldFlush? = null,
    ) {
        // The fallback handle is never flushed: it exists so that the field is wired
        // through one call site, whatever the test asks for.
        val fallback = remember { TextFieldFlush() }
        val state =
            rememberBridgedTextFieldState(
                source = upstream.source,
                onTextChanged = { newText -> upstream.push(newText) },
                flush = flush ?: fallback,
            )
        OutlinedTextField(
            state = state,
            modifier = Modifier.testTag(tag),
        )
    }

    /** A local field that reports every edit through [onEdit]. */
    @Composable
    private fun ObservedField(onEdit: () -> Unit) {
        val state =
            androidx.compose.foundation.text.input
                .rememberTextFieldState()
        ObserveTextFieldEdits(state) { onEdit() }
        OutlinedTextField(
            state = state,
            modifier = Modifier.testTag(FIELD),
        )
    }

    /** A field that only shows [value] and cannot be edited. */
    @Composable
    private fun AnchoredField(value: String) {
        val state = rememberAnchoredTextFieldState(value)
        OutlinedTextField(
            state = state,
            readOnly = true,
            modifier = Modifier.testTag(FIELD),
        )
    }

    /**
     * A rewrite to a previously pushed value must not be undone by disposal.
     *
     * The field pushed A, then B; the upstream intentionally rewrites to A (a value
     * the field once pushed). If the field leaves composition before taking the
     * rewrite, disposal must not push B back.
     */
    @Test
    fun disposal_does_not_undo_owned_rewrite_to_previously_pushed_value() =
        runIsolatedComposeTest {
            val upstream = OwnedUpstream("A")
            var visible by mutableStateOf(true)
            setContent {
                if (visible) {
                    OwnedBridgeField(upstream)
                }
            }

            awaitTag(FIELD).performTextReplacement("B")
            waitForIdle()
            assertEquals("B", upstream.value)

            upstream.rewrite("A")
            visible = false
            waitForIdle()

            assertEquals(
                "A",
                upstream.value,
                "disposal must not resend the old edit over an owned rewrite to a previously pushed value, got pushes=${upstream.pushes}",
            )
        }

    /**
     * Re-typing a previously pushed value after an external rewrite is a new edit.
     *
     * The field pushed A; upstream rewrote to B; user typed A again and flushed
     * immediately. The new A must reach upstream, not be deduped as the old A.
     */
    @Test
    fun retyping_previously_pushed_value_after_external_rewrite_is_delivered_on_flush() =
        runIsolatedComposeTest {
            val upstream = Upstream("A")
            val flush = TextFieldFlush()
            setContent { BridgeField(upstream, flush = flush) }

            awaitTag(FIELD).performTextReplacement("A2")
            waitForIdle()
            assertEquals("A2", upstream.value)

            upstream.rewrite("B")
            waitForIdle()
            assertTagTextEquals(FIELD, "B")

            awaitTag(FIELD).performTextReplacement("A")
            flush.flush()
            waitForIdle()

            assertEquals(
                "A",
                upstream.value,
                "re-typing a previously pushed value after external rewrite must be delivered, got pushes=${upstream.writes.toList()}",
            )
        }

    private companion object {
        const val FIELD = "bridge_field"

        /** The field bound to a static source, in the test that compares the two. */
        const val STATIC_FIELD = "bridge_field_static"

        /** The field bound to an owned source, in the test that compares the two. */
        const val OWNED_FIELD = "bridge_field_owned"
    }
}
