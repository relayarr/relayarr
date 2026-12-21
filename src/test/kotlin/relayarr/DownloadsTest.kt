package relayarr

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.request.forms.FormDataContent
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import relayarr.arr.ApiClient
import relayarr.downloads.RadarrDownloads
import relayarr.downloads.Sabnzbd
import relayarr.downloads.SonarrDownloads
import relayarr.protocol.DownloadRef
import relayarr.protocol.EpisodeNumber
import relayarr.protocol.QueueItem
import relayarr.protocol.ProtocolJson
import relayarr.protocol.Statuses
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Where downloads stand (the `downloads` piece), from the app's queue and history and SABnzbd's own queue. */
class DownloadsTest {
    private val clock = TestClock(Instant.parse("2026-12-14T12:00:00Z"))

    private fun app(name: String, answers: Map<String, String>) = ApiClient(HttpClient(MockEngine { request ->
        answers[request.url.encodedPath]?.let { respond(it, HttpStatusCode.OK, headersOf("Content-Type", "application/json")) }
            ?: respondError(HttpStatusCode.NotFound)
    }), name, "http://$name", "key")

    /** SABnzbd, with [queue] slots and [history] slots; asked with its key in a form, never the address. */
    private fun sab(queue: String, history: String = "[]") = Sabnzbd(ApiClient(HttpClient(MockEngine { request ->
        assertTrue(request.url.encodedQuery.isEmpty(), "nothing in the address")
        val mode = (request.body as FormDataContent).formData["mode"]
        respond(if (mode == "queue") """{"queue":{"slots":$queue}}""" else """{"history":{"slots":$history}}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
    }), "SABnzbd", "http://sab", ""), "sabkey")

    private fun check(statuses: List<relayarr.protocol.DownloadStatus>) =
        Schemas.check("calls.json#/\$defs/Statuses", ProtocolJson.encodeToString(Statuses.serializer(), Statuses(statuses)))

    private val movie = """{"id":4,"title":"Inception","tmdbId":27205,"imdbId":"tt1375666","monitored":true,"hasFile":false,
        |"images":[{"coverType":"poster","remoteUrl":"https://image.tmdb.org/p.jpg"}],"lastSearchTime":"2026-12-14T11:00:00Z"}""".trimMargin()

    @Test
    fun `a film downloading is told from SABnzbd's own queue, its progress brought up to date cheaply`() = runTest {
        val radarr = app("Radarr", mapOf(
            "/api/v3/movie/4" to movie,
            "/api/v3/history/movie" to """[{"eventType":"grabbed","downloadId":"SAB_1","date":"2026-12-14T11:30:00Z"}]""",
            "/api/v3/queue" to """{"records":[]}""",
        ))
        var left = 600
        val sab = Sabnzbd(ApiClient(HttpClient(MockEngine { request ->
            val mode = (request.body as FormDataContent).formData["mode"]
            val slots = """[{"nzo_id":"SAB_1","status":"Downloading","mb":"1000","mbleft":"$left","timeleft":"0:01:40"}]"""
            respond(if (mode == "queue") """{"queue":{"slots":$slots}}""" else """{"history":{"slots":[]}}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }), "SABnzbd", "http://sab", ""), "sabkey")
        val downloads = RadarrDownloads(radarr, sab, clock)
        val status = downloads.status(listOf(DownloadRef(title = 4))).single()
        check(listOf(status))
        assertEquals("downloading", status.state)
        assertEquals("Inception", status.name)
        assertEquals(1000L * 1024 * 1024, status.sizeBytes)
        assertEquals(100, status.secondsLeft)
        assertEquals(mapOf("tmdb" to "27205", "imdb" to "tt1375666"), status.ids)
        left = 100
        val later = downloads.progress(listOf(status)).single()
        assertEquals(100L * 1024 * 1024, later.leftBytes)
    }

