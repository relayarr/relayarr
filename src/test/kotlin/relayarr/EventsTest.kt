package relayarr

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.basicAuth
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.testing.testApplication
import io.ktor.server.routing.routing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import relayarr.arr.ApiClient
import relayarr.events.Delivery
import relayarr.events.EventLog
import relayarr.events.Events
import relayarr.events.HistoryCatchUp
import relayarr.events.Seen
import relayarr.events.hookRoutes
import relayarr.pairing.PairedSource
import relayarr.pairing.Pairing
import relayarr.pairing.Pairings
import relayarr.pairing.StateStore
import relayarr.protocol.PathSpace
import relayarr.protocol.ProtocolJson
import relayarr.server.Connector
import relayarr.server.Idempotency
import relayarr.server.Streams
import relayarr.server.connector
import relayarr.source.PathMap
import java.nio.file.Files
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Events (spec §7): kept, numbered, sent in order until taken, from the apps' webhooks and history, read back in pages. */
class EventsTest {
    private val clock = TestClock()

    private fun pairing(stream: String = "shows-1", key: String = "shows", address: String = "http://couchdog") = Pairing(
        couchdog = "c", address = address, tokenHash = "h", eventsToken = "e".repeat(40), pairedAt = "2026-12-14T00:00:00Z",
        space = PathSpace("library", listOf("/data")), sources = listOf(PairedSource(key, "shows", stream, listOf("/data/tv"))),
    )

    private fun event(type: String) = buildJsonObject { put("type", type) }

    @Test
    fun `numbers rise from 1 and outlive a restart, and what's older than 7 days is gone`() {
        val dir = Files.createTempDirectory("relayarr-events")
        val log = EventLog(dir, clock)
        log.open("shows-1")
        assertEquals(1, log.append("shows-1", event("changed")))
        assertEquals(2, log.append("shows-1", event("changed")))
        log.taken("shows-1", 1)
        val again = EventLog(dir, clock)
        assertEquals(EventLog.Stream(last = 2, taken = 1), again.stream("shows-1"))
        assertEquals(3, again.append("shows-1", event("changed")))
        assertEquals(listOf(2L, 3L), again.after("shows-1", 1)!!.map { it["seq"]!!.jsonPrimitive.long })
        clock.advance(Duration.ofDays(8))
        val later = EventLog(dir, clock)
        assertEquals(4, later.append("shows-1", event("changed")))
        assertNull(later.after("shows-1", 0), "1 to 3 are gone")
        assertEquals(4, later.first("shows-1"), "a gone names 4, the first still kept")
        assertEquals(listOf(4L), later.after("shows-1", 3)!!.map { it["seq"]!!.jsonPrimitive.long })
        Files.readAllLines(dir.resolve("shows-1.jsonl")).forEach { Schemas.check("events.json#/\$defs/Event", it) }
    }

    @Test
    fun `an ended stream is never started again`() {
        val log = EventLog(Files.createTempDirectory("relayarr-events"), clock)
        log.open("shows-1")
        log.append("shows-1", event("changed"))
        log.end("shows-1")
        log.open("shows-1")
        assertNull(log.append("shows-1", event("changed")))
    }

    /** A stand-in Couchdog: answers each batch with [answer] (taken, or an error), and keeps what it was sent, and where. */
    private class Couchdog(var answer: (List<Long>) -> Pair<HttpStatusCode, String>) {
        val batches = mutableListOf<List<Long>>()
        val urls = mutableListOf<String>()
        val client = HttpClient(MockEngine { request ->
            synchronized(urls) { urls += request.url.toString() }
            val body = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
            Schemas.check("events.json#/\$defs/EventBatch", body.toString())
            assertEquals("Bearer " + "e".repeat(40), request.headers["Authorization"])
            val seqs = body["events"]!!.jsonArray.map { it.jsonObject["seq"]!!.jsonPrimitive.long }
            synchronized(batches) { batches += seqs }
            val (status, text) = answer(seqs)
            respond(text, status, headersOf("Content-Type", "application/json"))
        })
    }

    private suspend fun until(what: String, check: () -> Boolean) {
        withTimeout(5.seconds) { while (!check()) delay(10.milliseconds) }.also { assertTrue(check(), what) }
    }

