package com.singularity.todo.sync.ingress

import com.singularity.todo.core.sync.binary.SyncBinaryPaths
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentLength
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream

/**
 * The largest request body the ingress accepts, in bytes.
 *
 * ## Why there is a number at all
 *
 * The ingress is a public door, and a door that reads whatever it is given
 * is a door that can be made to run out of memory: a caller that streams a
 * body of any size makes the service hold all of it in the heap before the
 * first byte of it is looked at. The `Authorization` check does not help -
 * the header is checked, but it is checked for PRESENCE, and a caller can
 * present a non-empty header of its own.
 *
 * ## Why this number
 *
 * A push is the only request that carries documents, and the client sends at
 * most `PUSH_BATCH_SIZE` (100) patches in one of them. Four megabytes holds
 * a full batch of ordinary documents with room to spare - a note, a task and
 * their fields are kilobytes, not megabytes - and it is small enough that a
 * flood of oversized requests cannot take the heap down. The pull, the
 * snapshot and the health requests are a few bytes each.
 *
 * The number lives here, in one place, because a limit that is written in
 * two places is a limit that will be changed in one of them.
 */
internal const val MAX_REQUEST_BODY_BYTES: Int = 4 * 1024 * 1024

/**
 * The request body was larger than the ingress accepts.
 *
 * The caller sent too much, so the answer is 413 and the database is never
 * asked: a body this size is refused before a single byte of it is decoded.
 */
internal class RequestBodyTooLargeException(val limit: Int) :
    RuntimeException("The request body is larger than the $limit bytes this endpoint accepts.")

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
 * A request whose body is larger than [MAX_REQUEST_BODY_BYTES] is refused
 * with 413, and the refusal happens before the body is decoded and before the
 * database is called: a body this size is not going to be applied, so there
 * is nothing to ask the database about it.
 *
 * ## What the routes do not log
 *
 * Nothing. No payload, no header, no token. The ingress sees documents, and
 * a document is the user's data; the logs of a sync service are the one place
 * that data ends up copied somewhere nobody chose.
 *
 * ## What the routes answer
 *
 * A CODE, from the closed list in [SyncIngressCode] - never a sentence and
 * never the text of an exception. Everything the ingress says goes over the
 * wire to whoever sent the request, so what it says is a stable identifier
 * and nothing about the inside of the server.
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
            SyncIngressCode.UNAUTHORIZED,
        )
        return
    }
    val body =
        try {
            readBody(MAX_REQUEST_BODY_BYTES)
        } catch (e: CancellationException) {
            // A cancelled request is not a bad request: the caller is gone,
            // and the coroutine must end the way it was told to end.
            throw e
        } catch (e: RequestBodyTooLargeException) {
            // The caller sent more than this endpoint accepts. The database is
            // not called: the body is never decoded, so nothing can be applied
            // from it, and asking would only spend the database's time.
            respond(
                HttpStatusCode.PayloadTooLarge,
                SyncIngressCode.BODY_TOO_LARGE,
            )
            return
        } catch (e: Exception) {
            respond(HttpStatusCode.BadRequest, SyncIngressCode.UNREADABLE_REQUEST)
            return
        }
    try {
        respondBytes(action(body, authorization), PROTOBUF)
    } catch (e: CancellationException) {
        throw e
    } catch (e: SyncIngressFailure) {
        respond(HttpStatusCode.fromValue(e.status), e.code)
    } catch (e: Exception) {
        // The backend failed in a way the codec did not name. The caller is
        // told the exchange failed, and nothing else: the detail stays in
        // the server's own hands.
        respond(HttpStatusCode.BadGateway, SyncIngressCode.BACKEND_FAILED)
    }
}

/**
 * Reads the body, and refuses to read more than [limit] bytes of it.
 *
 * ## Why the body is read by hand
 *
 * `receive<ByteArray>()` reads the whole body into memory and trusts the
 * caller to be reasonable. This door has no such trust: the body is read in
 * chunks, and the reading stops at the limit.
 *
 * ## Why the declared length is only a shortcut
 *
 * A `Content-Length` header is the caller's own claim about the size of the
 * body, and a claim can be a lie - a chunked request has no length at all.
 * So the header is used to refuse a request early, and the bytes that were
 * really read are counted as well: a request that understates its size is
 * stopped by the counter, not by the header.
 *
 * @throws RequestBodyTooLargeException when the body is larger than [limit].
 * @throws CancellationException when the caller goes away mid-body; the
 *   cancellation is the caller's answer and is not turned into a status.
 */
internal suspend fun readBodyWithinLimit(
    channel: ByteReadChannel,
    limit: Int,
): ByteArray {
    val body = ByteArrayOutputStream()
    val chunk = ByteArray(READ_CHUNK_BYTES)
    var finished = false
    while (!finished) {
        val read = channel.readAvailable(chunk, 0, chunk.size)
        when {
            // The body is over: the rest of it is not wanted, and the
            // connection stops carrying it.
            read < 0 -> {
                finished = true
            }

            read > 0 -> {
                body.write(chunk, 0, read)
                if (body.size() > limit) {
                    val tooLarge = RequestBodyTooLargeException(limit)
                    channel.cancel(tooLarge)
                    throw tooLarge
                }
            }
        }
    }
    return body.toByteArray()
}

/**
 * The body of a request, read within [limit] bytes.
 *
 * The declared length is checked first, so a request that says it is too big
 * is refused without its body being read at all; the bytes are counted as
 * well, so a request that understates its size is stopped anyway.
 */
private suspend fun ApplicationCall.readBody(limit: Int): ByteArray {
    val declared = request.contentLength()
    if (declared != null && declared > limit) {
        throw RequestBodyTooLargeException(limit)
    }
    return readBodyWithinLimit(receiveChannel(), limit)
}

/** How much of the body is held in memory at a time. */
private const val READ_CHUNK_BYTES: Int = 8 * 1024

/**
 * The content type of a Protobuf body.
 *
 * The same string the client sends, so that the two halves of the transport
 * agree on what a Protobuf body is.
 */
private val PROTOBUF: ContentType = ContentType.parse("application/x-protobuf")
