package relayarr

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import relayarr.arr.ApiClient
import relayarr.arr.RadarrActions
import relayarr.arr.SonarrActions
import relayarr.arr.arr
import relayarr.arr.bool
import relayarr.arr.get
import relayarr.arr.int
import relayarr.arr.str
import relayarr.protocol.AskedSeasons
import relayarr.protocol.FoundList
import relayarr.protocol.GetAnswer
import relayarr.protocol.GetRequest
import relayarr.protocol.ProtocolJson
import relayarr.protocol.Refusal
import relayarr.protocol.StopRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `get` and `stop` (spec §6.1, §6.4) against a Sonarr and a Radarr kept in memory. */
class ActionsTest {
    /** An app kept in memory: lists by path, items by `path/id`, lookups answered from [catalogue], commands kept. */
    private class App(name: String, val catalogue: Map<String, JsonElement>, val ignoresFilters: Boolean = false) {
        /** Its quality profiles: stock ones, and Relayarr's. */
        var profiles = """[{"id":1,"name":"Any"},{"id":4,"name":"HD-1080p"},{"id":5,"name":"Ultra-HD"},{"id":7,"name":"Relayarr HD-1080p"}]"""
        val items = mutableMapOf<String, MutableList<JsonObject>>()
        /** How many times its whole library was read. */
        var libraryReads = 0
        val commands = mutableListOf<String>()
        /** Its download queue: a record is gone once it's removed. */
        val queue = mutableListOf<JsonObject>()
        /** Queue records whose removal fails, and whether reading the queue does. */
        val failingRemovals = mutableSetOf<Int>()
        var queueUnreadable = false
        /** What reading the queue throws instead of answering, as a timeout or a refused connection does. */
        var queueThrows: (() -> Throwable)? = null
        /** What it grabbed moments ago: in its queue only once it has looked at its downloader. */
        val justGrabbed = mutableListOf<JsonObject>()
        /** Whether it never finishes looking at its downloader. */
        var refreshHangs = false
        private var refreshLooks = 0
        /** How many looks at its commands an import is still running for, and what it brings in once it's over. */
        var importLooks = 0
        var imports: () -> Unit = {}
        var importCommand = "ProcessMonitoredDownloads"
        /** The searches for titles it has under way, each over after [searchLooks] looks at its commands, and what they end with. */
        val searches = mutableListOf<JsonObject>()
        var searchLooks = 0
        var searchEnds: () -> Unit = {}
        /** How a look at its downloader ends. */
        var refreshEnds = "completed"
        /** Its history, and what its test of a downloader, by name, fails with. */
        val history = mutableListOf<JsonObject>()
        val downloaderFails = mutableMapOf<String, String>()
        /** What only shows in its queue once a downloader has been tried. */
        val unreached = mutableListOf<JsonObject>()
        /** Whether a search never answers. */
        var searchHangs = false
        val client = ApiClient(HttpClient(MockEngine { request ->
            val path = request.url.encodedPath.removePrefix("/api/v3")
            val parts = path.trim('/').split('/')
            fun ok(json: JsonElement) = respond(json.toString(), HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
            val body = (request.body as? TextContent)?.text?.let { Json.parseToJsonElement(it) }
            when {
                path.contains("lookup") && searchHangs -> kotlinx.coroutines.awaitCancellation()
                path.contains("lookup") -> catalogue[request.url.parameters["term"] ?: request.url.parameters["tmdbId"] ?: request.url.parameters["imdbId"] ?: ""]?.let(::ok)
                    ?: if (path.endsWith("/lookup")) ok(JsonArray(emptyList())) else respondError(HttpStatusCode.NotFound)
                path == "/command" && request.method == HttpMethod.Get -> {
                    if (searches.isNotEmpty()) {
                        val list = ok(JsonArray(searches.toList()))
                        if (--searchLooks == 0) { searches.clear(); searchEnds() }
                        return@MockEngine list
                    }
                    val running = importLooks > 0
                    if (running && --importLooks == 0) imports()
                    ok(Json.parseToJsonElement("""[{"id":1,"name":"RssSync","status":"started"},{"id":2,"name":"$importCommand","status":"${if (running) "started" else "completed"}"}]"""))
                }
                path == "/command/9" -> {
                    val done = !refreshHangs && ++refreshLooks % 2 == 0
                    if (done) { queue += justGrabbed; justGrabbed.clear() }
                    ok(Json.parseToJsonElement("""{"id":9,"status":"${if (done) refreshEnds else "started"}"}"""))
                }
                path == "/command" && body!!.jsonObject["name"].str() == "RefreshMonitoredDownloads" -> ok(Json.parseToJsonElement("""{"id":9,"status":"queued"}"""))
                path == "/command" -> { commands += body!!.jsonObject["name"].str()!!; ok(JsonObject(emptyMap())) }
                path.startsWith("/command/") && request.method == HttpMethod.Delete -> {
                    commands += "DELETE $path"
                    searches.removeAll { it["id"].int() == parts[1].toInt() }
                    ok(JsonObject(emptyMap()))
                }
                path.startsWith("/history/") && request.method == HttpMethod.Get && path !in items -> ok(JsonArray(history))
                path == "/downloadclient" -> ok(Json.parseToJsonElement("""[{"id":1,"name":"SAB","enable":true},{"id":2,"name":"Other","enable":true},{"id":3,"name":"Off","enable":false}]"""))
                path == "/downloadclient/test" -> {
                    justGrabbed += unreached
                    unreached.clear()
                    downloaderFails[body!!.jsonObject["name"].str()]?.let { respondError(HttpStatusCode.BadRequest, it) } ?: ok(JsonObject(emptyMap()))
                }
                path == "/qualityprofile" -> ok(Json.parseToJsonElement(profiles))
                path == "/rootfolder" -> ok(Json.parseToJsonElement("""[{"id":1,"path":"/data/tv"}]"""))
                path == "/queue" && queueThrows != null -> throw queueThrows!!()
                path == "/queue" && queueUnreadable -> respondError(HttpStatusCode.InternalServerError)
                path == "/queue" -> ok(Json.parseToJsonElement("""{"records":${JsonArray(queue)},"totalRecords":${queue.size}}"""))
                path == "/episode/monitor" -> {
                    val ids = body!!.jsonObject["episodeIds"].arr().mapNotNull { it.int() }
                    items["/episode"]?.replaceAll { e -> if (e["id"].int() in ids) JsonObject(e + ("monitored" to body.jsonObject["monitored"]!!)) else e }
                    ok(JsonObject(emptyMap()))
                }
                request.method == HttpMethod.Get && parts.size > 1 && path in items -> ok(JsonArray(items.getValue(path)))
                request.method == HttpMethod.Get && parts.size == 1 -> {
                    if (request.url.parameters.isEmpty()) libraryReads++
                    var list = items[path].orEmpty()
                    if (!ignoresFilters) request.url.parameters.names().forEach { k ->
                        val v = request.url.parameters[k]!!
                        if (k in setOf("tvdbId", "tmdbId", "seriesId", "seasonNumber")) list = list.filter { it[k].str() == v || it[k].int()?.toString() == v }
                    }
                    ok(JsonArray(list))
                }
                request.method == HttpMethod.Get -> items["/" + parts[0]]?.firstOrNull { it["id"].int() == parts[1].toInt() }?.let(::ok) ?: respondError(HttpStatusCode.NotFound)
                request.method == HttpMethod.Post && parts.size > 1 -> {
                    commands += "POST $path"
                    ok(JsonObject(emptyMap()))
                }
                request.method == HttpMethod.Post -> {
                    val list = items.getOrPut(path) { mutableListOf() }
                    val made = JsonObject(body!!.jsonObject + ("id" to JsonPrimitive(list.size + 1)))
                    list += made
                    if (path == "/series") {
                        // Sonarr reads the show's episodes: two in season 1 (aired), one in season 2 (yet to air), wanted as their season.
                        val wanted = made["seasons"].arr().filter { it["monitored"].bool() == true }.mapNotNull { it["seasonNumber"].int() }
                        items.getOrPut("/episode") { mutableListOf() } += listOf(1 to 1, 1 to 2, 2 to 1).mapIndexed { i, (s, n) ->
                            Json.parseToJsonElement("""{"id":${i + 1},"seriesId":${made["id"]},"seasonNumber":$s,"episodeNumber":$n,"monitored":${s in wanted},"hasFile":false,"airDateUtc":"${if (s == 1) "2019-07-0${n}T01:00:00Z" else "2099-01-01T01:00:00Z"}"}""").jsonObject
                        }
                    }
                    ok(made)
                }
                request.method == HttpMethod.Put -> {
                    val list = items.getValue("/" + parts[0])
                    list[list.indexOfFirst { it["id"].int() == parts[1].toInt() }] = body!!.jsonObject
                    ok(body)
                }
                request.method == HttpMethod.Delete && parts[0] == "queue" -> {
                    commands += "DELETE $path?${request.url.encodedQuery}"
                    val gone = queue.firstOrNull { it["id"].int() == parts[1].toInt() }
                    if (parts[1].toInt() in failingRemovals) respondError(HttpStatusCode.InternalServerError)
                    else if (gone == null) respondError(HttpStatusCode.NotFound)
                    else {
                        // The downloader's job goes with the first record removed: its other records go too, like Sonarr's.
                        queue.removeAll { it["downloadId"].str() == gone["downloadId"].str() }
                        ok(JsonObject(emptyMap()))
                    }
                }
                request.method == HttpMethod.Delete -> {
                    commands += "DELETE $path"
                    ok(JsonObject(emptyMap()))
                }
                else -> respondError(HttpStatusCode.MethodNotAllowed)
            }
        }), name, "http://app", "key")
    }

