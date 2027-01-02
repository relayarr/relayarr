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
                if (!greeting.startsWith("200") && !greeting.startsWith("201")) {
                    // A Usenet server that won't have it (too many connections, say) answers 400 or 502, with why.
                    val refused = Regex("^[45]\\d\\d ").containsMatchIn(greeting)
                    return@withContext Checked(false, if (refused) "Couldn't connect to ${server.host}. It says: ${greeting.take(SAID_MAX)}" else "That isn't a Usenet server. Check the address and port.")
                }
                if (server.username.isNullOrBlank()) {
                    send("QUIT")
                    return@withContext Checked(true, "Connected to ${server.host}. Enter your username and password to test them too.")
                }
                var answer = send("AUTHINFO USER ${server.username}")
                if (answer.startsWith("381")) answer = send("AUTHINFO PASS ${server.password.orEmpty()}")
                send("QUIT")
                when {
                    answer.startsWith("281") -> Checked(true, "Connected and signed in to ${server.host}.")
                    answer.startsWith("481") || answer.startsWith("482") -> Checked(false, "${server.host} didn't accept that username and password.")
                    answer.startsWith("502") -> Checked(false, "Couldn't sign in to ${server.host}. Your account may be inactive, or already using all its connections.")
                    else -> Checked(false, "Couldn't sign in to ${server.host}. It says: ${answer.take(SAID_MAX)}")
                }
            }
        } catch (e: java.net.UnknownHostException) {
            Checked(false, "Can't find ${server.host}. Check the address.")
        } catch (e: javax.net.ssl.SSLException) {
            Checked(false, "Couldn't connect securely to ${server.host} on port ${server.port}. Check the port, or turn off Secure connection.")
        } catch (e: java.io.IOException) {
            Checked(false, "Can't reach ${server.host} on port ${server.port}. Check the address and port.")
        }
    }

    /**
     * [indexer] tested by [prowlarr] (Relayarr's own, running) as Prowlarr will use it, from its own list's entry; else,
     * with a [IndexerSettings.url], by its Newznab API directly.
     */
    suspend fun indexer(indexer: IndexerSettings, prowlarr: ApiClient?): Checked {
        if (indexer.apiKey.isBlank()) return Checked(false, "Enter the indexer's API key. It's on your account page on its website.")
        if (prowlarr != null) {
            val list = try {
                prowlarr.get("/api/v1/indexer/schema").arr()
            } catch (e: Exception) {
                null
            }
            val schema = list?.firstOrNull { it["name"].str().equals(indexer.name, ignoreCase = true) }?.jsonObject
            // Prowlarr adds an indexer only by a name in its list, whatever its address: a test of the address would pass for nothing.
            if (schema == null && !list.isNullOrEmpty()) {
                return Checked(false, "${indexer.name} isn't in the list of indexers. Choose one from the list, or enter Generic Newznab as its name, and its address.")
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
                    Checked(true, "Connected to ${indexer.name}.")
                } catch (e: ApiException) {
                    // Prowlarr says why in its own words (its validation failures, already read out): a key turned
                    // down said plainly, anything else as it says it.
                    val why = e.said.trim()
                    Checked(
                        false,
                        when {
                            Regex("(?i)api ?key|credential|unauthori[sz]ed|forbidden").containsMatchIn(why) -> "${indexer.name} didn't accept the API key. Check it on your ${indexer.name} account page."
                            why.isNotEmpty() && '<' !in why -> "Couldn't connect to ${indexer.name}. It says: $why"
                            else -> "Couldn't connect to ${indexer.name}. Check the API key and try again."
                        },
                    )
                } catch (e: Exception) {
                    Checked(false, "Couldn't test ${indexer.name}. Try again.")
                }
            }
        }
        val url = indexer.url?.takeIf { it.isNotBlank() }?.trimEnd('/')
            ?: return Checked(false, if (prowlarr == null) "Can't test ${indexer.name} until Prowlarr is running. You can save it without testing." else "Couldn't test ${indexer.name}. Try again.")
        return try {
            val text = withTimeoutOrNull(TIMEOUT) {
                http.get("$url/api") {
                    url { parameters.append("t", "search"); parameters.append("q", "test"); parameters.append("limit", "1"); parameters.append("apikey", indexer.apiKey) }
                }.bodyAsText()
            } ?: return Checked(false, "Can't reach ${indexer.name}. Check its address.")
            val error = Regex("""<error[^>]*code="(\d+)"[^>]*description="([^"]*)"""").find(text)
            when {
                error?.groupValues?.get(1) == "100" -> Checked(false, "${indexer.name} didn't accept the API key.")
                error != null -> Checked(false, "Couldn't connect to ${indexer.name}. It says: ${error.groupValues[2]}")
                "<rss" in text || "<channel" in text -> Checked(true, "Connected to ${indexer.name}.")
                else -> Checked(false, "That address isn't an indexer's. Check it and try again.")
            }
        } catch (e: Exception) {
            Checked(false, "Can't reach ${indexer.name}. Check its address.")
        }
    }

    /** One of the household's apps at [url], asked with [apiKey]. */
    suspend fun app(app: OwnApp, url: String, apiKey: String): Checked {
        val base = url.trim().trimEnd('/')
        if (!base.startsWith("http://") && !base.startsWith("https://")) return Checked(false, "Enter the whole address, like http://192.168.1.20:${app.port}.")
        if (apiKey.isBlank()) return Checked(false, "Enter ${app.title}'s API key. ${keyWhere(app)}")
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
                        version == null -> Checked(false, notIts(app))
                        "\"queue\"" !in queue -> Checked(false, keyRefused(app))
                        else -> Checked(true, "Connected to SABnzbd $version.")
                    }
                } else {
                    val api = if (app == OwnApp.PROWLARR) "v1" else "v3"
                    val response = http.get("$base/api/$api/system/status") { header("X-Api-Key", apiKey) }
                    when (response.status.value) {
                        200 -> Checked(true, "Connected to ${app.title} ${relayarr.protocol.ProtocolJson.parseToJsonElement(response.bodyAsText()).jsonObject["version"].str().orEmpty()}.".replace(" .", "."))
                        401 -> Checked(false, keyRefused(app))
                        // Starting, or failing behind a proxy: the address may well be right.
                        in 500..599 -> Checked(false, cantReach(app))
                        else -> Checked(false, notIts(app))
                    }
                }
            } ?: Checked(false, cantReach(app))
        } catch (e: Exception) {
            Checked(false, cantReach(app))
        }
    }

    companion object {
        private const val TIMEOUT_MS = 10_000
        private val TIMEOUT = 10.seconds
        private const val SAID_MAX = 80

        /** One wording for each thing that can be wrong with an app of the household's, wherever it's said. */
        fun cantReach(app: OwnApp) = "Can't reach your ${app.title}. Check that it's running and the address is right."
        private fun notIts(app: OwnApp) = "That address isn't ${app.title}'s. Check it and try again."
        private fun keyRefused(app: OwnApp) = "${app.title} $KEY_REFUSED. ${keyWhere(app)}"

        /** In what [app] says of a key that's wrong: the key's the trouble, not the address. */
        const val KEY_REFUSED = "didn't accept the API key"

        /** Where the household copies [app]'s API key from, in its own page. */
        fun keyWhere(app: OwnApp): String = when (app) {
            OwnApp.SABNZBD -> "It's in SABnzbd under Config › General › Security › API Key."
            else -> "It's in ${app.title} under Settings › General › Security › API Key."
        }
    }
}