    @Test
    fun `a download paused once begun stays downloading, with no time left, and one not begun is waiting, paused or not`() = runTest {
        val radarr = app("Radarr", mapOf(
            "/api/v3/movie/4" to movie,
            "/api/v3/history/movie" to """[{"eventType":"grabbed","downloadId":"SAB_1","date":"2026-12-14T11:30:00Z"}]""",
            "/api/v3/queue" to """{"records":[]}""",
        ))
        // As SABnzbd says it: a job paused alone is "Paused"; with all of SABnzbd paused, its jobs are "Queued"; running,
        // every job it isn't holding is "Downloading", one waiting its turn too.
        for ((allPaused, job, left, state) in listOf(
            listOf(false, "Paused", 600, "downloading"),
            listOf(true, "Queued", 600, "downloading"),
            listOf(true, "Paused", 600, "downloading"),
            listOf(false, "Paused", 1000, "queued"),
            listOf(true, "Queued", 1000, "queued"),
            listOf(false, "Downloading", 1000, "queued"),
        )) {
            val sab = Sabnzbd(ApiClient(HttpClient(MockEngine { request ->
                val mode = (request.body as FormDataContent).formData["mode"]
                val slots = """[{"nzo_id":"SAB_1","status":"$job","mb":"1000","mbleft":"$left","timeleft":"0:00:00"}]"""
                respond(if (mode == "queue") """{"queue":{"paused":$allPaused,"slots":$slots}}""" else """{"history":{"slots":[]}}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
            }), "SABnzbd", "http://sab", ""), "sabkey")
            val downloads = RadarrDownloads(radarr, sab, clock)
            val status = downloads.status(listOf(DownloadRef(title = 4))).single()
            val case = "all paused: $allPaused, $job, $left MB left"
            assertEquals(state, status.state, case)
            if (job != "Downloading") assertNull(status.secondsLeft, case)
            val later = downloads.progress(listOf(status.copy(state = "queued"))).single()
            assertEquals(state, later.state, case)
            if (job != "Downloading") assertNull(later.secondsLeft, case)
        }
    }

    @Test
    fun `with one of its jobs paused, a download says no time left`() = runTest {
        val radarr = app("Radarr", mapOf(
            "/api/v3/movie/4" to movie,
            "/api/v3/history/movie" to """[{"eventType":"grabbed","downloadId":"SAB_1","date":"2026-12-14T11:30:00Z"},
                |{"eventType":"grabbed","downloadId":"SAB_2","date":"2026-12-14T11:31:00Z"}]""".trimMargin(),
            "/api/v3/queue" to """{"records":[]}""",
        ))
        val downloads = RadarrDownloads(radarr, sab("""[{"nzo_id":"SAB_1","status":"Paused","mb":"1000","mbleft":"600","timeleft":"0:00:00"},
            |{"nzo_id":"SAB_2","status":"Downloading","mb":"1000","mbleft":"500","timeleft":"0:01:40"}]""".trimMargin()), clock)
        val status = downloads.status(listOf(DownloadRef(title = 4))).single()
        assertEquals("downloading", status.state)
        assertNull(status.secondsLeft, "it won't finish while a job is paused")
        assertNull(downloads.progress(listOf(status)).single().secondsLeft)
    }

    @Test
    fun `with SABnzbd unread, the app's own record is downloading once begun, paused or not`() = runTest {
        fun radarr(status: String, size: Int?, left: Int, tracked: String = "downloading") = app("Radarr", mapOf(
            "/api/v3/movie/4" to movie,
            "/api/v3/history/movie" to "[]",
            "/api/v3/queue" to """{"records":[{"id":12,"movieId":4,"downloadId":"SAB_1","title":"Inception.2010.1080p","status":"$status",
                |${size?.let { "\"size\":$it," } ?: ""}"sizeleft":$left,"timeleft":"00:00:00","trackedDownloadState":"$tracked","trackedDownloadStatus":"ok"}]}""".trimMargin(),
        ))
        // Part of it downloaded is downloading whatever the app calls it, so pausing a record waiting its turn changes nothing.
        // By the app's word without a size; never one failed or ignored, with nothing left; importing wins.
        for (case in listOf(
            listOf("paused", 1000, 600, "downloading", "downloading"), listOf("paused", 1000, 1000, "downloading", "queued"),
            listOf("queued", 1000, 1000, "downloading", "queued"), listOf("queued", 1000, 600, "downloading", "downloading"),
            listOf("downloading", 1000, 1000, "downloading", "queued"), listOf("downloading", null, 0, "downloading", "downloading"),
            listOf("queued", 0, 0, "downloading", "queued"), listOf("failed", 1000, 0, "failedPending", "queued"),
            listOf("completed", 1000, 0, "ignored", "queued"), listOf("downloading", 1000, 400, "importPending", "importing"),
        )) {
            val (status, size, left, tracked, state) = case
            val answer = RadarrDownloads(radarr(status as String, size as Int?, left as Int, tracked as String), null, clock)
                .status(listOf(DownloadRef(title = 4))).single()
            assertEquals(state, answer.state, case.toString())
            if (status == "paused") assertNull(answer.secondsLeft)
        }
    }

    @Test
    fun `on disk, still looked for, stopped, and gone`() = runTest {
        fun radarr(movie: String?) = app("Radarr", buildMap {
            movie?.let { put("/api/v3/movie/4", it) }
            put("/api/v3/history/movie", "[]")
            put("/api/v3/queue", """{"records":[]}""")
        })
        val sab = sab("[]")
        assertEquals("on_disk", RadarrDownloads(radarr(movie.replace("\"hasFile\":false", "\"hasFile\":true")), sab, clock).status(listOf(DownloadRef(4))).single().state)
        val searching = RadarrDownloads(radarr(movie), sab, clock).status(listOf(DownloadRef(4))).single()
        assertEquals("searching", searching.state)
        assertEquals("2026-12-14T11:00:00Z", searching.lastSearchedAt)
        assertEquals("stopped", RadarrDownloads(radarr(movie.replace("\"monitored\":true", "\"monitored\":false")), sab, clock).status(listOf(DownloadRef(4))).single().state)
        val gone = RadarrDownloads(radarr(null), sab, clock).status(listOf(DownloadRef(4, name = "Inception"))).single()
        check(listOf(searching, gone))
        assertEquals("gone", gone.state)
        assertEquals("Inception", gone.name)
        val unnamed = RadarrDownloads(radarr(null), sab, clock).status(listOf(DownloadRef(4))).single()
        assertEquals("A deleted movie", unnamed.name, "sent with no name: words, never its number")
    }

    @Test
    fun `a deleted show sent with no name is named in words, never its number`() = runTest {
        // Only series 1 is in this Sonarr: series 2 has been deleted.
        val gone = SonarrDownloads(sonarr({ emptyList() }), sab("[]"), clock).status(listOf(DownloadRef(2, seasons = listOf(1)))).single()
        assertEquals("gone", gone.state)
        assertEquals("A deleted show", gone.name)
    }

    @Test
    fun `a failure moments ago, with nothing under way, is another copy being tried`() = runTest {
        val radarr = app("Radarr", mapOf(
            "/api/v3/movie/4" to movie,
            "/api/v3/history/movie" to """[{"eventType":"grabbed","downloadId":"SAB_1","date":"2026-12-14T11:58:00Z"},
                |{"eventType":"downloadFailed","downloadId":"SAB_1","date":"2026-12-14T11:59:30Z"}]""".trimMargin(),
            "/api/v3/queue" to """{"records":[]}""",
        ))
        val status = RadarrDownloads(radarr, sab("[]"), clock).status(listOf(DownloadRef(4))).single()
        assertEquals("queued", status.state)
        assertEquals(true, status.retrying)
    }

    @Test
    fun `a stuck download keeps its state and says why`() = runTest {
        val radarr = app("Radarr", mapOf(
            "/api/v3/movie/4" to movie,
            "/api/v3/history/movie" to "[]",
            "/api/v3/queue" to """{"records":[{"movieId":4,"downloadId":"SAB_1","trackedDownloadState":"importPending","trackedDownloadStatus":"warning",
                |"statusMessages":[{"messages":["No files found are eligible for import"]}]}]}""".trimMargin(),
        ))
        val status = RadarrDownloads(radarr, sab("[]"), clock).status(listOf(DownloadRef(4))).single()
        assertEquals("importing", status.state)
        assertEquals("No files found are eligible for import", status.problem)
    }

    @Test
    fun `a season is counted episode by episode, never jumping about`() = runTest {
        val episodes = (1..4).joinToString(",", "[", "]") { n ->
            """{"id":$n,"seasonNumber":1,"episodeNumber":$n,"monitored":true,"hasFile":${n == 1},"airDateUtc":"2026-01-0${n}T00:00:00Z","episodeFileId":${if (n == 1) 9 else 0}}"""
        }
        val sonarr = app("Sonarr", mapOf(
            "/api/v3/series/1" to """{"id":1,"title":"Severance","tvdbId":371980,"path":"/tv/Severance"}""",
            "/api/v3/episode" to episodes,
            "/api/v3/history/series" to """[{"eventType":"grabbed","downloadId":"SAB_2","episodeId":2,"date":"2026-12-14T11:00:00Z"},
                |{"eventType":"grabbed","downloadId":"SAB_3","episodeId":3,"date":"2026-12-14T11:00:00Z"}]""".trimMargin(),
            "/api/v3/queue" to """{"records":[]}""",
        ))
        val status = SonarrDownloads(sonarr, sab(
            """[{"nzo_id":"SAB_2","status":"Downloading","mb":"100","mbleft":"50","timeleft":"0:00:10"},{"nzo_id":"SAB_3","status":"Queued","mb":"100","mbleft":"100"}]""",
        ), clock).status(listOf(DownloadRef(1, seasons = listOf(1)))).single()
        check(listOf(status))
        assertEquals("downloading", status.state)
        assertEquals(1, status.episodesOnDisk)
        assertEquals(4, status.episodesTotal)
        // One on disk, one half way, two not started: 1.5 of 4.
        assertEquals(0.375, status.progress)
    }

    @Test
    fun `a card and a describe say the title as it is now`() = runTest {
        val radarr = app("Radarr", mapOf("/api/v3/movie/4" to movie))
        val downloads = RadarrDownloads(radarr, null, clock)
        assertEquals("Inception", downloads.card(4)!!.name)
        assertNull(downloads.card(5))
        assertEquals("https://image.tmdb.org/p.jpg", downloads.describe(DownloadRef(4, name = "Old name")).poster)
    }

    /**
     * Sonarr with Severance's episodes (S01E01-02, S02E01-02, none on disk), all followed but [unfollowed], and a queue of
     * [records] (null: unread), its pages noted in [pagesRead].
     */
    private fun sonarr(records: () -> List<String>?, pagesRead: MutableList<Int> = mutableListOf(), unfollowed: Set<Int> = emptySet()) = ApiClient(HttpClient(MockEngine { request ->
        fun ok(body: String) = respond(body, HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        when (request.url.encodedPath) {
            "/api/v3/series/1" -> ok("""{"id":1,"title":"Severance","tvdbId":371980,"path":"/tv/Severance"}""")
            "/api/v3/episode" -> ok(listOf(1 to 1, 1 to 2, 2 to 1, 2 to 2).mapIndexed { i, (season, n) ->
                """{"id":${i + 1},"seasonNumber":$season,"episodeNumber":$n,"monitored":${i + 1 !in unfollowed},"hasFile":false,"airDateUtc":"2026-01-0${i + 1}T00:00:00Z"}"""
            }.joinToString(",", "[", "]"))
            "/api/v3/history/series" -> ok("[]")
            "/api/v3/queue" -> {
                val page = request.url.parameters["page"]!!.toInt()
                pagesRead += page
                val all = records() ?: return@MockEngine respondError(HttpStatusCode.ServiceUnavailable)
                ok("""{"totalRecords":${all.size},"records":${all.drop((page - 1) * 200).take(200).joinToString(",", "[", "]")}}""")
            }
            else -> respondError(HttpStatusCode.NotFound)
        }
    }), "Sonarr", "http://sonarr", "key")

    /** A Sonarr queue record of the pack [job] for Severance's episode [episode] (its ids as in [sonarr]). */
    private fun record(id: Int, episode: Int, job: String? = "SAB_P", status: String = "downloading", title: String = "Severance.S01-S02.1080p") =
        """{"id":$id,"seriesId":1,"episodeId":$episode,${job?.let { "\"downloadId\":\"$it\"," } ?: ""}"title":"$title","status":"$status","indexer":"NZBgeek",
            |"protocol":"usenet","trackedDownloadState":"downloading","episode":{"id":$episode,"seasonNumber":${if (episode <= 2) 1 else 2},"episodeNumber":${(episode - 1) % 2 + 1}}}""".trimMargin()

    private val allFour = listOf(EpisodeNumber(1, 1, 1), EpisodeNumber(1, 2, 2), EpisodeNumber(2, 1, 3), EpisodeNumber(2, 2, 4))

    @Test
    fun `a pack is one queue item in every status that asks about part of it, with every episode it holds`() = runTest {
        // Sonarr's queue order isn't its ids' order.
        val queue = listOf(record(80, 4), record(78, 2), record(79, 3), record(77, 1))
        val downloads = SonarrDownloads(sonarr({ queue }), sab("""[{"nzo_id":"SAB_P","status":"Downloading","mb":"100","mbleft":"60"}]"""), clock)
        val statuses = downloads.status(listOf(DownloadRef(1, seasons = listOf(1)), DownloadRef(1, seasons = listOf(2))))
        check(statuses)
        for (status in statuses) {
            assertEquals(listOf(QueueItem(77, "Severance.S01-S02.1080p", allFour, paused = false)), status.items, "season ${status.ref.seasons}")
        }
    }

    @Test
    fun `the whole queue is read, a page at a time`() = runTest {
        val pages = mutableListOf<Int>()
        // 250 records of other shows' downloads first, then the pack.
        val others = (1000 until 1250).map { """{"id":$it,"seriesId":9,"episodeId":$it,"downloadId":"SAB_$it","title":"Other","status":"downloading"}""" }
        val queue = others + listOf(record(77, 1), record(78, 2))
        val status = SonarrDownloads(sonarr({ queue }, pagesRead = pages), sab("[]"), clock).status(listOf(DownloadRef(1, seasons = listOf(1)))).single()
        assertEquals(listOf(1, 2), pages)
        assertEquals(listOf(77), status.items!!.map { it.id })
    }

    @Test
    fun `a pending release with no download id yet is one item, not one per episode`() = runTest {
        val queue = listOf(record(901, 1, job = null, status = "delay"), record(902, 2, job = null, status = "delay"))
        val status = SonarrDownloads(sonarr({ queue }), sab("[]"), clock).status(listOf(DownloadRef(1, seasons = listOf(1)))).single()
        check(listOf(status))
        assertEquals(listOf(901), status.items!!.map { it.id })
        assertEquals(listOf(EpisodeNumber(1, 1, 1), EpisodeNumber(1, 2, 2)), status.items!!.single().episodes)
    }

    @Test
    fun `paused is anyone's pause, and left out when neither SABnzbd nor the app can say`() = runTest {
        val queue = listOf(record(77, 1, status = "paused"))
        val ref = listOf(DownloadRef(1, seasons = listOf(1)))
        suspend fun paused(sab: Sabnzbd?, records: List<String> = queue) =
            SonarrDownloads(sonarr({ records }), sab, clock).status(ref).single().items!!.single().paused
        assertEquals(true, paused(sab("""[{"nzo_id":"SAB_P","status":"Paused","mb":"100","mbleft":"60"}]""")))
        assertEquals(false, paused(sab("""[{"nzo_id":"SAB_P","status":"Downloading","mb":"100","mbleft":"60"}]""")))
        // All of SABnzbd paused: every download is.
        val allPaused = Sabnzbd(ApiClient(HttpClient(MockEngine { request ->
            val mode = (request.body as FormDataContent).formData["mode"]
            respond(if (mode == "queue") """{"queue":{"paused":true,"slots":[{"nzo_id":"SAB_P","status":"Downloading"}]}}""" else """{"history":{"slots":[]}}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }), "SABnzbd", "http://sab", ""), "sabkey")
        assertEquals(true, paused(allPaused))
        // SABnzbd not answering: Sonarr's own word; with none, nothing is said.
        val down = Sabnzbd(ApiClient(HttpClient(MockEngine { respondError(HttpStatusCode.ServiceUnavailable) }), "SABnzbd", "http://sab", ""), "sabkey")
        assertEquals(true, paused(down))
        assertNull(paused(down, listOf(record(77, 1).replace("\"status\":\"downloading\",", ""))))
    }

    @Test
    fun `progress asks SABnzbd alone, and leaves queue items out`() = runTest {
        val pagesRead = mutableListOf<Int>()
        val modes = mutableListOf<String>()
        var slots = """[{"nzo_id":"SAB_P","status":"Downloading","mb":"100","mbleft":"60"}]"""
        val sab = Sabnzbd(ApiClient(HttpClient(MockEngine { request ->
            val mode = (request.body as FormDataContent).formData["mode"]!!
            modes += mode
            respond(if (mode == "queue") """{"queue":{"slots":$slots}}""" else """{"history":{"slots":[]}}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }), "SABnzbd", "http://sab", ""), "sabkey")
        val downloads = SonarrDownloads(sonarr({ listOf(record(77, 1), record(78, 2)) }, pagesRead), sab, clock)
        val status = downloads.status(listOf(DownloadRef(1, seasons = listOf(1)))).single()
        assertEquals(listOf(77), status.items!!.map { it.id })
        pagesRead.clear()
        modes.clear()

        slots = """[{"nzo_id":"SAB_P","status":"Downloading","mb":"100","mbleft":"40"}]"""
        val later = downloads.progress(listOf(status)).single()
        check(listOf(later))
        assertEquals(40L * 1024 * 1024, later.leftBytes)
        assertNull(later.items, "Couchdog reads items from downloads/status (spec §6.3)")
        assertEquals(listOf("queue"), modes, "one request to SABnzbd")
        assertEquals(emptyList(), pagesRead, "Sonarr's queue unread")
    }

    @Test
    fun `a whole-show card counts the downloads of what the show follows, not an episode grabbed by hand`() = runTest {
        var queue = listOf(record(90, 4, job = "SAB_H", title = "Severance.S02E02.720p"))
        val downloads = SonarrDownloads(sonarr({ queue }, unfollowed = setOf(4)), sab("[]"), clock)
        val byHand = downloads.status(listOf(DownloadRef(1))).single()
        assertEquals("searching", byHand.state)
        assertNull(byHand.items)

        queue = queue + record(91, 1, job = "SAB_F", title = "Severance.S01E01.1080p")
        val followed = downloads.status(listOf(DownloadRef(1))).single()
        assertEquals("downloading", followed.state)
        assertEquals(listOf(91), followed.items!!.map { it.id })
    }

    @Test
    fun `a download Sonarr can't match to an episode is the whole show's, stuck with its problem, and no season's`() = runTest {
        val unmatched = """{"id":95,"seriesId":1,"downloadId":"SAB_U","title":"Severance.S02.Extras","status":"completed",
            |"trackedDownloadState":"importBlocked","trackedDownloadStatus":"warning",
            |"statusMessages":[{"messages":["Unable to parse episodes"]}]}""".trimMargin()
        val downloads = SonarrDownloads(sonarr({ listOf(unmatched) }), sab("[]"), clock)
        val (whole, season) = downloads.status(listOf(DownloadRef(1), DownloadRef(1, seasons = listOf(2))))
        check(listOf(whole, season))
        assertEquals("importing", whole.state)
        val item = whole.items!!.single()
        assertEquals(95, item.id)
        assertNull(item.episodes, "not known")
        assertEquals("Unable to parse episodes", item.problem)
        assertNull(season.items)
    }

    @Test
    fun `progress with SABnzbd absent or not answering answers the statuses as they were, without items`() = runTest {
        val down = Sabnzbd(ApiClient(HttpClient(MockEngine { respondError(HttpStatusCode.ServiceUnavailable) }), "SABnzbd", "http://sab", ""), "sabkey")
        for (sab in listOf(null, down)) {
            val downloads = SonarrDownloads(sonarr({ listOf(record(77, 1)) }), sab, clock)
            val status = downloads.status(listOf(DownloadRef(1, seasons = listOf(1)))).single()
            assertEquals(listOf(77), status.items!!.map { it.id })
            assertEquals(status.copy(items = null), downloads.progress(listOf(status)).single(), "SABnzbd: $sab")
        }
    }

    @Test
    fun `a stuck item says what's wrong with it, and a status with nothing queued lists none`() = runTest {
        val radarr = app("Radarr", mapOf(
            "/api/v3/movie/4" to movie,
            "/api/v3/history/movie" to "[]",
            "/api/v3/queue" to """{"records":[{"id":12,"movieId":4,"downloadId":"SAB_1","title":"Inception.2010.1080p","status":"completed","trackedDownloadState":"importBlocked",
                |"trackedDownloadStatus":"warning","statusMessages":[{"messages":["No files found are eligible for import"]}]}]}""".trimMargin(),
        ))
        val status = RadarrDownloads(radarr, sab("[]"), clock).status(listOf(DownloadRef(4))).single()
        check(listOf(status))
        assertEquals("importing", status.state, "an import that's blocked is being imported, not waiting to download")
        assertEquals(listOf(QueueItem(12, "Inception.2010.1080p", paused = false, problem = "No files found are eligible for import")), status.items)

        val empty = app("Radarr", mapOf("/api/v3/movie/4" to movie, "/api/v3/history/movie" to "[]", "/api/v3/queue" to """{"records":[]}"""))
        assertNull(RadarrDownloads(empty, sab("[]"), clock).status(listOf(DownloadRef(4))).single().items)
    }
}
