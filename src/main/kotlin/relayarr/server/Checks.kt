package relayarr.server

import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import relayarr.apps.OwnApp
import relayarr.arr.ApiClient
import relayarr.arr.ApiException
import relayarr.arr.arr
import relayarr.arr.get
import relayarr.arr.int
import relayarr.arr.str
import relayarr.settings.IndexerSettings
import relayarr.settings.UsenetSettings
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocketFactory
import kotlin.time.Duration.Companion.seconds

/** A test's outcome, as the page shows it inside its box: whether it worked, and one sentence. */
@kotlinx.serialization.Serializable
data class Checked(val ok: Boolean, val said: String)

/**
 * The page's "Test" buttons: a Usenet provider signed in to over NNTP (no download), an indexer through Relayarr's own
 * Prowlarr (Prowlarr's own test of it) or by its Newznab API, and one of the household's apps by its key.
 */
class Checks(private val http: HttpClient) {
    /** Signs in to the provider as SABnzbd would, then says goodbye: greeting 200/201, then AUTHINFO answered 281. */
    suspend fun usenet(server: UsenetSettings): Checked = withContext(Dispatchers.IO) {
        try {
            val plain = Socket().apply { soTimeout = TIMEOUT_MS; connect(InetSocketAddress(server.host, server.port), TIMEOUT_MS) }
            val socket = if (server.ssl) (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(plain, server.host, server.port, true) else plain
            socket.use {
                val reader = BufferedReader(InputStreamReader(it.getInputStream(), Charsets.ISO_8859_1))
                val writer = PrintWriter(it.getOutputStream(), true)
                fun send(line: String): String { writer.print("$line\r\n"); writer.flush(); return reader.readLine().orEmpty() }
                val greeting = reader.readLine().orEmpty()
                if (!greeting.startsWith("200") && !greeting.startsWith("201")) return@withContext Checked(false, "The server answered, but not as a Usenet server does: ${greeting.take(80)}")
                if (server.username.isNullOrBlank()) {
                    send("QUIT")
                    return@withContext Checked(true, "Connected to ${server.host}. No username given, so the sign-in wasn't tried.")
                }
                var answer = send("AUTHINFO USER ${server.username}")
                if (answer.startsWith("381")) answer = send("AUTHINFO PASS ${server.password.orEmpty()}")
                send("QUIT")
                when {
                    answer.startsWith("281") -> Checked(true, "Connected and signed in to ${server.host}.")
                    answer.startsWith("481") || answer.startsWith("482") -> Checked(false, "${server.host} turned down the username or password.")
                    answer.startsWith("502") -> Checked(false, "${server.host} refused the sign-in: the account may be inactive or out of connections.")
                    else -> Checked(false, "${server.host} answered the sign-in unexpectedly: ${answer.take(80)}")
                }
            }
        } catch (e: java.net.UnknownHostException) {
            Checked(false, "No server called ${server.host} was found. Check the address.")
        } catch (e: javax.net.ssl.SSLException) {
            Checked(false, "${server.host} didn't take a secure connection on port ${server.port}. Check the port, or turn SSL off.")
        } catch (e: java.io.IOException) {
            Checked(false, "${server.host} didn't answer on port ${server.port}. Check the address and port.")
        }
    }

    /**
     * [indexer] tested by [prowlarr] (Relayarr's own, running) as Prowlarr will use it, from its own list's entry; else,
     * with a [IndexerSettings.url], by its Newznab API directly.
     */
    suspend fun indexer(indexer: IndexerSettings, prowlarr: ApiClient?): Checked {
        if (indexer.apiKey.isBlank()) return Checked(false, "Give the indexer's API key, from your account page on its site.")
        if (prowlarr != null) {
            val schema = try {
                prowlarr.get("/api/v1/indexer/schema").arr().firstOrNull { it["name"].str().equals(indexer.name, ignoreCase = true) }?.jsonObject
            } catch (e: Exception) {
                null
            }
            if (schema != null) {
                val fields = schema["fields"].arr().map { f ->
                    val name = f["name"].str()
                    val value = when (name) {
                        "apiKey" -> JsonPrimitive(indexer.apiKey)
                        "baseUrl" -> indexer.url?.takeIf { it.isNotBlank() }?.let(::JsonPrimitive) ?: f.jsonObject["value"] ?: JsonPrimitive("")
                        else -> f.jsonObject["value"] ?: kotlinx.serialization.json.JsonNull
                    }
                    JsonObject(f.jsonObject + ("value" to value))
                }
                val body = JsonObject(schema + mapOf("fields" to kotlinx.serialization.json.JsonArray(fields), "name" to JsonPrimitive(indexer.name), "enable" to JsonPrimitive(true), "appProfileId" to JsonPrimitive(1)))
                return try {
                    prowlarr.post("/api/v1/indexer/test", body)
                    Checked(true, "${indexer.name} answered, and took the key.")
                } catch (e: ApiException) {
                    // Prowlarr says why in its own words (its validation failures, already read out): a key turned
                    // down said plainly, anything else as it says it.
                    val why = e.said.trim()
                    Checked(
                        false,
                        when {
                            Regex("(?i)api ?key|credential|unauthori[sz]ed|forbidden").containsMatchIn(why) -> "${indexer.name} turned down the API key. Check it on your account page there."
                            why.isNotEmpty() && '<' !in why -> "${indexer.name}: $why"
                            else -> "${indexer.name} didn't take the key, or didn't answer."
                        },
                    )
                } catch (e: Exception) {
                    Checked(false, "Relayarr's Prowlarr couldn't test ${indexer.name} just now. Try again in a moment.")
                }
            }
        }
        val url = indexer.url?.takeIf { it.isNotBlank() }?.trimEnd('/')
            ?: return Checked(false, if (prowlarr == null) "Relayarr's Prowlarr isn't running yet, so ${indexer.name} can't be tested. Try again once it is." else "Prowlarr doesn't know an indexer called ${indexer.name}: pick it from the list, or give its address.")
        return try {
            val text = withTimeoutOrNull(TIMEOUT) {
                http.get("$url/api") {
                    url { parameters.append("t", "search"); parameters.append("q", "test"); parameters.append("limit", "1"); parameters.append("apikey", indexer.apiKey) }
                }.bodyAsText()
            } ?: return Checked(false, "${indexer.name} didn't answer in time.")
            val error = Regex("""<error[^>]*code="(\d+)"[^>]*description="([^"]*)"""").find(text)
            when {
                error?.groupValues?.get(1) == "100" -> Checked(false, "${indexer.name} turned down the API key.")
                error != null -> Checked(false, "${indexer.name}: ${error.groupValues[2]}")
                "<rss" in text || "<channel" in text -> Checked(true, "${indexer.name} answered, and took the key.")
                else -> Checked(false, "That address answered, but not as a Newznab indexer does.")
            }
        } catch (e: Exception) {
            Checked(false, "${indexer.name} didn't answer at $url.")
        }
    }

    /** One of the household's apps at [url], asked with [apiKey]. */
    suspend fun app(app: OwnApp, url: String, apiKey: String): Checked {
        val base = url.trim().trimEnd('/')
        if (!base.startsWith("http://") && !base.startsWith("https://")) return Checked(false, "Give the address with http:// or https://, like http://${app.key}:${app.port}.")
        if (apiKey.isBlank()) return Checked(false, "Give ${app.title}'s API key: ${keyWhere(app)}")
        return try {
            withTimeoutOrNull(TIMEOUT) {
                if (app == OwnApp.SABNZBD) {
                    // Asked as a form, never with the key in the address (where an error's message would carry it).
                    suspend fun ask(mode: String) = http.submitForm("$base/api", io.ktor.http.parameters {
                        append("mode", mode); append("output", "json"); append("limit", "1"); append("apikey", apiKey)
                    }).bodyAsText()
                    val text = ask("version")
                    val version = runCatching { relayarr.protocol.ProtocolJson.parseToJsonElement(text).jsonObject["version"].str() }.getOrNull()
                    // SABnzbd answers its version to anyone: the key is checked by asking for its queue.
                    val queue = ask("queue")
                    when {
                        version == null -> Checked(false, "Something answered at $base, but not SABnzbd.")
                        "\"queue\"" !in queue -> Checked(false, "SABnzbd $version answered, but turned down the key. ${keyWhere(app)}")
                        else -> Checked(true, "Connected to SABnzbd $version.")
                    }
                } else {
                    val api = if (app == OwnApp.PROWLARR) "v1" else "v3"
                    val response = http.get("$base/api/$api/system/status") { header("X-Api-Key", apiKey) }
                    when (response.status.value) {
                        200 -> Checked(true, "Connected to ${app.title} ${relayarr.protocol.ProtocolJson.parseToJsonElement(response.bodyAsText()).jsonObject["version"].str().orEmpty()}.".replace(" .", "."))
                        401 -> Checked(false, "${app.title} turned down the key. ${keyWhere(app)}")
                        else -> Checked(false, "Something answered at $base, but not ${app.title} (HTTP ${response.status.value}).")
                    }
                }
            } ?: Checked(false, "${app.title} didn't answer at $base in time.")
        } catch (e: Exception) {
            Checked(false, "Nothing answered at $base. Check the address, and that Relayarr's container can reach it.")
        }
    }

    companion object {
        private const val TIMEOUT_MS = 10_000
        private val TIMEOUT = 10.seconds

        /** Where the household copies [app]'s API key from, in its own page. */
        fun keyWhere(app: OwnApp): String = when (app) {
            OwnApp.SABNZBD -> "It's in SABnzbd under Config › General › Security › API Key."
            else -> "It's in ${app.title} under Settings › General › Security › API Key."
        }
    }
}
