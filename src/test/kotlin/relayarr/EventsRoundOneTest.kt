package relayarr

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.forms.FormDataContent
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import relayarr.arr.ApiClient
import relayarr.downloads.FinishedWatch
import relayarr.events.Delivery
import relayarr.protocol.EpisodeNumber
import relayarr.events.EventLog
import relayarr.events.Events
import relayarr.events.HistoryCatchUp
import relayarr.events.Seen
import relayarr.pairing.PairedSource
import relayarr.pairing.Pairing
import relayarr.protocol.PathSpace
import relayarr.source.PathMap
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Review round 1 on #4: crash safety, pruned and lowered streams, upgrades, and SABnzbd's finished jobs. */
class EventsRoundOneTest {
    private val clock = TestClock()
    private fun event(type: String) = buildJsonObject { put("type", type) }
    private val pairing = Pairing(
        couchdog = "c", address = "http://couchdog", tokenHash = "h", eventsToken = "e".repeat(40), pairedAt = "2026-12-14T00:00:00Z",
        space = PathSpace("library", listOf("/data")), sources = listOf(PairedSource("shows", "shows", "shows-1", listOf("/data/tv"))),
    )

    @Test
    fun `a number is taken from the log itself, and a line cut short is dropped from it, never numbered twice`() {
        val dir = Files.createTempDirectory("relayarr-events")
        val log = EventLog(dir, clock)
        log.open("shows-1")
        log.append("shows-1", event("changed"))
        log.append("shows-1", event("changed"))
        // A crash after the line was written, before streams.json said so; and a third line cut short.
        val streams = dir.resolve("streams.json")
        Files.writeString(streams, Files.readString(streams).replace("\"last\":2", "\"last\":1"))
        Files.writeString(dir.resolve("shows-1.jsonl"), """{"seq":3,"at":"2026-12""", StandardOpenOption.APPEND)
        val again = EventLog(dir, clock)
        assertEquals(2, again.stream("shows-1")!!.last)
        assertEquals(3, again.append("shows-1", event("changed")))
        assertEquals(listOf(1L, 2L, 3L), again.after("shows-1", 0)!!.map { it["seq"]!!.jsonPrimitive.long })
        Files.readAllLines(dir.resolve("shows-1.jsonl")).forEach { Schemas.check("events.json#/\$defs/Event", it) }
    }

