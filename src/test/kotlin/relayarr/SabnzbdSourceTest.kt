package relayarr

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import relayarr.apps.AppBuild
import relayarr.apps.AppFetch
import relayarr.apps.Download
import relayarr.apps.Lock
import relayarr.apps.LockFile
import relayarr.apps.Manifest
import relayarr.apps.Part
import relayarr.apps.TreeHash
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** SABnzbd from its source on Windows (its build made of parts), and Relayarr's look at its own releases. */
class SabnzbdSourceTest {
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun zip(entries: Map<String, String>): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { out -> for ((name, text) in entries) { out.putNextEntry(ZipEntry(name)); out.write(text.toByteArray()); out.closeEntry() } }
    }.toByteArray()

    @Test
    fun `SABnzbd on Windows is its source on Python of its own, with its libraries pinned in a lock file pip can check`() {
        val windows = Manifest.apps.getValue("sabnzbd").forPlatform("windows-x64")!!
        assertEquals("python/python.exe", windows.python)
        assertTrue(windows.urls.single().endsWith("-src.tar.gz"), "the same source as everywhere")
        assertTrue(windows.parts.any { it.urls.single().startsWith("https://www.python.org/ftp/python/") && it.into == "python" })
        assertTrue(windows.parts.any { it.take == "SABnzbd/win" }, "par2, UnRAR and 7-Zip from its own Windows build")
        val lock = assertNotNull(windows.lock)
        val wheels = LockFile.parts(lock)
        assertTrue(wheels.size > 40 && wheels.all { it.urls.single().endsWith(".whl") && it.size > 0 && it.into == "python/Lib/site-packages" })
        assertTrue(wheels.any { "pywin32" in it.urls.single() } && wheels.any { "sabctools" in it.urls.single() })
        assertTrue("..\\SABnzbd-5.1.3" in windows.files.getValue("python/python314._pth"), "its Python finds SABnzbd's own package")
        assertTrue(windows.wholeSize > 10 * windows.size, "its card says what's downloaded in all, not only its source: ${windows.wholeSize}")
    }

    /** A Python on this machine, or null (the test then says so and checks only the command). */
    private fun python(): String? = listOf("python3", "python").firstOrNull { name ->
        runCatching { ProcessBuilder(name, "--version").redirectErrorStream(true).start().let { it.inputStream.readAllBytes(); it.waitFor() == 0 } }.getOrDefault(false)
    }

    @Test
    fun `SABnzbd's Python writes no bytecode into its build, so its tree hash still holds after it runs`() {
        val command = relayarr.apps.OwnApps.sabnzbdCommand("python.exe", "SABnzbd-5.1.3/SABnzbd.py")
        assertEquals(listOf("python.exe", "-B", "SABnzbd-5.1.3/SABnzbd.py"), command)
        val python = python() ?: return println("No Python here: only the command checked")
        // A build with a module imported by its script, as SABnzbd's package is; the environment's setting left out, as
        // an embeddable Python's ._pth makes it ignored.
        val build = Files.createTempDirectory("relayarr-build")
        Files.createDirectories(build.resolve("app/pkg"))
        Files.writeString(build.resolve("app/pkg/__init__.py"), "VALUE = 1\n")
        Files.writeString(build.resolve("app/main.py"), "import pkg\nprint(pkg.VALUE)\n")
        val before = TreeHash.of(build)
        val run = ProcessBuilder(relayarr.apps.OwnApps.sabnzbdCommand(python, build.resolve("app/main.py").toString()))
            .directory(build.resolve("app").toFile()).redirectErrorStream(true)
            .also { it.environment().remove("PYTHONDONTWRITEBYTECODE") }.start()
        assertEquals("1", run.inputStream.bufferedReader().readText().trim())
        assertEquals(0, run.waitFor())
        assertFalse(Files.exists(build.resolve("app/pkg/__pycache__")), "no __pycache__ in the build")
        assertEquals(before, TreeHash.of(build), "the build is still the one pinned after it ran")
    }

    @Test
    fun `a lock file is PyPI's own wheels each with its hash and size, and nothing else`() {
        val lock = Lock("x.lock", "site", "libraries")
        val parts = LockFile.parts("# a note\n\nsix @ https://files.pythonhosted.org/p/six-1.17.0-py2.py3-none-any.whl --hash=sha256:${"a".repeat(64)}  # size: 11050\n", lock)
        assertEquals(listOf(Part(listOf("https://files.pythonhosted.org/p/six-1.17.0-py2.py3-none-any.whl"), "a".repeat(64), 11050, "site", what = "libraries")), parts)
        assertFailsWith<IllegalStateException> { LockFile.parts("six==1.17.0\n", lock) }
        assertFailsWith<IllegalArgumentException> { LockFile.parts("six @ https://example.com/six.whl --hash=sha256:${"a".repeat(64)}  # size: 1\n", lock) }
        assertFailsWith<IllegalArgumentException> { LockFile.parts("six @ https://files.pythonhosted.org/six.tar.gz --hash=sha256:${"a".repeat(64)}  # size: 1\n", lock) }
    }

    @Test
    fun `a build made of parts is fetched part by part, put together, checked as a whole and read-only`() = runBlocking {
        val main = "main".toByteArray()
        val python = zip(mapOf("python.exe" to "py", "python314._pth" to "as shipped"))
        val tools = zip(mapOf("SABnzbd/win/par2/par2.exe" to "par2", "SABnzbd/SABnzbd-console.exe" to "not wanted"))
        val wheel = zip(mapOf("six.py" to "six"))
        val files = mapOf("https://a.example/main.tar.gz" to main, "https://a.example/python.zip" to python, "https://a.example/bin.zip" to tools, "https://a.example/six.whl" to wheel)
        val seen = mutableListOf<AppFetch.State>()
        val http = HttpClient(MockEngine { request -> respond(ByteReadChannel(files.getValue(request.url.toString())), HttpStatusCode.OK) })
        fun part(url: String, into: String, take: String? = null, what: String) = Part(listOf(url), sha(files.getValue(url)), files.getValue(url).size.toLong(), into, take, what)
        val pth = "python.zip\r\n..\\App\r\nimport site\r\n"
        val expected = Files.createTempDirectory("relayarr-expected").also { dir ->
            Files.createDirectories(dir.resolve("App/win/par2"))
            Files.writeString(dir.resolve("App/SABnzbd.py"), "sab")
            Files.writeString(dir.resolve("App/win/par2/par2.exe"), "par2")
            Files.createDirectories(dir.resolve("python/Lib/site-packages"))
            Files.writeString(dir.resolve("python/python.exe"), "py")
            Files.writeString(dir.resolve("python/python314._pth"), pth)
            Files.writeString(dir.resolve("python/Lib/site-packages/six.py"), "six")
        }
        val download = Download(
            listOf("https://a.example/main.tar.gz"), sha(main), main.size.toLong(), TreeHash.of(expected),
            python = "python/python.exe",
            parts = listOf(
                part("https://a.example/python.zip", "python", what = "Python"),
                part("https://a.example/bin.zip", "App", take = "SABnzbd/win", what = "par2"),
                part("https://a.example/six.whl", "python/Lib/site-packages", what = "libraries"),
            ),
            files = mapOf("python/python314._pth" to pth),
        )
        val build = AppBuild("1.0", "https://github.com/x/y", "App/SABnzbd.py", "App/SABnzbd.py", mapOf("windows-x64" to download))
        val folder = Files.createTempDirectory("relayarr-apps")
        val fetch = AppFetch("sabnzbd", build, "windows-x64", folder, http, unpack = { _, into ->
            Files.createDirectories(into.resolve("App"))
            Files.writeString(into.resolve("App/SABnzbd.py"), "sab")
        })
        val watch = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launchWatching(fetch, seen)
        fetch.fetch()
        watch.cancel()
        assertEquals(AppFetch.State.Ready, fetch.state)
        assertEquals(null, fetch.verify())
        assertEquals("par2", Files.readString(fetch.installed.resolve("App/win/par2/par2.exe")), "only what was taken from it")
        assertFalse(Files.exists(fetch.installed.resolve("App/SABnzbd-console.exe")) || Files.exists(fetch.installed.resolve("App/SABnzbd")))
        assertEquals(pth, Files.readString(fetch.installed.resolve("python/python314._pth")), "its own lines, not the one shipped")
        assertEquals(fetch.installed.resolve("python/python.exe"), fetch.python)
        assertFalse(Files.isWritable(fetch.installed.resolve("python/python.exe")))
        assertEquals(listOf("sabnzbd-1.0"), Files.list(folder).use { it.map { p -> p.fileName.toString() }.toList() }, "every part's download gone")
        // The page's progress counts the whole build, part by part.
        val total = files.values.sumOf { it.size.toLong() }
        assertTrue(seen.filterIsInstance<AppFetch.State.Fetching>().all { it.size == total })
    }

    private fun kotlinx.coroutines.CoroutineScope.launchWatching(fetch: AppFetch, seen: MutableList<AppFetch.State>) = launch {
        while (true) {
            fetch.state.let { if (seen.lastOrNull() != it) seen += it }
            kotlinx.coroutines.delay(1)
        }
    }

    @Test
    fun `a tarball's long names and folders are unpacked here, and nothing outside its folder`() {
        val work = Files.createTempDirectory("relayarr-tar")
        val long = "SABnzbd-5.1.3/" + "a-rather-long-folder-name-".repeat(5) + "/interfaces/Glitter/templates/a-file-with-a-long-name.html"
        Files.createDirectories(work.resolve("src").resolve(long).parent)
        Files.writeString(work.resolve("src").resolve(long), "long")
        Files.writeString(work.resolve("src/SABnzbd-5.1.3/SABnzbd.py"), "sab")
        val archive = work.resolve("source.tar.gz")
        val made = ProcessBuilder("tar", "--format=pax", "-czf", archive.toString(), "-C", work.resolve("src").toString(), "SABnzbd-5.1.3").redirectErrorStream(true).start()
        assertEquals(0, made.waitFor(), made.inputStream.bufferedReader().readText())
        val into = Files.createDirectories(work.resolve("out"))
        AppFetch.untarHere(archive, into)
        assertEquals("long", Files.readString(into.resolve(long)))
        assertEquals("sab", Files.readString(into.resolve("SABnzbd-5.1.3/SABnzbd.py")))
        assertTrue(long.length > 100, "longer than a plain tar header holds")
    }

    private fun releases(version: String, answer: HttpStatusCode, latest: String = "0.2.0", on: Boolean = true, asked: MutableList<io.ktor.client.request.HttpRequestData> = mutableListOf(), code: Int? = null) =
        ReleaseCheck(HttpClient(MockEngine { request ->
            asked += request
            if (answer == HttpStatusCode.OK) {
                respond("""{"versionCode":20,"versionName":"$latest","linux":{"path":"/relayarr/relayarr/releases/download/v$latest/relayarr-$latest.tar.gz","size":1,"sha256":"00","signature":"AA==","minRuntime":1}}""", answer, headersOf("Content-Type", "application/json"))
            } else {
                respondError(answer)
            }
        }), version, { on }, code = code)

    @Test
    fun `Relayarr looks for its own newer release anonymously, says it with its link, and stays quiet otherwise`() = runBlocking {
        val asked = mutableListOf<io.ktor.client.request.HttpRequestData>()
        val newer = releases("0.1.0", HttpStatusCode.OK, asked = asked)
        newer.look()
        assertEquals(ReleaseCheck.Release("0.2.0", "https://github.com/relayarr/relayarr/releases/tag/v0.2.0"), newer.newer)
        assertEquals("Relayarr 0.2.0 is out (this is 0.1.0): https://github.com/relayarr/relayarr/releases/tag/v0.2.0", newer.said())
        val request = asked.single()
        assertEquals("https://github.com/relayarr/relayarr/releases/latest/download/relayarr.json", request.url.toString())
        assertEquals("Relayarr/0.1.0", request.headers["User-Agent"])
        assertTrue(request.headers.names().none { it.equals("Authorization", ignoreCase = true) || it.equals("Cookie", ignoreCase = true) }, "no account, nothing of the household's")
        // Not newer, none published (or none to be seen), or not this release's to say: nothing said.
        releases("0.2.0", HttpStatusCode.OK).also { it.look(); assertNull(it.said()) }
        releases("0.3.0", HttpStatusCode.OK).also { it.look(); assertNull(it.newer) }
        releases("0.1.0", HttpStatusCode.NotFound).also { it.look(); assertNull(it.newer) }
        releases(ReleaseCheck.UNKNOWN, HttpStatusCode.OK).also { it.look(); assertNull(it.newer) }
        // A release's build compares by code: 20 is newer than 19, whatever the names say.
        releases("0.1.19", HttpStatusCode.OK, latest = "0.1.20", code = 19).also { it.look(); assertEquals("0.1.20", it.newer?.version) }
        releases("0.1.20", HttpStatusCode.OK, latest = "0.1.20", code = 20).also { it.look(); assertNull(it.newer) }
        // A build that isn't a release's (code 0: Windows' from a plain jar, a test's) compares by version.
        releases("0.1.20", HttpStatusCode.OK, latest = "0.1.20", code = 0).also { it.look(); assertNull(it.newer) }
        releases("0.1.0", HttpStatusCode.OK, latest = "0.1.20", code = 0).also { it.look(); assertEquals("0.1.20", it.newer?.version) }
        // Read because Couchdog asked it to update, while looking is off: kept, but never said to be out.
        releases("0.1.0", HttpStatusCode.OK, on = false).also { it.read(); assertNotNull(it.latest); assertNull(it.newer) }
        // An address for the list that isn't one: GitHub's, not a crash.
        val misnamed = mutableListOf<io.ktor.client.request.HttpRequestData>()
        ReleaseCheck(HttpClient(MockEngine { request -> misnamed += request; respondError(HttpStatusCode.NotFound) }), "0.1.0", { true }, listUrl = "not an address").look()
        assertEquals("https://github.com/relayarr/relayarr/releases/latest/download/relayarr.json", misnamed.single().url.toString())
        // Turned off: not even asked.
        val off = mutableListOf<io.ktor.client.request.HttpRequestData>()
        releases("0.1.0", HttpStatusCode.OK, on = false, asked = off).also { it.look(); assertNull(it.newer) }
        assertTrue(off.isEmpty())
        // What this build is (build.gradle.kts passes it): 0.1.0 and code 0, older than any release, unless it's a
        // release's build (-Prelayarr.code=<n>), 0.1.<n>.
        assertEquals(System.getProperty("relayarr.version"), ReleaseCheck.thisVersion, "its own version, from its build")
        assertEquals(System.getProperty("relayarr.code").toInt(), ReleaseCheck.thisCode, "its own code, from its build")
        if (System.getProperty("relayarr.code") == "0") assertEquals("0.1.0", ReleaseCheck.thisVersion, "a build that isn't a release's: 0.1.0, older than any release")
        // Another setting changed: nothing asked. Turned on: it looks at once.
        var on = false
        val changes = mutableListOf<io.ktor.client.request.HttpRequestData>()
        val check = ReleaseCheck(HttpClient(MockEngine { request -> changes += request; respondError(HttpStatusCode.NotFound) }), "0.1.0", { on })
        check.settingsChanged()
        assertTrue(changes.isEmpty())
        on = true
        check.settingsChanged()
        check.settingsChanged()
        assertEquals(1, changes.size, "once, as it was turned on")
    }
}
