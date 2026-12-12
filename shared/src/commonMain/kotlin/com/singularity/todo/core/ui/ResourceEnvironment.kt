package com.singularity.todo.core.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.rememberUpdatedState
import org.jetbrains.compose.resources.ResourceEnvironment
import org.jetbrains.compose.resources.rememberResourceEnvironment

/**
 * The resource environment the app reads its words in.
 *
 * One source, named. The app has no language setting of its own — the "Language" row
 * in the settings screen is a placeholder — so the language it is in is the one the
 * platform's resource environment carries, and that environment is the
 * composition's own.
 *
 * Every word the app shows is read in this environment: a composable reads it
 * where it composes, and code that reads a word outside a composition takes
 * this environment as an argument. A caller that read the process's locale
 * instead would read a language the rest of the screen is not in — the app would
 * say two languages at once, one screenful at a time.
 *
 * The named source is not an abstraction over a language setting that does not
 * exist. It is the one place that says which environment the app reads in, so
 * that the day a setting does exist has one place to change.
 *
 * @see docs/decisions/2026-12-12-the-app-reads-its-words-in-one-environment.md
 */
@Composable
fun rememberAppResourceEnvironment(): ResourceEnvironment = rememberResourceEnvironment()

/**
 * The environment the app's words are read in — the current one, kept current.
 *
 * The environment a composition is in changes when the platform's language changes,
 * but a collector that is running keeps the value it captured when it started: a
 * `LaunchedEffect` keyed on something else does not restart, so the value it closed
 * over goes stale, and the words that arrive afterwards are said in the language the
 * screen was in when it started.
 *
 * This is the answer to that: the value is held in a state that is written on every
 * recomposition and read on every use, so the collector keeps running and still reads
 * the environment that is in force now.
 *
 * The state is the point — a caller that wants the value itself reads
 * `rememberAppResourceEnvironment()`; a caller whose work outlives a frame reads this.
 */
@Composable
fun rememberCurrentResourceEnvironment(): State<ResourceEnvironment> =
    rememberUpdatedState(rememberAppResourceEnvironment())