    @Test
    fun `untaken events gone, it sends from the earliest it keeps, and a Couchdog that went back gets what it lacks`() = runBlocking {
        val log = EventLog(Files.createTempDirectory("relayarr-events"), clock)
        val sent = mutableListOf<List<Long>>()
        var answer: (List<Long>) -> Long = { it.last() }
        val couchdog = HttpClient(MockEngine { request ->
            val seqs = Json.parseToJsonElement((request.body as TextContent).text).jsonObject["events"]!!.jsonArray.map { it.jsonObject["seq"]!!.jsonPrimitive.long }
            synchronized(sent) { sent += seqs }
            respond("""{"taken":${answer(seqs)}}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        })
        log.open("shows-1")
        repeat(3) { log.append("shows-1", event("changed")) }
        clock.advance(Duration.ofDays(8))
        log.prune()
        log.append("shows-1", event("changed"))
        val scope = CoroutineScope(SupervisorJob())
        val delivery = Delivery(log, scope, { couchdog }, retry = 100.milliseconds)
        delivery.sync(listOf(pairing))
        withTimeout(5.seconds) { while (log.stream("shows-1")!!.taken != 4L) delay(10) }
        assertEquals(listOf(4L), synchronized(sent) { sent.first() }, "from 4, the earliest kept, never 1 to 3, which are gone")
        // Couchdog restored from a backup: it says it took only 1. What's kept after that is sent again.
        log.append("shows-1", event("changed"))
        answer = { seqs -> if (seqs.first() == 5L) 1 else seqs.last() }
        delivery.nudge("shows-1")
        // Read under the lock it's written under: Delivery sends on its own thread.
        withTimeout(5.seconds) { while (synchronized(sent) { sent.none { it.first() == 4L && it.last() == 5L } }) delay(10) }
        withTimeout(5.seconds) { while (log.stream("shows-1")!!.taken != 5L) delay(10) }
        scope.cancel()
    }

    private fun eventsOn(dir: java.nio.file.Path): Pair<EventLog, Events> {
        val log = EventLog(dir, clock)
        val delivery = Delivery(log, CoroutineScope(SupervisorJob()), { HttpClient(MockEngine { respond("{}", HttpStatusCode.ServiceUnavailable) }) }, retry = 1.seconds)
        delivery.sync(listOf(pairing))
        return log to Events(log, delivery, { listOf(pairing) }, PathMap(), Seen(dir))
    }

    @Test
    fun `an upgrade told by the webhook is never told by the history as a first copy`() = runBlocking {
        val dir = Files.createTempDirectory("relayarr-events")
        val (log, events) = eventsOn(dir)
        events.upgraded("shows", 1, listOf(EpisodeNumber(1, 1, 22)), "SAB_9")
        events.imported("shows", 1, listOf(EpisodeNumber(1, 1, 22)), "SAB_9", "2026-12-14T11:00:00Z")
        assertEquals(0, log.stream("shows-1")!!.last)
    }

    @Test
    fun `the history knows an upgrade by a deletion behind its mark, or by a copy the item had`() = runBlocking {
        val dir = Files.createTempDirectory("relayarr-events")
        val (log, events) = eventsOn(dir)
        var since = "[]"
        var deletions = "[]"
        var titleHistory = "[]"
        val sonarr = ApiClient(HttpClient(MockEngine { request ->
            val body = when {
                request.url.encodedPath.endsWith("/since") && request.url.parameters["eventType"] == "episodeFileDeleted" -> deletions
                request.url.encodedPath.endsWith("/since") -> since
                request.url.encodedPath.endsWith("/history/series") -> titleHistory
                else -> """{"records":[{"id":10,"date":"2026-12-14T10:00:00Z","eventType":"grabbed"}]}"""
            }
            respond(body, HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }), "Sonarr", "http://sonarr", "key")
        val app = HistoryCatchUp.Watched(sonarr, "shows", films = false)
        val watch = HistoryCatchUp(listOf(app), events, dir)
        watch.look(app)
        // Episode 22's old file was deleted for an upgrade before the mark; its import comes in this look.
        deletions = """[{"id":9,"date":"2026-12-14T09:59:30Z","eventType":"episodeFileDeleted","episodeId":22,"data":{"reason":"Upgrade"}}]"""
        // Episode 23 had a copy imported long ago, never deleted: this import is an upgrade too.
        titleHistory = """[{"id":2,"date":"2026-11-01T00:00:00Z","eventType":"downloadFolderImported","episodeId":23}]"""
        since = """[
            {"id":11,"date":"2026-12-14T10:00:10Z","eventType":"downloadFolderImported","seriesId":1,"episodeId":22,"downloadId":"SAB_2","episode":{"seasonNumber":1,"episodeNumber":1}},
            {"id":12,"date":"2026-12-14T10:01:00Z","eventType":"downloadFolderImported","seriesId":1,"episodeId":23,"downloadId":"SAB_3","episode":{"seasonNumber":1,"episodeNumber":2}},
            {"id":13,"date":"2026-12-14T10:02:00Z","eventType":"downloadFolderImported","seriesId":1,"episodeId":24,"downloadId":"SAB_4","episode":{"seasonNumber":1,"episodeNumber":3}}]"""
        watch.look(app)
        val told = log.after("shows-1", 0)!!
        assertEquals(listOf("""[{"season":1,"number":3,"id":24}]"""), told.map { it["episodes"].toString() }, "only episode 24 is a first copy")
    }

    @Test
    fun `a history that can't be read is said in health until it can`() = runBlocking {
        val dir = Files.createTempDirectory("relayarr-events")
        val (_, events) = eventsOn(dir)
        var refuse = true
        val sonarr = ApiClient(HttpClient(MockEngine {
            if (refuse) respond("", HttpStatusCode.Unauthorized) else respond("""{"records":[]}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }), "Sonarr", "http://sonarr", "key")
        val app = HistoryCatchUp.Watched(sonarr, "shows", films = false)
        val watch = HistoryCatchUp(listOf(app), events, dir)
        watch.look(app)
        val said = watch.problemsFor("shows").single()
        assertEquals("Relayarr can't read Sonarr's history, so some news may be missed.", said)
        assertEquals(emptyList(), watch.problemsFor("films"))
        refuse = false
        watch.look(app)
        assertEquals(emptyList(), watch.problemsFor("shows"))
    }

    @Test
    fun `SABnzbd finishing a job tells Sonarr and Radarr to look at once`() = runBlocking {
        var slots = """[{"nzo_id":"SAB_1","status":"Completed"}]"""
        val sab = ApiClient(HttpClient(MockEngine { request ->
            assertEquals("history", (request.body as FormDataContent).formData["mode"])
            respond("""{"history":{"slots":$slots}}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }), "SABnzbd", "http://sab", "")
        val told = mutableListOf<String>()
        fun app(name: String) = ApiClient(HttpClient(MockEngine { request ->
            told += name + " " + (request.body as TextContent).text
            respond("{}", HttpStatusCode.Created, headersOf("Content-Type", "application/json"))
        }), name, "http://$name", "key")
        val watch = FinishedWatch(sab, "sabkey", listOf(app("Sonarr"), app("Radarr")))
        watch.look()
        assertTrue(told.isEmpty(), "the first look only notes what's there")
        watch.look()
        assertTrue(told.isEmpty(), "nothing new")
        slots = """[{"nzo_id":"SAB_2","status":"Downloading"},{"nzo_id":"SAB_1","status":"Completed"}]"""
        watch.look()
        assertTrue(told.isEmpty(), "still downloading")
        slots = """[{"nzo_id":"SAB_2","status":"Failed"},{"nzo_id":"SAB_1","status":"Completed"}]"""
        watch.look()
        assertEquals(listOf("Sonarr {\"name\":\"RefreshMonitoredDownloads\"}", "Radarr {\"name\":\"RefreshMonitoredDownloads\"}"), told)
    }
}