    private fun check(answer: GetAnswer) = Schemas.check("calls.json#/\$defs/GetAnswer", ProtocolJson.encodeToString(GetAnswer.serializer(), answer))

    private fun radarr() = App("Radarr", mapOf(
        "680" to Json.parseToJsonElement("""{"title":"Pulp Fiction","tmdbId":680,"imdbId":"tt0110912","year":1994}"""),
    ))

    @Test
    fun `a film new to Relayarr's own Radarr is added with Relayarr's profile and looked for, and asked again claims nothing`() = runTest {
        val app = radarr()
        val actions = RadarrActions(app.client, null, owns = true)
        val first = actions.get(GetRequest(ids = mapOf("tmdb" to "680")))
        check(first)
        assertEquals(relayarr.protocol.Claim(emptyList(), alreadyHere = false, alreadyWanted = false), first.claim)
        val added = app.items.getValue("/movie").single()
        assertEquals(7, added["qualityProfileId"].int())
        assertEquals(true, added["addOptions"]["searchForMovie"].bool())
        val again = actions.get(GetRequest(ids = mapOf("tmdb" to "680")))
        assertEquals(first.title, again.title)
        assertEquals(relayarr.protocol.Claim(emptyList(), alreadyHere = false, alreadyWanted = true), again.claim)
        assertEquals(1, app.items.getValue("/movie").size)
    }

    @Test
    fun `in the household's Radarr a film gets the profile most of their films use, never Relayarr's`() = runTest {
        val app = radarr()
        // Theirs: two films on Ultra-HD, one on Any, and two an older Relayarr added with its own.
        app.items["/movie"] = listOf(5, 1, 5, 7, 7).mapIndexed { i, p -> Json.parseToJsonElement("""{"id":${i + 1},"title":"Film $i","tmdbId":${9000 + i},"qualityProfileId":$p,"monitored":true}""").jsonObject }.toMutableList()
        RadarrActions(app.client, null).get(GetRequest(ids = mapOf("tmdb" to "680")))
        assertEquals(5, app.items.getValue("/movie").last()["qualityProfileId"].int())
    }

    @Test
    fun `with no titles yet, the household's stock HD-1080p, else the first profile they have`() = runTest {
        val app = radarr()
        RadarrActions(app.client, null).get(GetRequest(ids = mapOf("tmdb" to "680")))
        assertEquals(4, app.items.getValue("/movie").single()["qualityProfileId"].int())
        val bare = radarr()
        bare.profiles = """[{"id":3,"name":"Relayarr HD-1080p"},{"id":8,"name":"Mine"},{"id":9,"name":"Also mine"}]"""
        RadarrActions(bare.client, null).get(GetRequest(ids = mapOf("tmdb" to "680")))
        assertEquals(8, bare.items.getValue("/movie").single()["qualityProfileId"].int())
        // A tie goes to the one the app lists first.
        val tied = listOf(Json.parseToJsonElement("""{"id":3,"name":"Relayarr HD-1080p"}"""), Json.parseToJsonElement("""{"id":8,"name":"A"}"""), Json.parseToJsonElement("""{"id":9,"name":"B"}"""))
        assertEquals(8, relayarr.arr.AddProfile.pick(tied, listOf(9, 8, 3, 3, 3))!!["id"].int())
    }

    @Test
    fun `a profile chosen by name wins, in any case, and one they don't have falls back to the most used`() = runTest {
        val app = sonarr()
        SonarrActions(app.client, null, profile = "ultra-hd").get(GetRequest(ids = mapOf("tvdb" to "305288"), seasons = AskedSeasons(1)))
        assertEquals(5, app.items.getValue("/series").single()["qualityProfileId"].int())
        val other = sonarr()
        SonarrActions(other.client, null, profile = "Gone").get(GetRequest(ids = mapOf("tvdb" to "305288"), seasons = AskedSeasons(1)))
        assertEquals(4, other.items.getValue("/series").single()["qualityProfileId"].int())
    }

