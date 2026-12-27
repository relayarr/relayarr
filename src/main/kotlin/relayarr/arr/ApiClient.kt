package relayarr.arr

import io.ktor.client.HttpClient
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.Parameters
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.http.isSuccess
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.time.Duration

/** One of the apps refused a call: [status], what it [said], and its whole [answer]. */
open class ApiException(val service: String, val status: Int, val said: String, val answer: String = "") : Exception("$service: HTTP $status $said")

/**
 * What answered at an app's address isn't its API (a sign-in page in front of it, the wrong address, an app still
 * starting): the app's fault, never the caller's.
 */
class NotItsApi(service: String, status: Int) : ApiException(service, status, "answered with what isn't its API")

/**
 * A thin JSON client for one of the apps (Sonarr, Radarr, Prowlarr), at [baseUrl] with its API key ([apiKey], sent as
 * `X-Api-Key`). Answers are untyped [JsonElement]s.
 */
class ApiClient(
    private val http: HttpClient,
    val name: String,
    val baseUrl: String,
    private val apiKey: String,
) {
    suspend fun get(path: String, vararg params: Pair<String, Any?>): JsonElement = call(HttpMethod.Get, path, params)

    /** [get], failing as not answering ([java.io.IOException]) when the app takes longer than [within]. */
    suspend fun getWithin(within: Duration, path: String, vararg params: Pair<String, Any?>): JsonElement =
        withTimeoutOrNull(within) { call(HttpMethod.Get, path, params) }
            ?: throw java.io.IOException("$name didn't answer within $within")

    suspend fun post(path: String, body: JsonElement? = null, vararg params: Pair<String, Any?>): JsonElement =
        call(HttpMethod.Post, path, params, body)

    /**
     * A POST of a form ([fields]), never in the address: what SABnzbd's API takes, so its key and a password never sit
     * in a URL that an error or a log could show.
     */
    suspend fun form(path: String, vararg fields: Pair<String, Any?>): JsonElement =
        call(HttpMethod.Post, path, emptyArray(), form = Parameters.build { fields.forEach { (k, v) -> if (v != null) append(k, v.toString()) } })

    suspend fun put(path: String, body: JsonElement?, vararg params: Pair<String, Any?>): JsonElement =
        call(HttpMethod.Put, path, params, body)

    suspend fun delete(path: String, body: JsonElement? = null, vararg params: Pair<String, Any?>): JsonElement =
        call(HttpMethod.Delete, path, params, body)

    private suspend fun call(
        method: HttpMethod,
        path: String,
        params: Array<out Pair<String, Any?>>,
        body: JsonElement? = null,
        form: Parameters? = null,
    ): JsonElement {
        val response = http.request(baseUrl.trimEnd('/') + path) {
            this.method = method
            header("X-Api-Key", apiKey)
            header("Accept", "application/json")
            // Percent-encode values (spaces as %20, not '+'): the apps reject '+' as a reserved character, which
            // breaks every multi-word search.
            params.forEach { (k, v) ->
                if (v != null) url.encodedParameters.append(k.encodeURLParameter(), v.toString().encodeURLParameter())
            }
            if (body != null) {
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }
            if (form != null) setBody(FormDataContent(form))
        }
        val text = response.bodyAsText()
        if (!response.status.isSuccess()) throw ApiException(name, response.status.value, said(text), text)
        if (text.isBlank()) return JsonNull
        return try {
            Json.parseToJsonElement(text)
        } catch (e: SerializationException) {
            throw NotItsApi(name, response.status.value)
        }
    }
}

/**
 * What an app's refusal says: the messages of its validation errors (`[{"errorMessage": …}]`) or its `message`, else
 * the start of its answer.
 */
private fun said(text: String): String {
    val json = runCatching { Json.parseToJsonElement(text) }.getOrNull()
    val messages = json.arr().mapNotNull { it["errorMessage"].str() }.ifEmpty { listOfNotNull(json["message"].str()) }
    return messages.joinToString("; ").ifEmpty { text.take(ERROR_SHOWN) }
}

private const val ERROR_SHOWN = 300

// Small helpers for reading untyped JSON.
fun JsonElement?.obj(): JsonObject? = this as? JsonObject
fun JsonElement?.arr(): List<JsonElement> = (this as? JsonArray) ?: emptyList()
operator fun JsonElement?.get(key: String): JsonElement? = (this as? JsonObject)?.get(key)
fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.takeIf { it.isString || it.toString() != "null" }?.content
fun JsonElement?.int(): Int? = (this as? JsonPrimitive)?.intOrNull
fun JsonElement?.long(): Long? = (this as? JsonPrimitive)?.longOrNull
fun JsonElement?.double(): Double? = (this as? JsonPrimitive)?.doubleOrNull
fun JsonElement?.bool(): Boolean? = (this as? JsonPrimitive)?.booleanOrNull
