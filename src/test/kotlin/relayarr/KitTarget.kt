package relayarr

import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import relayarr.events.Delivery
import relayarr.events.EventLog
import relayarr.events.Events
import relayarr.events.Seen
import relayarr.pairing.CouchdogAddresses
import relayarr.pairing.Pairings
import relayarr.pairing.StateStore
import relayarr.server.Connector
import relayarr.server.Idempotency
import relayarr.server.Streams
import relayarr.server.connector
import relayarr.source.PathMap
import java.nio.file.Files

/**
 * Relayarr's protocol over two sources kept in memory, for the protocol's conformance kit (`couchdog-source-protocol`'s
 * `kit/`) to check without Sonarr or Radarr: run with the test classes on the class path (`relayarr.KitTarget 8789`),
 * it prints its pairing code, and its small page at `/` shows it. Everything it keeps is in a new temporary folder.
 * `RELAYARR_COUCHDOG_ADDRESSES` and `RELAYARR_BEHIND_FORWARDING` are read as Relayarr reads them.
 *
 * The handshake names the small page at `/`, with no sign-in, rather than Relayarr's own Connect page (`/connect`):
 * the kit can't sign in, so on `/connect` its `pairing.page` check would only skip. What the kit can't check there
 * (the code in the page as text, the 10-minute line, a redirect or 401 when signed out, never a 403) is `AdminTest`'s.
 */
object KitTarget {
    @JvmStatic
    fun main(args: Array<String>) {
        val port = args.getOrNull(0)?.toInt() ?: Config.DEFAULT_PORT
        val dir = Files.createTempDirectory("relayarr-kit")
        val films = FakeSource("films", "movie", titles = listOf(FakeSource.title(1).copy(kind = "movie", path = "/data/movies/Title 1")), roots = listOf("/data/movies"))
        val sources = listOf(KitSource(FakeSource()), KitSource(films))
        val pairings = Pairings(StateStore(dir), sources, addresses = Config(System.getenv()).let {
            CouchdogAddresses(it.couchdogAddresses, forwarding = relayarr.pairing.Forwarding(it.behindForwarding))
        })
        val log = EventLog(dir.resolve("events"))
        val delivery = Delivery(log, CoroutineScope(SupervisorJob() + Dispatchers.IO))
        val events = Events(log, delivery, { pairings.pairings }, PathMap(), Seen(dir))
        pairings.onChange = delivery::sync
        val connector = Connector(pairings, sources, streams = Streams(log, delivery, events), idempotency = Idempotency(dir))
        // Listening first, so the code is printed only once it can be paired with.
        embeddedServer(Netty, port = port) { connector(connector) }.start(wait = false)
        println("Pairing code: ${runBlocking { pairings.currentCode().first }}")
        Thread.currentThread().join()
    }
}

/**
 * A source kept in memory as the kit meets it: its files under its own root folder, what's coming inside the window
 * asked, and `get` and `stop` answering, as Relayarr's own sources do, `not_found` for a title it can't find (the kit
 * acts on nothing unless told to).
 */
private class KitSource(private val fake: FakeSource) : relayarr.source.Source by fake {
    override suspend fun files(titleId: Int) = fake.files(titleId)?.map { it.copy(path = "${fake.roots.first()}/Title $titleId/a.mkv") }

    /** What's coming, a day into the window asked (the fake's own date is fixed, and passes). */
    override suspend fun upcoming(from: java.time.Instant, to: java.time.Instant) =
        fake.upcoming(from, to).map { it.copy(at = from.plus(java.time.Duration.ofDays(1)).truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString()) }

    override val actions = object : relayarr.arr.Actions {
        override val pieces: List<String> = emptyList()
        override suspend fun get(request: relayarr.protocol.GetRequest): relayarr.protocol.GetAnswer = throw relayarr.protocol.Refusal.notFound()
        override suspend fun stop(request: relayarr.protocol.StopRequest): relayarr.protocol.Said = throw relayarr.protocol.Refusal.notFound()
    }
}