    @Test
    fun `Relayarr's own Sonarr gives new shows the profile chosen there, else Relayarr's 1080p one`() = runTest {
        val own = sonarr()
        SonarrActions(own.client, null, owns = true, profile = "ultra-hd").get(GetRequest(ids = mapOf("tvdb" to "305288"), seasons = AskedSeasons(1)))
        assertEquals(5, own.items.getValue("/series").single()["qualityProfileId"].int(), "one the household made there")
        val gone = sonarr()
        SonarrActions(gone.client, null, owns = true, profile = "Gone").get(GetRequest(ids = mapOf("tvdb" to "305288"), seasons = AskedSeasons(1)))
        assertEquals(7, gone.items.getValue("/series").single()["qualityProfileId"].int(), "one it doesn't have: Relayarr's 1080p")
        val unchosen = sonarr()
        SonarrActions(unchosen.client, null, owns = true).get(GetRequest(ids = mapOf("tvdb" to "305288"), seasons = AskedSeasons(1)))
        assertEquals(7, unchosen.items.getValue("/series").single()["qualityProfileId"].int(), "none chosen: Relayarr's 1080p")
    }

    @Test
    fun `Relayarr's own profile is never taken as the household's choice, named in any case`() = runTest {
        val app = sonarr()
        SonarrActions(app.client, null, profile = "relayarr hd-1080p").get(GetRequest(ids = mapOf("tvdb" to "305288"), seasons = AskedSeasons(1)))
        assertEquals(4, app.items.getValue("/series").single()["qualityProfileId"].int(), "the automatic pick: their stock HD-1080p")
    }

    @Test
    fun `the most-used pick is kept for hours, read again once that's passed or its profile is gone`() = runTest {
        val app = radarr()
        app.items["/movie"] = mutableListOf(Json.parseToJsonElement("""{"id":1,"title":"Theirs","tmdbId":1,"qualityProfileId":5,"monitored":true}""").jsonObject)
        val time = kotlin.time.TestTimeSource()
        val picker = relayarr.arr.AddProfile(app.client, "/api/v3/movie", owns = false, time = time)
        picker.warm()
        assertEquals(1, app.libraryReads)
        // The household moves everything to HD-1080p: kept as it was, for now.
        app.items.getValue("/movie").replaceAll { JsonObject(it + ("qualityProfileId" to JsonPrimitive(4))) }
        repeat(3) { assertEquals(5, picker.id()) }
        assertEquals(1, app.libraryReads, "an add reads the profiles alone")
        time += relayarr.arr.AddProfile.KEPT_FOR
        assertEquals(4, picker.id())
        assertEquals(2, app.libraryReads)
        // Its profile gone: worked out again at once.
        app.items.getValue("/movie").replaceAll { JsonObject(it + ("qualityProfileId" to JsonPrimitive(5))) }
        app.profiles = """[{"id":1,"name":"Any"},{"id":5,"name":"Ultra-HD"}]"""
        assertEquals(5, picker.id())
        assertEquals(3, app.libraryReads)
    }

    @Test
    fun `the profile is chosen in the environment by name, for the household's Sonarr and Radarr each`() {
        val config = Config(mapOf("RELAYARR_SONARR_PROFILE" to " HD-1080p ", "RELAYARR_RADARR_PROFILE" to ""))
        assertEquals("HD-1080p", config.sonarrProfile)
        assertEquals(null, config.radarrProfile, "blank is unset: the most used")
    }

    @Test
    fun `stopping a film leaves it unwanted, and one Radarr doesn't keep, or no catalogue knows, is not_found`() = runTest {
        val app = radarr()
        val actions = RadarrActions(app.client, null)
        assertEquals(HttpStatusCode.NotFound, assertFailsWith<Refusal> { actions.stop(StopRequest(ids = mapOf("tmdb" to "680"))) }.status)
        actions.get(GetRequest(ids = mapOf("tmdb" to "680")))
        actions.stop(StopRequest(ids = mapOf("tmdb" to "680")))
        assertEquals(false, app.items.getValue("/movie").single()["monitored"].bool())
        // Asked for again: wanted again, a claim of its own.
        val again = actions.get(GetRequest(ids = mapOf("tmdb" to "680")))
        assertEquals(relayarr.protocol.Claim(emptyList(), alreadyHere = false, alreadyWanted = false), again.claim)
        assertEquals(HttpStatusCode.NotFound, assertFailsWith<Refusal> { actions.get(GetRequest(ids = mapOf("tmdb" to "999999"))) }.status)
    }

    private fun sonarr() = App("Sonarr", mapOf(
        "tvdb:305288" to Json.parseToJsonElement(
            """[{"title":"Stranger Things","tvdbId":305288,"tmdbId":66732,"seasons":[{"seasonNumber":0,"monitored":false},{"seasonNumber":1,"monitored":true},{"seasonNumber":2,"monitored":true}]}]""",
        ),
    ))

    @Test
    fun `a show new to Sonarr wants only the seasons asked for, and later seasons never by themselves`() = runTest {
        val app = sonarr()
        val actions = SonarrActions(app.client, null)
        val answer = actions.get(GetRequest(ids = mapOf("tvdb" to "305288"), seasons = AskedSeasons(1)))
        check(answer)
        assertEquals(listOf(1), answer.claim.seasons)
        assertEquals(listOf(1, 2), answer.episodes)
        val added = app.items.getValue("/series").single()
        assertEquals("none", added["monitorNewItems"].str())
        assertEquals("skip", added["addOptions"]["monitor"].str(), "never none, which unmonitors it all")
        assertEquals(listOf(0 to false, 1 to true, 2 to false), added["seasons"].arr().map { it["seasonNumber"].int() to (it["monitored"].bool() == true) })
        // Again: nothing new.
        val again = actions.get(GetRequest(ids = mapOf("tvdb" to "305288"), seasons = AskedSeasons(1)))
        assertEquals(relayarr.protocol.Claim(emptyList(), alreadyHere = false, alreadyWanted = true), again.claim)
        // Season 2 asked for: its own claim, looked for.
        val second = actions.get(GetRequest(ids = mapOf("tvdb" to "305288"), seasons = AskedSeasons(2)))
        assertEquals(listOf(2), second.claim.seasons)
        assertTrue("SeasonSearch" in app.commands)
    }

