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

    @Test
    fun `a season pack is one queue item, with every episode it holds, paused as SABnzbd says`() = runTest {
        val episodes = (1..2).joinToString(",", "[", "]") { n ->
            """{"id":$n,"seasonNumber":1,"episodeNumber":$n,"monitored":true,"hasFile":false,"airDateUtc":"2026-01-0${n}T00:00:00Z"}"""
        }
        val record = { id: Int, n: Int, job: String ->
            """{"id":$id,"seriesId":1,"episodeId":$n,"downloadId":"$job","title":"Severance.S01.1080p","status":"paused",
                |"trackedDownloadState":"downloading","episode":{"id":$n,"seasonNumber":1,"episodeNumber":$n}}""".trimMargin()
        }
        val sonarr = app("Sonarr", mapOf(
            "/api/v3/series/1" to """{"id":1,"title":"Severance","tvdbId":371980,"path":"/tv/Severance"}""",
            "/api/v3/episode" to episodes,
            "/api/v3/history/series" to "[]",
            "/api/v3/queue" to """{"records":[${record(78, 2, "SAB_P")},${record(77, 1, "SAB_P")}]}""",
        ))
        var slots = """[{"nzo_id":"SAB_P","status":"Paused","mb":"100","mbleft":"60"}]"""
        val sab = Sabnzbd(ApiClient(HttpClient(MockEngine { request ->
            val mode = (request.body as FormDataContent).formData["mode"]
            respond(if (mode == "queue") """{"queue":{"slots":$slots}}""" else """{"history":{"slots":[]}}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }), "SABnzbd", "http://sab", ""), "sabkey")
        val downloads = SonarrDownloads(sonarr, sab, clock)
        val status = downloads.status(listOf(DownloadRef(1, seasons = listOf(1)))).single()
        check(listOf(status))
        val item = status.items!!.single()
        assertEquals(77, item.id)
        assertEquals("Severance.S01.1080p", item.name)
        assertEquals(listOf(EpisodeNumber(1, 1, 1), EpisodeNumber(1, 2, 2)), item.episodes)
        assertTrue(item.paused)

        slots = """[{"nzo_id":"SAB_P","status":"Downloading","mb":"100","mbleft":"40"}]"""
        val later = downloads.progress(listOf(status)).single()
        check(listOf(later))
        assertEquals(false, later.items!!.single().paused)
    }

    @Test
    fun `a stuck item says what's wrong with it, and a status with nothing queued lists none`() = runTest {
        val radarr = app("Radarr", mapOf(
            "/api/v3/movie/4" to movie,
            "/api/v3/history/movie" to "[]",
            "/api/v3/queue" to """{"records":[{"id":12,"movieId":4,"downloadId":"SAB_1","title":"Inception.2010.1080p","trackedDownloadState":"importPending",
                |"trackedDownloadStatus":"warning","statusMessages":[{"messages":["No files found are eligible for import"]}]}]}""".trimMargin(),
        ))
        val status = RadarrDownloads(radarr, sab("[]"), clock).status(listOf(DownloadRef(4))).single()
        check(listOf(status))
        assertEquals(listOf(QueueItem(12, "Inception.2010.1080p", problem = "No files found are eligible for import")), status.items)

        val empty = app("Radarr", mapOf("/api/v3/movie/4" to movie, "/api/v3/history/movie" to "[]", "/api/v3/queue" to """{"records":[]}"""))
        assertNull(RadarrDownloads(empty, sab("[]"), clock).status(listOf(DownloadRef(4))).single().items)
    }
}
