package relayarr.events

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import org.slf4j.LoggerFactory
import relayarr.pairing.Pairing
import relayarr.pairing.PairedSource
import relayarr.protocol.ProtocolJson
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Sends each stream's events to its Couchdog (spec §7): everything after what it took, in order, at most 100 at a time,
 * until it's taken. A delivery that fails (no answer, its token refused, not ready, any error but `unknown_stream`) is
 * tried again within [retry]; so is what a batch taken only in part left. `unknown_stream` ends the stream. One sender
 * for each stream, woken as soon as something's written to it ([nudge]).
 */
class Delivery(
    private val log: EventLog,
    private val scope: CoroutineScope,
    private val clientFor: (pin: String?) -> HttpClient = CouchdogClients()::of,
    private val retry: Duration = 30.seconds,
) {
    private class Sender(val job: Job, val wake: Channel<Unit>)

    private val senders = ConcurrentHashMap<String, Sender>()

    /** Whether each stream's last delivery got through, by stream; absent before the first. */
    private val reached = ConcurrentHashMap<String, Boolean>()

    /** Starts a sender for each stream of [pairings], and ends (and forgets) the streams no pairing has any more. */
    @Synchronized
    fun sync(pairings: List<Pairing>) {
        val wanted = pairings.flatMap { p -> p.sources.map { it.stream to (p to it) } }.toMap()
        for ((stream, sender) in senders) {
            if (stream !in wanted) {
                sender.job.cancel()
                senders.remove(stream)
                reached.remove(stream)
            }
        }
        for ((stream, paired) in wanted) {
            log.open(stream)
            if (senders.containsKey(stream) || log.stream(stream)?.ended == true) continue
            val wake = Channel<Unit>(Channel.CONFLATED)
            senders[stream] = Sender(scope.launch { send(paired.first, paired.second, wake) }, wake)
        }
        log.streams().filter { it !in wanted }.forEach(log::close)
    }

    /** Something was written to [stream]: send it now. */
    fun nudge(stream: String) {
        senders[stream]?.wake?.trySend(Unit)
    }

    /** False when [stream]'s events can't be delivered now; true when they can, or nothing's been tried yet. */
    fun reaches(stream: String): Boolean = reached[stream] != false

    private suspend fun send(pairing: Pairing, source: PairedSource, wake: Channel<Unit>) {
        val stream = source.stream
        val url = pairing.eventsAddress + "/couchdog/v1/sources/" + source.sourceId.encodeURLPathPart() + "/events"
        val client = clientFor(pairing.certificate)
        var saidFailing = false
        while (true) {
            val state = log.stream(stream) ?: return
            if (state.last <= state.taken) {
                withTimeoutOrNull(IDLE) { wake.receive() }
                continue
            }
            // From just after what was taken, or the earliest it still keeps when those are gone: Couchdog, seeing
            // a batch start past what it took, catches up what's gone from imports and takes the stream on from there.
            val batch = log.sendable(stream, state.taken)
            if (batch.isEmpty()) {
                withTimeoutOrNull(IDLE) { wake.receive() }
                continue
            }
            val outcome = try {
                val response = client.post(url) {
                    bearerAuth(pairing.eventsToken)
                    contentType(ContentType.Application.Json)
                    setBody(JsonObject(mapOf("stream" to JsonPrimitive(stream), "events" to JsonArray(batch))).toString())
                }
                val text = response.bodyAsText()
                val json = runCatching { ProtocolJson.parseToJsonElement(text).jsonObject }.getOrNull()
                when {
                    response.status.isSuccess() -> json?.get("taken")?.jsonPrimitive?.longOrNull?.let { Outcome.Taken(it) }
                        ?: Outcome.Failed("answered what isn't an EventAnswer")
                    json?.get("error")?.jsonPrimitive?.content == UNKNOWN_STREAM -> Outcome.Ended
                    else -> Outcome.Failed("${response.status.value} ${json?.get("error")?.jsonPrimitive?.content ?: text.take(ERROR_SHOWN)}")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Outcome.Failed(e.message ?: e.toString())
            }
            when (outcome) {
                is Outcome.Taken -> {
                    reached[stream] = true
                    if (saidFailing) logger.info("Events reach Couchdog {} again", pairing.couchdog)
                    saidFailing = false
                    log.taken(stream, outcome.taken)
                    // Taken only in part: what's left is tried again within the minute, never at once.
                    if (outcome.taken < batch.last()["seq"]!!.jsonPrimitive.long) withTimeoutOrNull(retry) { wake.receive() }
                }
                Outcome.Ended -> {
                    logger.info("Couchdog {} no longer knows stream {}: it ends", pairing.couchdog, stream)
                    log.end(stream)
                    reached.remove(stream)
                    senders.remove(stream)
                    return
                }
                is Outcome.Failed -> {
                    reached[stream] = false
                    if (!saidFailing) logger.warn("Events can't reach Couchdog {} ({}): trying again every {}", pairing.couchdog, outcome.why, retry)
                    saidFailing = true
                    kotlinx.coroutines.delay(retry)
                }
            }
        }
    }

    private sealed interface Outcome {
        data class Taken(val taken: Long) : Outcome
        data object Ended : Outcome
        data class Failed(val why: String) : Outcome
    }

    private companion object {
        val logger = LoggerFactory.getLogger(Delivery::class.java)
        const val UNKNOWN_STREAM = "unknown_stream"
        const val ERROR_SHOWN = 200

        /** With nothing to send, a look anyway this often (a nudge missed never strands an event). */
        val IDLE = 1.minutes
    }
}

/** One HTTP client for each certificate pinned (and one for plain HTTP), shared by every sender that uses it. */
class CouchdogClients {
    private val clients = ConcurrentHashMap<String, HttpClient>()

    fun of(pin: String?): HttpClient = clients.getOrPut(pin ?: PLAIN) { couchdogClient(pin) }

    private companion object {
        const val PLAIN = ""
    }
}

/** Plain for an http Couchdog; for an https one ([pin], its certificate's SHA-256 in hex), trusting that certificate alone. */
fun couchdogClient(pin: String?): HttpClient = HttpClient(OkHttp) {
    install(HttpTimeout) {
        connectTimeoutMillis = 10.seconds.inWholeMilliseconds
        requestTimeoutMillis = 30.seconds.inWholeMilliseconds
    }
    if (pin != null) {
        val trust = PinnedTrust(pin)
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        engine {
            config {
                sslSocketFactory(ssl.socketFactory, trust)
                // The pin is the identity: Couchdog's certificate names whatever it chose.
                hostnameVerifier { _, _ -> true }
            }
        }
    }
}

/** Trusts the certificate whose SHA-256 is [pinned] (hex), matched by that alone, and nothing else. */
class PinnedTrust(private val pinned: String) : X509TrustManager {
    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
        val leaf = chain.firstOrNull() ?: throw CertificateException("No certificate")
        val hash = MessageDigest.getInstance("SHA-256").digest(leaf.encoded).joinToString("") { "%02x".format(it) }
        if (!MessageDigest.isEqual(hash.toByteArray(), pinned.lowercase().toByteArray())) throw CertificateException("Not the certificate paired with")
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) =
        throw CertificateException("Relayarr takes no client certificates")

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}