    @Test
    fun `sent in order until taken, the rest of a batch taken in part sent again, unknown_stream ending it`() = runBlocking {
        val log = EventLog(Files.createTempDirectory("relayarr-events"), clock)
        var takeUpTo = 2L
        val couchdog = Couchdog { seqs -> HttpStatusCode.OK to """{"taken":${minOf(seqs.last(), takeUpTo)}}""" }
        val scope = CoroutineScope(SupervisorJob())
        val delivery = Delivery(log, scope, { couchdog.client }, retry = 100.milliseconds)
        delivery.sync(listOf(pairing()))
        repeat(3) { log.append("shows-1", event("changed")); delivery.nudge("shows-1") }
        until("2 taken") { log.stream("shows-1")?.taken == 2L }
        takeUpTo = 10
        until("3 taken, sent again after the part taken") { log.stream("shows-1")?.taken == 3L }
        assertTrue(couchdog.batches.last() == listOf(3L))
        assertTrue(delivery.reaches("shows-1"))
        couchdog.answer = { HttpStatusCode.Conflict to """{"error":"unknown_stream"}""" }
        log.append("shows-1", event("changed"))
        delivery.nudge("shows-1")
        until("the stream ended") { log.stream("shows-1")?.ended == true }
        scope.cancel()
    }

    @Test
    fun `events go to the address checked at pairing, and a pairing from before to the address it named`() = runBlocking {
        val log = EventLog(Files.createTempDirectory("relayarr-events"), clock)
        val couchdog = Couchdog { seqs -> HttpStatusCode.OK to """{"taken":${seqs.last()}}""" }
        val scope = CoroutineScope(SupervisorJob())
        val delivery = Delivery(log, scope, { couchdog.client }, retry = 100.milliseconds)
        val checked = pairing(address = "http://couchdog.example.com:8787").copy(sendTo = "http://192.0.2.5:8787")
        val before = pairing(stream = "films-1", key = "films", address = "http://couchdog.example.com:8788")
        delivery.sync(listOf(checked, before))
        log.append("shows-1", event("changed")); delivery.nudge("shows-1")
        log.append("films-1", event("changed")); delivery.nudge("films-1")
        until("both taken") { log.stream("shows-1")?.taken == 1L && log.stream("films-1")?.taken == 1L }
        assertEquals(
            setOf("http://192.0.2.5:8787/couchdog/v1/sources/shows/events", "http://couchdog.example.com:8788/couchdog/v1/sources/shows/events"),
            couchdog.urls.toSet(),
        )
        scope.cancel()
    }

    @Test
    fun `a delivery that fails says so in health and is tried again`() = runBlocking {
        val log = EventLog(Files.createTempDirectory("relayarr-events"), clock)
        var refuse = true
        val couchdog = Couchdog { seqs -> if (refuse) HttpStatusCode.Unauthorized to """{"error":"unauthorized"}""" else HttpStatusCode.OK to """{"taken":${seqs.last()}}""" }
        val scope = CoroutineScope(SupervisorJob())
        val delivery = Delivery(log, scope, { couchdog.client }, retry = 100.milliseconds)
        delivery.sync(listOf(pairing()))
        log.append("shows-1", event("test"))
        delivery.nudge("shows-1")
        until("not reaching") { !delivery.reaches("shows-1") }
        refuse = false
        until("taken once it's accepted") { log.stream("shows-1")?.taken == 1L }
        assertTrue(delivery.reaches("shows-1"))
        scope.cancel()
    }

    @Test
    fun `a pairing gone ends its streams`() = runBlocking {
        val log = EventLog(Files.createTempDirectory("relayarr-events"), clock)
        val scope = CoroutineScope(SupervisorJob())
        val delivery = Delivery(log, scope, { Couchdog { HttpStatusCode.OK to """{"taken":0}""" }.client })
        delivery.sync(listOf(pairing()))
        assertEquals(EventLog.Stream(), log.stream("shows-1"))
        delivery.sync(emptyList())
        assertNull(log.stream("shows-1"))
        scope.cancel()
    }

    private fun hook(type: String, body: String) = """{"eventType":"$type",$body}"""

