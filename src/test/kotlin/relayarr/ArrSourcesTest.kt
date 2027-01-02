package relayarr

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import relayarr.arr.ApiClient
import relayarr.arr.RadarrFilms
import relayarr.arr.SonarrShows
import relayarr.arr.arr
import relayarr.arr.get
import relayarr.arr.int
import relayarr.protocol.Episodes
import relayarr.protocol.Files
import relayarr.protocol.Imports
import relayarr.protocol.ProtocolJson
import relayarr.protocol.Title
import relayarr.protocol.TitlePage
import relayarr.protocol.UpcomingList
import relayarr.source.PathMap
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Sonarr's and Radarr's answers (captured from the pinned images, Sonarr 4.0.20 and Radarr 7.0.3, in
 * `src/test/resources`) read into the protocol's terms, each checked against its schema.
 */
class ArrSourcesTest {
    /** Every call the apps were asked, in order; safe to add to at once, as calls go out together. */
    private val asked = java.util.concurrent.CopyOnWriteArrayList<String>()

    private fun client(app: String, answers: Map<String, String>): ApiClient {
        val engine = MockEngine { request ->
            asked += request.url.encodedPath + "?" + request.url.encodedQuery
            assertEquals("key", request.headers["X-Api-Key"])
            // Answered by path, or by path and the history's event type, or by path and the query.
            val body = answers[request.url.encodedPath + "?" + request.url.encodedQuery]
                ?: request.url.parameters["eventType"]?.let { answers[request.url.encodedPath + "#" + it] }
                ?: answers[request.url.encodedPath] ?: return@MockEngine respondError(HttpStatusCode.NotFound)
            respond(body, HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }
        return ApiClient(HttpClient(engine), app, "http://$app:1", "key")
    }

    private fun resource(path: String) = javaClass.getResource("/$path")!!.readText()

    /** The item with [id] in a list the app answered, as it answers it alone. */
    private fun one(path: String, id: Int) = kotlinx.serialization.json.Json.parseToJsonElement(resource(path)).arr()
        .first { it["id"].int() == id }.toString()

    private val sonarrAnswers = mapOf(
        "/api/v3/series" to resource("sonarr/series.json"),
        "/api/v3/series/1" to one("sonarr/series.json", 1),
        "/api/v3/episode" to resource("sonarr/episodes.json"),
        "/api/v3/episode/22" to """{"id":22,"seriesId":1}""",
        "/api/v3/episodefile" to resource("sonarr/episodefiles.json"),
        "/api/v3/qualityprofile" to resource("sonarr/qualityprofile.json"),
        "/api/v3/diskspace" to resource("sonarr/diskspace.json"),
        "/api/v3/health" to resource("sonarr/health.json"),
        "/api/v3/rootfolder" to """[{"path":"/tv/","freeSpace":1392311427072,"id":1}]""",
        "/api/v3/calendar" to """[{"seriesId":1,"seasonNumber":3,"episodeNumber":1,"title":"Hello","airDate":"2026-12-19",
            |"airDateUtc":"2026-12-19T02:00:00Z","id":90},{"seriesId":1,"seasonNumber":3,"episodeNumber":2,"id":91}]""".trimMargin(),
        "/api/v3/history/since#episodeFileDeleted" to """[
            |{"episodeId":24,"seriesId":1,"date":"2026-12-14T10:00:00Z","eventType":"episodeFileDeleted","data":{"reason":"Upgrade"}},
            |{"episodeId":22,"seriesId":1,"date":"2026-12-14T08:00:00Z","eventType":"episodeFileDeleted","data":{"reason":"Manual"}}]""".trimMargin(),
        "/api/v3/history/since" to """[
            |{"episodeId":24,"seriesId":1,"date":"2026-12-14T10:00:01Z","eventType":"downloadFolderImported",
            | "episode":{"seasonNumber":1,"episodeNumber":3,"hasFile":true},"series":{"title":"Severance"}},
            |{"episodeId":22,"seriesId":1,"date":"2026-12-14T09:30:12.5Z","eventType":"downloadFolderImported",
            | "episode":{"seasonNumber":1,"episodeNumber":1,"hasFile":true},
            | "series":{"title":"Severance (2022)","year":2022,"tvdbId":371980,"tmdbId":95396,"imdbId":"tt11280740"}},
            |{"episodeId":23,"seriesId":1,"date":"2026-12-14T09:31:00Z","eventType":"downloadFolderImported",
            | "episode":{"seasonNumber":1,"episodeNumber":2,"hasFile":false},"series":{"title":"Severance"}}]""".trimMargin(),
    )

    private fun sonarr(paths: PathMap = PathMap()) = SonarrShows(client("Sonarr", sonarrAnswers), paths)

    @Test
    fun `Sonarr's series are titles`() = runTest {
        val titles = sonarr().titles()
        val json = ProtocolJson.encodeToString(TitlePage.serializer(), TitlePage(titles))
        Schemas.check("calls.json#/\$defs/TitlePage", json)
        val show = titles.single()
        assertEquals(mapOf("tmdb" to "95396", "tvdb" to "371980", "imdb" to "tt11280740"), show.ids)
        assertEquals("Severance", show.description.name)
        assertEquals("/data/tv/Severance", show.path)
        assertEquals(1, show.files)
        assertEquals("Any", show.quality?.name)
        assertEquals(listOf(0 to false, 1 to false, 2 to false), show.seasons.map { it.number to it.wanted })
    }

    @Test
    fun `paths are mapped into Couchdog's space`() = runTest {
        val shows = sonarr(PathMap.parse("/data/tv=/media/shows"))
        assertEquals("/media/shows/Severance", shows.title(1)!!.path)
        assertTrue(shows.files(1)!!.single().path.startsWith("/media/shows/Severance/Season 1/"))
        // Sonarr's /tv/ isn't mapped: as it is, without the trailing slash.
        assertEquals(listOf("/tv"), shows.roots())
    }

    @Test
    fun `a show's episodes, files and the show of an episode`() = runTest {
        val shows = sonarr()
        val episodes = shows.episodes(1, pictures = true)!!
        Schemas.check("calls.json#/\$defs/Episodes", ProtocolJson.encodeToString(Episodes.serializer(), Episodes(episodes)))
        val first = episodes.first { it.season == 1 && it.number == 1 }
        assertEquals(1, first.fileId)
        assertTrue(first.file!!.endsWith("S01E01 - Good News About Hell WEBDL-1080p.mkv"))
        assertTrue(first.description.still!!.startsWith("https://"))
        assertTrue("includeImages=true" in asked.first { it.startsWith("/api/v3/episode?") })
        val files = shows.files(1)!!
        Schemas.check("calls.json#/\$defs/Files", ProtocolJson.encodeToString(Files.serializer(), Files(files)))
        assertEquals(listOf(1), files.single().numbers)
        assertEquals(2_000_000, files.single().sizeBytes)
        assertEquals(1, shows.showOf(22))
        assertNull(shows.showOf(5))
        assertNull(shows.episodes(5, pictures = false))
        assertNull(shows.title(5))
    }

    @Test
    fun `imports are first copies still on disk, upcoming what airs`() = runTest {
        val shows = sonarr()
        val imports = shows.importsSince(Instant.parse("2026-12-14T00:00:00Z"))
        Schemas.check("calls.json#/\$defs/Imports", ProtocolJson.encodeToString(Imports.serializer(), Imports(imports)))
        // Episode 3's import replaced a copy (its old file deleted for an upgrade a second before): not a first copy.
        val one = imports.single()
        assertEquals("Severance", one.name)
        assertEquals("2026-12-14T09:30:12.500Z", one.at)
        assertTrue(asked.any { "eventType=downloadFolderImported" in it })
        val upcoming = shows.upcoming(Instant.parse("2026-12-14T00:00:00Z"), Instant.parse("2026-12-21T00:00:00Z"))
        Schemas.check("calls.json#/\$defs/UpcomingList", ProtocolJson.encodeToString(UpcomingList.serializer(), UpcomingList(upcoming)))
        assertEquals(listOf(3 to 1), upcoming.map { it.season to it.number })
    }

    @Test
    // In real time: health's wait is the wall clock's, which a test's virtual time would skip.
    fun `health, disk and roots`() = kotlinx.coroutines.runBlocking<Unit> {
        val shows = sonarr()
        // Sonarr's own four lines become the household's words: two that matter (no indexer, no download client), and
        // Allowed Hosts left to Relayarr's log and page, where its own lines are kept in full.
        assertEquals(
            listOf("Sonarr has no indexer to search with, so it can't find downloads.", "Sonarr can't reach its download client, so nothing downloads."),
            shows.problems(),
        )
        assertEquals(4, shows.ownLines.size)
        assertTrue(shows.ownLines.any { "Allowed Hosts" in it })
        assertTrue(shows.disk()!!.totalBytes > 0)
        val down = SonarrShows(ApiClient(HttpClient(MockEngine { throw java.io.IOException("refused") }), "Sonarr", "http://x", "key"), PathMap())
        assertEquals(listOf("Sonarr isn't answering."), down.problems())
        val refusing = SonarrShows(client("Sonarr", emptyMap()).let {
            ApiClient(HttpClient(MockEngine { respondError(HttpStatusCode.Unauthorized) }), "Sonarr", "http://x", "key")
        }, PathMap())
        assertEquals(listOf("Sonarr turned down Relayarr's key: check it on Relayarr's page."), refusing.problems())
    }

    private val radarrAnswers = mapOf(
        "/api/v3/movie" to resource("radarr/movies.json"),
        "/api/v3/movie/1" to one("radarr/movies.json", 1),
        "/api/v3/movie?tmdbId=603" to "[" + one("radarr/movies.json", 1) + "]",
        "/api/v3/qualityprofile" to resource("radarr/qualityprofile.json"),
        "/api/v3/calendar" to """[
            |{"id":4,"title":"Coming","hasFile":false,"inCinemas":"2026-11-01T00:00:00Z","digitalRelease":"2026-12-16T00:00:00Z"},
            |{"id":5,"title":"Later","hasFile":false,"inCinemas":"2026-12-15T00:00:00Z","digitalRelease":"2027-03-01T00:00:00Z"},
            |{"id":6,"title":"Here","hasFile":true,"digitalRelease":"2026-12-16T00:00:00Z"}]""".trimMargin(),
        "/api/v3/history/since" to """[
            |{"movieId":1,"date":"2026-12-14T10:00:00Z","eventType":"downloadFolderImported","movie":{"title":"The Matrix","year":1999,"tmdbId":603,"movieFileId":1}},
            |{"movieId":2,"date":"2026-12-14T10:05:00Z","eventType":"downloadFolderImported","movie":{"title":"Gone","movieFileId":0}},
            |{"movieId":3,"date":"2026-12-14T10:06:00Z","eventType":"downloadFolderImported","movie":{"title":"Better","movieFileId":9}}]""".trimMargin(),
        "/api/v3/history/since#movieFileDeleted" to """[
            |{"movieId":3,"date":"2026-12-14T10:05:58Z","eventType":"movieFileDeleted","data":{"reason":"Upgrade"}}]""".trimMargin(),
    )

    @Test
    fun `Radarr's films are titles, with their file`() = runTest {
        val films = RadarrFilms(client("Radarr", radarrAnswers), PathMap())
        val film = films.titles().first { it.id == 1 }
        assertEquals(3, films.titles().size)
        Schemas.check("types.json#/\$defs/Title", ProtocolJson.encodeToString(Title.serializer(), film))
        assertEquals(mapOf("tmdb" to "603", "imdb" to "tt0133093"), film.ids)
        assertEquals("/data/movies/The Matrix (1999)/The Matrix (1999) Bluray-1080p.mkv", film.file)
        assertEquals("2001-03-19", film.description.released)
        assertEquals(emptyList(), films.episodes(1, pictures = false))
        assertNull(films.episodes(9, pictures = false))
        assertEquals(3_000_000, films.files(1)!!.single().sizeBytes)
        assertEquals(listOf(1), films.importsSince(Instant.EPOCH).map { it.title })
        val upcoming = films.upcoming(Instant.parse("2026-12-14T00:00:00Z"), Instant.parse("2026-12-21T00:00:00Z"))
        // Film 5 is only in cinemas then: nothing can be got of it yet.
        assertEquals(listOf(4 to "2026-12-16T00:00:00Z"), upcoming.map { it.title to it.at })
        // By TMDB's id, Radarr is asked for that one film, not the whole library.
        asked.clear()
        assertEquals(listOf(1), films.titlesByIds(mapOf("tmdb" to "603", "anidb" to "1")).map { it.id })
        assertTrue(asked.none { it == "/api/v3/movie?" }, "asked $asked")
        assertEquals(emptyList(), films.titlesByIds(mapOf("tmdb" to "1")))
    }

    @Test
    fun `what isn't the app's API is the app's fault, said as such`() = kotlinx.coroutines.runBlocking<Unit> {
        val html = ApiClient(HttpClient(MockEngine { respond("<html>Sign in</html>", HttpStatusCode.OK) }), "Sonarr", "http://x", "key")
        val shows = SonarrShows(html, PathMap())
        assertEquals(listOf("Something other than Sonarr answered at its address."), shows.problems())
        kotlin.test.assertFailsWith<relayarr.arr.NotItsApi> { shows.titles() }
    }

    @Test
    fun `a slow app's health is said within Couchdog's 5 s`() = kotlinx.coroutines.runBlocking<Unit> {
        val slow = ApiClient(HttpClient(MockEngine { kotlinx.coroutines.delay(10_000); respond("[]", HttpStatusCode.OK) }), "Sonarr", "http://x", "key")
        val started = System.nanoTime()
        assertEquals(listOf("Sonarr isn't answering."), SonarrShows(slow, PathMap()).problems())
        assertTrue(System.nanoTime() - started < 5_000_000_000L)
    }

    @Test
    fun `by TheTVDB's id, Sonarr is asked for that one show`() = runTest {
        val answers = sonarrAnswers + ("/api/v3/series?tvdbId=371980" to resource("sonarr/series.json"))
        val shows = SonarrShows(client("Sonarr", answers), PathMap())
        assertEquals(listOf(1), shows.titlesByIds(mapOf("tvdb" to "371980")).map { it.id })
        assertTrue(asked.none { it == "/api/v3/series?" }, "asked $asked")
        // By IMDb's alone, from the list.
        assertEquals(listOf(1), shows.titlesByIds(mapOf("imdb" to "tt11280740")).map { it.id })
    }

    @Test
    fun `the apps' health in the household's words - what matters said plainly, the rest dropped, the disk when nearly full`() {
        fun check(source: String, type: String = "warning") = relayarr.arr.HealthWords.Check(source, type, "$source said in Sonarr's own words")
        val words = relayarr.arr.HealthWords.of(
            "Radarr",
            listOf(check("DownloadClientStatusCheck", "error"), check("RemotePathMappingCheck"), check("RootFolderCheck", "error"), check("IndexerStatusCheck"),
                check("UpdateCheck"), check("AllowedHostsCheck"), check("ProxyCheck", "error"), check("SomethingNew", "error"), check("SomethingElse")),
        )
        assertEquals(
            listOf(
                "Radarr can't reach its download client, so nothing downloads.",
                "Radarr can't move finished downloads into the library.",
                "Radarr's library folder is missing or can't be written to.",
                "Radarr's indexers aren't answering, so it can't find downloads.",
                "Radarr reports a problem: SomethingNew said in Sonarr's own words.",
            ),
            words,
        )
        assertTrue(words.none { "SomethingElse" in it || "ProxyCheck" in it }, "a warning it has no sentence for, and noise, left out")
        assertEquals(
            listOf("Radarr reports a problem. Relayarr's page has the details."),
            relayarr.arr.HealthWords.of("Radarr", listOf(relayarr.arr.HealthWords.Check("SomethingNew", "error", " "))),
            "an error saying nothing",
        )
        fun full(path: String, folder: String, free: Long, total: Long) = relayarr.arr.HealthWords.driveNearlyFull(
            relayarr.arr.NewTitles.Drive(path, folder, relayarr.protocol.Disk(free, total)),
        )
        val fit = "Free up some space there so new downloads fit."
        assertEquals("Drive D: is nearly full (8 GB free). $fit", full("D:\\", "D:\\Movies", 8_000_000_000, 4_000_000_000_000))
        assertEquals("The drive with /data is nearly full (40 GB free). $fit", full("/data", "/data/tv", 40_000_000_000, 1_000_000_000_000), "under 5%")
        assertEquals("The drive with /data/tv is nearly full (8 GB free). $fit", full("/", "/data/tv", 8_000_000_000, 1_000_000_000_000), "the main drive")
        kotlin.test.assertNull(full("/data", "/data/tv", 500_000_000_000, 2_000_000_000_000))
    }

    @Test
    fun `a title gone from the app's catalogue is named, from the app's own list`() {
        fun said(app: String, source: String, names: List<String>) = relayarr.arr.HealthWords.of(
            app, listOf(relayarr.arr.HealthWords.Check(source, "error", "Die Serie X wurde aus TheTVDB entfernt")), mapOf(source to names),
        ).single()
        assertEquals("Example Show: Extras is no longer on TheTVDB, so Sonarr can't keep it up to date.", said("Sonarr", "RemovedSeriesCheck", listOf("Example Show: Extras")))
        assertEquals(
            "Love, Death & Robots, Bar (2020) and Baz are no longer on TheTVDB, so Sonarr can't keep them up to date.",
            said("Sonarr", "RemovedSeriesCheck", listOf("Love, Death & Robots", "Bar (2020)", "Baz")),
        )
        assertEquals("A, B and 3 others are no longer on TMDb, so Radarr can't keep them up to date.", said("Radarr", "RemovedMovieCheck", listOf("A", "B", "C", "D", "E")))
        assertEquals("Some of Sonarr's shows are no longer on TheTVDB, so Sonarr can't keep them up to date.", said("Sonarr", "RemovedSeriesCheck", emptyList()))
    }

    @Test
    fun `another error in the app's own words, on one line, short, ending once`() {
        fun said(message: String) = relayarr.arr.HealthWords.of("Radarr", listOf(relayarr.arr.HealthWords.Check("SomethingNew", "error", message))).single()
        assertEquals("Radarr reports a problem: Is the disk full?", said("Is the disk full?"))
        assertEquals("Radarr reports a problem: It stopped (code 3).", said("It stopped (code 3)"))
        assertEquals("Radarr reports a problem: Two lines here.", said("Two lines\n  here."))
        val long = said("x".repeat(500))
        assertTrue(long.endsWith("…"))
        assertEquals("Radarr reports a problem: ".length + 200, long.length)
    }

    @Test
    // In real time: health's wait is the wall clock's, which a test's virtual time would skip.
    fun `a removed show is named from Sonarr's series, whatever language its message is in`() = kotlinx.coroutines.runBlocking<Unit> {
        val answers = sonarrAnswers + mapOf(
            "/api/v3/health" to """[{"source":"RemovedSeriesCheck","type":"error","message":"Die Serie Gone (tvdbid 9) wurde aus TheTVDB entfernt"}]""",
            "/api/v3/series" to """[{"id":1,"title":"Kept","status":"continuing"},{"id":2,"title":"Gone Show","status":"deleted"}]""",
        )
        assertEquals(listOf("Gone Show is no longer on TheTVDB, so Sonarr can't keep it up to date."), SonarrShows(client("Sonarr", answers), PathMap()).problems())
    }

    @Test
    // In real time, as health's own: its deadline is the wall clock's.
    fun `a library too slow to read leaves the names out, within health's time, and isn't read again at once`() = kotlinx.coroutines.runBlocking<Unit> {
        var listReads = 0
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/v3/health" -> respond("""[{"source":"RemovedSeriesCheck","type":"error","message":"…"}]""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
                "/api/v3/series" -> { listReads++; kotlinx.coroutines.delay(30_000); respond("[]", HttpStatusCode.OK, headersOf("Content-Type", "application/json")) }
                else -> respond("[]", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
            }
        }
        val shows = SonarrShows(ApiClient(HttpClient(engine), "Sonarr", "http://x", "key"), PathMap())
        val started = System.nanoTime()
        val said = listOf("Some of Sonarr's shows are no longer on TheTVDB, so Sonarr can't keep them up to date.")
        assertEquals(said, shows.problems())
        assertTrue(System.nanoTime() - started < 4_900_000_000L, "within health's time")
        assertEquals(said, shows.problems())
        assertEquals(1, listReads, "not read again straight after running out of time")
    }

