package com.singularity.todo.sync.ingress

import com.singularity.todo.core.sync.binary.SyncBinaryPaths
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException

/**
 * The ingress's routes.
 *
 * ## One shape for all four
 *
 * Every route takes a Protobuf body and answers with a Protobuf body, and
 * every route needs the caller's own credentials. The four differ only in
 * which message they carry, so they share one handler: a route that had its
 * own copy of "read the header, read the body, call the codec, answer" would
 * be four places where the answer's shape could differ.
 *
 * ## What the routes refuse
 *
 * A request without an `Authorization` header is refused with 401, and the
 * refusal happens BEFORE the body is read. An unauthenticated caller must not
 * be able to make the service spend work on its behalf.
 *
 * ## What the routes do not log
 *
 * Nothing. No payload, no header, no token. The ingress sees documents, and
 * a document is the user's data; the logs of a sync service are the one place
 * that data ends up copied somewhere nobody chose.
 */
fun Application.syncIngressRoutes(codec: SyncIngressCodec) {
    routing {
        post(SyncBinaryPaths.PUSH) { call.answer(codec::push) }
        post(SyncBinaryPaths.PULL) { call.answer(codec::pull) }
        post(SyncBinaryPaths.SNAPSHOT) { call.answer(codec::snapshot) }
        post(SyncBinaryPaths.HEALTH) { call.answer(codec::health) }
    }
}

/**
 * The one handler: the caller's credentials, the body, the codec's answer.
 */
@Suppress("TooGenericExceptionCaught", "SwallowedException")
private suspend fun ApplicationCall.answer(action: suspend (ByteArray, String) -> ByteArray) {
    val authorization = request.headers[HttpHeaders.Authorization]
    if (authorization.isNullOrBlank()) {
        respond(
            HttpStatusCode.Unauthorized,
            "This endpoint requires the caller's own credentials.",
        )
        return
    }
    val body =
        try {
            receive<ByteArray>()
        } catch (e: CancellationException) {
            // A cancelled request is not a bad request: the caller is gone,
            // and the coroutine must end the way it was told to end.
            throw e
        } catch (e: Exception) {
            respond(HttpStatusCode.BadRequest, "The request body could not be read.")
            return
        }
    try {
        respondBytes(action(body, authorization), PROTOBUF)
    } catch (e: CancellationException) {
        throw e
    } catch (e: SyncIngressFailure) {
        respond(HttpStatusCode.fromValue(e.status), e.message ?: "The request failed.")
    } catch (e: Exception) {
        // The backend failed in a way the codec did not name. The caller is
        // told the exchange failed, and nothing else: the detail stays in
        // the server's own hands.
        respond(HttpStatusCode.BadGateway, "The sync backend failed.")
    }
}

/**
 * The content type of a Protobuf body.
 *
 * The same string the client sends, so that the two halves of the transport
 * agree on what a Protobuf body is.
 */
private val PROTOBUF: ContentType = ContentType.parse("application/x-protobuf")
