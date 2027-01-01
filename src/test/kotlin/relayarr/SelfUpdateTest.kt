package relayarr

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import relayarr.pairing.Pairings
import relayarr.pairing.StateStore
import relayarr.protocol.PairAnswer
import relayarr.protocol.ProtocolJson
import relayarr.server.Connector
import relayarr.server.connector
import relayarr.update.BundleCheck
import relayarr.update.LINUX_INSTALL
import relayarr.update.Launcher
import relayarr.update.SelfUpdate
import relayarr.update.UpdateList
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.time.Instant
import java.time.ZoneId
import java.util.Base64
import java.util.Collections
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * Relayarr updating itself under the launcher (spec §9): getting the update ready when Couchdog first asks
 * (`POST /couchdog/v1/update`), and switching to it when Couchdog asks again; or both by itself at night, unpaired.
 */
class SelfUpdateTest {
    private val key: KeyPair = rsa()
    private val home: Path = Files.createTempDirectory("relayarr-launcher")
    private val publicKey: Path = pem(key, "key")

    private fun pem(pair: KeyPair, name: String): Path = home.resolveSibling("${home.fileName}-$name.pem").also {
        Files.writeString(it, "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder().encodeToString(pair.public.encoded) + "\n-----END PUBLIC KEY-----\n")
    }

    private fun launcher(code: Int? = 5, runtime: Int = 1, onTrial: Boolean = false, key: Path = publicKey) = Launcher(home, runtime, key, code, onTrial)

    /**
     * A release's update list and bundle, served as GitHub serves them: the bundle's address on github.com, answering
     * a `Range` with `206` while [ranges]; redirected to another host first when [redirect]. [asked] collects every
     * request.
     */
    private class Published(var list: UpdateList?, var bundle: ByteArray) {
        val asked: MutableList<HttpRequestData> = Collections.synchronizedList(mutableListOf())
        var ranges = true
        var redirect = false

        /** The next bundle requests that fail with `503`. */
        @Volatile
        var failing = 0

        /** The next bundle body stops after this many bytes. */
        @Volatile
        var cutAt: Int? = null

        /** A `206` that starts here instead of where it was asked. */
        var wrongStart: Long? = null

        /** Holds the bundle's answer until completed. */
        var gate: CompletableDeferred<Unit>? = null

        /** The list can't be read (`503`). */
        @Volatile
        var listDown = false

        /** Answered once in place of the bundle, as a `200` of its own length (a captive portal's page). */
        @Volatile
        var portal: ByteArray? = null

        /** The next bundle answer runs on past the bundle's size, with no length said. */
        @Volatile
        var longer = false

        /** The next `Range` is answered `416`. */
        @Volatile
        var range416 = false

        /** The bundle's body, written by the test as it goes. */
        @Volatile
        var stream: ByteChannel? = null

        val bundleRequests get() = synchronized(asked) { asked.filter { !it.url.encodedPath.endsWith("relayarr.json") } }

        val http = HttpClient(MockEngine { request ->
            asked += request
            val path = request.url.encodedPath
            when {
                path.endsWith("/releases/latest/download/relayarr.json") && listDown -> respondError(HttpStatusCode.ServiceUnavailable)
                path.endsWith("/releases/latest/download/relayarr.json") -> list?.let {
                    respond(ProtocolJson.encodeToString(UpdateList.serializer(), it), HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
                } ?: respondError(HttpStatusCode.NotFound)
                request.url.host == "github.com" && path.endsWith(".tar.gz") && redirect ->
                    respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://objects.example.com/release-asset?token=abc"))
                request.url.host != "github.com" || path.endsWith(".tar.gz") -> {
                    gate?.await()
                    if (failing > 0) {
                        failing--
                        return@MockEngine respondError(HttpStatusCode.ServiceUnavailable)
                    }
                    portal?.let { page ->
                        portal = null
                        return@MockEngine respond(ByteReadChannel(page), HttpStatusCode.OK, headersOf(HttpHeaders.ContentLength, page.size.toString()))
                    }
                    stream?.let { body -> return@MockEngine respond(body, HttpStatusCode.OK) }
                    if (longer) {
                        longer = false
                        return@MockEngine respond(ByteReadChannel(bundle + ByteArray(5000)), HttpStatusCode.OK)
                    }
                    if (range416 && request.headers[HttpHeaders.Range] != null) {
                        range416 = false
                        return@MockEngine respondError(HttpStatusCode.RequestedRangeNotSatisfiable)
                    }
                    val cut = cutAt?.also { cutAt = null }
                    val from = request.headers[HttpHeaders.Range]?.removePrefix("bytes=")?.removeSuffix("-")?.toLong()
                    if (from != null && ranges) {
                        val start = wrongStart ?: from
                        val body = bundle.copyOfRange(start.toInt(), bundle.size)
                        respond(ByteReadChannel(if (cut != null) body.copyOf(cut) else body), HttpStatusCode.PartialContent, headersOf(HttpHeaders.ContentRange, "bytes $start-${bundle.size - 1}/${bundle.size}"))
                    } else if (cut != null) {
                        respond(ByteReadChannel(bundle.copyOf(cut)), HttpStatusCode.OK)
                    } else {
                        respond(ByteReadChannel(bundle), HttpStatusCode.OK, headersOf(HttpHeaders.ContentLength, bundle.size.toString()))
                    }
                }
                else -> respondError(HttpStatusCode.NotFound)
            }
        })
    }

    /** Release [code] published, its bundle's bundle.info saying [infoCode], signed by [signedBy]. */
    private fun published(code: Int = 7, signedBy: KeyPair = key, minRuntime: Int = 1, infoCode: Int = code): Published {
        val bundle = bundle(infoCode)
        return Published(listing(code, bundle, signedBy, minRuntime), bundle)
    }

    private fun listing(code: Int, bundle: ByteArray, signedBy: KeyPair = key, minRuntime: Int = 1) = UpdateList(
        versionCode = code, versionName = "0.1.$code",
        linux = UpdateList.Bundle(
            path = "/relayarr/relayarr/releases/download/v0.1.$code/relayarr-0.1.$code.tar.gz",
            size = bundle.size.toLong(), sha256 = sha256(bundle), signature = sign(bundle, signedBy), minRuntime = minRuntime,
        ),
    )

    /** Publishes release [code] (a new bundle) on this. */
    private fun Published.publish(code: Int, bundle: ByteArray = bundle(code)) {
        this.bundle = bundle
        list = listing(code, bundle)
    }

    /** Counts its stops; the first [failing] can't be made. */
    private class Exits(var failing: Int = 0) {
        var count = 0
        val exit: () -> Unit = {
            if (failing > 0) {
                failing--
                throw IllegalStateException("can't stop")
            }
            count++
        }
    }

    /** The waits between tries, as asked for. */
    private val waits: MutableList<Duration> = Collections.synchronizedList(mutableListOf())

    /** Relayarr 0.1.[code] under [launcher]; having looked at its releases already when [looked]. */
    private fun updates(
        published: Published, launcher: Launcher? = launcher(), code: Int? = 5, exits: Exits = Exits(), paired: Boolean = false,
        looking: Boolean = true, at: String = "2026-12-15T12:00:00Z", looked: Boolean = false, http: HttpClient = published.http,
        onPause: suspend () -> Unit = {}, isPaired: () -> Boolean = { paired }, freeSpace: (Path) -> Long? = { null },
        byCommand: Boolean = false,
    ): SelfUpdate {
        val releases = ReleaseCheck(http, if (code == null) ReleaseCheck.UNKNOWN else "0.1.$code", { looking }, code = code)
        if (looked) runBlocking { releases.look() }
        return SelfUpdate(
            http, releases, launcher, paired = isPaired, looking = { looking },
            clock = java.time.Clock.fixed(Instant.parse(at), ZoneId.of("UTC")), zone = { ZoneId.of("UTC") }, exit = exits.exit,
            pause = { waits += it; onPause() }, freeSpace = freeSpace, byCommand = byCommand,
        )
    }

    private fun checked(state: SelfUpdate.State): SelfUpdate.State {
        Schemas.check("calls.json#/\$defs/Update", ProtocolJson.encodeToString(SelfUpdate.State.serializer(), state))
        return state
    }

    private fun names(dir: Path = home): Set<String> = Files.list(dir).use { files -> files.map { it.fileName.toString() }.toList().toSet() }

    private fun clear() = Files.list(home).use { files -> files.toList() }.forEach { it.toFile().deleteRecursively() }

    private fun partial(code: Int, bytes: ByteArray): Path =
        home.resolve("getting").also { Files.createDirectories(it) }.resolve("$code-${sha256(bytes)}.part")

    @Test
    fun `asked first, it gets the update and says so, and asked once it's ready, it stages it and stops`() = runBlocking {
        val release = published()
        val exits = Exits()
        val updates = updates(release, exits = exits)
        val (first, getting) = updates.update()
        assertFalse(first, "not switching: it's getting it")
        checked(getting)
        assertNotNull(getting.download, "409 with download")
        assertTrue(getting.behind)
        assertEquals(0, exits.count)
        updates.awaitDownload()
        val ready = checked(updates.state())
        assertEquals(SelfUpdate.Download("ready"), ready.download)
        assertEquals(setOf("ready"), names(), "made whole, nothing left of the download")
        assertEquals(0, exits.count, "getting an update restarts nothing")

        val (second, switching) = updates.update()
        assertTrue(second, "202: switching now")
        checked(switching)
        assertEquals(1, exits.count, "it stops, for the launcher to take the bundle in")
        assertEquals("0.1.7", switching.latest)
        assertEquals(7, switching.latestCode)
        val staged = home.resolve("staged")
        assertTrue(release.bundle.contentEquals(Files.readAllBytes(staged.resolve("bundle.tar.gz"))))
        assertEquals(release.list!!.linux!!.signature, Files.readString(staged.resolve("bundle.sig")))
        assertTrue(names(staged).containsAll(setOf("bundle.tar.gz", "bundle.sig")), "what the launcher takes in (it reads nothing else)")
        assertEquals(setOf("staged", "switched"), names())
        assertEquals(
            listOf(
                "https://github.com/relayarr/relayarr/releases/latest/download/relayarr.json",
                "https://github.com/relayarr/relayarr/releases/download/v0.1.7/relayarr-0.1.7.tar.gz",
                "https://github.com/relayarr/relayarr/releases/latest/download/relayarr.json",
            ),
            release.asked.map { it.url.toString() },
        )
        assertTrue(release.asked.all { it.headers["User-Agent"] == "Relayarr/0.1.5" && it.headers["Authorization"] == null })
        // Asked again while it stops: it's already switching.
        assertFalse(updates.update().first)
        assertEquals(1, exits.count)
    }

    @Test
    fun `asked again while it's downloading, it says how far it's got and starts no second download`() = runBlocking {
        val release = published()
        release.gate = CompletableDeferred()
        val updates = updates(release)
        val (first, _) = updates.update()
        assertFalse(first)
        repeat(3) {
            val (again, state) = updates.update()
            assertFalse(again)
            checked(state)
            assertNotNull(state.download)
            assertTrue(state.download!!.state in setOf("waiting", "downloading"), state.download.toString())
        }
        release.gate!!.complete(Unit)
        updates.awaitDownload()
        assertEquals(1, release.bundleRequests.size, "one download")
        assertEquals("ready", updates.state().download?.state)
    }

    @Test
    fun `a partial download is resumed where it stopped, with Range`() = runBlocking {
        val release = published()
        val have = release.bundle.size / 3
        Files.write(partial(7, release.bundle), release.bundle.copyOf(have))
        val updates = updates(release)
        updates.update()
        updates.awaitDownload()
        assertEquals(listOf("bytes=$have-"), release.bundleRequests.map { it.headers[HttpHeaders.Range] })
        assertEquals("ready", updates.state().download?.state)
        assertTrue(release.bundle.contentEquals(Files.readAllBytes(home.resolve("ready/bundle.tar.gz"))))
    }

    @Test
    fun `a server that answers a Range with the whole file starts it again from nothing`() = runBlocking {
        val release = published()
        release.ranges = false
        Files.write(partial(7, release.bundle), release.bundle.copyOf(release.bundle.size / 2))
        val updates = updates(release)
        updates.update()
        updates.awaitDownload()
        assertEquals("ready", updates.state().download?.state)
        assertTrue(release.bundle.contentEquals(Files.readAllBytes(home.resolve("ready/bundle.tar.gz"))), "not appended to what it had")
    }

    @Test
    fun `a 206 that starts anywhere but where it stopped is thrown away, and it starts again`() = runBlocking {
        val release = published()
        release.wrongStart = 0
        Files.write(partial(7, release.bundle), release.bundle.copyOf(100))
        val updates = updates(release)
        updates.update()
        updates.awaitDownload()
        assertEquals(listOf("bytes=100-", null), release.bundleRequests.map { it.headers[HttpHeaders.Range] })
        assertEquals("ready", updates.state().download?.state)
        assertTrue(release.bundle.contentEquals(Files.readAllBytes(home.resolve("ready/bundle.tar.gz"))))
    }

    @Test
    fun `each try starts at the list's address, follows its redirect, and keeps Range across it`() = runBlocking {
        val release = published()
        release.redirect = true
        release.failing = 1
        release.cutAt = 0
        val have = 50
        Files.write(partial(7, release.bundle), release.bundle.copyOf(have))
        val updates = updates(release)
        updates.update()
        updates.awaitDownload()
        assertEquals("ready", updates.state().download?.state)
        assertEquals(
            listOf(
                "github.com" to "bytes=$have-", "objects.example.com" to "bytes=$have-", // 503
                "github.com" to "bytes=$have-", "objects.example.com" to "bytes=$have-", // its body cut at nothing
                "github.com" to "bytes=$have-", "objects.example.com" to "bytes=$have-",
            ),
            release.bundleRequests.map { it.url.host to it.headers[HttpHeaders.Range] },
        )
        assertTrue(release.bundle.contentEquals(Files.readAllBytes(home.resolve("ready/bundle.tar.gz"))))
    }

    @Test
    fun `a release whose sha256 changed starts afresh`() = runBlocking {
        val old = bundle(7)
        val release = published()
        release.publish(7, bundle(7, extra = "rebuilt"))
        Files.write(partial(7, old), old.copyOf(old.size / 2))
        val updates = updates(release)
        updates.update()
        updates.awaitDownload()
        assertEquals(listOf<String?>(null), release.bundleRequests.map { it.headers[HttpHeaders.Range] }, "nothing resumed of the old one")
        assertTrue(release.bundle.contentEquals(Files.readAllBytes(home.resolve("ready/bundle.tar.gz"))))
    }

    @Test
    fun `failures of the network are tried again, further apart each time but at most an hour, saying when`() = runBlocking {
        val release = published()
        release.failing = 8
        lateinit var self: SelfUpdate
        val retries = mutableListOf<SelfUpdate.Download?>()
        self = updates(release, onPause = { retries += checked(self.state()).download })
        self.update()
        self.awaitDownload()
        assertEquals(listOf(1.minutes, 2.minutes, 4.minutes, 8.minutes, 16.minutes, 32.minutes, 1.hours, 1.hours), waits)
        assertEquals("waiting", retries.first()!!.state)
        assertEquals("2026-12-15T12:01:00Z", retries.first()!!.retryAt)
        assertEquals("2026-12-15T13:00:00Z", retries.last()!!.retryAt)
        assertEquals("ready", self.state().download?.state)
    }

    @Test
    fun `a body that stops part way is resumed, and the waits start short again once it got somewhere`() = runBlocking {
        val release = published()
        release.failing = 2
        val updates = updates(release)
        updates.update()
        updates.awaitDownload()
        assertEquals(listOf(1.minutes, 2.minutes), waits)
        waits.clear()
        // Another release: a failure, then a body cut short.
        release.publish(8)
        release.failing = 1
        release.cutAt = 100
        updates.update()
        updates.awaitDownload()
        assertEquals(listOf(1.minutes, 1.minutes), waits, "it got 100 bytes before the second wait")
        assertEquals(listOf(null, null, "bytes=100-"), release.bundleRequests.takeLast(3).map { it.headers[HttpHeaders.Range] })
        assertEquals("ready", updates.state().download?.state)
        assertTrue(release.bundle.contentEquals(Files.readAllBytes(home.resolve("ready/bundle.tar.gz"))))
    }

    @Test
    fun `a whole download that isn't what its release says is a problem, and isn't fetched again until the list changes`() = runBlocking {
        val cases = listOf(
            published(signedBy = rsa()) to "Relayarr 0.1.7's download isn't what its release says: its signature isn't Relayarr's.",
            published(infoCode = 6) to "Relayarr 0.1.7's download isn't what its release says: it's version code 6, not the 7 its list says.",
            published().also { it.bundle = bundle(7, name = "couchdog"); it.list = listing(7, it.bundle) } to "Relayarr 0.1.7's download isn't what its release says: it's a bundle of couchdog, not Relayarr.",
        )
        for ((release, why) in cases) {
            clear()
            val exits = Exits()
            val updates = updates(release, exits = exits)
            updates.update()
            updates.awaitDownload()
            val state = checked(updates.state())
            assertEquals(why, state.problem)
            assertNull(state.download)
            val (switched, again) = updates.update()
            assertFalse(switched)
            assertNull(again.download, "409 without download: the problem stands")
            assertEquals(why, again.problem)
            assertEquals(1, release.bundleRequests.size, "not fetched again: $why")
            assertEquals(0, exits.count)
            assertFalse(Files.exists(home.resolve("ready")))
            assertFalse(Files.exists(home.resolve("staged")))
        }
        // The list names another release: got afresh.
        clear()
        val release = cases.first().first
        val updates = updates(release)
        updates.update()
        updates.awaitDownload()
        assertNotNull(updates.state().problem)
        release.publish(8)
        val (_, state) = updates.update()
        assertNull(state.problem)
        updates.awaitDownload()
        assertEquals("ready", updates.state().download?.state)
    }

    @Test
    fun `a ready update that's no longer the newest is dropped when asked, and the newest got instead`() = runBlocking {
        // Superseded, a release pulled (the list's newest goes back to an older code), and an asset replaced.
        for ((code, bytes) in listOf(8 to bundle(8), 6 to bundle(6), 7 to bundle(7, extra = "replaced"))) {
            clear()
            val release = published()
            val exits = Exits()
            val updates = updates(release, exits = exits)
            updates.update()
            updates.awaitDownload()
            assertEquals("ready", updates.state().download?.state)
            release.publish(code, bytes)
            val (switched, state) = updates.update()
            assertFalse(switched, "not switched to what isn't the newest: $code")
            checked(state)
            assertNotNull(state.download)
            // The stale one is dropped. What's ready by now, if anything, is the newest: getting it started at once, and
            // a small bundle can be got before this looks.
            if (Files.exists(home.resolve("ready/bundle.tar.gz"))) {
                assertTrue(bytes.contentEquals(Files.readAllBytes(home.resolve("ready/bundle.tar.gz"))), "only the newest is ready: $code")
            }
            updates.awaitDownload()
            assertTrue(updates.update().first)
            assertTrue(bytes.contentEquals(Files.readAllBytes(home.resolve("staged/bundle.tar.gz"))))
            assertEquals(1, exits.count)
        }
    }

    @Test
    fun `at start, a ready update no newer than this one, for a newer runtime, or not signed with this image's key is dropped`() {
        fun readyOne(): Published {
            clear()
            val release = published()
            val updates = updates(release)
            runBlocking {
                updates.update()
                updates.awaitDownload()
            }
            assertTrue(Files.exists(home.resolve("ready")))
            // And partials beside it: one of a release no newer than this one, one of a newer.
            Files.createDirectories(home.resolve("getting"))
            Files.writeString(home.resolve("getting/5-abc.part"), "x")
            Files.writeString(home.resolve("getting/8-abc.part"), "x")
            return release
        }
        val kept = updates(readyOne())
        assertEquals("ready", kept.state().download?.state, "still good: kept")
        assertEquals(setOf("8-abc.part"), names(home.resolve("getting")), "a partial no newer than this one is dropped")

        updates(readyOne(), launcher = launcher(code = 7), code = 7)
        assertFalse(Files.exists(home.resolve("ready")), "a newer image came")
        assertEquals(emptySet(), names(home.resolve("getting")), "and the partials with it")
        updates(readyOne(), launcher = launcher(runtime = 0))
        assertFalse(Files.exists(home.resolve("ready")), "for a newer runtime")
        updates(readyOne(), launcher = launcher(key = pem(rsa(), "other")))
        assertFalse(Files.exists(home.resolve("ready")), "another key")
    }

    @Test
    fun `a release the launcher went back from or refused isn't got or switched to again, until a newer one is out`() = runBlocking {
        val release = published()
        val exits = Exits()
        val updates = updates(release, exits = exits)
        updates.update()
        updates.awaitDownload()
        Files.writeString(home.resolve("outcome"), "result=rolled-back\nversion=0.1.7\nfrom=0.1.5\nreason=it wasn't healthy within 180 seconds\nat=1765800000\n")
        val (switched, state) = updates.update()
        assertFalse(switched)
        checked(state)
        assertNull(state.download)
        assertEquals("Relayarr 0.1.7 didn't start well (it wasn't healthy within 180 seconds), so Relayarr went back to 0.1.5. Relayarr's log says more.", state.problem)
        assertFalse(Files.exists(home.resolve("ready")))
        assertEquals(1, release.bundleRequests.size)
        // Refused before the launcher could say which: the one it switched to.
        Files.writeString(home.resolve("switched"), "version=0.1.7\ncode=7\n")
        Files.writeString(home.resolve("outcome"), "result=refused\nversion=\nfrom=0.1.5\nreason=its bundle.info doesn't read\nat=1765800000\n")
        assertEquals("Relayarr's launcher refused Relayarr 0.1.7: its bundle.info doesn't read.", updates.update().second.problem)
        assertEquals(1, release.bundleRequests.size)
        // A newer one is out.
        release.publish(8)
        val (_, newer) = updates.update()
        assertNull(newer.problem)
        assertNotNull(newer.download)
        updates.awaitDownload()
        assertEquals(0, exits.count)
    }

    @Test
    fun `the launcher's word is said only for the release on offer`() {
        Files.writeString(home.resolve("outcome"), "result=rolled-back\nversion=0.1.7\nfrom=0.1.5\nreason=it wasn't healthy within 180 seconds\nat=1765800000\n")
        assertNotNull(updates(published(), looked = true).state().problem)
        assertNull(updates(published(code = 5), looked = true).state().problem, "up to date: nothing to say")
        Files.writeString(home.resolve("outcome"), "result=installed\nversion=0.1.6\nfrom=0.1.5\nreason=\nat=1765800000\n")
        assertNull(updates(published(), looked = true).state().problem, "installed is no problem")
        Files.writeString(home.resolve("outcome"), "result=rolled-back\nversion=0.1.6\nfrom=0.1.5\nreason=it stopped before it was healthy\nat=1765800000\n")
        assertNull(updates(published(), looked = true).state().problem, "0.1.6 went back, and 0.1.7 is on offer")
    }

    @Test
    fun `up to date, needing a newer image, or without a launcher, there's nothing to do`() = runBlocking {
        val upToDate = updates(published(code = 5))
        val (switched, state) = upToDate.update()
        assertFalse(switched)
        assertNull(checked(state).download)
        assertFalse(updates(Published(null, ByteArray(0))).update().first, "no release published")
        val blocked = updates(published(minRuntime = 2))
        val (_, said) = blocked.update()
        assertTrue(said.behind)
        assertNull(checked(said).download)
        assertTrue(said.blocked!!.startsWith("Relayarr 0.1.7 needs a newer image than this one."), said.blocked)
        val byCommand = updates(published(minRuntime = 2), byCommand = true).update().second.blocked!!
        assertTrue(byCommand.endsWith(LINUX_INSTALL) && "git" !in byCommand.substringBefore(LINUX_INSTALL), byCommand)
        // The jar run by hand: no launcher, so it can't.
        val bare = updates(published(), launcher = null)
        assertFalse(bare.canUpdateItself)
        assertFalse(bare.update().first)
        assertNull(bare.state().download)
        assertTrue(names().isEmpty())
    }

    @Test
    fun `under Windows' launcher, a release's Windows runtime decides, and one that needs a newer Setup or doesn't say is blocked`() = runBlocking {
        val windows = launcher().copy(runtimeKey = Launcher.MIN_WINDOWS_RUNTIME)
        fun windowsRelease(runtime: Int?) = published().apply { list = list!!.copy(linux = list!!.linux!!.copy(minRuntime = 5, minWindowsRuntime = runtime)) }

        for (runtime in listOf(null, 2)) {
            clear()
            val (switched, said) = updates(windowsRelease(runtime), launcher = windows).update()
            assertFalse(switched)
            assertNull(checked(said).download, "nothing fetched for Windows runtime $runtime")
            assertEquals(
                "Relayarr 0.1.7 needs a newer Relayarr Setup than the one installed on this PC. To update, run " +
                    "Relayarr-Setup-0.1.7.exe from its release: its data and settings are kept, and from then on it updates itself again.",
                said.blocked,
            )
        }

        // Its own runtime (the image's minRuntime, 5, isn't Windows'): got, then switched to.
        clear()
        val exits = Exits()
        val updates = updates(windowsRelease(1), launcher = windows, exits = exits)
        assertTrue(updates.canUpdateItself)
        updates.update()
        updates.awaitDownload()
        assertNull(checked(updates.state()).blocked)
        assertEquals(SelfUpdate.Download("ready"), updates.state().download)
        assertEquals("1", Files.readAllLines(home.resolve("ready/info")).first { it.startsWith("minRuntime=") }.substringAfter('='), "the runtime it needs here")
        assertTrue(updates.update().first)
        assertEquals(1, exits.count)
        assertTrue(Files.isDirectory(home.resolve("staged")))
    }

    @Test
    fun `under a Mac's launcher, a release that needs a newer Mac runtime, or doesn't say, asks for the install command again`() = runBlocking {
        val mac = launcher().copy(runtimeKey = Launcher.MIN_MAC_RUNTIME)
        fun macRelease(runtime: Int?) = published().apply { list = list!!.copy(linux = list!!.linux!!.copy(minRuntime = 5, minMacRuntime = runtime)) }
        for (runtime in listOf(null, 2)) {
            clear()
            val (switched, said) = updates(macRelease(runtime), launcher = mac).update()
            assertFalse(switched)
            assertNull(checked(said).download)
            assertTrue(said.blocked!!.endsWith(": " + relayarr.update.MAC_INSTALL), "the command is last, to copy to the end: ${said.blocked}")
        }
        clear()
        val updates = updates(macRelease(1), launcher = mac)
        updates.update()
        updates.awaitDownload()
        assertNull(checked(updates.state()).blocked)
        assertEquals(SelfUpdate.Download("ready"), updates.state().download)
    }

    @Test
    fun `unpaired, it gets the update and switches to it by itself once a night, while looking for releases is on`() {
        fun night(paired: Boolean = false, looking: Boolean = true, at: String = "2026-12-15T04:00:00Z", outcome: String? = null): Int {
            clear()
            outcome?.let { Files.writeString(home.resolve("outcome"), it) }
            val exits = Exits()
            val release = published()
            val updates = updates(release, exits = exits, paired = paired, looking = looking, at = at)
            runBlocking {
                updates.nightly()
                updates.awaitDownload()
                updates.nightly()
                updates.awaitDownload()
            }
            assertTrue(release.bundleRequests.size <= 1)
            return exits.count
        }
        assertEquals(1, night(), "once, at 4: got, then switched to once ready")
        assertEquals(0, night(at = "2026-12-15T14:00:00Z"), "not by day")
        assertEquals(0, night(paired = true), "paired: Couchdog's to ask")
        assertEquals(0, night(looking = false), "looking for releases is off")
        assertEquals(0, night(outcome = "result=rolled-back\nversion=0.1.7\nfrom=0.1.5\nreason=it stopped\nat=1765000000\n"), "gone back from: not again")
    }

    @Test
    fun `a night whose look at the releases failed is looked at again`() = runBlocking {
        val release = published()
        var down = true
        val http = HttpClient(MockEngine { request ->
            if (down) return@MockEngine respondError(HttpStatusCode.ServiceUnavailable)
            val path = request.url.encodedPath
            if (path.endsWith("relayarr.json")) respond(ProtocolJson.encodeToString(UpdateList.serializer(), release.list!!), HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
            else respond(ByteReadChannel(release.bundle), HttpStatusCode.OK)
        })
        val exits = Exits()
        val updates = updates(release, exits = exits, at = "2026-12-15T04:00:00Z", http = http)
        updates.nightly()
        updates.awaitDownload()
        assertEquals(0, exits.count)
        down = false
        updates.nightly()
        updates.awaitDownload()
        assertEquals(1, exits.count, "looked again, and updated")
    }

    @Test
    fun `with OkHttp, as it runs, Range is kept across GitHub's redirect, asking the list's address`() = runBlocking {
        val release = published()
        val have = release.bundle.size / 2
        Files.write(partial(7, release.bundle), release.bundle.copyOf(have))
        val seen = Collections.synchronizedList(mutableListOf<Pair<String, String?>>())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${server.address.port}"
        val list = release.list!!.copy(linux = release.list!!.linux!!.copy(path = "/download/relayarr-0.1.7.tar.gz"))
        server.createContext("/relayarr.json") { exchange ->
            val body = ProtocolJson.encodeToString(UpdateList.serializer(), list).toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/download/") { exchange ->
            seen += exchange.requestURI.path to exchange.requestHeaders.getFirst("Range")
            exchange.responseHeaders.add("Location", "$base/objects/asset?expires=soon")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.createContext("/objects/") { exchange ->
            val range = exchange.requestHeaders.getFirst("Range")
            seen += exchange.requestURI.path to range
            val from = range!!.removePrefix("bytes=").removeSuffix("-").toInt()
            exchange.responseHeaders.add("Content-Range", "bytes $from-${release.bundle.size - 1}/${release.bundle.size}")
            exchange.sendResponseHeaders(206, (release.bundle.size - from).toLong())
            exchange.responseBody.use { it.write(release.bundle, from, release.bundle.size - from) }
        }
        server.start()
        try {
            val http = HttpClient(OkHttp)
            val releases = ReleaseCheck(http, "0.1.5", { true }, code = 5, listUrl = "$base/relayarr.json")
            val updates = SelfUpdate(http, releases, launcher(), paired = { true }, looking = { true }, exit = {})
            updates.update()
            updates.awaitDownload()
            assertEquals(listOf("/download/relayarr-0.1.7.tar.gz" to "bytes=$have-", "/objects/asset" to "bytes=$have-"), seen.toList())
            assertEquals("ready", updates.state().download?.state)
            assertTrue(release.bundle.contentEquals(Files.readAllBytes(home.resolve("ready/bundle.tar.gz"))))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `a check that throws doesn't end the download for good, and the next ask gets the newest`() = runBlocking {
        // Not a gzip, yet the size, sha256 and signature its list says: reading its bundle.info throws.
        val junk = ByteArray(3000) { (it * 31).toByte() }
        val release = Published(listing(7, junk), junk)
        val paused = CompletableDeferred<SelfUpdate.State>()
        lateinit var self: SelfUpdate
        self = updates(release, onPause = {
            paused.complete(self.state())
            awaitCancellation()
        })
        self.update()
        val waiting = withTimeout(10_000) { paused.await() }
        assertEquals("waiting", checked(waiting).download?.state, "still under way, to try again")
        assertNotNull(waiting.download?.retryAt)
        release.publish(8)
        val (_, state) = self.update()
        assertNotNull(state.download)
        withTimeout(10_000) { self.awaitDownload() }
        assertEquals("ready", self.state().download?.state)
    }

    @Test
    fun `a list it can't read is a 409 with download, waiting with nothing held, and a ready one kept without switching`() = runBlocking {
        val release = published()
        release.listDown = true
        val exits = Exits()
        val updates = updates(release, exits = exits)
        val (switched, state) = updates.update()
        assertFalse(switched)
        assertEquals(SelfUpdate.Download("waiting", retryAt = "2026-12-15T12:05:00Z"), checked(state).download)
        assertEquals(state.download, checked(updates.state()).download, "a GET says what the POST said")
        assertTrue(release.bundleRequests.isEmpty())
        release.listDown = false
        updates.update()
        updates.awaitDownload()
        release.listDown = true
        val (again, held) = updates.update()
        assertFalse(again)
        assertEquals("ready", checked(held).download?.state)
        assertTrue(Files.exists(home.resolve("ready/bundle.tar.gz")))
        assertEquals(0, exits.count)
        assertEquals("ready", checked(updates.state()).download?.state)
        release.listDown = false
        assertTrue(updates.update().first)
        assertEquals(1, exits.count)
    }

    @Test
    fun `up to date as far as it knows, a list it can't read says no download`() = runBlocking {
        val release = published(code = 5)
        val updates = updates(release, looked = true)
        release.listDown = true
        val (switched, state) = updates.update()
        assertFalse(switched)
        assertNull(checked(state).download)
        assertNull(updates.state().download)
    }

    @Test
    fun `asked while it waits to try again, it tries at once, with no second download`() = runBlocking {
        val release = published()
        release.failing = 1
        val updates = updates(release, onPause = { awaitCancellation() })
        updates.update()
        withTimeout(10_000) { while (updates.state().download?.retryAt == null) delay(10) }
        assertEquals("waiting", updates.state().download?.state)
        // The network is back, and Couchdog asks.
        val (_, state) = updates.update()
        assertNotNull(state.download)
        withTimeout(10_000) { updates.awaitDownload() }
        assertEquals("ready", updates.state().download?.state)
        assertEquals(2, release.bundleRequests.size)
        assertEquals(1, waits.size)
    }

    @Test
    fun `a stopped download writes nothing more, and the next one waits for it to end`() = runBlocking {
        val release = published()
        val old = release.bundle
        val body = ByteChannel()
        release.stream = body
        val updates = updates(release)
        updates.update()
        body.writeFully(old.copyOf(100))
        body.flush()
        val part = partial(7, old)
        withTimeout(10_000) { while (!Files.exists(part) || Files.size(part) < 100) delay(10) }
        // The asset is replaced: the old download is stopped mid-body.
        release.stream = null
        release.publish(7, bundle(7, extra = "replaced"))
        updates.update()
        runCatching {
            body.writeFully(old.copyOfRange(100, old.size))
            body.flush()
        }
        withTimeout(10_000) { updates.awaitDownload() }
        assertFalse(Files.exists(part))
        assertTrue(release.bundle.contentEquals(Files.readAllBytes(home.resolve("ready/bundle.tar.gz"))))
    }

    @Test
    fun `a pairing that comes while its own nightly update runs leaves the switch to Couchdog`() = runBlocking {
        val release = published()
        release.gate = CompletableDeferred()
        var paired = false
        val exits = Exits()
        val updates = updates(release, exits = exits, at = "2026-12-15T04:00:00Z", isPaired = { paired })
        updates.nightly()
        paired = true
        release.gate!!.complete(Unit)
        updates.awaitDownload()
        assertEquals(0, exits.count)
        assertEquals("ready", updates.state().download?.state)
        assertTrue(updates.update().first, "Couchdog's ask switches")
        assertEquals(1, exits.count)

        // Paired just as it was about to switch: checked again inside, right before staging.
        clear()
        var asked = 0
        val late = Exits()
        val lately = updates(published(), exits = late, at = "2026-12-15T04:00:00Z", isPaired = { asked++ >= 2 })
        lately.nightly()
        lately.awaitDownload()
        assertEquals(0, late.count)
        assertFalse(Files.exists(home.resolve("staged")))
        assertEquals("ready", lately.state().download?.state)
    }

    @Test
    fun `a switch that fails before the handover stages nothing, and one that can't stop takes it back`() = runBlocking {
        val release = published()
        val exits = Exits(failing = 1)
        val updates = updates(release, exits = exits)
        updates.update()
        updates.awaitDownload()
        // Its note of the release can't be written: nothing staged, still ready, and a problem while it keeps failing.
        Files.createDirectories(home.resolve("switched/in-the-way"))
        repeat(2) {
            val (first, state) = updates.update()
            assertFalse(first)
            assertEquals("ready", checked(state).download?.state)
            assertTrue(state.problem!!.startsWith("Relayarr 0.1.7 is ready, but couldn't be put where its launcher takes it in: "), state.problem)
            assertEquals(state.problem, updates.state().problem, "a GET says it too")
            assertFalse(Files.exists(home.resolve("staged")))
            assertTrue(Files.exists(home.resolve("ready/bundle.tar.gz")))
        }
        home.resolve("switched").toFile().deleteRecursively()
        // Staged, but it can't stop: taken back, still ready, and its note as it was.
        Files.writeString(home.resolve("switched"), "version=0.1.6\ncode=6\n")
        val (second, again) = updates.update()
        assertFalse(second)
        assertEquals("ready", checked(again).download?.state)
        assertEquals("Relayarr 0.1.7 is ready, but Relayarr couldn't stop to switch to it: can't stop.", again.problem)
        assertFalse(Files.exists(home.resolve("staged")))
        assertTrue(Files.exists(home.resolve("ready/bundle.tar.gz")))
        assertEquals("version=0.1.6\ncode=6\n", Files.readString(home.resolve("switched")), "it never names a release that wasn't staged")
        assertEquals(0, exits.count)
        // And once it can: no problem left.
        val (third, switched) = updates.update()
        assertTrue(third)
        assertNull(switched.problem)
        assertEquals(1, exits.count)
        assertTrue(Files.exists(home.resolve("staged/bundle.tar.gz")))
        assertTrue(Files.readString(home.resolve("switched")).startsWith("version=0.1.7"))
    }

    @Test
    fun `a page that isn't the bundle (a captive portal's), or more than its size, is tried again, not a problem`() = runBlocking {
        val release = published()
        release.portal = "<html>Sign in to the hotel's wifi</html>".toByteArray()
        val updates = updates(release)
        updates.update()
        updates.awaitDownload()
        assertEquals(listOf(1.minutes), waits)
        assertEquals("ready", updates.state().download?.state)
        waits.clear()
        release.publish(8)
        release.longer = true
        updates.update()
        updates.awaitDownload()
        assertEquals(listOf(1.minutes), waits)
        assertNull(updates.state().problem)
        assertTrue(release.bundle.contentEquals(Files.readAllBytes(home.resolve("ready/bundle.tar.gz"))))
    }

    @Test
    fun `a 416 drops the partial, and it starts again`() = runBlocking {
        val release = published()
        release.range416 = true
        Files.write(partial(7, release.bundle), release.bundle.copyOf(100))
        val updates = updates(release)
        updates.update()
        updates.awaitDownload()
        assertEquals(listOf("bytes=100-", null), release.bundleRequests.map { it.headers[HttpHeaders.Range] })
        assertTrue(release.bundle.contentEquals(Files.readAllBytes(home.resolve("ready/bundle.tar.gz"))))
    }

    @Test
    fun `no room for the download is said in words, and nothing is downloaded`() = runBlocking {
        val release = published()
        val updates = updates(release, freeSpace = { 10 })
        updates.update()
        updates.awaitDownload()
        val state = checked(updates.state())
        assertEquals(
            "There isn't room for Relayarr 0.1.7's download (1 MB) where Relayarr keeps its data. Once there is, it's " +
                "tried again with the next release, or when Relayarr restarts.",
            state.problem,
        )
        assertNull(state.download)
        assertNull(updates.update().second.download)
        assertTrue(release.bundleRequests.isEmpty())
    }

    @Test
    fun `a build that isn't a release's says no code`() {
        val state = checked(updates(published(), code = 0).state())
        assertNull(state.code)
        assertFalse(ProtocolJson.encodeToString(SelfUpdate.State.serializer(), state).contains("\"code\""))
        assertEquals(5, checked(updates(published()).state()).code)
    }

    @Test
    fun `Content-Range is read for where it starts and its total`() {
        assertEquals(100L to 2000L, SelfUpdate.contentRange("bytes 100-1999/2000"))
        assertNull(SelfUpdate.contentRange("bytes 100-1999/*"))
        assertNull(SelfUpdate.contentRange("items 0-1/2"))
    }

    @Test
    fun `under the launcher, a version on trial is trusted once the launcher marks it good`() {
        val trial = launcher(onTrial = true)
        assertFalse(trial.trusted())
        Files.createDirectories(home.resolve("versions/5"))
        Files.writeString(home.resolve("versions/5/.good"), "")
        assertTrue(trial.trusted())
        assertTrue(launcher(code = 9, onTrial = false).trusted(), "not on trial: trusted from the start")
        assertEquals(
            Launcher(Path.of("/relayarr/launcher"), 1, Path.of("/etc/relayarr/update-key.pem"), 12, true),
            Launcher.fromEnv(mapOf("LAUNCHER_APP" to "relayarr", "LAUNCHER_HOME" to "/relayarr/launcher", "LAUNCHER_RUNTIME" to "1",
                "LAUNCHER_PUBLIC_KEY" to "/etc/relayarr/update-key.pem", "LAUNCHER_APP_CODE" to "12", "LAUNCHER_ON_TRIAL" to "true")),
        )
        assertNull(Launcher.fromEnv(mapOf("LAUNCHER_PUBLIC_KEY" to "/k.pem")), "no launcher")
        assertNull(Launcher.fromEnv(mapOf("LAUNCHER_APP" to "couchdog", "LAUNCHER_HOME" to "/h", "LAUNCHER_PUBLIC_KEY" to "/k.pem")), "another app's")
    }

    @Test
    fun `bundle info is read from the tar's start, as the launcher reads it`() {
        assertEquals(mapOf("name" to "relayarr", "code" to "7", "version" to "0.1.7", "minRuntime" to "1"), BundleCheck.bundleInfo(bundle(7).inputStream()))
    }

    /** Pairs with [pairings] as Couchdog would; its token. */
    private suspend fun ApplicationTestBuilder.pair(pairings: Pairings): String {
        val code = pairings.currentCode().first
        val pair = client.post("/couchdog/pair") {
            contentType(ContentType.Application.Json)
            setBody("""{"code":"$code","couchdog":{"instance":"c0ffee00-1234-4abc-9def-001122334455","address":"http://couchdog:8787"},"eventsToken":"q8T1mZ0rWkX4bY7cN2vH5sJ9dL3fG6pA","sources":[{"key":"shows","sourceId":"shows"}],"space":{"kind":"media_server","roots":["/data/tv"]}}""")
        }
        return ProtocolJson.decodeFromString(PairAnswer.serializer(), pair.bodyAsText()).token
    }

    @Test
    fun `Couchdog reads and asks for the update with its token from pairing, and is refused without one`() = testApplication {
        val dir = Files.createTempDirectory("relayarr")
        val sources = listOf(FakeSource())
        val pairings = Pairings(StateStore(dir), sources, emptyMap(), TestClock(), addresses = TestAddresses)
        val exits = Exits()
        val updates = updates(published(), exits = exits)
        application { connector(Connector(pairings, sources, selfUpdate = updates)) }
        val handshake = client.get("/couchdog/source").bodyAsText()
        Schemas.check("handshake.json", handshake)
        assertEquals("updates_itself", Json.parseToJsonElement(handshake).jsonObject["update"]!!.jsonPrimitive.content)
        assertEquals("10", Json.parseToJsonElement(handshake).jsonObject["revision"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/couchdog/v1/update").status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/couchdog/v1/update").status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/couchdog/v1/update") { bearerAuth("not-a-token") }.status)
        val token = pair(pairings)
        val before = client.get("/couchdog/v1/update") { bearerAuth(token) }.bodyAsText()
        Schemas.check("calls.json#/\$defs/Update", before)
        assertEquals("0.1.5", Json.parseToJsonElement(before).jsonObject["version"]!!.jsonPrimitive.content)
        val getting = client.post("/couchdog/v1/update") { bearerAuth(token); contentType(ContentType.Application.Json); setBody("{}") }
        assertEquals(HttpStatusCode.Conflict, getting.status, getting.bodyAsText())
        Schemas.check("calls.json#/\$defs/Update", getting.bodyAsText())
        assertNotNull(Json.parseToJsonElement(getting.bodyAsText()).jsonObject["download"], "getting it")
        updates.awaitDownload()
        val ready = client.get("/couchdog/v1/update") { bearerAuth(token) }.bodyAsText()
        Schemas.check("calls.json#/\$defs/Update", ready)
        assertEquals("ready", Json.parseToJsonElement(ready).jsonObject["download"]!!.jsonObject["state"]!!.jsonPrimitive.content)
        val asked = client.post("/couchdog/v1/update") { bearerAuth(token); contentType(ContentType.Application.Json); setBody("{}") }
        assertEquals(HttpStatusCode.Accepted, asked.status, asked.bodyAsText())
        Schemas.check("calls.json#/\$defs/Update", asked.bodyAsText())
        assertEquals("0.1.7", Json.parseToJsonElement(asked.bodyAsText()).jsonObject["latest"]!!.jsonPrimitive.content)
        assertEquals(1, exits.count)
        val again = client.post("/couchdog/v1/update") { bearerAuth(token) }
        assertEquals(HttpStatusCode.Conflict, again.status, "already switching")
        Schemas.check("calls.json#/\$defs/Update", again.bodyAsText())
    }

    @Test
    fun `without the launcher, it reports its version and answers 409 when asked`() = testApplication {
        val sources = listOf(FakeSource())
        val pairings = Pairings(StateStore(Files.createTempDirectory("relayarr")), sources, emptyMap(), TestClock(), addresses = TestAddresses)
        val release = published()
        application { connector(Connector(pairings, sources, selfUpdate = updates(release, launcher = null))) }
        val handshake = client.get("/couchdog/source").bodyAsText()
        Schemas.check("handshake.json", handshake)
        assertEquals("reports", Json.parseToJsonElement(handshake).jsonObject["update"]!!.jsonPrimitive.content)
        val token = pair(pairings)
        val asked = client.post("/couchdog/v1/update") { bearerAuth(token); contentType(ContentType.Application.Json); setBody("{}") }
        assertEquals(HttpStatusCode.Conflict, asked.status)
        Schemas.check("calls.json#/\$defs/Update", asked.bodyAsText())
        assertNull(Json.parseToJsonElement(asked.bodyAsText()).jsonObject["download"])
        assertTrue(release.bundleRequests.isEmpty())
    }

    @Test
    fun `a connector that doesn't update itself says nothing of it and answers 404, as Couchdog expects`() = testApplication {
        val sources = listOf(FakeSource())
        application { connector(Connector(Pairings(StateStore(Files.createTempDirectory("relayarr")), sources, emptyMap(), TestClock()), sources)) }
        assertEquals(HttpStatusCode.NotFound, client.get("/couchdog/v1/update").status)
        assertNull(Json.parseToJsonElement(client.get("/couchdog/source").bodyAsText()).jsonObject["update"])
    }

    companion object {
        fun rsa(): KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

        fun sign(bytes: ByteArray, key: KeyPair): String =
            Base64.getEncoder().encodeToString(Signature.getInstance("SHA256withRSA").run { initSign(key.private); update(bytes); sign() })

        fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        /** A bundle as the build makes it: a gzipped tar, bundle.info first, then the jar ([extra] in it: another build). */
        fun bundle(code: Int, name: String = "relayarr", extra: String = ""): ByteArray {
            val tar = ByteArrayOutputStream()
            fun entry(file: String, content: ByteArray) {
                val header = ByteArray(512)
                file.toByteArray().copyInto(header, 0)
                "0000644\u0000".toByteArray().copyInto(header, 100)
                "0000000\u0000".toByteArray().copyInto(header, 108)
                "0000000\u0000".toByteArray().copyInto(header, 116)
                "%011o\u0000".format(content.size).toByteArray().copyInto(header, 124)
                "00000000000\u0000".toByteArray().copyInto(header, 136)
                header[156] = '0'.code.toByte()
                "ustar\u000000".toByteArray().copyInto(header, 257)
                "        ".toByteArray().copyInto(header, 148)
                val sum = header.sumOf { it.toInt() and 0xff }
                "%06o\u0000 ".format(sum).toByteArray().copyInto(header, 148)
                tar.write(header)
                tar.write(content)
                tar.write(ByteArray((512 - content.size % 512) % 512))
            }
            entry("bundle.info", "name=$name\ncode=$code\nversion=0.1.$code\nminRuntime=1\n".toByteArray())
            // Enough of a jar that a download has parts to resume.
            entry("relayarr.jar", ("jar $code $extra\n" + (0 until 4000).joinToString("") { "${(it * 7919 + code) % 10007} " }).toByteArray())
            tar.write(ByteArray(1024))
            return ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(tar.toByteArray()) } }.toByteArray()
        }
    }
}