    @Test
    fun `Sonarr's webhooks are events, paths in Couchdog's space`() = testApplication {
        val log = EventLog(Files.createTempDirectory("relayarr-events"), clock)
        val delivery = Delivery(log, CoroutineScope(SupervisorJob()), { Couchdog { HttpStatusCode.ServiceUnavailable to "{}" }.client }, retry = 1.seconds)
        delivery.sync(listOf(pairing()))
        val events = Events(log, delivery, { listOf(pairing()) }, PathMap.parse("/tv=/data/tv"), Seen(Files.createTempDirectory("relayarr-seen")))
        // Sonarr's history has the import (its webhook names no time): the event is timed by it.
        val sonarr = ApiClient(HttpClient(MockEngine { request ->
            val body = if (request.url.encodedPath.endsWith("/history/since")) {
                """[{"id":11,"date":"2026-12-14T11:00:00.1234567Z","eventType":"downloadFolderImported","seriesId":1,"episodeId":22,"downloadId":"SAB_1"}]"""
            } else {
                """{"records":[]}"""
            }
            respond(body, HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }), "Sonarr", "http://sonarr", "key")
        routing { hookRoutes("secret", events, mapOf("sonarr" to "shows"), mapOf("sonarr" to sonarr)) }
        suspend fun send(body: String, password: String = "secret") = client.post("/hooks/sonarr") {
            basicAuth("relayarr", password)
            contentType(ContentType.Application.Json)
            setBody(body)
        }.status
        assertEquals(HttpStatusCode.Unauthorized, send(hook("Test", "\"series\":{\"id\":1}"), password = "wrong"))
        assertEquals(HttpStatusCode.NotFound, client.post("/hooks/lidarr") { basicAuth("relayarr", "secret") }.status)
        val episodes = "\"episodes\":[{\"id\":22,\"seasonNumber\":1,\"episodeNumber\":1}]"
        send(hook("Test", "\"series\":{\"id\":1}"))
        send(hook("Grab", "\"series\":{\"id\":1},$episodes,\"downloadId\":\"SAB_1\""))
        send(hook("Download", "\"series\":{\"id\":1},$episodes,\"downloadId\":\"SAB_1\",\"isUpgrade\":false,\"episodeFile\":{\"path\":\"/tv/S/a.mkv\"}"))
        // The same import, told again (its retry): once.
        send(hook("Download", "\"series\":{\"id\":1},$episodes,\"downloadId\":\"SAB_1\",\"isUpgrade\":false,\"episodeFile\":{\"path\":\"/tv/S/a.mkv\"}"))
        send(hook("Download", "\"series\":{\"id\":1},$episodes,\"downloadId\":\"SAB_2\",\"isUpgrade\":true,\"episodeFile\":{\"path\":\"/tv/S/b.mkv\"},\"deletedFiles\":[{\"path\":\"/tv/S/a.mkv\"}]"))
        send(hook("Rename", "\"series\":{\"id\":1},\"renamedEpisodeFiles\":[{\"previousPath\":\"/tv/S/b.mkv\",\"path\":\"/tv/S/c.mkv\"}]"))
        send(hook("EpisodeFileDelete", "\"series\":{\"id\":1},\"episodeFile\":{\"path\":\"/tv/S/c.mkv\"}"))
        send(hook("ManualInteractionRequired", "\"series\":{\"id\":1,\"title\":\"Severance\"},$episodes,\"downloadStatusMessages\":[{\"messages\":[\"No files found are eligible for import\"]}]"))
        send(hook("SeriesDelete", "\"series\":{\"id\":1,\"path\":\"/tv/S\"}"))
        // A show's import naming no episode is a change, never an import of the whole show (as Couchdog had it).
        send(hook("Download", "\"series\":{\"id\":1},\"episodes\":[],\"downloadId\":\"SAB_5\",\"isUpgrade\":false"))
        val sent = log.after("shows-1", 0)!!
        sent.forEach { Schemas.check("events.json#/\$defs/Event", it.toString()) }
        assertEquals(
            listOf("changed", "imported", "files_gone", "files_replaced", "changed", "files_renamed", "changed", "files_gone", "changed", "stuck", "files_gone", "changed", "changed"),
            sent.map { it["type"]!!.jsonPrimitive.content },
        )
        assertEquals("""[{"season":1,"number":1,"id":22}]""", sent[1]["episodes"].toString())
        assertEquals("2026-12-14T11:00:00.123Z", sent[1]["at"]!!.jsonPrimitive.content, "its history record's time, to the millisecond")
        assertEquals("""[{"from":"/data/tv/S/a.mkv","to":"/data/tv/S/b.mkv"}]""", sent[3]["replacements"].toString())
        assertEquals("""[{"from":"/data/tv/S/b.mkv","to":"/data/tv/S/c.mkv"}]""", sent[5]["renames"].toString())
        assertEquals("No files found are eligible for import", sent[9]["problem"]!!.jsonPrimitive.content)
        assertEquals("""["/data/tv/S"]""", sent[10]["paths"].toString())
    }

    @Test
    fun `a stuck pack names the item downloads status names, read from the whole queue`() = testApplication {
        val log = EventLog(Files.createTempDirectory("relayarr-events"), clock)
        val delivery = Delivery(log, CoroutineScope(SupervisorJob()), { Couchdog { HttpStatusCode.ServiceUnavailable to "{}" }.client }, retry = 1.seconds)
        delivery.sync(listOf(pairing()))
        val events = Events(log, delivery, { listOf(pairing()) }, PathMap(), Seen(Files.createTempDirectory("relayarr-seen")))
        // 250 other downloads, then the pack's records in an order that isn't their ids'.
        val records = (1000 until 1250).map { """{"id":$it,"seriesId":9,"downloadId":"SAB_$it"}""" } +
            listOf(82, 77, 79).map { """{"id":$it,"seriesId":1,"downloadId":"SAB_P"}""" }
        val sonarr = ApiClient(HttpClient(MockEngine { request ->
            val page = request.url.parameters["page"]!!.toInt()
            respond("""{"totalRecords":${records.size},"records":${records.drop((page - 1) * 200).take(200).joinToString(",", "[", "]")}}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }), "Sonarr", "http://sonarr", "key")
        routing { hookRoutes("secret", events, mapOf("sonarr" to "shows"), mapOf("sonarr" to sonarr)) }
        client.post("/hooks/sonarr") {
            basicAuth("relayarr", "secret")
            contentType(ContentType.Application.Json)
            setBody(hook("ManualInteractionRequired", "\"series\":{\"id\":1,\"title\":\"Severance\"},\"downloadId\":\"SAB_P\""))
        }
        val stuck = log.after("shows-1", 0)!!.single { it["type"]!!.jsonPrimitive.content == "stuck" }
        assertEquals(77, stuck["item"]!!.jsonPrimitive.int)
    }

    @Test
    fun `history catches up the imports a webhook missed, once whoever saw them first`() = runBlocking {
        val dir = Files.createTempDirectory("relayarr-events")
        val log = EventLog(dir, clock)
        val delivery = Delivery(log, CoroutineScope(SupervisorJob()), { Couchdog { HttpStatusCode.ServiceUnavailable to "{}" }.client }, retry = 1.seconds)
        delivery.sync(listOf(pairing()))
        val events = Events(log, delivery, { listOf(pairing()) }, PathMap(), Seen(dir))
        var history = """{"records":[{"id":10,"date":"2026-12-14T10:00:00Z","eventType":"grabbed"}]}"""
        var since = "[]"
        val sonarr = ApiClient(HttpClient(MockEngine { request ->
            respond(if (request.url.encodedPath.endsWith("/since")) since else history, HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }), "Sonarr", "http://sonarr", "key")
        val watch = HistoryCatchUp(listOf(HistoryCatchUp.Watched(sonarr, "shows", films = false)), events, dir)
        val app = watch.let { HistoryCatchUp.Watched(sonarr, "shows", films = false) }
        watch.look(app)
        assertEquals(0, log.stream("shows-1")!!.last, "the first look only notes where the history is")
        // A webhook saw the first import; the history then has both, and an upgrade's import beside its deletion.
        events.imported("shows", 1, listOf(relayarr.protocol.EpisodeNumber(1, 1, 22)), "SAB_1", "2026-12-14T11:00:00Z")
        since = """[
            {"id":11,"date":"2026-12-14T11:00:00Z","eventType":"downloadFolderImported","seriesId":1,"episodeId":22,"downloadId":"SAB_1","episode":{"seasonNumber":1,"episodeNumber":1}},
            {"id":12,"date":"2026-12-14T11:05:00Z","eventType":"downloadFolderImported","seriesId":1,"episodeId":23,"downloadId":"SAB_2","episode":{"seasonNumber":1,"episodeNumber":2}},
            {"id":13,"date":"2026-12-14T11:09:59Z","eventType":"episodeFileDeleted","seriesId":1,"episodeId":22,"data":{"reason":"Upgrade"}},
            {"id":14,"date":"2026-12-14T11:10:00Z","eventType":"downloadFolderImported","seriesId":1,"episodeId":22,"downloadId":"SAB_3","episode":{"seasonNumber":1,"episodeNumber":1}}]"""
        watch.look(app)
        val sent = log.after("shows-1", 0)!!
        assertEquals(listOf("""[{"season":1,"number":1,"id":22}]""", """[{"season":1,"number":2,"id":23}]"""), sent.map { it["episodes"].toString() })
        // And never again, after a restart too.
        HistoryCatchUp(listOf(app), events, dir).look(app)
        assertEquals(2, log.stream("shows-1")!!.last)
    }

    @Test
    fun `an imported event and the same import in GET imports carry the identical at, by the webhook or the history`() = testApplication {
        // One import in Sonarr's history, as its API answers it (seven digits of a second).
        val record = """{"id":11,"date":"2026-12-14T11:00:00.1234567Z","eventType":"downloadFolderImported","seriesId":1,"episodeId":22,"downloadId":"SAB_1",
            |"series":{"title":"Severance","year":2022,"tvdbId":371980},"episode":{"seasonNumber":1,"episodeNumber":1,"hasFile":true}}""".trimMargin()
        val sonarr = ApiClient(HttpClient(MockEngine { request ->
            val body = when {
                request.url.parameters["eventType"] == "episodeFileDeleted" -> "[]"
                request.url.encodedPath.endsWith("/history/since") || request.url.encodedPath.endsWith("/history/series") -> "[$record]"
                else -> """{"records":[$record]}"""
            }
            respond(body, HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }), "Sonarr", "http://sonarr", "key")
        val entry = relayarr.arr.SonarrShows(sonarr, PathMap()).importsSince(java.time.Instant.parse("2026-12-14T00:00:00Z")).single()
        val episodes = "\"episodes\":[{\"id\":22,\"seasonNumber\":1,\"episodeNumber\":1}]"
        for (by in listOf("webhook", "history")) {
            val dir = Files.createTempDirectory("relayarr-events")
            // The log's clock is elsewhere: the event mustn't take its time from it.
            val log = EventLog(dir, clock)
            val delivery = Delivery(log, CoroutineScope(SupervisorJob()), { Couchdog { HttpStatusCode.ServiceUnavailable to "{}" }.client }, retry = 1.seconds)
            delivery.sync(listOf(pairing()))
            val events = Events(log, delivery, { listOf(pairing()) }, PathMap(), Seen(dir))
            if (by == "webhook") {
                application { routing { hookRoutes("secret", events, mapOf("sonarr" to "shows"), mapOf("sonarr" to sonarr)) } }
                client.post("/hooks/sonarr") {
                    basicAuth("relayarr", "secret")
                    contentType(ContentType.Application.Json)
                    setBody(hook("Download", "\"series\":{\"id\":1},$episodes,\"downloadId\":\"SAB_1\",\"isUpgrade\":false"))
                }
            } else {
                // Where it left off, from before the import.
                Files.writeString(dir.resolve("marks.json"), """{"shows":{"id":10,"date":"2026-12-14T10:00:00Z"}}""")
                val app = HistoryCatchUp.Watched(sonarr, "shows", films = false)
                HistoryCatchUp(listOf(app), events, dir).look(app)
            }
            val imported = log.after("shows-1", 0)!!.single { it["type"]!!.jsonPrimitive.content == "imported" }
            assertEquals(entry.at, imported["at"]!!.jsonPrimitive.content, "by the $by")
            assertEquals("2026-12-14T11:00:00.123Z", entry.at, "to the millisecond")
            assertEquals("""[{"season":1,"number":1,"id":22}]""", imported["episodes"].toString(), "a show's import lists its episodes")
        }
    }

    @Test
    fun `a manual import, with no download, is told from the webhook at once, timed by its record, and once`() = testApplication {
        // Imported by hand a moment ago: its record has no downloadId; an older one for the same episode is passed over.
        val now = java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
        fun record(id: Int, at: java.time.Instant) = """{"id":$id,"date":"$at","eventType":"downloadFolderImported","seriesId":1,"episodeId":22,
            |"episode":{"seasonNumber":1,"episodeNumber":1,"hasFile":true}}""".trimMargin()
        val asked = mutableListOf<String>()
        val sonarr = ApiClient(HttpClient(MockEngine { request ->
            request.url.parameters["date"]?.let(asked::add)
            val body = if (request.url.encodedPath.endsWith("/history/since")) "[${record(11, now.minusSeconds(120))},${record(12, now)}]" else "[]"
            respond(body, HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }), "Sonarr", "http://sonarr", "key")
        val dir = Files.createTempDirectory("relayarr-events")
        val log = EventLog(dir, clock)
        val delivery = Delivery(log, CoroutineScope(SupervisorJob()), { Couchdog { HttpStatusCode.ServiceUnavailable to "{}" }.client }, retry = 1.seconds)
        delivery.sync(listOf(pairing()))
        val events = Events(log, delivery, { listOf(pairing()) }, PathMap(), Seen(dir))
        application { routing { hookRoutes("secret", events, mapOf("sonarr" to "shows"), mapOf("sonarr" to sonarr)) } }
        client.post("/hooks/sonarr") {
            basicAuth("relayarr", "secret")
            contentType(ContentType.Application.Json)
            setBody(hook("Download", "\"series\":{\"id\":1},\"episodes\":[{\"id\":22,\"seasonNumber\":1,\"episodeNumber\":1}],\"isUpgrade\":false"))
        }
        val imported = log.after("shows-1", 0)!!.filter { it["type"]!!.jsonPrimitive.content == "imported" }
        assertEquals(1, imported.size, "told at once, by the webhook")
        assertEquals(now.toString(), imported.single()["at"]!!.jsonPrimitive.content, "its latest record's time")
        assertTrue(asked.all { java.time.Duration.between(java.time.Instant.parse(it), now) <= java.time.Duration.ofMinutes(11) }, "only the last few minutes looked at")
        // The history's catch-up then finds the same import: not told again.
        Files.writeString(dir.resolve("marks.json"), """{"shows":{"id":10,"date":"${now.minusSeconds(600)}"}}""")
        val app = HistoryCatchUp.Watched(sonarr, "shows", films = false)
        HistoryCatchUp(listOf(app), events, dir).look(app)
        assertEquals(1, log.after("shows-1", 0)!!.count { it["type"]!!.jsonPrimitive.content == "imported" }, "the catch-up dedupes it")
    }

    @Test
    fun `a show's import whose history record names no episode is a change, never an imported event without episodes`() = runBlocking {
        val dir = Files.createTempDirectory("relayarr-events")
        val log = EventLog(dir, clock)
        val delivery = Delivery(log, CoroutineScope(SupervisorJob()), { Couchdog { HttpStatusCode.ServiceUnavailable to "{}" }.client }, retry = 1.seconds)
        delivery.sync(listOf(pairing()))
        val events = Events(log, delivery, { listOf(pairing()) }, PathMap(), Seen(dir))
        val sonarr = ApiClient(HttpClient(MockEngine { request ->
            val body = if (request.url.parameters["eventType"] == "episodeFileDeleted") "[]" else
                """[{"id":11,"date":"2026-12-14T11:00:00Z","eventType":"downloadFolderImported","seriesId":1,"episodeId":22,"downloadId":"SAB_1"}]"""
            respond(body, HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }), "Sonarr", "http://sonarr", "key")
        Files.writeString(dir.resolve("marks.json"), """{"shows":{"id":10,"date":"2026-12-14T10:00:00Z"}}""")
        val app = HistoryCatchUp.Watched(sonarr, "shows", films = false)
        HistoryCatchUp(listOf(app), events, dir).look(app)
        assertEquals(listOf("changed"), log.after("shows-1", 0)!!.map { it["type"]!!.jsonPrimitive.content })
    }

    @Test
    fun `events are read back in pages, a test event is an action, and health says what's been sent`() = testApplication {
        val dir = Files.createTempDirectory("relayarr")
        val sources = listOf(FakeSource())
        val pairings = Pairings(StateStore(dir), sources, clock = clock, addresses = TestAddresses)
        val log = EventLog(dir.resolve("events"), clock)
        val delivery = Delivery(log, CoroutineScope(SupervisorJob()), { Couchdog { HttpStatusCode.ServiceUnavailable to "{}" }.client }, retry = 1.seconds)
        val events = Events(log, delivery, { pairings.pairings }, PathMap(), Seen(dir))
        pairings.onChange = delivery::sync
        val connector = Connector(pairings, sources, clock = clock, streams = Streams(log, delivery, events), idempotency = Idempotency(dir))
        application { connector(connector) }
        val code = pairings.currentCode().first
        val answer = client.post("/couchdog/pair") {
            contentType(ContentType.Application.Json)
            setBody("""{"code":"$code","couchdog":{"instance":"c","address":"http://couchdog.invalid"},"eventsToken":"${"e".repeat(40)}","sources":[{"key":"shows","sourceId":"shows"}],"space":{"kind":"library","roots":["/data"]}}""")
        }.bodyAsText()
        val token = Json.parseToJsonElement(answer).jsonObject["token"]!!.jsonPrimitive.content
        val stream = Json.parseToJsonElement(answer).jsonObject["sources"]!!.jsonArray[0].jsonObject["stream"]!!.jsonPrimitive.content
        suspend fun test(key: String?, body: String = "") = client.post("/couchdog/v1/sources/shows/events/test") {
            bearerAuth(token)
            key?.let { header("Idempotency-Key", it) }
            setBody(body)
        }

        assertEquals(HttpStatusCode.BadRequest, test(null).status)
        assertEquals(HttpStatusCode.BadRequest, test("k".repeat(65)).status)
        val first = test("one")
        assertEquals(HttpStatusCode.OK, first.status)
        Schemas.check("types.json#/\$defs/Said", first.bodyAsText())
        assertEquals(first.bodyAsText(), test("one").bodyAsText(), "the same key: the same answer, and nothing more")
        assertEquals(1, log.stream(stream)!!.last)
        assertEquals(HttpStatusCode.Conflict, test("one", """{"x":1}""").status)
        repeat(150) { events.changed("shows", 1) }
        val page = Json.parseToJsonElement(client.get("/couchdog/v1/sources/shows/events?stream=$stream&after=0") { bearerAuth(token) }.bodyAsText().also {
            Schemas.check("calls.json#/\$defs/EventPage", it)
        }).jsonObject
        assertEquals(100, page["events"]!!.jsonArray.size)
        assertEquals("test", page["events"]!!.jsonArray[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(100, page["next"]!!.jsonPrimitive.int)
        val health = Json.parseToJsonElement(client.get("/couchdog/v1/sources/shows/health") { bearerAuth(token) }.bodyAsText()).jsonObject
        assertEquals(151, health["eventsSent"]!!.jsonObject[stream]!!.jsonPrimitive.int)
        // At most 30 an hour.
        repeat(29) { assertEquals(HttpStatusCode.OK, test("t$it").status) }
        val tooMany = test("t30")
        assertEquals(HttpStatusCode.TooManyRequests, tooMany.status)
        assertEquals("too_many", Json.parseToJsonElement(tooMany.bodyAsText()).jsonObject["error"]!!.jsonPrimitive.content)
        assertTrue((tooMany.headers["Retry-After"]?.toLong() ?: 0) > 0, "Retry-After, on the first answer")
        val replayed = test("t30")
        assertEquals(HttpStatusCode.TooManyRequests, replayed.status)
        assertEquals(tooMany.headers["Retry-After"], replayed.headers["Retry-After"], "and on the same key asked again")
        // too_many was never kept under its key: an hour on, the same key acts.
        clock.advance(java.time.Duration.ofHours(1))
        assertEquals(HttpStatusCode.OK, test("t30").status, "tried afresh")
    }
}