    @Test
    fun `a season's aired episodes count whether or not Sonarr wants them`() {
        fun json(text: String) = kotlinx.serialization.json.Json.parseToJsonElement(text)
        fun season(n: Int, counted: Int, total: Int, extra: String = "") = """{"seasonNumber":$n,"statistics":{"episodeCount":$counted,"totalEpisodeCount":$total$extra}}"""
        // An ended show nobody asked for: Sonarr counts nothing, but every season aired whole.
        val ended = json("""{"status":"ended","ended":true,"lastAired":"2018-11-02T00:00:00Z","seasons":[${season(1, 0, 13)},${season(2, 0, 13)}]}""")
        assertEquals(listOf(13, 13), ended["seasons"].arr().map { relayarr.arr.airedIn(ended, it) })
        // Still running: the seasons before its last aired whole; its last, what Sonarr counts; one with its own dates, by them.
        val running = json("""{"status":"continuing","lastAired":"2026-12-01T00:00:00Z","seasons":[${season(1, 0, 9)},${season(2, 3, 10, ",\"previousAiring\":\"2026-12-01T00:00:00Z\",\"nextAiring\":\"2026-12-20T00:00:00Z\"")},${season(3, 0, 8)}]}""")
        assertEquals(listOf(9, 3, 0), running["seasons"].arr().map { relayarr.arr.airedIn(running, it) })
        // Never aired at all.
        val upcoming = json("""{"status":"upcoming","seasons":[${season(1, 0, 10)}]}""")
        assertEquals(0, relayarr.arr.airedIn(upcoming, upcoming["seasons"].arr()[0]))
    }

