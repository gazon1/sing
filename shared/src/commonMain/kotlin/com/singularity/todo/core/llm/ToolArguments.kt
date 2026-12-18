@file:Suppress(
    // A provider that sends arguments which are not JSON has made a mistake, and the
    // mistake is turned into bad arguments on purpose: the caller has a way of saying
    // that, and the details of the provider's mistake are not the app's business.
    "SwallowedException",
)

package com.singularity.todo.core.llm

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull

/**
 * The arguments of a tool call, as the provider wrote them.
 *
 * A provider that sends arguments which are not JSON has made a mistake, and the
 * caller knows what to do with them: they are bad arguments, and the transport says
 * so with [JsonNull]. Only that mistake is caught here.
 *
 * A fatal error — a `VirtualMachineError`, a `StackOverflowError`, a `LinkageError` —
 * is the JVM saying that the process is in trouble. It is not a provider's bad
 * arguments, and it has to reach the code that can deal with it instead of being
 * turned into an empty list of arguments that the model would call wrong.
 *
 * [parse] is the seam the tests use to say what the provider's answer looks like.
 */
internal fun parseToolArguments(
    raw: String,
    parse: (String) -> JsonElement,
): JsonElement =
    try {
        parse(raw)
    } catch (malformed: SerializationException) {
        JsonNull
    }
