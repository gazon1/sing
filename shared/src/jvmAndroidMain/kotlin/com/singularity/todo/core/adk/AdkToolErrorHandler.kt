package com.singularity.todo.core.adk

import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.callbacks.OnToolErrorCallback
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.FunctionTool
import com.google.adk.kt.tools.ToolContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerializationException

/**
 * What a failed tool call looks like to the model, in ADK's own error callback.
 *
 * ## Why this is ADK's
 *
 * A tool that fails is not an accident of the transport: it is the model being told that its
 * call did not work, and the shape of that answer belongs to the runtime that makes the call.
 * ADK catches the failure, asks this callback what to say, and sends the answer to the model
 * as the result of the call — so the model can try again, with better arguments.
 *
 * ## The two answers
 *
 * - the arguments did not fit the tool — the model sent something the tool cannot read, and
 *   the answer names the tool and points at the description;
 * - the tool failed — the tool itself broke, and the answer says so.
 *
 * The wording is the app's own, unchanged: a tool that fails under ADK fails the way it failed
 * before, and the model is told the same thing about it.
 */
internal class AdkToolErrorHandler : OnToolErrorCallback {
    override suspend fun call(
        context: ToolContext,
        tool: BaseTool,
        args: Map<String, Any?>,
        error: Throwable,
    ): CallbackChoice<Unit, Map<String, Any?>> {
        // ADK already rethrows direct cancellation, but a wrapped cancellation or a timeout
        // from inside a tool can reach the error callback.
        generateSequence(error) { it.cause }.filterIsInstance<CancellationException>().firstOrNull()?.let { throw it }
        currentCoroutineContext().ensureActive()
        val diagnostic = message(tool.name, error)
        currentCoroutineContext().ensureActive()
        return CallbackChoice.Break(mapOf(FunctionTool.ERROR_KEY to diagnostic))
    }

    private fun message(
        toolName: String,
        error: Throwable,
    ): String =
        when (error) {
            is SerializationException,
            is IllegalArgumentException,
            -> {
                "The arguments did not fit the tool \"$toolName\" (${error.message}). " +
                    "Check the argument names and the allowed values in the tool's description."
            }

            else -> {
                "The tool failed: ${error.message ?: error::class.simpleName}"
            }
        }
}
