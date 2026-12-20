package com.singularity.todo.core.llm.contract

/**
 * The conversation a turn belongs to: its name, and what was said in it so far.
 *
 * ## What it is for
 *
 * Two things, both of them the app's:
 *
 * - [id] is the name of the conversation. The runtime remembers the conversation by it, so
 *   the second turn of a conversation is the same conversation and not a new one.
 * - [history] is what was said in it. It is the app's own transcript, and it is what the
 *   conversation is restored from when the runtime's memory is empty — after the app was
 *   restarted, for instance. It contains text messages, without the previous ADK tool events.
 *   Room persists the local transcript and can transfer it through a backup. Ordinary sync
 *   does not transfer chat history.
 *
 * ## Why the history travels with the session
 *
 * A runtime that keeps the conversation in its own memory loses it when the process dies.
 * The app's transcript does not: it is written down, and the app is what writes it down.
 * So the app hands the runtime both — the name of the conversation and the words of it —
 * and the runtime uses the words only where the name has nothing yet.
 */
data class AgentSession(val id: String, val history: List<ChatMessage> = emptyList())
