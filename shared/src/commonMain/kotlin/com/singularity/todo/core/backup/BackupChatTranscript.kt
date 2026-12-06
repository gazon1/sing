package com.singularity.todo.core.backup

/**
 * The transcript of one payload, checked before a word of it is written.
 *
 * ## Why the archive is checked at all
 *
 * A payload that says the same thing twice is a payload that cannot be
 * written. The transcript of a conversation holds one message per place, and
 * one row per id — and the importer resolves such a collision by taking the
 * row that stands in the way out. That is the right thing to do for a
 * transcript the account already holds, and the wrong thing to do for a
 * transcript the archive carries twice: the second message takes the place of
 * the first, the first is deleted, and the restore succeeds without saying
 * that a message of the archive was lost on the way in.
 *
 * The database does not catch it. The unique index on
 * `(conversation_id, position)` holds — the importer took the row out before
 * it wrote the next one — so the constraint is satisfied and the archive's
 * words are gone.
 *
 * ## Why the check is per payload
 *
 * A chain is a base and the changes that follow it, and a change carries a
 * message the base already carries: that is what a change *is*. The same id
 * in two payloads of one chain is an update, and the check must not read it
 * as a contradiction. The check is therefore over one payload at a time —
 * the base on its own, and every change on its own.
 *
 * ## What is checked
 *
 * - the ids of the conversations are unique;
 * - the ids of the messages are unique;
 * - the places of the messages are unique within their conversation;
 * - the role of every message is a role this build knows.
 *
 * The conversation a message hangs off is not checked here — it takes the
 * database to answer, and it lives with the importer, where the database is.
 */
internal fun validateChatTranscript(payload: BackupPayload) {
    // The role is read here as well, so that a name this build does not know
    // is refused before the first row of the payload is written — the same
    // rule the role has on its own, at the place where the whole payload is
    // checked.
    for (message in payload.chatMessages) {
        message.role.readRole()
    }
    val problem = chatTranscriptProblem(payload)
    if (problem != null) {
        throw BackupPayloadError.InvalidChatTranscript(problem)
    }
}

/**
 * What is wrong with the transcript of this payload, if anything is.
 *
 * The first thing that is wrong is the one that is said: a payload that
 * contradicts itself in three ways is still one damaged archive, and the
 * person restoring needs the reason, not the list of reasons.
 */
private fun chatTranscriptProblem(payload: BackupPayload): String? {
    val conversationIds = mutableSetOf<String>()
    for (conversation in payload.chatConversations) {
        if (!conversationIds.add(conversation.id)) {
            return "the conversation '${conversation.id}' is carried twice"
        }
    }
    val messageIds = mutableSetOf<String>()
    val places = mutableSetOf<Pair<String, Int>>()
    for (message in payload.chatMessages) {
        if (!messageIds.add(message.id)) {
            return "the message '${message.id}' is carried twice"
        }
        val place = message.conversationId to message.position
        if (!places.add(place)) {
            return "two messages stand at the place '${message.position}' of the conversation " +
                "'${message.conversationId}' — a transcript holds one message per place"
        }
    }
    return null
}
