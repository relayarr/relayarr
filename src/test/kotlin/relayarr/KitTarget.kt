package relayarr

import io.ktor.server.engine.embeddedServer
import io.ktor.client.engine.mock.respond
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
        val sources = listOf(KitSource(FakeSource(), downloading = true), KitSource(films))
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
 * asked, and `get`, `follow` and `stop` answering, as Relayarr's own sources do, `not_found` for a title it can't find (the kit
 * acts on nothing unless told to). [downloading] gives it the `downloads` and `fixes_stuck` pieces over a Sonarr and a
 * SABnzbd kept in memory ([KitSonarr]), so the kit reads its downloads' queue items. Whatever is searched for is found,
 * with the day it came out (`finds_titles`, and for shows `follows_tvdb`).
 */
private class KitSource(private val fake: FakeSource, downloading: Boolean = false) : relayarr.source.Source by fake {
    private val sonarr = if (downloading) KitSonarr(fake) else null

    override val pieces: List<String> = if (downloading) listOf("downloads", "fixes_stuck", "finds_titles", "follows_tvdb") else listOf("finds_titles")

    override val downloads: relayarr.downloads.Downloads? = sonarr?.let { relayarr.downloads.SonarrDownloads(it.client, it.sab) }

    override suspend fun files(titleId: Int) = fake.files(titleId)?.map { it.copy(path = "${fake.roots.first()}/Title $titleId/a.mkv") }

    /** What's coming, a day into the window asked (the fake's own date is fixed, and passes). */
    override suspend fun upcoming(from: java.time.Instant, to: java.time.Instant) =
        fake.upcoming(from, to).map { it.copy(at = from.plus(java.time.Duration.ofDays(1)).truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString()) }

    override val actions = object : relayarr.arr.Actions {
        private val fixing = sonarr?.let { relayarr.arr.SonarrActions(it.client, null) }
        override val pieces: List<String> = this@KitSource.pieces - "downloads"
        override suspend fun get(request: relayarr.protocol.GetRequest): relayarr.protocol.GetAnswer = throw relayarr.protocol.Refusal.notFound()
        override suspend fun follow(request: relayarr.protocol.Follow): relayarr.protocol.GetAnswer = throw relayarr.protocol.Refusal.notFound()
        override suspend fun stop(request: relayarr.protocol.StopRequest): relayarr.protocol.Said = throw relayarr.protocol.Refusal.notFound()
        override suspend fun fix(item: Int, request: relayarr.protocol.Fix): relayarr.protocol.Said =
            fixing?.fix(item, request) ?: throw relayarr.protocol.Refusal.unsupported()

        override suspend fun lookup(query: String, kind: String?) = relayarr.protocol.FoundList(
            listOf(
                if (fake.kind == "movie") relayarr.protocol.Found(mapOf("tmdb" to "2001"), "movie", query, 1999, released = "1999-03-31")
                else show(1001, query),
            ).filter { kind == null || it.kind == kind },
        )

        override suspend fun lookupTvdb(tvdb: Int) = relayarr.protocol.FoundList(listOf(show(tvdb, "Title $tvdb")))

        private fun show(tvdb: Int, name: String) =
            relayarr.protocol.Found(mapOf("tvdb" to "$tvdb"), "show", name, 2026, firstAired = "2026-01-01")
    }
}

/** A Sonarr with [fake]'s shows, each one's only episode downloading as queue item 500 + the show's id, and the SABnzbd it's in. */
private class KitSonarr(private val fake: FakeSource) {
    private val json = io.ktor.http.headersOf("Content-Type", "application/json")

    private fun record(id: Int) =
        """{"id":${500 + id},"seriesId":$id,"episodeId":${id * 100 + 1},"downloadId":"SAB_$id","title":"Title.$id.S01E01","status":"downloading",""" +
            """"trackedDownloadState":"downloading","episode":{"id":${id * 100 + 1},"seasonNumber":1,"episodeNumber":1}}"""

    val client = relayarr.arr.ApiClient(io.ktor.client.HttpClient(io.ktor.client.engine.mock.MockEngine { request ->
        val path = request.url.encodedPath
        val shows = fake.titles
        val series = path.removePrefix("/api/v3/series/").toIntOrNull()?.let { id -> shows.firstOrNull { it.id == id } }
        when {
            series != null -> respond("""{"id":${series.id},"title":"Title ${series.id}","tvdbId":${series.ids["tvdb"]}}""", io.ktor.http.HttpStatusCode.OK, json)
            path == "/api/v3/episode" -> {
                val id = request.url.parameters["seriesId"]!!.toInt()
                respond("""[{"id":${id * 100 + 1},"seriesId":$id,"seasonNumber":1,"episodeNumber":1,"monitored":true,"hasFile":false,"airDateUtc":"2026-01-01T00:00:00Z"}]""", io.ktor.http.HttpStatusCode.OK, json)
            }
            path == "/api/v3/history/series" -> respond("[]", io.ktor.http.HttpStatusCode.OK, json)
            path == "/api/v3/queue" -> respond("""{"totalRecords":${shows.size},"records":${shows.joinToString(",", "[", "]") { record(it.id) }}}""", io.ktor.http.HttpStatusCode.OK, json)
            else -> respond("{}", io.ktor.http.HttpStatusCode.NotFound, json)
        }
    }), "Sonarr", "http://sonarr", "key")

    val sab = relayarr.downloads.Sabnzbd(relayarr.arr.ApiClient(io.ktor.client.HttpClient(io.ktor.client.engine.mock.MockEngine { request ->
        val mode = (request.body as io.ktor.client.request.forms.FormDataContent).formData["mode"]
        val slots = fake.titles.joinToString(",", "[", "]") { """{"nzo_id":"SAB_${it.id}","status":"Downloading","mb":"100","mbleft":"40","timeleft":"0:01:00"}""" }
        respond(if (mode == "queue") """{"queue":{"paused":false,"slots":$slots}}""" else """{"history":{"slots":[]}}""", io.ktor.http.HttpStatusCode.OK, json)
    }), "SABnzbd", "http://sab", ""), "key")
}
