package com.singularity.todo.core.ui

import org.jetbrains.compose.resources.ResourceEnvironment
import org.jetbrains.compose.resources.getString
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.good_afternoon
import singularity_todo.shared.generated.resources.good_evening
import singularity_todo.shared.generated.resources.good_morning

/**
 * The three times of day the agenda greets a person by.
 *
 * Which hour belongs to which of them is the user's own setting and stays where
 * it is. The *words* are the bundle's: a greeting is a sentence, not a label, and
 * it has to be said in the language the rest of the app is said in.
 */
enum class Greeting {
    Morning,
    Afternoon,
    Evening,
}

/**
 * The agenda's greeting, in the app's language.
 *
 * A port rather than a call to the resource system, so that the code which
 * chooses the hour does not also choose the language — and so that a test can say
 * which greeting a given hour produces without the process's locale deciding
 * what the words are.
 *
 * The environment is an argument rather than a detail. The language the app is
 * in is the one the resource environment carries, and that is the composition's
 * environment: a caller that read the process's locale instead would read a
 * language the rest of the screen is not in. See
 * `docs/decisions/2026-12-12-the-app-reads-its-words-in-one-environment.md`.
 */
fun interface GreetingLocalizer {
    suspend fun localize(
        greeting: Greeting,
        environment: ResourceEnvironment,
    ): String
}

/**
 * The greeting the resource bundle holds.
 *
 * The suspend twin of `stringResource`: the greeting is written when the clock
 * crosses an hour boundary, which happens outside any composition, and a
 * composition that reads it later is given the environment to read it in.
 */
object BundleGreetingLocalizer : GreetingLocalizer {
    override suspend fun localize(
        greeting: Greeting,
        environment: ResourceEnvironment,
    ): String =
        getString(
            environment,
            when (greeting) {
                Greeting.Morning -> Res.string.good_morning
                Greeting.Afternoon -> Res.string.good_afternoon
                Greeting.Evening -> Res.string.good_evening
            },
        )
}
