package com.singularity.todo.core.ui.components

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics

/**
 * Desktop implementation: the real scrollbar, drawn over the list.
 *
 * The adapter is remembered against the state so a recomposition does not
 * restart a drag that is in progress.
 *
 * The state is also published on the container through
 * [PlatformScrollbarSemantics.listState]. That is a semantics property, not a
 * `testTag`: a tag written here would be a second tag on a node that already has
 * one — the notes list carries `TestTags.NOTES_LIST` — and Compose keeps one value
 * per key, so whichever tag came second would silently replace the other.
 *
 * This file is in `:shared`'s own `jvmMain`, next to the `expect` in
 * `commonMain`. An `actual` has to live in the module that declares its
 * `expect` — a module that only depends on `:shared` could not satisfy it,
 * because a dependency's `expect` is not the dependent's to answer.
 */
@Composable
actual fun Modifier.platformVerticalScrollbar(state: LazyListState): Modifier =
    this.semantics { this[PlatformScrollbarSemantics.listState] = state }

/**
 * Desktop implementation: the real scrollbar, over a `verticalScroll` column.
 *
 * The state is published through [PlatformScrollbarSemantics.columnState], for the
 * reason given on the list overload.
 */
@Composable
actual fun Modifier.platformVerticalScrollbar(state: ScrollState): Modifier =
    this.semantics { this[PlatformScrollbarSemantics.columnState] = state }
