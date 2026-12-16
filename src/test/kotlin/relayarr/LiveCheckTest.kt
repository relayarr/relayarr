package relayarr

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import relayarr.pairing.certificateCheck
import java.net.URI
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Pairs with a running connector as Couchdog would and reads every core call, each answer checked against the
 * protocol's schemas. Only with `RELAYARR_LIVE_URL` set (its address); `RELAYARR_LIVE_HTTPS` (its https address) checks
 * its certificate's check against its page, and reads over https too, trusting that certificate alone.
 */
class LiveCheckTest {
    private val address = System.getenv("RELAYARR_LIVE_URL")
    private val https = System.getenv("RELAYARR_LIVE_HTTPS")

    @Test
    fun `a live connector answers as the protocol says`() = runBlocking {
        if (address == null) return@runBlocking
        val plain = HttpClient(OkHttp)
        val page = plain.get("$address/").bodyAsText()
        val code = Regex("""class=code>(\d{3}) (\d{3})<""").find(page)!!.let { it.groupValues[1] + it.groupValues[2] }
        val handshake = plain.get("$address/couchdog/source").bodyAsText()
        Schemas.check("handshake.json", handshake)
        println("handshake: $handshake")
        val keys = Json.parseToJsonElement(handshake).jsonObject["sources"]!!.jsonArray.map { it.jsonObject["key"]!!.jsonPrimitive.content }

        var client = plain
        var base = address
        if (https != null) {
            val der = certificateOf(URI(https))
            val shown = Regex("""Certificate check <b class=code>([A-Z2-7]{8})<""").find(page)!!.groupValues[1]
            assertEquals(shown, certificateCheck(der), "the check Couchdog would show is the one the page shows")
            println("certificate check: $shown, as the page shows")
            client = pinnedClient(der)
            base = https
        }
        // From revision 5 a pairing names where it comes from (spec §5): this machine's address on the way to the connector.
        val here = java.net.DatagramSocket().use { it.connect(java.net.InetAddress.getByName(URI(base).host), 9); it.localAddress }
            .let { if (it is java.net.Inet6Address) "[${it.hostAddress}]" else it.hostAddress }
        val request = """{"code":"$code","couchdog":{"instance":"live-check","address":"http://$here:8787"},
            |"eventsToken":"${"e".repeat(40)}","sources":[${keys.joinToString { """{"key":"$it","sourceId":"live-$it"}""" }}],
            |"space":{"kind":"library","roots":["/data"]}}""".trimMargin()
        val answer = client.post("$base/couchdog/pair") {
            contentType(ContentType.Application.Json)
            setBody(request)
        }.bodyAsText()
        Schemas.check("pairing.json#/\$defs/Answer", answer)
        println("paired: ${answer.replace(Regex("\"token\":\"[^\"]+\""), "\"token\":\"…\"")}")
        val token = Json.parseToJsonElement(answer).jsonObject["token"]!!.jsonPrimitive.content
        val streams = Json.parseToJsonElement(answer).jsonObject["sources"]!!.jsonArray.associate {
            it.jsonObject["key"]!!.jsonPrimitive.content to it.jsonObject["stream"]!!.jsonPrimitive.content
        }

        suspend fun read(sourceId: String, path: String, schema: String): String {
            val text = client.get("$base/couchdog/v1/sources/$sourceId/$path") { bearerAuth(token) }.bodyAsText()
            Schemas.check(if ('.' in schema) schema else "calls.json#/\$defs/$schema", text)
            println("$sourceId/$path: ${text.take(300)}")
            return text
        }
        for (key in keys) {
            val id = "live-$key"
            val titles = Json.parseToJsonElement(read(id, "titles", "TitlePage")).jsonObject["titles"]!!.jsonArray
            assertTrue(titles.isNotEmpty(), "$key keeps something")
            val first = titles.first().jsonObject
            val titleId = first["id"]!!.jsonPrimitive.int
            read(id, "titles/$titleId", "types.json#/\$defs/Title")
            read(id, "titles?ids=" + first["ids"].toString().encodeURLParameter(), "Titles")
            val episodes = Json.parseToJsonElement(read(id, "titles/$titleId/episodes?pictures=true", "Episodes")).jsonObject["episodes"]!!.jsonArray
            episodes.firstOrNull()?.let { read(id, "episodes/${it.jsonObject["id"]!!.jsonPrimitive.int}/show", "ShowOf") }
            read(id, "titles/$titleId/files", "Files")
            read(id, "disk", "Disk")
            read(id, "imports?since=" + "2020-01-01T00:00:00Z".encodeURLParameter(), "Imports")
            read(id, "upcoming?from=2026-01-01T00:00:00Z&to=2027-12-31T00:00:00Z", "UpcomingList")
            read(id, "health", "Health")
            read(id, "events?stream=${streams[key]}&after=0", "EventPage")
        }
        client.delete("$base/couchdog/pair") { bearerAuth(token) }
        Unit
    }

    private fun certificateOf(uri: URI): ByteArray {
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(TrustAny), null) }
        (ssl.socketFactory.createSocket(uri.host, uri.port) as SSLSocket).use { socket ->
            socket.startHandshake()
            return (socket.session.peerCertificates.first() as X509Certificate).encoded
        }
    }

    private fun pinnedClient(der: ByteArray): HttpClient {
        val trust = object : X509TrustManager {
            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
                if (!chain.first().encoded.contentEquals(der)) throw java.security.cert.CertificateException("not the pinned one")
            }
            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        return HttpClient(OkHttp) {
            engine {
                config {
                    sslSocketFactory(ssl.socketFactory, trust)
                    hostnameVerifier { _, _ -> true }
                }
            }
        }
    }

    private object TrustAny : X509TrustManager {
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) = Unit
        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}