    @Test
    fun `stopping a season leaves it and its episodes unwanted, and the whole show unwanted when asked`() = runTest {
        val app = sonarr()
        val actions = SonarrActions(app.client, null)
        actions.get(GetRequest(ids = mapOf("tvdb" to "305288"), seasons = AskedSeasons(1, 2)))
        actions.stop(StopRequest(ids = mapOf("tvdb" to "305288"), season = 2))
        val series = app.items.getValue("/series").single()
        assertEquals(listOf(1), series["seasons"].arr().filter { it["monitored"].bool() == true }.mapNotNull { it["seasonNumber"].int() })
        assertFalse(app.items.getValue("/episode").any { it["seasonNumber"].int() == 2 && it["monitored"].bool() == true })
        actions.stop(StopRequest(ids = mapOf("tmdb" to "66732")))
        assertEquals(false, app.items.getValue("/series").single()["monitored"].bool())
        assertEquals(HttpStatusCode.NotFound, assertFailsWith<Refusal> { actions.stop(StopRequest(ids = mapOf("tvdb" to "1"))) }.status)
        assertEquals(HttpStatusCode.NotFound, assertFailsWith<Refusal> { actions.get(GetRequest(ids = mapOf("tvdb" to "1"), seasons = AskedSeasons(1))) }.status)
    }

    @Test
    fun `what a source must have and hasn't is not_found, doing nothing`() = runTest {
        val radarr = radarr()
        val films = RadarrActions(radarr.client, null)
        films.get(GetRequest(ids = mapOf("tmdb" to "680")))
        assertEquals(HttpStatusCode.NotFound, assertFailsWith<Refusal> { films.deleteSeason(1, 1) }.status, "a film has no seasons")
        assertEquals(HttpStatusCode.NotFound, assertFailsWith<Refusal> { films.deleteFiles(1, relayarr.protocol.DeleteFiles(listOf(1))) }.status)
        assertEquals(HttpStatusCode.NotFound, assertFailsWith<Refusal> { films.search(99, relayarr.protocol.Search()) }.status)
        val sonarr = sonarr()
        val shows = SonarrActions(sonarr.client, null)
        assertEquals(HttpStatusCode.NotFound, assertFailsWith<Refusal> { shows.chooseEpisodes(relayarr.protocol.ChooseEpisodes(listOf(999), wanted = true)) }.status)
        assertEquals(HttpStatusCode.NotFound, assertFailsWith<Refusal> { shows.follow(relayarr.protocol.Follow(ids = mapOf("tmdb" to "1"))) }.status)
        assertTrue(sonarr.commands.isEmpty() && radarr.commands.count { it == "MoviesSearch" } == 0)
    }

    private fun check(found: FoundList) = Schemas.check("calls.json#/\$defs/FoundList", ProtocolJson.encodeToString(FoundList.serializer(), found))

    @Test
    // On the real clock: a test's own would run out the search's time while the app answers.
    fun `a film found by name says the first day it could be seen, in cinemas or at home, and none when Radarr has none`() = kotlinx.coroutines.runBlocking<Unit> {
        val app = App("Radarr", mapOf("light" to Json.parseToJsonElement(
            """[{"title":"Cinemas First","tmdbId":1,"year":2026,"inCinemas":"2026-11-20T00:00:00Z","digitalRelease":"2027-02-01T00:00:00Z","physicalRelease":"2027-03-01T00:00:00Z"},
            |{"title":"Home First","tmdbId":2,"year":2026,"inCinemas":"2026-12-04T00:00:00Z","digitalRelease":"2026-11-27T00:00:00Z"},
            |{"title":"Only A Year","tmdbId":3,"year":2028,"inCinemas":"0001-01-01T00:00:00Z"}]""".trimMargin(),
        )))
        val found = RadarrActions(app.client, null).lookup("light", "movie")
        check(found)
        assertEquals(listOf("2026-11-20", "2026-11-27", null), found.titles.map { it.released })
        assertEquals(listOf(2026, 2026, 2028), found.titles.map { it.year })
        assertTrue(found.titles.all { it.firstAired == null })
    }

    @Test
    // On the real clock: a test's own would run out the search's time while the app answers.
    fun `a show found by name, or by TheTVDB's id, says when it first aired`() = kotlinx.coroutines.runBlocking<Unit> {
        val show = """{"title":"Low Tide","tvdbId":300055,"year":2022,"firstAired":"2022-02-18T00:00:00Z"}"""
        val app = App("Sonarr", mapOf(
            "tide" to Json.parseToJsonElement("[$show,{\"title\":\"Announced\",\"tvdbId\":300056}]"),
            "tvdb:300055" to Json.parseToJsonElement("[$show]"),
        ))
        val actions = SonarrActions(app.client, null)
        val found = actions.lookup("tide", "show")
        check(found)
        assertEquals(listOf("2022-02-18", null), found.titles.map { it.firstAired })
        assertTrue(found.titles.all { it.released == null })
        assertEquals("2022-02-18", actions.lookupTvdb(300055).titles.single().firstAired)
    }

    @Test
    fun `a show followed by another catalogue's id is found through Sonarr's, specials and all`() = runTest {
        val app = App("Sonarr", sonarr().catalogue + ("tmdb:66732" to sonarr().catalogue.getValue("tvdb:305288")))
        val answer = SonarrActions(app.client, null).follow(relayarr.protocol.Follow(ids = mapOf("tmdb" to "66732"), seasons = AskedSeasons(0, 1)))
        check(answer)
        assertEquals(listOf(0, 1), answer.claim.seasons)
        assertEquals(listOf(0 to true, 1 to true, 2 to false), app.items.getValue("/series").single()["seasons"].arr().map { it["seasonNumber"].int() to (it["monitored"].bool() == true) })
    }

    @Test
    fun `a paused show switched on for what was asked wants that alone, never the seasons it still had flagged`() = runTest {
        val app = sonarr()
        val actions = SonarrActions(app.client, null)
        actions.get(GetRequest(ids = mapOf("tvdb" to "305288"), seasons = AskedSeasons(1, 2)))
        // Paused from its own page: the series off, its seasons still flagged.
        app.items.getValue("/series").replaceAll { JsonObject(it + ("monitored" to JsonPrimitive(false)) + ("monitorNewItems" to JsonPrimitive("all"))) }
        val answer = actions.get(GetRequest(ids = mapOf("tvdb" to "305288"), seasons = AskedSeasons(2)))
        assertEquals(listOf(2), answer.claim.seasons)
        val series = app.items.getValue("/series").single()
        assertEquals(true, series["monitored"].bool())
        assertEquals(listOf(2), series["seasons"].arr().filter { it["monitored"].bool() == true }.mapNotNull { it["seasonNumber"].int() })
        assertFalse(app.items.getValue("/episode").any { it["seasonNumber"].int() == 1 && it["monitored"].bool() == true })
        assertEquals("all", series["monitorNewItems"].str(), "a household's show keeps how it takes new seasons")
    }

