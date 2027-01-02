package relayarr

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import relayarr.pairing.Pairings
import relayarr.pairing.StateStore
import relayarr.protocol.PairAnswer
import io.ktor.client.request.header
import kotlinx.coroutines.runBlocking
import relayarr.protocol.ProtocolJson
import relayarr.server.Connector
import relayarr.server.connector
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProtocolRoutesTest {
    private val shows = FakeSource()
    private val films = FakeSource("films", "movie", titles = listOf(FakeSource.title(1).copy(kind = "movie")), roots = listOf("/data/movies"))

    private class Setup(val test: ApplicationTestBuilder, val connector: Connector, val clock: TestClock, val dir: Path)

    private fun withConnector(
        adopts: Map<String, String> = emptyMap(),
        dir: Path = Files.createTempDirectory("relayarr"),
        needsSetup: (relayarr.source.Source) -> List<String> = { emptyList() },
        addresses: relayarr.pairing.CouchdogAddresses = TestAddresses,
        /** Its events kept in [EventLog] at this clock, when given. */
        log: ((TestClock) -> relayarr.events.EventLog)? = null,
        mappingIgnored: Boolean = false,
        block: suspend Setup.() -> Unit,
    ) =
        testApplication {
            val clock = TestClock()
            val sources = listOf(shows, films)
            val pairings = Pairings(StateStore(dir), sources, adopts, clock, addresses = addresses, mappingIgnored = mappingIgnored)
            val streams = log?.invoke(clock)?.let { events ->
                val delivery = relayarr.events.Delivery(events, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob()))
                relayarr.server.Streams(events, delivery, relayarr.events.Events(events, delivery, { pairings.pairings }, relayarr.source.PathMap(), relayarr.events.Seen(dir)))
            }
            val connector = Connector(pairings, sources, clock = clock, needsSetup = needsSetup, streams = streams)
            application { connector(connector) }
            Setup(this, connector, clock, dir).block()
        }

    private suspend fun Setup.code() = connector.pairings.currentCode().first

    private fun request(
        code: String,
        instance: String = "c0ffee00-1234-4abc-9def-001122334455",
        sources: String = """[{"key":"shows","sourceId":"shows-2"},{"key":"films","sourceId":"films"}]""",
        roots: String = """["/data/tv","/data/movies"]""",
        address: String = "http://couchdog:8787",
    ) = """{"code":"$code","couchdog":{"instance":"$instance","address":"$address"},"eventsToken":"q8T1mZ0rWkX4bY7cN2vH5sJ9dL3fG6pA",
        |"sources":$sources,"space":{"kind":"media_server","roots":$roots}}""".trimMargin()

    private suspend fun Setup.pairRaw(body: String): HttpResponse = test.client.post("/couchdog/pair") {
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend fun Setup.pair(body: String? = null): PairAnswer {
        val response = pairRaw(body ?: request(code()))
        val text = response.bodyAsText()
        assertEquals(HttpStatusCode.OK, response.status, text)
        Schemas.check("pairing.json#/\$defs/Answer", text)
        return ProtocolJson.decodeFromString(PairAnswer.serializer(), text)
    }

    private suspend fun Setup.call(token: String?, path: String, sourceId: String = "shows-2"): HttpResponse =
        test.client.get("/couchdog/v1/sources/$sourceId/$path") { token?.let { bearerAuth(it) } }

    /** [path]'s answer, checked against [schema] (a `$defs` name in calls.json). */
    private suspend fun Setup.read(token: String, path: String, schema: String, sourceId: String = "shows-2"): JsonObject {
        val response = call(token, path, sourceId)
        val text = response.bodyAsText()
        assertEquals(HttpStatusCode.OK, response.status, text)
        Schemas.check(if ('.' in schema) schema else "calls.json#/\$defs/$schema", text)
        return Json.parseToJsonElement(text).jsonObject
    }

    private suspend fun Setup.refused(response: HttpResponse, status: HttpStatusCode, error: String) {
        val text = response.bodyAsText()
        assertEquals(status, response.status, text)
        Schemas.check("types.json#/\$defs/Error", text)
        assertEquals(error, Json.parseToJsonElement(text).jsonObject["error"]?.jsonPrimitive?.content)
    }

    @Test
    fun `the handshake needs no token and says what it has`() = withConnector {
        val text = test.client.get("/couchdog/source").bodyAsText()
        Schemas.check("handshake.json", text)
        val handshake = Json.parseToJsonElement(text).jsonObject
        assertEquals(listOf("shows", "films"), handshake["sources"]!!.jsonArray.map { it.jsonObject["key"]!!.jsonPrimitive.content })
        assertEquals(connector.pairings.instance, handshake["instance"]!!.jsonPrimitive.content)
    }

    @Test
    fun `every core read answers as the schemas say`() = withConnector {
        val token = pair().token
        read(token, "titles/1", "types.json#/\$defs/Title")
        read(token, "titles/1/episodes?pictures=true", "Episodes")
        read(token, "titles/1/files", "Files")
        read(token, "episodes/101/show", "ShowOf")
        read(token, "disk", "Disk")
        read(token, "imports?since=" + "2026-12-13T00:00:00Z".encodeURLParameter(), "Imports")
        // Before until, when given: the fake's one import is at 11:00.
        assertEquals(1, read(token, "imports?since=2026-12-13T00:00:00Z&until=2026-12-14T11:00:01Z", "Imports")["imports"]!!.jsonArray.size)
        assertEquals(0, read(token, "imports?since=2026-12-13T00:00:00Z&until=2026-12-14T11:00:00Z", "Imports")["imports"]!!.jsonArray.size)
        // Since is inclusive: an import at since itself is in; one a millisecond before it isn't.
        assertEquals(1, read(token, "imports?since=2026-12-14T11:00:00Z", "Imports")["imports"]!!.jsonArray.size)
        assertEquals(0, read(token, "imports?since=2026-12-14T11:00:00.001Z", "Imports")["imports"]!!.jsonArray.size)
        read(token, "upcoming?from=2026-12-14T00:00:00Z&to=2026-12-21T00:00:00Z", "UpcomingList")
        val health = read(token, "health", "Health")
        assertEquals("fine", health["state"]!!.jsonPrimitive.content)
        read(token, "titles/1", "types.json#/\$defs/Title", sourceId = "films")
    }

    @Test
    fun `the pairing answer says the connector's own time at pairing`() = withConnector {
        assertEquals("2026-12-14T12:00:00Z", pair().pairedAt)
    }

    @Test
    fun `titles come in pages, in order of id`() = withConnector {
        val token = pair().token
        val seen = mutableListOf<Int>()
        var after: Int? = null
        do {
            val page = read(token, "titles?limit=3" + (after?.let { "&after=$it" } ?: ""), "TitlePage")
            seen += page["titles"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.int }
            after = page["next"]?.jsonPrimitive?.int
        } while (after != null)
        assertEquals((1..7).toList(), seen)
    }

    @Test
    fun `titles by ids match on any catalogue`() = withConnector {
        val token = pair().token
        val ids = """{"tvdb":"1003","anidb":"77"}""".encodeURLParameter()
        val found = read(token, "titles?ids=$ids", "Titles")["titles"]!!.jsonArray
        assertEquals(listOf(3), found.map { it.jsonObject["id"]!!.jsonPrimitive.int })
        refused(call(token, "titles?ids=" + "nope".encodeURLParameter()), HttpStatusCode.BadRequest, "bad_request")
    }

    @Test
    fun `health says needs_setup while the household has something to give, whatever else is wrong`() =
        withConnector(needsSetup = { listOf("Add an indexer and a Usenet provider on Relayarr's Setup page.") }) {
            val token = pair().token
            // Sonarr saying it has no indexer is what the setup line says already: said once.
            shows.problems = listOf(relayarr.arr.HealthWords.noIndexer("Sonarr"))
            val health = read(token, "health", "Health")
            assertEquals("needs_setup", health["state"]!!.jsonPrimitive.content)
            assertEquals("Add an indexer and a Usenet provider on Relayarr's Setup page.", health["said"]!!.jsonArray.single().jsonPrimitive.content)
            shows.problems = listOf("Sonarr can't reach its indexer.")
            val both = read(token, "health", "Health")
            assertEquals("needs_setup", both["state"]!!.jsonPrimitive.content)
            assertTrue("Sonarr can't reach its indexer." in both["said"]!!.jsonArray.map { it.jsonPrimitive.content })
            shows.problems = emptyList()
        }

    @Test
    fun `what isn't there is not_found, and a piece it hasn't got is unsupported`() = withConnector {
        val token = pair().token
        refused(call(token, "titles/99"), HttpStatusCode.NotFound, "not_found")
        refused(call(token, "titles/99/episodes"), HttpStatusCode.NotFound, "not_found")
        refused(call(token, "episodes/9999/show"), HttpStatusCode.NotFound, "not_found")
        refused(call(token, "recycle-bin"), HttpStatusCode.NotImplemented, "unsupported")
    }

    @Test
    fun `an action is checked in the spec's order - token, key, unsupported, then the key's earlier use`() = withConnector {
        val token = pair().token
        suspend fun rename(key: String?, body: String, bearer: String? = token) = test.client.post("/couchdog/v1/sources/shows-2/titles/1/rename") {
            bearer?.let { bearerAuth(it) }
            key?.let { header("Idempotency-Key", it) }
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        refused(rename(null, "{}", bearer = null), HttpStatusCode.Unauthorized, "unauthorized")
        refused(rename(null, "{}"), HttpStatusCode.BadRequest, "bad_request")
        refused(rename("k".repeat(65), "{}"), HttpStatusCode.BadRequest, "bad_request")
        refused(rename("one", "{}"), HttpStatusCode.NotImplemented, "unsupported")
        // The same key with another body: still unsupported, never idempotency_conflict (it was never kept).
        refused(rename("one", "{\"episodeFiles\":[1]}"), HttpStatusCode.NotImplemented, "unsupported")
    }

    @Test
    fun `a source it didn't pair is forbidden with the token, before the key, so never kept under it`() = withConnector {
        val token = pair(request(code(), sources = """[{"key":"shows","sourceId":"shows-2"}]""")).token
        suspend fun rename(sourceId: String, key: String?) = test.client.post("/couchdog/v1/sources/$sourceId/titles/1/rename") {
            bearerAuth(token)
            key?.let { header("Idempotency-Key", it) }
            contentType(ContentType.Application.Json)
            setBody("{}")
        }
        refused(rename("films", null), HttpStatusCode.Forbidden, "forbidden")
        refused(rename("films", "two"), HttpStatusCode.Forbidden, "forbidden")
        // The key wasn't kept: on the source it did pair, it's this call's own.
        refused(rename("shows-2", "two"), HttpStatusCode.NotImplemented, "unsupported")
    }

    @Test
    fun `a not_ready answer isn't kept under its key, so asking again acts afresh`() = runBlocking {
        val idempotency = relayarr.server.Idempotency()
        var runs = 0
        suspend fun act() = idempotency.once("pairing", "k", "POST", "/get", "{}", keep = { it.status != 503 }) {
            runs++
            if (runs == 1) relayarr.server.Idempotency.Answer(503, """{"error":"not_ready"}""") else relayarr.server.Idempotency.Answer(200, "{}")
        }
        assertEquals(503, act().status)
        assertEquals(200, act().status, "tried again")
        assertEquals(200, act().status, "and that one kept")
        assertEquals(2, runs)
    }

    @Test
    fun `a call needs its pairing's token, for a source it paired`() = withConnector {
        val token = pair(request(code(), sources = """[{"key":"shows","sourceId":"shows-2"}]""")).token
        refused(call(null, "titles"), HttpStatusCode.Unauthorized, "unauthorized")
        refused(call("x".repeat(43), "titles"), HttpStatusCode.Unauthorized, "unauthorized")
        refused(call(token, "titles", sourceId = "films"), HttpStatusCode.Forbidden, "forbidden")
    }

    @Test
    fun `events older than it keeps are gone, naming the first it still keeps`() {
        val dir = Files.createTempDirectory("relayarr")
        var kept: relayarr.events.EventLog? = null
        withConnector(dir = dir, log = { clock -> relayarr.events.EventLog(dir.resolve("events"), clock).also { kept = it } }) {
            val answer = pair()
            val stream = answer.sources.first { it.key == "shows" }.stream
            val log = kept!!
            log.open(stream)
            repeat(3) { log.append(stream, kotlinx.serialization.json.buildJsonObject { put("type", kotlinx.serialization.json.JsonPrimitive("changed")) }) }
            clock.advance(Duration.ofDays(8))
            log.prune()
            log.append(stream, kotlinx.serialization.json.buildJsonObject { put("type", kotlinx.serialization.json.JsonPrimitive("changed")) })
            val response = call(answer.token, "events?stream=$stream&after=0")
            refused(response, HttpStatusCode.Gone, "gone")
            assertEquals(4, Json.parseToJsonElement(response.bodyAsText()).jsonObject["from"]!!.jsonPrimitive.int)
            assertEquals(listOf(4), read(answer.token, "events?stream=$stream&after=3", "EventPage")["events"]!!.jsonArray.map { it.jsonObject["seq"]!!.jsonPrimitive.int })
        }
    }

    @Test
    fun `events are read by the stream paired, and there are none yet`() = withConnector {
        val answer = pair()
        val stream = answer.sources.first { it.key == "shows" }.stream
        val page = read(answer.token, "events?stream=$stream&after=0", "EventPage")
        assertTrue(page["events"]!!.jsonArray.isEmpty())
        val films = answer.sources.first { it.key == "films" }.stream
        refused(call(answer.token, "events?stream=$films&after=0"), HttpStatusCode.Conflict, "unknown_stream")
        val health = read(answer.token, "health", "Health")
        assertEquals(0, health["eventsSent"]!!.jsonObject[stream]!!.jsonPrimitive.int)
    }

    @Test
    fun `a wrong code is refused, five of them make a new one, and an old one has expired`() = withConnector {
        val first = code()
        val wrong = if (first == "000000") "000001" else "000000"
        repeat(4) { refused(pairRaw(request(wrong)), HttpStatusCode.Unauthorized, "wrong_code") }
        assertEquals(first, code())
        refused(pairRaw(request(wrong)), HttpStatusCode.Unauthorized, "wrong_code")
        val second = code()
        assertNotEquals(first, second)
        // Replaced after too many guesses, the first is just wrong now; one that ran out unused has expired.
        refused(pairRaw(request(first)), HttpStatusCode.Unauthorized, "wrong_code")
        clock.advance(Duration.ofMinutes(11))
        refused(pairRaw(request(second)), HttpStatusCode.Gone, "code_expired")
        pair()
    }

    @Test
    fun `a folder Couchdog doesn't play from is refused in words that say what to do in Couchdog, never naming a setting`() = withConnector {
        shows.roots = listOf("C:\\Media\\tv")
        val response = pairRaw(request(code(), sources = """[{"key":"shows","sourceId":"shows-2"}]""", roots = """["C:\\Videos"]"""))
        refused(response, HttpStatusCode.Conflict, "path_mismatch")
        val said = Json.parseToJsonElement(response.bodyAsText()).jsonObject["said"]!!.jsonPrimitive.content
        assertTrue("Add C:\\Media\\tv under Plays from in This Couchdog, then pair again." in said && "RELAYARR_" !in said, said)
    }

    @Test
    fun `with the folder mapping ignored, a refused folder says the mapping couldn't be read, not to add the apps' own folder`() = withConnector(mappingIgnored = true) {
        shows.roots = listOf("/data/tv")
        val response = pairRaw(request(code(), sources = """[{"key":"shows","sourceId":"shows-2"}]""", roots = """["/srv/media"]"""))
        refused(response, HttpStatusCode.Conflict, "path_mismatch")
        val said = Json.parseToJsonElement(response.bodyAsText()).jsonObject["said"]!!.jsonPrimitive.content
        assertTrue("couldn't be read" in said && "Add /data/tv" !in said && "RELAYARR_" !in said, said)
    }

    @Test
    fun `a wrong code is wrong, whatever its shape, and a dash or the wrong number of digits is wrong too`() = withConnector {
        val code = code()
        val wrong = if (code == "000000") "000001" else "000000"
        refused(pairRaw(request(wrong)), HttpStatusCode.Unauthorized, "wrong_code")
        refused(pairRaw(request("${code.take(3)}-${code.drop(3)}")), HttpStatusCode.Unauthorized, "wrong_code")
        refused(pairRaw(request("${code}7")), HttpStatusCode.Unauthorized, "wrong_code")
        refused(pairRaw(request(code.take(3))), HttpStatusCode.Unauthorized, "wrong_code")
        assertEquals(code, code())
    }

    @Test
    fun `a pairing refused for anything but its code leaves the code as it was`() = withConnector {
        val code = code()
        refused(pairRaw(request(code, roots = "[\"/elsewhere\"]")), HttpStatusCode.Conflict, "path_mismatch")
        refused(pairRaw(request(code, sources = "[{\"key\":\"music\",\"sourceId\":\"m\"}]")), HttpStatusCode.BadRequest, "unknown_source")
        assertEquals(code, code())
        pair(request(code))
    }

    @Test
    fun `a Couchdog address on another host than the request came from is refused, neither using the code nor counting against it`() = withConnector {
        val code = code()
        // More times than wrong codes may come before a new one: none of them counts.
        repeat(6) {
            val response = pairRaw(request(code, address = "http://192.0.2.1:8787"))
            refused(response, HttpStatusCode.BadRequest, "bad_request")
            val said = Json.parseToJsonElement(response.bodyAsText()).jsonObject["said"]!!.jsonPrimitive.content
            assertTrue("http://192.0.2.1:8787" in said && "needs to be told its address" in said && "RELAYARR_" !in said, said)
        }
        assertEquals(code, code())
        assertTrue(connector.pairings.pairings.isEmpty())
        pair(request(code))
        // Its events go to the address that was checked: the name, looked up once at pairing, as this machine.
        val paired = connector.pairings.pairings.single()
        assertEquals("http://couchdog:8787", paired.address)
        assertEquals("http://127.0.0.1:8787", paired.sendTo)
    }

    @Test
    fun `behind forwarding, even a request over loopback pairs only at an address the setting names, the code unused till then`() {
        val on = relayarr.pairing.Forwarding(relayarr.pairing.Forwarding.Mode.ON)
        withConnector(addresses = relayarr.pairing.CouchdogAddresses(forwarding = on)) {
            val code = code()
            val response = pairRaw(request(code, address = "http://127.0.0.1:9999"))
            refused(response, HttpStatusCode.BadRequest, "bad_request")
            assertTrue("needs to be told its address" in response.bodyAsText() && "RELAYARR_" !in response.bodyAsText())
            assertEquals(code, code())
        }
        withConnector(addresses = relayarr.pairing.CouchdogAddresses(listOf("http://127.0.0.1:9999"), forwarding = on)) {
            pair(request(code(), address = "http://127.0.0.1:9999"))
            assertEquals("http://127.0.0.1:9999", connector.pairings.pairings.single().eventsAddress)
        }
    }

    @Test
    fun `the handshake says where the pairing code is`() = withConnector {
        val text = test.client.get("/couchdog/source").bodyAsText()
        Schemas.check("handshake.json", text)
        val handshake = Json.parseToJsonElement(text).jsonObject
        assertEquals(11, handshake["revision"]!!.jsonPrimitive.int)
        val pairing = handshake["pairing"]!!.jsonObject
        assertEquals("/", pairing["page"]!!.jsonPrimitive.content)
        assertNull(pairing["port"])
        assertNull(pairing["tls"])
        assertEquals(HttpStatusCode.OK, test.client.get(pairing["page"]!!.jsonPrimitive.content).status)
    }

    @Test
    fun `whatever isn't the protocol's is not_found, in JSON`() = withConnector {
        val response = test.client.get("/couchdog/v2/sources/shows/titles")
        refused(response, HttpStatusCode.NotFound, "not_found")
        assertEquals(ContentType.Application.Json, response.headers["Content-Type"]?.let(ContentType::parse)?.withoutParameters())
    }

    @Test
    fun `at most 20 wrong codes an hour`() = withConnector {
        repeat(20) { pairRaw(request("abc")) }
        val response = pairRaw(request(code()))
        refused(response, HttpStatusCode.TooManyRequests, "too_many")
        assertTrue((response.headers["Retry-After"]?.toLong() ?: 0) > 0)
        clock.advance(Duration.ofMinutes(61))
        pair()
    }

    @Test
    fun `a pairing repeated with its code gets the same answer, and the code is then used`() = withConnector {
        val code = code()
        val first = pair(request(code))
        assertEquals(first, pair(request(code)))
        refused(pairRaw(request(code, instance = "another")), HttpStatusCode.Unauthorized, "wrong_code")
    }

    @Test
    fun `only the very same request gets a used code's answer again, and only while its pairing stands`() = withConnector {
        val code = code()
        val first = pair(request(code))
        val other = request(code).replace("q8T1mZ0rWkX4bY7cN2vH5sJ9dL3fG6pA", "z".repeat(40))
        refused(pairRaw(other), HttpStatusCode.Unauthorized, "wrong_code")
        refused(pairRaw(request(code, roots = """["/data"]""")), HttpStatusCode.Unauthorized, "wrong_code")
        assertEquals(first, pair(request(code)))
        test.client.delete("/couchdog/pair") { bearerAuth(first.token) }
        refused(pairRaw(request(code)), HttpStatusCode.Unauthorized, "wrong_code")
    }

    @Test
    fun `an app that isn't answering as itself is not_ready, never Couchdog's bad_request`() = withConnector {
        val token = pair().token
        shows.failing = relayarr.arr.NotItsApi("Sonarr", 200)
        refused(call(token, "titles"), HttpStatusCode.ServiceUnavailable, "not_ready")
        shows.failing = java.io.IOException("refused")
        refused(call(token, "titles"), HttpStatusCode.ServiceUnavailable, "not_ready")
    }

    @Test
    fun `pairing again replaces the pairing, its token and its streams`() = withConnector {
        val first = pair()
        val second = pair()
        assertNotEquals(first.token, second.token)
        assertNotEquals(first.sources.map { it.stream }, second.sources.map { it.stream })
        refused(call(first.token, "titles"), HttpStatusCode.Unauthorized, "unauthorized")
        read(second.token, "titles", "TitlePage")
        assertEquals(1, connector.pairings.pairings.size)
    }

    @Test
    fun `one Couchdog at a time, another refused until the first is disconnected, and the same one pairs again`() = withConnector {
        val first = pair()
        val other = pairRaw(request(code(), instance = "test-server"))
        refused(other, HttpStatusCode.Conflict, "cannot")
        assertTrue("Disconnect that one on Relayarr's page first." in other.bodyAsText())
        val again = pair()
        read(again.token, "titles", "TitlePage")
        assertEquals(1, connector.pairings.pairings.size)
        // Disconnected on Relayarr's page: its token is refused, and another Couchdog may pair.
        assertTrue(connector.pairings.disconnect())
        refused(call(again.token, "titles"), HttpStatusCode.Unauthorized, "unauthorized")
        read(pair(request(code(), instance = "test-server")).token, "titles", "TitlePage")
        assertTrue(first.token != again.token)
    }

    @Test
    fun `unpairing forgets the token`() = withConnector {
        val token = pair().token
        assertEquals(HttpStatusCode.NoContent, test.client.delete("/couchdog/pair") { bearerAuth(token) }.status)
        refused(call(token, "titles"), HttpStatusCode.Unauthorized, "unauthorized")
        refused(test.client.delete("/couchdog/pair") { bearerAuth(token) }, HttpStatusCode.Unauthorized, "unauthorized")
    }

    @Test
    fun `folders outside Couchdog's are a path_mismatch naming the folder`() = withConnector {
        val response = pairRaw(request(code(), roots = """["/data/tv2","/data/movies"]"""))
        refused(response, HttpStatusCode.Conflict, "path_mismatch")
        assertTrue("/data/tv" in response.bodyAsText())
        // Inside one of Couchdog's, by whole segments, is fine.
        pair(request(code(), roots = """["/data","/elsewhere"]"""))
    }

    private suspend fun HttpResponse.folders(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject.getValue("folders").jsonObject

    private fun JsonObject.titles() = getValue("titles").jsonArray.map { it.jsonObject.getValue("kind").jsonPrimitive.content to it.jsonObject.getValue("path").jsonPrimitive.content }

    private fun JsonObject.skip() = getValue("skip").jsonArray.map { it.jsonPrimitive.content }

    @Test
    fun `every folder Couchdog doesn't have is named at once, and only after the right code`() = withConnector {
        shows.roots = listOf("/data/tv", "/more/tv")
        shows.folderNotes = relayarr.source.FolderNotes(listOf("/data/usenet/incomplete", "/more"), "Change them in Sonarr.")
        val code = code()
        val wrong = if (code == "000000") "000001" else "000000"
        assertTrue("folders" !in pairRaw(request(wrong, roots = """["/data/tv"]""")).bodyAsText())
        val response = pairRaw(request(code, roots = """["/data/tv"]"""))
        refused(response, HttpStatusCode.Conflict, "path_mismatch")
        val folders = response.folders()
        assertEquals(listOf("show" to "/more/tv", "movie" to "/data/movies"), folders.titles())
        // One that holds a folder of titles is never to be skipped.
        assertEquals(listOf("/data/usenet/incomplete"), folders.skip())
        assertEquals("Change them in Sonarr. Change them in the app.", folders.getValue("change").jsonObject.getValue("said").jsonPrimitive.content)
        assertTrue("/more/tv and /data/movies" in response.bodyAsText(), "in its words too, for an older Couchdog")
        // Added there, the same code pairs.
        pair(request(code, roots = """["/data/tv","/more/tv","/data/movies"]"""))
    }

    @Test
    fun `a folder Couchdog may see somewhere else is never one to add, in the refusal's words either`() = withConnector {
        shows.roots = listOf("/tv")
        shows.folderNotes = relayarr.source.FolderNotes(map = "Tell it there.", unmapped = { _, _ -> true })
        val said = Json.parseToJsonElement(pairRaw(request(code(), roots = """["/srv"]""")).bodyAsText()).jsonObject.getValue("said").jsonPrimitive.content
        assertTrue("Couchdog may see /tv somewhere else. Tell it there. Add /data/movies under Plays from" in said, said)
        val only = pairRaw(request(code(), sources = """[{"key":"shows","sourceId":"shows-2"}]""", roots = """["/srv"]""")).bodyAsText()
        assertTrue("Tell it there. Then pair again." in only && "Plays from" !in only, only)
    }

    @Test
    fun `health says every folder in use, whatever its state, and one chosen that isn't used yet`() = withConnector {
        val token = pair().token
        shows.next = "/new/tv"
        shows.folderNotes = relayarr.source.FolderNotes(listOf("/recycle"), unmapped = { _, here -> assertTrue(here, "on this computer"); true })
        shows.problems = listOf("Sonarr isn't answering.")
        val folders = read(token, "health", "Health").getValue("folders").jsonObject
        assertEquals(listOf("show" to "/data/tv", "show" to "/new/tv"), folders.titles())
        assertEquals(listOf(null, true), folders.getValue("titles").jsonArray.map { it.jsonObject["unmapped"]?.jsonPrimitive?.content?.toBoolean() }, "what Couchdog plays from is the same to both")
        assertEquals(emptyList(), folders.skip(), "it may be another folder there")
        shows.roots = emptyList()
        shows.next = null
        assertEquals(emptyList(), read(token, "health", "Health").getValue("folders").jsonObject.titles())
    }

    @Test
    fun `told that Couchdog's folders changed, it answers its own among them, and new titles follow`() = withConnector {
        val token = pair().token
        suspend fun tell(vararg roots: String, with: String? = token) = test.client.post("/couchdog/v1/folders") {
            with?.let { bearerAuth(it) }
            contentType(ContentType.Application.Json)
            setBody("""{"space":{"kind":"library","roots":[${roots.joinToString(",") { "\"$it\"" }}]}}""")
        }
        suspend fun told(vararg roots: String): List<List<String>> {
            val text = tell(*roots).also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText()
            Schemas.check("calls.json#/\$defs/FoldersAnswer", text)
            return Json.parseToJsonElement(text).jsonObject.getValue("sources").jsonArray.map { s -> s.jsonObject.getValue("roots").jsonArray.map { it.jsonPrimitive.content } }
        }
        refused(tell("/data", with = null), HttpStatusCode.Unauthorized, "unauthorized")
        refused(tell("/data", with = "no-such-token"), HttpStatusCode.Unauthorized, "unauthorized")
        refused(tell(), HttpStatusCode.BadRequest, "bad_request")
        assertTrue(!connector.pairings.follows)

        shows.roots = listOf("/data/tv", "/new/tv")
        assertEquals(1, connector.pairings.without("shows", "/new/tv").size)
        assertEquals(listOf(listOf("/data/tv", "/new/tv"), listOf("/data/movies")), told("/data", "/new"))
        assertEquals(emptyList(), connector.pairings.without("shows", "/new/tv"))
        assertTrue(connector.pairings.follows)
        assertEquals(StateStore(dir).load().pairings, connector.pairings.pairings, "kept")

        // None left there: nothing is refused, and the app is still known for the same one.
        assertEquals(listOf(emptyList(), emptyList()), told("/elsewhere"))
        connector.pairings.disconnect()
        pair(request(code(), sources = """[{"key":"shows","sourceId":"shows-2","adopt":true}]""", roots = """["/data","/new"]"""))
    }

    @Test
    fun `a source the connector hasn't got is unknown_source`() = withConnector {
        refused(pairRaw(request(code(), sources = """[{"key":"music","sourceId":"music"}]""")), HttpStatusCode.BadRequest, "unknown_source")
        // Named beside one that has a folder outside Couchdog's, it's still the unknown source that's said.
        val both = """[{"key":"shows","sourceId":"shows"},{"key":"music","sourceId":"music"}]"""
        refused(pairRaw(request(code(), sources = both, roots = """["/elsewhere"]""")), HttpStatusCode.BadRequest, "unknown_source")
    }

    @Test
    fun `the same Couchdog pairing again after unpairing takes its ids back, even after a restart, and no other Couchdog does`() {
        val dir = Files.createTempDirectory("relayarr")
        val adopting = """[{"key":"shows","sourceId":"shows-2","adopt":true},{"key":"films","sourceId":"films","adopt":true}]"""
        withConnector(dir = dir) {
            val token = pair().token
            assertEquals(HttpStatusCode.NoContent, test.client.delete("/couchdog/pair") { bearerAuth(token) }.status)
        }
        withConnector(dir = dir) {
            refused(pairRaw(request(code(), instance = "another-couchdog", sources = adopting)), HttpStatusCode.Conflict, "cannot_adopt")
            val again = pair(request(code(), sources = adopting))
            read(again.token, "titles", "TitlePage")
            assertEquals(emptyList(), StateStore(dir).load().unpaired, "its own again")
        }
    }

    @Test
    fun `a source pointed at another app since it was unpaired can't take its id back`() = withConnector {
        val token = pair().token
        test.client.delete("/couchdog/pair") { bearerAuth(token) }
        shows.app = "http://192.0.2.20:8989"
        val adopting = """[{"key":"shows","sourceId":"shows-2","adopt":true}]"""
        refused(pairRaw(request(code(), sources = adopting)), HttpStatusCode.Conflict, "cannot_adopt")
        // Paired under a new id instead, the old one has nothing more to come back to.
        pair(request(code(), sources = """[{"key":"shows","sourceId":"shows-3"}]"""))
        assertEquals(emptyList(), StateStore(dir).load().unpaired.filter { it.key == "shows" })
    }

    @Test
    fun `a source repointed while paired, or whose folders all changed, can't adopt its id either`() = withConnector {
        pair()
        val adopting = """[{"key":"shows","sourceId":"shows-2","adopt":true}]"""
        shows.roots = listOf("/data/other")
        refused(pairRaw(request(code(), sources = adopting, roots = """["/data"]""")), HttpStatusCode.Conflict, "cannot_adopt")
        // A folder added beside the old one is still the same library.
        shows.roots = listOf("/data/tv", "/data/tv-more")
        pair(request(code(), sources = adopting, roots = """["/data"]"""))
        shows.app = "http://192.0.2.20:8989"
        refused(pairRaw(request(code(), sources = adopting, roots = """["/data"]""")), HttpStatusCode.Conflict, "cannot_adopt")
    }

    @Test
    fun `the app Relayarr runs keeps its id whatever its folders, and the household's at the same address never takes it`() = withConnector {
        shows.own = true
        pair()
        val adopting = """[{"key":"shows","sourceId":"shows-2","adopt":true}]"""
        shows.roots = listOf("/data/other")
        pair(request(code(), sources = adopting, roots = """["/data"]"""))
        // The household's own in its place, at the same address and with the same folder: other titles, so other ids.
        shows.own = false
        refused(pairRaw(request(code(), sources = adopting, roots = """["/data"]""")), HttpStatusCode.Conflict, "cannot_adopt")
    }

    @Test
    fun `a pairing from before it was kept whose app it has notes it, while the folders show it's the same one`() {
        shows.own = true
        films.own = true
        val dir = Files.createTempDirectory("relayarr")
        withConnector(dir = dir) { pair() }
        val store = StateStore(dir)
        store.save(store.load().let { s -> s.copy(pairings = s.pairings.map { p -> p.copy(sources = p.sources.map { it.copy(own = null) }) }) })
        films.roots = listOf("/data/films")
        withConnector(dir = dir) {
            assertTrue(connector.pairings.noteApps())
            assertEquals(listOf(true, null), StateStore(dir).load().pairings.single().sources.map { it.own }, "the movies' folder had changed already")
            shows.roots = listOf("/data/other")
            pair(request(code(), sources = """[{"key":"shows","sourceId":"shows-2","adopt":true}]""", roots = """["/data"]"""))
        }
    }

    @Test
    fun `a source left out of a pairing again can take its id back later`() = withConnector {
        pair()
        pair(request(code(), sources = """[{"key":"shows","sourceId":"shows-2","adopt":true}]"""))
        pair(request(code(), sources = """[{"key":"shows","sourceId":"shows-2","adopt":true},{"key":"films","sourceId":"films","adopt":true}]"""))
    }

    @Test
    fun `an id is adopted only where the connector kept it, or is set to`() = withConnector {
        refused(pairRaw(request(code(), sources = """[{"key":"shows","sourceId":"sonarr","adopt":true}]""")), HttpStatusCode.Conflict, "cannot_adopt")
        pair(request(code(), sources = """[{"key":"shows","sourceId":"shows-2"}]"""))
        pair(request(code(), sources = """[{"key":"shows","sourceId":"shows-2","adopt":true}]"""))
    }

    @Test
    fun `the spec's own pairing request pairs a connector set to adopt its apps' ids`() =
        withConnector(adopts = mapOf("shows" to "sonarr", "films" to "radarr")) {
            val example = javaClass.getResource("/protocol/examples/pairing-request.json")!!.readText()
            val answer = pair(example.replace("482913", code()))
            read(answer.token, "titles", "TitlePage", sourceId = "sonarr")
            read(answer.token, "titles", "TitlePage", sourceId = "radarr")
        }

    @Test
    fun `an https Couchdog must send its certificate`() = withConnector {
        refused(pairRaw(request(code(), address = "https://couchdog.lan:8788")), HttpStatusCode.BadRequest, "bad_request")
        val example = javaClass.getResource("/protocol/examples/pairing-request-https.json")!!.readText()
        val answer = pair(example.replace("482913", code()))
        assertEquals("3f5a0c9e1b7d2f4a6c8e0b1d3f5a7c9e1b3d5f7a9c0e2b4d6f8a0c1e3b5d7f90", connector.pairings.pairings.single().certificate)
        read(answer.token, "titles", "TitlePage")
    }

    @Test
    fun `pairings and the instance outlive a restart, and the token itself isn't kept`() {
        val dir = Files.createTempDirectory("relayarr")
        var token = ""
        var instance = ""
        withConnector(dir = dir) {
            token = pair().token
            instance = connector.pairings.instance
        }
        assertTrue(token !in Files.readString(dir.resolve("state.json")))
        withConnector(dir = dir) {
            assertEquals(instance, connector.pairings.instance)
            read(token, "titles", "TitlePage")
        }
    }

    @Test
    fun `the page shows the code`() = withConnector {
        pair()
        val page = test.client.get("/").bodyAsText()
        val code = code()
        assertTrue("<span>${code.take(3)}</span>" in page && "<span>${code.drop(3)}</span>" in page)
        // How many Couchdogs, never which.
        assertTrue("Paired with one Couchdog." in page)
        assertTrue("couchdog:8787" !in page && "shows-2" !in page)
        assertTrue("It changes every 10 minutes" in page)
        assertNull(connector.certificateCheck)
    }
}