    @Test
    fun `a running show's last season, nobody asked for, counts its aired episodes from Sonarr's own list`() = runTest {
        val series = """[{"id":7,"title":"Still Airing","tvdbId":81797,"status":"continuing","lastAired":"2026-12-01T00:00:00Z","monitored":true,
            |"statistics":{"episodeFileCount":0},"seasons":[
            |{"seasonNumber":1,"monitored":true,"statistics":{"episodeCount":0,"totalEpisodeCount":10}},
            |{"seasonNumber":2,"monitored":false,"statistics":{"episodeCount":0,"totalEpisodeCount":8}}]}]""".trimMargin()
        val episodes = (1..8).joinToString(",", "[", "]") { n ->
            """{"id":$n,"seasonNumber":2,"episodeNumber":$n,"airDateUtc":"${if (n <= 3) "2026-11-0${n}T00:00:00Z" else "2099-01-01T00:00:00Z"}"}"""
        }
        val shows = SonarrShows(client("Sonarr", mapOf("/api/v3/series" to series, "/api/v3/series/7" to series.trim().removePrefix("[").removeSuffix("]"), "/api/v3/episode" to episodes, "/api/v3/qualityprofile" to "[]")), PathMap())
        assertEquals(listOf(1 to 10, 2 to 3), shows.titles().single().seasons.map { it.number to it.aired })
        assertEquals(listOf(1 to 10, 2 to 3), shows.title(7)!!.seasons.map { it.number to it.aired }, "the same, one title alone")
        // And found by its catalogue id, as Couchdog looks titles up.
        assertEquals(listOf(1 to 10, 2 to 3), shows.titlesByIds(mapOf("tvdb" to "81797")).single().seasons.map { it.number to it.aired }, "the same, by its tvdb id")
        // Only that season asked for, and once in five minutes.
        val reads = asked.filter { it.startsWith("/api/v3/episode?") }
        assertEquals(1, reads.size, "$reads")
        assertTrue("seasonNumber=2" in reads.single() && "seriesId=7" in reads.single(), reads.single())
    }

