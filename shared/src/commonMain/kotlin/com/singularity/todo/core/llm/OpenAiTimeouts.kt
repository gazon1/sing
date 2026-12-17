package com.singularity.todo.core.llm

import com.aallam.openai.api.http.Timeout
import kotlin.time.Duration.Companion.seconds

/**
 * The network limits of the OpenAI-compatible endpoints the app talks to.
 *
 * The limits live here, in one place, because they are a product decision and not a
 * detail of one call site: the transport that answers the model and the catalogue
 * that lists the models are two different conversations with the same endpoint, and
 * they do not have the same patience.
 *
 * ## What the two policies are
 *
 * [completion] serves the model itself. It has no deadline for the whole answer — a
 * streamed answer may legitimately run for minutes, and a deadline on the whole
 * request would cut it off mid-sentence. What it does have is a limit on the
 * *silence*: the socket limit expires when the endpoint stops sending, so a dead
 * connection ends the wait instead of hanging it.
 *
 * [catalog] serves the settings screen, which asks one short question and shows the
 * answer. There the whole request is bounded, because the user is waiting for a list
 * and a list that takes a minute is a list that is not coming.
 */
internal object OpenAiTimeouts {
    /** How long the connection to the endpoint may take. */
    private val CONNECT_TIMEOUT = 10.seconds

    /** How long the endpoint may stay silent before the wait is given up. */
    private val SOCKET_TIMEOUT = 60.seconds

    /** How long the whole model list may take. */
    private val CATALOG_REQUEST_TIMEOUT = 15.seconds

    /**
     * The limits of the transport that answers the model.
     *
     * - connect: the endpoint has to answer the handshake in this long;
     * - socket: the endpoint has to send *something* in this long — the limit on the
     *   silence between the fragments of a streamed answer, not on the answer itself;
     * - request: none, on purpose. A total deadline would be a deadline on the
     *   generation, and a generation is not instant.
     *
     * The socket limit is a limit on the *silence*, not on the whole operation: a
     * generation that keeps sending for five minutes is a generation that is working.
     * How long the whole AI operation may take is a product decision that has not been
     * made yet, and it belongs above this transport, not inside it.
     */
    val completion: Timeout =
        Timeout(
            request = null,
            connect = CONNECT_TIMEOUT,
            socket = SOCKET_TIMEOUT,
        )

    /**
     * The limits of the model catalogue.
     *
     * These are the limits the model list had before the OpenAI client took it over:
     * the settings screen asks the question while the user waits, so a slow endpoint
     * must not leave it spinning.
     */
    val catalog: Timeout =
        Timeout(
            request = CATALOG_REQUEST_TIMEOUT,
            connect = CONNECT_TIMEOUT,
            socket = null,
        )
}