    @Test
    fun `seasons all wants every regular season aired now, never specials or one yet to air, and follow takes it too`() = runTest {
        val app = sonarr()
        val actions = SonarrActions(app.client, null)
        val answer = actions.get(GetRequest(ids = mapOf("tvdb" to "305288"), seasons = AskedSeasons(all = true)))
        assertEquals(listOf(1), answer.claim.seasons, "as numbers: season 1 alone has aired")
        assertEquals(listOf(0 to false, 1 to true, 2 to false), app.items.getValue("/series").single()["seasons"].arr().map { it["seasonNumber"].int() to (it["monitored"].bool() == true) })
        assertEquals("none", app.items.getValue("/series").single()["monitorNewItems"].str())
        // Again: nothing new; and by follow, the same.
        assertEquals(emptyList(), actions.get(GetRequest(ids = mapOf("tvdb" to "305288"), seasons = AskedSeasons(all = true))).claim.seasons)
        assertEquals(emptyList(), actions.follow(relayarr.protocol.Follow(ids = mapOf("tvdb" to "305288"), seasons = AskedSeasons(all = true))).claim.seasons)
        // Wire: "all" read and written as the string.
        val read = relayarr.protocol.ProtocolJson.decodeFromString(GetRequest.serializer(), """{"ids":{"tvdb":"1"},"seasons":"all","future":true}""")
        assertEquals(AskedSeasons(all = true), read.seasons)
        assertTrue(read.future)
        Schemas.check("calls.json#/\$defs/GetRequest", relayarr.protocol.ProtocolJson.encodeToString(GetRequest.serializer(), read))
        assertEquals(AskedSeasons(), relayarr.protocol.ProtocolJson.decodeFromString(GetRequest.serializer(), """{"ids":{"tvdb":"1"}}""").seasons, "absent: none")
    }

    @Test
    fun `owning the apps, a show asked for takes no later seasons by itself, until future asks it to, and a stop ends that`() = runTest {
        val app = sonarr()
        val actions = SonarrActions(app.client, null, owns = true)
        fun newItems() = app.items.getValue("/series").single()["monitorNewItems"].str()
        actions.get(GetRequest(ids = mapOf("tvdb" to "305288"), seasons = AskedSeasons(1)))
        assertEquals("none", newItems())
        val following = actions.get(GetRequest(ids = mapOf("tvdb" to "305288"), seasons = AskedSeasons(1), future = true))
        assertEquals("all", newItems(), "future: the seasons to come")
        assertEquals(emptyList(), following.claim.seasons)
        assertFalse(following.claim.alreadyWanted, "following the seasons to come is new")
        // Asked later for one more season without future: what it follows stays.
        app.items.getValue("/series").replaceAll { JsonObject(it + ("monitored" to JsonPrimitive(false))) }
        actions.get(GetRequest(ids = mapOf("tvdb" to "305288"), seasons = AskedSeasons(2)))
        assertEquals("all", newItems())
        actions.stop(StopRequest(ids = mapOf("tvdb" to "305288")))
        assertEquals("none", newItems(), "a stop without a season ends future")
    }

    @Test
    fun `an app that ignores the filter, or a catalogue answering another title, is never taken at its word`() = runTest {
        val app = App("Radarr", radarr().catalogue + ("13" to Json.parseToJsonElement("""{"title":"Pulp Fiction","tmdbId":680}""")), ignoresFilters = true)
        val actions = RadarrActions(app.client, null)
        actions.get(GetRequest(ids = mapOf("tmdb" to "680")))
        // The library holds Pulp Fiction alone; a stop for another film must touch nothing.
        assertEquals(HttpStatusCode.NotFound, assertFailsWith<Refusal> { actions.stop(StopRequest(ids = mapOf("tmdb" to "13"))) }.status)
        assertEquals(true, app.items.getValue("/movie").single()["monitored"].bool())
        // Asked for 13, the catalogue answers 680: not 13, so nothing's added.
        assertEquals(HttpStatusCode.NotFound, assertFailsWith<Refusal> { actions.get(GetRequest(ids = mapOf("tmdb" to "13"))) }.status)
        assertEquals(1, app.items.getValue("/movie").size)
        val shows = App("Sonarr", sonarr().catalogue, ignoresFilters = true)
        val showActions = SonarrActions(shows.client, null)
        showActions.get(GetRequest(ids = mapOf("tvdb" to "305288"), seasons = AskedSeasons(1)))
        assertEquals(HttpStatusCode.NotFound, assertFailsWith<Refusal> { showActions.stop(StopRequest(ids = mapOf("tvdb" to "1"))) }.status)
        assertEquals(true, shows.items.getValue("/series").single()["monitored"].bool())
    }

    @Test
    fun `replacing turns down the copy that's there now, whatever order the history comes in`() = runTest {
        val app = radarr()
        val actions = RadarrActions(app.client, null)
        actions.get(GetRequest(ids = mapOf("tmdb" to "680")))
        app.items.getValue("/movie").replaceAll { JsonObject(it + ("movieFile" to Json.parseToJsonElement("""{"id":5,"path":"/data/movies/Pulp Fiction (1994)/Pulp Fiction.mkv"}"""))) }
        // Oldest first, and both copies imported at the same standard path.
        app.items["/history/movie"] = Json.parseToJsonElement("""[
            {"id":1,"date":"2026-11-01T00:00:00Z","eventType":"grabbed","downloadId":"A"},
            {"id":2,"date":"2026-11-01T01:00:00Z","eventType":"downloadFolderImported","downloadId":"A","data":{"importedPath":"/data/movies/Pulp Fiction (1994)/Pulp Fiction.mkv"}},
            {"id":3,"date":"2026-12-01T00:00:00Z","eventType":"grabbed","downloadId":"B"},
            {"id":4,"date":"2026-12-01T01:00:00Z","eventType":"downloadFolderImported","downloadId":"B","data":{"importedPath":"/data/movies/Pulp Fiction (1994)/Pulp Fiction.mkv"}}]""").arr().map { it.jsonObject }.toMutableList()
        actions.replace(1, relayarr.protocol.Replace())
        assertTrue("POST /history/failed/3" in app.commands, "${app.commands}")
        assertFalse("POST /history/failed/1" in app.commands)
    }

    @Test
    fun `an episode alone is wanted by itself, its season left as it was`() = runTest {
        val app = sonarr()
        val actions = SonarrActions(app.client, null)
        val answer = actions.get(GetRequest(ids = mapOf("tvdb" to "305288"), seasons = AskedSeasons(1), episode = 2))
        check(answer)
        assertEquals(listOf(2), answer.episodes)
        assertEquals(emptyList(), answer.claim.seasons)
        val episodes = app.items.getValue("/episode")
        assertEquals(listOf(2), episodes.filter { it["monitored"].bool() == true }.mapNotNull { it["id"].int() })
        assertTrue("EpisodeSearch" in app.commands)
    }