    @Test
    fun `a last season Sonarr can't count falls back to its estimate, isn't asked again at once, and ended or counted shows never ask`() = runTest {
        val running = """{"id":7,"title":"Still Airing","tvdbId":81797,"status":"continuing","lastAired":"2026-12-01T00:00:00Z","monitored":true,
            |"statistics":{"episodeFileCount":0},"seasons":[
            |{"seasonNumber":1,"monitored":true,"statistics":{"episodeCount":0,"totalEpisodeCount":10}},
            |{"seasonNumber":2,"monitored":false,"statistics":{"episodeCount":0,"totalEpisodeCount":8}}]}""".trimMargin()
        val ended = """{"id":8,"title":"Over","tvdbId":1,"status":"ended","ended":true,"lastAired":"2018-01-01T00:00:00Z","monitored":true,"statistics":{},
            |"seasons":[{"seasonNumber":1,"monitored":false,"statistics":{"episodeCount":0,"totalEpisodeCount":6}}]}""".trimMargin()
        val counted = """{"id":9,"title":"Wanted","tvdbId":2,"status":"continuing","lastAired":"2026-12-01T00:00:00Z","monitored":true,"statistics":{},
            |"seasons":[{"seasonNumber":1,"monitored":true,"statistics":{"episodeCount":4,"totalEpisodeCount":10,"previousAiring":"2026-12-01T00:00:00Z","nextAiring":"2026-12-20T00:00:00Z"}}]}""".trimMargin()
        // No /api/v3/episode answer: Sonarr failing to list the season.
        val shows = SonarrShows(client("Sonarr", mapOf("/api/v3/series" to "[$running,$ended,$counted]", "/api/v3/qualityprofile" to "[]")), PathMap())
        val titles = shows.titles().associateBy { it.id }
        assertEquals(listOf(1 to 10, 2 to 0), titles.getValue(7).seasons.map { it.number to it.aired }, "Sonarr's own count, as before")
        assertEquals(listOf(1 to 6), titles.getValue(8).seasons.map { it.number to it.aired })
        assertEquals(listOf(1 to 4), titles.getValue(9).seasons.map { it.number to it.aired })
        shows.titles()
        val reads = asked.filter { it.startsWith("/api/v3/episode?") }
        assertEquals(1, reads.size, "the failure kept a minute; ended and counted shows never asked: $reads")
        assertTrue("seriesId=7" in reads.single())
    }
}
