package relayarr

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import relayarr.Config.Place.Of
import relayarr.apps.OwnApp
import relayarr.apps.OwnApps
import relayarr.apps.Supervisor
import relayarr.arr.ApiClient
import relayarr.arr.HealthWords
import relayarr.downloads.Sabnzbd
import relayarr.downloads.WaitingForDrive
import relayarr.events.Delivery
import relayarr.events.EventLog
import relayarr.pairing.Pairings
import relayarr.pairing.StateStore
import relayarr.setup.DriveWords
import relayarr.setup.DriveWords.Gone
import relayarr.setup.ImportsHold
import relayarr.setup.Library.State
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What Relayarr does while the drive of a folder its own apps save in is away. */
class DriveAwayTest {
    private val work = Files.createTempDirectory("drive-away")

    @AfterTest
    fun tidy() {
        work.toFile().deleteRecursively()
    }

    private val drives = mapOf(
        "RELAYARR_MOVIES_FOLDER" to "$work/one/Movies", "RELAYARR_TV_FOLDER" to "$work/two/TV", "RELAYARR_DOWNLOADS_FOLDER" to "$work/one/Relayarr downloads",
    )

    @Test
    fun `each folder is on its own drive, and deleted files stay on their titles' own`() {
        val config = Config(drives)
        fun named(path: String) = Path.of(path).fileName.toString()
        assertEquals(Path.of("$work/one/Relayarr deleted files/movies"), Path.of(config.moviesRecycle))
        assertEquals(Path.of("$work/two/Relayarr deleted files/tv"), Path.of(config.tvRecycle))
        assertEquals("Relayarr downloads", named(config.usenetFolder))
        val before = Config(mapOf("RELAYARR_MEDIA" to "$work/Media", "RELAYARR_APP_MEDIA" to "$work/Media"))
        assertEquals(listOf("usenet", "movies", "tv"), listOf(before.usenetFolder, before.moviesRecycle, before.tvRecycle).map(::named), "an install from before is as it was")
        assertEquals(Path.of("$work/Media/recycle/tv"), Path.of(before.tvRecycle))
    }