    @Test
    fun `a pack's item, named by its lowest id, pauses and removes the whole pack`() = runTest {
        val sent = mutableListOf<String>()
        val sonarr = ApiClient(HttpClient(MockEngine { request ->
            if (request.method == HttpMethod.Delete) sent += "DELETE ${request.url.encodedPath}?${request.url.encodedQuery}"
            val records = listOf(82, 77, 79).joinToString(",", "[", "]") { """{"id":$it,"seriesId":1,"downloadId":"SAB_P","title":"Severance.S01"}""" }
            respond(if (request.method == HttpMethod.Delete) "{}" else """{"totalRecords":3,"records":$records}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }), "Sonarr", "http://sonarr", "key")
        val sab = relayarr.arr.SabnzbdControl(ApiClient(HttpClient(MockEngine { request ->
            val form = (request.body as io.ktor.client.request.forms.FormDataContent).formData
            sent += "SABnzbd ${form["mode"]} ${form["name"]} ${form["value"]}"
            respond("""{"status":true}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }), "SABnzbd", "http://sab", ""), "sabkey")
        val actions = SonarrActions(sonarr, sab)
        actions.control(relayarr.protocol.Control("pause", 77))
        actions.fix(77, relayarr.protocol.Fix("remove"))
        assertEquals(listOf("SABnzbd queue pause SAB_P", "DELETE /api/v3/queue/77?removeFromClient=true&blocklist=true"), sent)
    }

    private fun queued(id: Int, vararg fields: String, job: String = "SAB_$id") = Json.parseToJsonElement("""{"id":$id,"downloadId":"$job"${fields.joinToString("") { ",$it" }}}""").jsonObject

    @Test
    fun `deleting a film first removes its downloads from the queue and the downloader, and leaves other films' alone`() = runTest {
        val app = radarr()
        val actions = RadarrActions(app.client, null, owns = true)
        val id = actions.get(GetRequest(ids = mapOf("tmdb" to "680"))).title
        app.queue += listOf(queued(31, "\"movieId\":$id"), queued(32, "\"movieId\":${id + 1}"))
        actions.deleteTitle(id)
        assertEquals(listOf("DELETE /queue/31?removeFromClient=true&blocklist=false", "DELETE /movie/$id"), app.commands.filter { it.startsWith("DELETE") })
        assertEquals(listOf(32), app.queue.mapNotNull { it["id"].int() })
    }

    @Test
    fun `deleting a show removes every queue item of it before the show goes, a season only that season's`() = runTest {
        val app = sonarr()
        val actions = SonarrActions(app.client, null)
        val id = actions.get(GetRequest(ids = mapOf("tvdb" to "305288"), seasons = AskedSeasons(1, 2))).title
        fun records() = listOf(
            queued(41, "\"seriesId\":$id", "\"seasonNumber\":1"),
            queued(42, "\"seriesId\":$id", "\"episode\":{\"seasonNumber\":2}"),
            queued(43, "\"seriesId\":${id + 1}", "\"seasonNumber\":1"),
        )
        app.queue += records()
        actions.deleteSeason(id, 2)
        assertEquals(listOf(41, 43), app.queue.mapNotNull { it["id"].int() }, "only season 2's item is removed")
        app.commands.clear()
        actions.deleteTitle(id)
        assertEquals(listOf("DELETE /queue/41?removeFromClient=true&blocklist=false", "DELETE /series/$id"), app.commands.filter { it.startsWith("DELETE") })
        assertEquals(listOf(43), app.queue.mapNotNull { it["id"].int() })
    }

    @Test
    fun `a season pack is one download with a record per episode, removed once, and the show still goes`() = runTest {
        val app = sonarr()
        val actions = SonarrActions(app.client, null)
        val id = actions.get(GetRequest(ids = mapOf("tvdb" to "305288"), seasons = AskedSeasons(1, 2))).title
        app.queue += listOf(51, 52, 53).map { queued(it, "\"seriesId\":$id", "\"seasonNumber\":1", job = "SAB_PACK") }
        val said = actions.deleteTitle(id)
        assertEquals(listOf("DELETE /queue/51?removeFromClient=true&blocklist=false", "DELETE /series/$id"), app.commands.filter { it.startsWith("DELETE") })
        assertFalse("couldn't be stopped" in said.said)
        app.queue += listOf(54, 55).map { queued(it, "\"seriesId\":$id", "\"seasonNumber\":1", job = "SAB_PACK2") }
        app.commands.clear()
        actions.stop(StopRequest(ids = mapOf("tvdb" to "305288"), season = 1))
        assertEquals(listOf("DELETE /queue/54?removeFromClient=true&blocklist=false"), app.commands.filter { it.startsWith("DELETE") })
    }

    @Test
    fun `a pack across seasons stops whole when one of its seasons is deleted`() = runTest {
        val app = sonarr()
        val actions = SonarrActions(app.client, null)
        val id = actions.get(GetRequest(ids = mapOf("tvdb" to "305288"), seasons = AskedSeasons(1, 2))).title
        app.queue += listOf(queued(61, "\"seriesId\":$id", "\"seasonNumber\":1", job = "SAB_MULTI"), queued(62, "\"seriesId\":$id", "\"seasonNumber\":2", job = "SAB_MULTI"))
        actions.deleteSeason(id, 2)
        assertEquals(emptyList(), app.queue.mapNotNull { it["id"].int() })
    }

    @Test
    fun `a delete stops watching the title first, and still deletes when the queue can't be read, saying so`() = runTest {
        val app = radarr()
        val actions = RadarrActions(app.client, null, owns = true)
        val id = actions.get(GetRequest(ids = mapOf("tmdb" to "680"))).title
        app.queueUnreadable = true
        app.commands.clear()
        val said = actions.deleteTitle(id)
        assertEquals(listOf("DELETE /movie/$id"), app.commands)
        assertEquals(false, app.items.getValue("/movie").single()["monitored"].bool(), "unmonitored before it went")
        assertTrue("Couldn't stop some of its downloads." in said.said)
        assertFalse("HTTP" in said.said || "500" in said.said)
    }

    /** A queue record of a download, for [of] ("movieId" or "seriesId" 1), its download in [state]. */
    private fun downloadOf(id: Int, of: String, state: String = "downloading") =
        Json.parseToJsonElement("""{"id":$id,"$of":1,"seasonNumber":1,"downloadId":"d$id","trackedDownloadState":"$state"}""").jsonObject

