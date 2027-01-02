package relayarr

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import relayarr.apps.OwnApps
import relayarr.apps.Supervisor
import relayarr.events.Delivery
import relayarr.events.EventLog
import relayarr.pairing.Pairings
import relayarr.pairing.StateStore
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What Relayarr runs for its settings: rebuilt as they change, one core at a time. */
class RuntimeTest {
    private fun runtime(scope: CoroutineScope, inContainer: Boolean = false): Runtime {
        val dir = Files.createTempDirectory("relayarr-runtime")
        val http = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })
        val own = OwnApps(emptySet(), dir, http, Supervisor(scope), "python3", scope = scope)
        lateinit var runtime: Runtime
        val pairings = Pairings(StateStore(dir), { runtime.core.sources })
        val log = EventLog(dir.resolve("events"))
        runtime = Runtime(http, own, { pairings }, log, Delivery(log, scope), dir.resolve("events"), scope, inContainer)
        return runtime
    }

    /** What the movies' app says of its folders, with [env], Relayarr in a container or not. */
    private fun notes(vararg env: Pair<String, String>, inContainer: Boolean = false) = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val dir = Files.createTempDirectory("relayarr-notes")
        runtime(scope, inContainer).build(mapOf("RELAYARR_DATA" to dir.toString(), "RELAYARR_MEDIA" to dir.toString(), "RELAYARR_APP_MEDIA" to dir.toString()) + env)
            .sources.single { it.key == "films" }.folderNotes.also { scope.cancel() }
    }

    @Test
    fun `a folder is offered to Couchdog only where it's sure to be the same one there`() {
        val here = Files.createTempDirectory("relayarr-films").toString()
        val away = "/no/such/folder"
        val ours = notes("RELAYARR_RUN" to "radarr")
        assertEquals(false, ours.unmapped(away, true), "Relayarr's own app, its drive away: still this computer's")
        assertEquals(true, ours.unmapped(here, false), "Couchdog is on another computer")
        assertEquals(false, ours.unmapped("\\\\nas\\films", false), "a share is the same from there")

        val theirs = arrayOf("RADARR_URL" to "http://localhost:7878", "RADARR_API_KEY" to "k")
        assertEquals(false, notes(*theirs).unmapped(here, true))
        assertEquals(true, notes(*theirs).unmapped(away, true), "their app is in a container")
        assertEquals(true, notes("RADARR_URL" to "http://nas:7878", "RADARR_API_KEY" to "k").unmapped(here, true), "their app is on another computer")
        assertEquals(emptyList(), notes(*theirs).skip, "nothing of theirs")
        for (odd in listOf("/films\u0000", "", "?", "C:\\a:b|c", "/films:x?")) notes(*theirs).unmapped(odd, true) // never thrown

        val mapped = notes("RELAYARR_RUN" to "radarr", "RELAYARR_PATHS" to "/data=/srv/media", inContainer = true)
        assertEquals(false, mapped.unmapped("/srv/media/movies", false))
        assertEquals(true, mapped.unmapped("/other", true))
    }

    @Test
    fun `a container's folder is changed where it's mapped, and told of first where it isn't`() {
        val mapped = notes("RELAYARR_RUN" to "radarr", "RELAYARR_PATHS" to "/data=/srv/media", inContainer = true).change!!
        assertTrue("both MEDIA_DIR and RELAYARR_PATHS" in mapped && "docker compose up -d" in mapped, mapped)
        val unmapped = notes("RELAYARR_RUN" to "radarr", inContainer = true).change!!
        assertTrue("set RELAYARR_PATHS" in unmapped && "change MEDIA_DIR there too" in unmapped && "docker compose up -d" in unmapped, unmapped)
    }

    @Test
    fun `both apps' recycle bins are skipped, whichever is connected`() {
        val library = Files.createTempDirectory("relayarr-bins").toString()
        val skip = notes("RELAYARR_RUN" to "radarr,sonarr", "RELAYARR_MEDIA" to library, "RELAYARR_APP_MEDIA" to library).skip
        assertEquals(listOf("tv", "movies").map { Config(emptyMap()).run { join(join(library, "recycle"), it) } }, skip)
    }

    @Test
    fun `the downloads and bins of a library folder used before are still skipped`() {
        val data = Files.createTempDirectory("relayarr-before").toString()
        val (old, new) = List(2) { Files.createTempDirectory("relayarr-library").toString() }
        fun skip(library: String) = notes("RELAYARR_RUN" to "radarr,sabnzbd", "RELAYARR_DATA" to data, "RELAYARR_MEDIA" to library, "RELAYARR_APP_MEDIA" to library).skip
        val before = skip(old)
        assertEquals(3, before.size, "$before")
        assertEquals(6, skip(new).size)
        assertTrue(skip(new).containsAll(before))
        assertEquals(before, skip(old).take(3), "back to it, each is named once")
        Files.writeString(java.nio.file.Path.of(data).resolve("skip.json"), "not json")
        assertEquals(before, skip(old), "one that can't be read stops nothing")
    }

    @Test
    fun `a folder whose drive doesn't answer isn't waited for`() {
        val never = java.util.concurrent.CountDownLatch(1)
        val started = System.nanoTime()
        assertEquals(false, relayarr.source.FoldersHere.has("/gone-away") { never.await(); true })
        assertTrue((System.nanoTime() - started) / 1_000_000 < 3_000)
        assertEquals(false, relayarr.source.FoldersHere.has("/fails") { error("the disk failed") })
        for (address in listOf("//nas/films", "\\\\nas\\films", "/\\nas/films")) if (Config(emptyMap()).windows) {
            assertEquals(false, relayarr.source.FoldersHere.has(address) { error("opened") })
        }
        never.countDown()
    }

    private fun CoroutineScope.cores() = coroutineContext.job.children.filter { it.isActive }.toList()

    @Test
    fun `changes close together end with one core, a change that can't be applied leaves the one before, and try again ends with its core`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val runtime = runtime(scope)
        val env = mapOf("RELAYARR_DATA" to Files.createTempDirectory("relayarr-data").toString())
        runtime.build(env)
        runtime.start()
        // Many at once, as two saves (or a save beside reset-password) would: one core left.
        (1..8).map { scope.async { runtime.rebuild(env) } }.awaitAll()
        val after = scope.cores().filter { it !is kotlinx.coroutines.Deferred<*> }
        assertEquals(1, after.size, "$after")
        // A change that can't be built: said, and the core before carries on.
        val running = after.single()
        runtime.rebuild(env + ("RELAYARR_INDEXERS" to "not json"))
        assertTrue(runtime.lastFailure != null)
        assertTrue(running.isActive)
        // Try again runs in the core's work: the next change ends it with the rest.
        runtime.retry()
        assertTrue(running.children.any(), "a child of the core's job")
        runtime.rebuild(env)
        assertNull(runtime.lastFailure)
        withTimeout(5.seconds) { while (running.isActive) delay(10) }
        assertTrue(running.children.none { it.isActive })
        scope.cancel()
    }
}