    @Test
    fun `a missing folder holds its own app alone, is never made elsewhere, and can be made again`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val http = HttpClient(MockEngine { respond("{}") })
        val own = OwnApps(emptySet(), work.resolve("data"), http, Supervisor(scope), "python3", scope = scope)
        val events = work.resolve("data/events")
        val log = EventLog(events)
        lateinit var runtime: Runtime
        val pairings = Pairings(StateStore(work.resolve("data")), { runtime.core.sources })
        runtime = Runtime(http, own, { pairings }, log, Delivery(log, scope), events, scope)
        val env = drives + mapOf("RELAYARR_DATA" to "$work/data", "RELAYARR_RUN" to "radarr,sonarr,sabnzbd")
        try {
            runtime.build(env)
            assertEquals(emptyList(), runtime.libraryProblems().filter { "nearly full" !in it })
            assertTrue(Files.isDirectory(work.resolve("one/Relayarr downloads/complete")) && Files.isDirectory(work.resolve("two/Relayarr deleted files/tv")))

            Files.move(work.resolve("one"), work.resolve("unplugged"))
            runtime.build(env)
            assertFalse(Files.exists(work.resolve("one")), "nothing is made where the drive was")
            assertTrue(own.isHeld(OwnApp.SABNZBD) && own.status(OwnApp.SABNZBD) == OwnApps.Status.Waiting)
            assertEquals(2, runtime.libraryProblems("films").size, "${runtime.libraryProblems("films")}")
            assertEquals(1, runtime.libraryProblems("shows").size, "shows are on the other drive, but download through the missing one")
            assertTrue("downloads once" in runtime.asked("films", 7)!!)

            Files.move(work.resolve("unplugged"), work.resolve("one"))
            runtime.build(env)
            assertFalse(own.isHeld(OwnApp.SABNZBD))
            assertNull(runtime.asked("films", 7))

            work.resolve("two/TV").toFile().deleteRecursively()
            runtime.build(env)
            assertEquals(listOf(Of.SHOWS), runtime.makeable())
            runtime.makeAgain(Of.MOVIES) // it's there: nothing to make
            runtime.makeAgain(Of.SHOWS)
            assertTrue(Files.isDirectory(work.resolve("two/TV")) && runtime.makeable().isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `a missing drive is named once, with what's on it and how to give it its letter back`() {
        val words = DriveWords(DriveWords.On.WINDOWS)
        val movies = Gone(Of.MOVIES, "E:\\Movies", State.Away(driveGone = true))
        val downloads = Gone(Of.DOWNLOADS, "e:\\Relayarr downloads", State.Away(driveGone = true))
        val said = words.of(listOf(movies, downloads)).single()
        assertEquals(
            "Can't find drive E:. Your movies and downloads are on it. Downloads wait until it's back. Connect the drive. If it's connected, Windows may " +
                "have given it another letter. In Disk Management, change it back to E:.",
            said,
        )
        val unusable = words.of(listOf(movies.copy(state = State.Unusable("denied")))).single()
        assertTrue("New movies wait until that's fixed." in unusable, unusable)
        assertEquals("Can't find drive E:. Connect it, and the download starts again.", words.short(movies))
        // Its drive is there: nothing to connect.
        val moved = words.of(listOf(movies.copy(state = State.Away()))).single()
        assertTrue("drive" !in moved && "put it back" in moved, moved)
        assertTrue("turned on" in words.of(listOf(movies.copy(folder = "\\\\nas\\Movies", state = State.Away()))).single())
        assertTrue("container" in DriveWords(DriveWords.On.CONTAINER).of(listOf(Gone(Of.SHOWS, "/mnt/tv", State.Away()))).single())
    }

    @Test
    fun `an app imports nothing while its folder is away, and only what Relayarr turned off is turned on again`() = runBlocking {
        var on = true
        val sent = mutableListOf<String>()
        val app = ApiClient(HttpClient(MockEngine { request ->
            if (request.method == HttpMethod.Put) request.body.toByteArray().decodeToString().let { sent += it; on = "\"enableCompletedDownloadHandling\":true" in it }
            respond("""{"id":1,"enableCompletedDownloadHandling":$on,"other":"kept"}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }), "Radarr", "http://radarr:7878", "k")
        val hold = ImportsHold(app, work.resolve("held"))
        hold.keep(away = false)
        assertEquals(0, sent.size)
        repeat(2) { hold.keep(away = true) }
        assertEquals(false, on)
        // Relayarr started again meanwhile.
        repeat(2) { ImportsHold(app, work.resolve("held")).keep(away = false) }
        assertEquals(true, on)
        assertTrue(sent.size == 2 && sent.all { "\"other\":\"kept\"" in it }, "$sent")
        on = false
        hold.keep(away = true)
        hold.keep(away = false)
        assertEquals(2, sent.size, "the person had turned it off")
    }

    @Test
    fun `an app that doesn't take it, or turns it on again meanwhile, is asked again until it does`() = runBlocking {
        var on = true
        var takes = false
        val app = ApiClient(HttpClient(MockEngine { request ->
            if (request.method == HttpMethod.Put && !takes) return@MockEngine respond("busy", HttpStatusCode.InternalServerError)
            if (request.method == HttpMethod.Put) on = "\"enableCompletedDownloadHandling\":true" in request.body.toByteArray().decodeToString()
            respond("""{"id":1,"enableCompletedDownloadHandling":$on}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }), "Radarr", "http://radarr:7878", "k")
        val hold = ImportsHold(app, work.resolve("held"))
        runCatching { hold.keep(away = true) }
        assertEquals(true, on)
        takes = true
        hold.keep(away = true)
        assertEquals(false, on)
        on = true
        hold.keep(away = true)
        assertEquals(false, on)
        takes = false
        runCatching { hold.keep(away = false) }
        takes = true
        hold.keep(away = false)
        assertEquals(true, on)
    }

    @Test
    fun `what's paused doesn't keep Relayarr from looking for a drive`() {
        fun jobs(paused: Boolean, queued: String, finished: String = "Completed") =
            Sabnzbd.Jobs(mapOf("a" to buildJsonObject { put("status", queued) }), mapOf("b" to buildJsonObject { put("status", finished) }), paused)
        assertTrue(jobs(paused = false, "Downloading").busy)
        assertFalse(jobs(paused = true, "Queued").busy)
        assertFalse(jobs(paused = false, "Paused").busy)
        assertTrue(jobs(paused = true, "Paused", finished = "Extracting").busy)
    }

    @Test
    fun `whoever waits for a title is told once, only when the drive stays away, and not again after a restart`() {
        var now = Instant.parse("2027-01-02T10:00:00Z")
        val clock = object : Clock() {
            override fun getZone() = ZoneOffset.UTC
            override fun withZone(zone: java.time.ZoneId?) = this
            override fun instant() = now
        }
        fun waiting() = WaitingForDrive(work, clock)
        assertEquals(emptySet(), waiting().due("films", setOf(1)))
        waiting().asked("films", 2)
        now = now.plusSeconds(14 * 60)
        assertEquals(emptySet(), waiting().due("films", setOf(1)))
        now = now.plusSeconds(60)
        assertEquals(setOf(1, 2), waiting().due("films", setOf(1)))
        assertEquals(setOf(3), waiting().due("films", setOf(1, 3)))
        waiting().back("films")
        assertEquals(emptySet(), waiting().due("films", setOf(1)), "away again: counted from then")
    }

    @Test
    fun `an app's own words for a missing drive are left out`() {
        val checks = listOf("RootFolderCheck", "DownloadClientCheck", "IndexerRssCheck").map { HealthWords.Check(it, "error", "m") }
        val said = HealthWords.of("Radarr", checks)
        assertEquals(listOf(HealthWords.noIndexer("Radarr")), said - HealthWords.whileAway("Radarr", "Radarr").toSet() - HealthWords.whileAway("SABnzbd", "Radarr").toSet())
    }
}
