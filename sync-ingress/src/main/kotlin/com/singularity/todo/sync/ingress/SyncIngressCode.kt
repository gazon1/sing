package com.singularity.todo.sync.ingress

/**
 * The codes the ingress answers with.
 *
 * ## Why a closed list
 *
 * Everything the ingress says to a caller goes over the wire, and the caller
 * is whoever sent the request. So the ingress says CODES, and the codes are
 * the ones below - the whole vocabulary of the service's answers, in one
 * place, where a reader can see it.
 *
 * A refusal used to answer with the text of the exception that raised it.
 * That text is not a vocabulary: it says whatever the failure happened to
 * say - a document type, a field name, a patch id, a number the caller sent -
 * and it changes with every line of the code that raised it. Answering with
 * it would make the answer depend on the inside of the server, and would let
 * a NEW refusal start describing that inside simply by being new.
 *
 * ## The list is closed
 *
 * A code that is not on the list is not answered with itself: it becomes
 * [REFUSED]. So the answer is always one of these, whatever raised it.
 *
 * ## Where the specific codes come from
 *
 * The four request refusals are the codes the protocol model itself raises -
 * `core.sync.binary` and `core.sync.SyncRpcPayload` - and the ingress test
 * pins them end to end, so a rename on that side fails here instead of
 * quietly turning a specific refusal into a generic one.
 */
internal object SyncIngressCode {
    /** The request carried no credentials. */
    const val UNAUTHORIZED = "sync.unauthorized"

    /** The body was larger than the ingress accepts. */
    const val BODY_TOO_LARGE = "sync.body_too_large"

    /** The body was not a message this endpoint accepts, or could not be read. */
    const val UNREADABLE_REQUEST = "sync.unreadable_request"

    /** The patch names a document type this build does not know. */
    const val UNKNOWN_DOCUMENT_TYPE = "sync.unknown_document_type"

    /** The patch names a field and says no operation for it. */
    const val MALFORMED_OPERATION = "sync.malformed_operation"

    /** The patch carries no logical clock and cannot be merged. */
    const val PATCH_WITHOUT_CLOCK = "sync.patch_without_clock"

    /** The request carries a document value the contract cannot read. */
    const val MALFORMED_VALUE = "sync.malformed_value"

    /** The backend answered with something that is not the answer this endpoint gives. */
    const val MALFORMED_ANSWER = "sync.malformed_answer"

    /** The backend answered with a status of its own. */
    const val BACKEND_REFUSED = "sync.backend_refused"

    /** The backend failed in a way the ingress did not name. */
    const val BACKEND_FAILED = "sync.backend_failed"

    /** A refusal whose reason is not one the ingress speaks. */
    const val REFUSED = "sync.refused"

    /** Every code the ingress may answer with. */
    val ALL: Set<String> =
        setOf(
            UNAUTHORIZED,
            BODY_TOO_LARGE,
            UNREADABLE_REQUEST,
            UNKNOWN_DOCUMENT_TYPE,
            MALFORMED_OPERATION,
            PATCH_WITHOUT_CLOCK,
            MALFORMED_VALUE,
            MALFORMED_ANSWER,
            BACKEND_REFUSED,
            BACKEND_FAILED,
            REFUSED,
        )

    /**
     * The code to answer with, for the code something raised.
     *
     * A code that is not on the list becomes [REFUSED]: the answer stays
     * inside the vocabulary the ingress may speak, whatever raised it.
     */
    fun of(code: String): String = if (code in ALL) code else REFUSED
}
