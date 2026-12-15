package relayarr.server

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import relayarr.protocol.ProtocolJson
import relayarr.protocol.Refusal
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Actions' idempotency keys (spec §6.4): within a pairing, a key and the call it was first sent with (method, path,
 * body compared as JSON), and the answer that call got, kept [KEPT_FOR] in `idempotency.json` ([folder]; in memory
 * alone without one). The same key with the same call gets that answer again and does nothing more; with another,
 * `idempotency_conflict`; while the first is still running, `in_progress`.
 */
class Idempotency(private val folder: Path? = null, private val clock: Clock = Clock.systemUTC()) {
    /** An answer as it was sent: its status and body. */
    @Serializable
    data class Answer(val status: Int, val body: String, val retryAfter: Long? = null)

    @Serializable
    private data class Entry(val scope: String, val key: String, val call: String, val at: String, val answer: Answer? = null)

    private val file = folder?.resolve("idempotency.json")
    private val entries: MutableList<Entry> =
        if (file != null && Files.exists(file)) ProtocolJson.decodeFromString(ListSerializer(Entry.serializer()), Files.readString(file)).toMutableList() else mutableListOf()

    /**
     * Runs [action] once for [key] within [scope] (a pairing), for the call [method] [path] with [body]; the answer it
     * gave, again, for the same call with the same key. An answer [keep] turns down (`not_ready`) isn't kept: the
     * same key then acts afresh.
     */
    suspend fun once(
        scope: String,
        key: String,
        method: String,
        path: String,
        body: String,
        keep: (Answer) -> Boolean = { true },
        action: suspend () -> Answer,
    ): Answer {
        val call = fingerprint(method, path, body)
        synchronized(this) {
            prune()
            val earlier = entries.firstOrNull { it.scope == scope && it.key == key }
            if (earlier != null) {
                if (!MessageDigest.isEqual(earlier.call.toByteArray(), call.toByteArray())) {
                    throw Refusal(HttpStatusCode.Conflict, "idempotency_conflict", "This key was used for another action.")
                }
                return earlier.answer ?: throw Refusal(HttpStatusCode.Conflict, "in_progress", "That's still being done: ask again shortly.")
            }
            entries += Entry(scope, key, call, clock.instant().toString())
        }
        val answer = try {
            action()
        } catch (e: Throwable) {
            synchronized(this) { entries.removeAll { it.scope == scope && it.key == key } }
            throw e
        }
        synchronized(this) {
            val at = entries.indexOfFirst { it.scope == scope && it.key == key }
            if (at >= 0) {
                if (keep(answer)) entries[at] = entries[at].copy(answer = answer) else entries.removeAt(at)
            }
            save()
        }
        return answer
    }

    private fun prune() {
        val oldest = clock.instant().minus(KEPT_FOR)
        entries.removeAll { runCatching { Instant.parse(it.at) }.getOrNull()?.isBefore(oldest) != false }
    }

    private fun save() {
        if (folder == null || file == null) return
        Files.createDirectories(folder)
        val temp = folder.resolve("idempotency.json.new")
        Files.deleteIfExists(temp)
        val ownerOnly = runCatching { PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")) }.getOrNull()
        if (ownerOnly == null || runCatching { Files.createFile(temp, ownerOnly) }.isFailure) Files.createFile(temp)
        Files.writeString(temp, ProtocolJson.encodeToString(ListSerializer(Entry.serializer()), entries.filter { it.answer != null }))
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun fingerprint(method: String, path: String, body: String): String {
        // Bodies compared as JSON: the same object however it's spaced or ordered.
        val json: JsonElement = if (body.isBlank()) JsonNull else runCatching { canonical(ProtocolJson.parseToJsonElement(body)) }.getOrElse { throw Refusal.badRequest("The body isn't JSON.") }
        val text = "$method $path $json"
        return MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun canonical(json: JsonElement): JsonElement = when (json) {
        is kotlinx.serialization.json.JsonObject -> kotlinx.serialization.json.JsonObject(json.toSortedMap().mapValues { canonical(it.value) })
        is kotlinx.serialization.json.JsonArray -> kotlinx.serialization.json.JsonArray(json.map(::canonical))
        else -> json
    }

    companion object {
        /** At least the spec's 24 hours. */
        val KEPT_FOR: Duration = Duration.ofHours(48)
        const val MAX_KEY = 64
    }
}