    @Test
    fun `a delete or a stop stops what was grabbed moments ago, not in the queue yet`() = runTest {
        val app = radarr()
        val actions = RadarrActions(app.client, null)
        actions.get(GetRequest(ids = mapOf("tmdb" to "680")))
        app.justGrabbed += downloadOf(81, "movieId")
        assertEquals("Pulp Fiction won't be downloaded. Files you have are kept.", actions.stop(StopRequest(ids = mapOf("tmdb" to "680"))).said)
        app.justGrabbed += downloadOf(82, "movieId")
        assertEquals("Pulp Fiction is deleted.", actions.deleteTitle(1).said)
        assertEquals(
            listOf("DELETE /queue/81?removeFromClient=true&blocklist=false", "DELETE /queue/82?removeFromClient=true&blocklist=false", "DELETE /movie/1"),
            app.commands.filter { it.startsWith("DELETE") },
        )
    }

    @Test
    fun `a Radarr that never finishes looking at its downloader still deletes, saying a download may be running`() = runTest {
        val app = radarr()
        val actions = RadarrActions(app.client, null)
        actions.get(GetRequest(ids = mapOf("tmdb" to "680")))
        app.refreshHangs = true
        assertTrue("Couldn't stop some of its downloads." in actions.deleteTitle(1).said)
        assertEquals("DELETE /movie/1", app.commands.last())
    }

    @Test
    fun `a film deleted while it's being imported goes only once the import is over, or says a file may be left`() = runTest {
        val app = radarr()
        val actions = RadarrActions(app.client, null)
        actions.get(GetRequest(ids = mapOf("tmdb" to "680")))
        app.queue += downloadOf(83, "movieId", "importing")
        app.importLooks = 3
        app.imports = { app.commands += "imported" }
        assertEquals("Pulp Fiction is deleted.", actions.deleteTitle(1).said)
        assertEquals(listOf("imported", "DELETE /movie/1"), app.commands.takeLast(2))

        app.queue += downloadOf(84, "movieId", "importing")
        app.importLooks = Int.MAX_VALUE
        assertEquals("Pulp Fiction is deleted. A download of it was still being added to the library, so a file of it may be left there.", actions.deleteTitle(1).said)
        assertEquals("DELETE /movie/1", app.commands.last())
    }

    @Test
    fun `a season deleted while it's being imported takes what the import brought in`() = runTest {
        val app = App("Sonarr", emptyMap())
        app.items["/series"] = mutableListOf(Json.parseToJsonElement("""{"id":1,"title":"Show","monitored":true,"seasons":[{"seasonNumber":1,"monitored":true}]}""").jsonObject)
        app.items["/episodefile"] = mutableListOf()
        app.queue += downloadOf(85, "seriesId", "importPending")
        app.importLooks = 3
        app.imports = { app.items.getValue("/episodefile") += Json.parseToJsonElement("""{"id":7,"seriesId":1,"seasonNumber":1,"size":5}""").jsonObject }
        val said = SonarrActions(app.client, null).deleteSeason(1, 1)
        assertEquals("Season 1 of Show is deleted.", said.said)
        assertEquals("DELETE /episodefile/bulk", app.commands.last())
    }

    /** A command searching for titles, as the app lists it. */
    private fun search(id: Int, name: String, body: String, status: String = "started") =
        Json.parseToJsonElement("""{"id":$id,"name":"$name","status":"$status","body":{$body}}""").jsonObject

    @Test
    fun `a film deleted while it's being searched for has what the search grabs stopped too`() = runTest {
        val app = radarr()
        val actions = RadarrActions(app.client, null)
        actions.get(GetRequest(ids = mapOf("tmdb" to "680")))
        app.searches += search(5, "MoviesSearch", """"movieIds":[1]""")
        app.searchLooks = 3
        app.searchEnds = { app.justGrabbed += downloadOf(86, "movieId") }
        assertEquals("Pulp Fiction is deleted.", actions.deleteTitle(1).said)
        assertEquals(listOf("DELETE /queue/86?removeFromClient=true&blocklist=false", "DELETE /movie/1"), app.commands.filter { it.startsWith("DELETE") })

        // One that goes on and on: deleted, and said. Another film's is no matter.
        app.searches += search(6, "MoviesSearch", """"movieIds":[1,2]""")
        app.searchLooks = Int.MAX_VALUE
        assertEquals("Pulp Fiction is deleted. A search for it was still running, so it may start downloading. If it does, stop it in your download app.", actions.deleteTitle(1).said)
        app.searches[0] = search(7, "MoviesSearch", """"movieIds":[2]""")
        assertEquals("Pulp Fiction is deleted.", actions.deleteTitle(1).said)
    }

    @Test
    fun `a search of a season that hasn't begun is taken back when the season is stopped, and only that season's`() = runTest {
        val app = App("Sonarr", emptyMap())
        app.items["/series"] = mutableListOf(Json.parseToJsonElement("""{"id":1,"title":"Show","tvdbId":9,"monitored":true,"seasons":[{"seasonNumber":1,"monitored":true},{"seasonNumber":2,"monitored":true}]}""").jsonObject)
        app.items["/episode"] = listOf(1 to 1, 2 to 2).map { (id, s) -> Json.parseToJsonElement("""{"id":$id,"seriesId":1,"seasonNumber":$s,"episodeNumber":1,"monitored":true}""").jsonObject }.toMutableList()
        app.searches += listOf(
            search(5, "SeasonSearch", """"seriesId":1,"seasonNumber":1""", "queued"),
            search(6, "EpisodeSearch", """"episodeIds":[1]""", "queued"),
            search(7, "SeasonSearch", """"seriesId":1,"seasonNumber":2""", "queued"),
            search(8, "EpisodeSearch", """"episodeIds":[2]""", "queued"),
            search(9, "SeasonSearch", """"seriesId":2,"seasonNumber":1""", "queued"),
        )
        app.searchLooks = Int.MAX_VALUE
        assertEquals("Season 1 of Show won't be downloaded. Files you have are kept.", SonarrActions(app.client, null).stop(StopRequest(ids = mapOf("tvdb" to "9"), season = 1)).said)
        assertEquals(listOf("DELETE /command/5", "DELETE /command/6"), app.commands.filter { it.startsWith("DELETE") })
    }

    @Test
    fun `a stuck download being imported by hand is waited for when its film is deleted`() = runTest {
        val app = radarr()
        val actions = RadarrActions(app.client, null)
        actions.get(GetRequest(ids = mapOf("tmdb" to "680")))
        app.queue += downloadOf(87, "movieId", "importBlocked")
        app.importCommand = "ManualImport"
        app.importLooks = 3
        app.imports = { app.commands += "imported" }
        assertEquals("Pulp Fiction is deleted.", actions.deleteTitle(1).said)
        assertEquals(listOf("imported", "DELETE /movie/1"), app.commands.takeLast(2))
    }

