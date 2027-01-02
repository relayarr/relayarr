package relayarr.protocol

import io.ktor.http.HttpStatusCode

/**
 * A call answered with the protocol's `Error` (spec §6.6): [status], its [error] and, where it helps, [said] in words for
 * the person. [retryAfterSeconds] goes with `too_many`.
 */
class Refusal(
    val status: HttpStatusCode,
    val error: String,
    val said: String? = null,
    val retryAfterSeconds: Long? = null,
    /** With `gone` from `GET events` (revision 6, spec §7): the first event the stream still keeps. */
    val from: Long? = null,
    /** With `path_mismatch` (revision 11, spec §5): every folder Couchdog doesn't have. */
    val folders: Folders? = null,
) : Exception("${status.value} $error${said?.let { ": $it" } ?: ""}") {
    companion object {
        fun badRequest(said: String) = Refusal(HttpStatusCode.BadRequest, "bad_request", said)
        fun unknownSource(key: String) = Refusal(HttpStatusCode.BadRequest, "unknown_source", "This connector has no source \"$key\".")
        fun unauthorized() = Refusal(HttpStatusCode.Unauthorized, "unauthorized")
        fun wrongCode() = Refusal(HttpStatusCode.Unauthorized, "wrong_code", "That isn't the code this connector shows.")
        fun forbidden() = Refusal(HttpStatusCode.Forbidden, "forbidden")
        fun notFound(said: String? = null) = Refusal(HttpStatusCode.NotFound, "not_found", said)
        fun cannot(said: String) = Refusal(HttpStatusCode.Conflict, "cannot", said)
        fun cannotAdopt(said: String) = Refusal(HttpStatusCode.Conflict, "cannot_adopt", said)
        fun pathMismatch(said: String, folders: Folders) = Refusal(HttpStatusCode.Conflict, "path_mismatch", said, folders = folders)
        fun unknownStream() = Refusal(HttpStatusCode.Conflict, "unknown_stream")
        fun codeExpired() = Refusal(HttpStatusCode.Gone, "code_expired", "That code has expired: the connector shows a new one.")
        fun tooMany(retryAfterSeconds: Long) = Refusal(HttpStatusCode.TooManyRequests, "too_many", "Too many tries: wait a while.", retryAfterSeconds)
        fun unsupported() = Refusal(HttpStatusCode.NotImplemented, "unsupported")
        fun notReady(said: String) = Refusal(HttpStatusCode.ServiceUnavailable, "not_ready", said)
    }
}