    /** A film in Radarr, with a download the history has as grabbed by [downloader] and its queue leaves out. */
    private suspend fun grabbedBy(downloader: String): Pair<App, RadarrActions> {
        val app = radarr()
        val actions = RadarrActions(app.client, null)
        actions.get(GetRequest(ids = mapOf("tmdb" to "680")))
        app.history += Json.parseToJsonElement("""{"id":1,"movieId":1,"eventType":"grabbed","downloadId":"d88","data":{"downloadClientName":"$downloader"}}""").jsonObject
        return app to actions
    }

    private val unreachable = """[{"propertyName":"Host","errorMessage":"Unable to connect"}]"""
    private val setUpWrong = """[{"propertyName":"MovieCategory","errorMessage":"Category is missing"},{"propertyName":"","errorMessage":"Careful","isWarning":true}]"""

    @Test
    fun `a download its downloader doesn't answer for is said when its film is deleted, where it can still be stopped`() = runTest {
        val (app, actions) = grabbedBy("SAB")
        app.downloaderFails["SAB"] = unreachable
        assertEquals("Pulp Fiction is deleted. Couldn't stop some of its downloads. Stop them in your download app.", actions.deleteTitle(1).said)
        assertTrue("top them in Radarr" in actions.stop(StopRequest(ids = mapOf("tmdb" to "680"))).said)
        app.downloaderFails.clear()
        app.refreshEnds = "failed"
        assertTrue("Couldn't stop some of its downloads." in actions.deleteTitle(1).said)
        val (_, off) = grabbedBy("Off")
        assertTrue("Couldn't stop some of its downloads." in off.deleteTitle(1).said)
    }

    @Test
    fun `an old download nothing is said of when its own downloader answers, whatever another does or its settings lack`() = runTest {
        val (app, actions) = grabbedBy("SAB")
        app.downloaderFails["Other"] = unreachable
        assertEquals("Pulp Fiction is deleted.", actions.deleteTitle(1).said)
        // One that doesn't say where it went: the downloader that's turned off is no matter.
        app.history += Json.parseToJsonElement("""{"id":2,"movieId":1,"eventType":"grabbed","downloadId":"d89"}""").jsonObject
        app.downloaderFails.clear()
        assertEquals("Pulp Fiction is deleted.", actions.deleteTitle(1).said)
        app.downloaderFails["SAB"] = setUpWrong
        assertEquals("Pulp Fiction is deleted.", actions.deleteTitle(1).said)
        // Set up wrong and given up on for a while: the test doesn't end that, so the queue still leaves it out.
        app.items["/health"] = mutableListOf(Json.parseToJsonElement("""{"source":"DownloadClientStatusCheck","type":"error"}""").jsonObject)
        assertTrue("Couldn't stop some of its downloads." in actions.deleteTitle(1).said)
    }

    @Test
    fun `a downloader that missed the first look and answers the second has its download stopped`() = runTest {
        val (app, actions) = grabbedBy("SAB")
        // It's being imported by then: that's waited for too.
        app.unreached += downloadOf(88, "movieId", "importPending")
        app.importLooks = 3
        app.imports = { app.commands += "imported" }
        assertEquals("Pulp Fiction is deleted.", actions.deleteTitle(1).said)
        assertEquals(listOf("DELETE /queue/88?removeFromClient=true&blocklist=false", "imported", "DELETE /movie/1"), app.commands.takeLast(3))
    }

    @Test
    fun `a search for everything missing isn't waited for, only said, and one yet to begin is no matter`() = runTest {
        val app = radarr()
        val actions = RadarrActions(app.client, null)
        actions.get(GetRequest(ids = mapOf("tmdb" to "680")))
        app.searches += search(5, "MissingMoviesSearch", "\"monitored\":true")
        app.searchLooks = 100
        assertEquals("Pulp Fiction is deleted. Radarr is searching for everything that's missing, so it may start downloading. If it does, stop it in your download app.", actions.deleteTitle(1).said)
        assertEquals(99, app.searchLooks, "looked at once")
        app.searches[0] = search(6, "MissingMoviesSearch", "\"monitored\":true", "queued")
        assertEquals("Pulp Fiction is deleted.", actions.deleteTitle(1).said)
        assertFalse(app.commands.any { it.startsWith("DELETE /command") })
    }

    @Test
    fun `a search by name an app doesn't answer fails as not answering inside Couchdog's 10 seconds`() = runTest {
        for (search in listOf<suspend (App) -> Unit>({ RadarrActions(it.client, null).lookup("x", null) }, { SonarrActions(it.client, null).lookup("x", null) })) {
            val app = radarr().apply { searchHangs = true }
            val from = testScheduler.currentTime
            assertFailsWith<java.io.IOException> { search(app) }
            assertTrue(testScheduler.currentTime - from < 10_000)
        }
    }

    @Test
    fun `one removal failing doesn't stop the others or the delete, and is said in plain words`() = runTest {
        val app = sonarr()
        val actions = SonarrActions(app.client, null)
        val id = actions.get(GetRequest(ids = mapOf("tvdb" to "305288"), seasons = AskedSeasons(1, 2))).title
        app.queue += listOf(queued(71, "\"seriesId\":$id"), queued(72, "\"seriesId\":$id"))
        app.failingRemovals += 71
        val said = actions.deleteTitle(id)
        assertEquals(listOf(71), app.queue.mapNotNull { it["id"].int() })
        assertEquals("DELETE /series/$id", app.commands.last())
        assertTrue("Couldn't stop some of its downloads." in said.said)
        assertFalse("HTTP" in said.said || "500" in said.said)
    }

    @Test
    fun `a delete still goes when the queue read times out or the connection fails, saying so`() = runTest {
        val failures = listOf<() -> Throwable>(
            { HttpRequestTimeoutException("http://radarr/api/v3/queue", 1000) },
            { java.net.ConnectException("Connection refused") },
        )
        for (failure in failures) {
            val app = radarr()
            val actions = RadarrActions(app.client, null, owns = true)
            val id = actions.get(GetRequest(ids = mapOf("tmdb" to "680"))).title
            app.queueThrows = failure
            app.commands.clear()
            val said = actions.deleteTitle(id)
            assertEquals(listOf("DELETE /movie/$id"), app.commands)
            assertEquals(false, app.items.getValue("/movie").single()["monitored"].bool(), "unmonitored before it went")
            assertTrue("Couldn't stop some of its downloads." in said.said)
            assertFalse("Connection" in said.said || "timeout" in said.said.lowercase())
        }
    }
}
