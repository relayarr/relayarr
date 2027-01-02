package relayarr

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import relayarr.apps.AppFetch
import relayarr.apps.Launch
import relayarr.apps.Manifest
import relayarr.apps.PrivateData
import relayarr.apps.Supervisor
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Relayarr native on Windows: upstream's own Windows builds, its settings file, Windows' paths. */
class WindowsTest {
    @Test
    fun `each arr has upstream's own Windows build, which runs its exe, and SABnzbd its source on Python of its own`() {
        assertEquals("windows-x64", Manifest.platformOf("Windows 11", "amd64"))
        for ((name, app) in Manifest.apps - "unrar" - "sabnzbd") {
            val build = app.forPlatform("windows-x64")
            assertTrue(build != null && build.urls.all { it.endsWith(".zip") }, name)
            assertTrue(build.run.orEmpty().endsWith(".exe"), "$name runs its own exe, not ${build.run}")
        }
        // SABnzbd's frozen Windows build won't run under a service; its source on python.org's Python does.
        val sabnzbd = Manifest.apps.getValue("sabnzbd")
        val windows = sabnzbd.forPlatform("windows-x64")!!
        assertEquals(sabnzbd.forPlatform("linux-x64")?.urls, windows.urls, "the same source as on Linux")
        assertEquals("python/python.exe", windows.python)
    }

    private fun zip(entries: Map<String, String>): Path {
        val file = Files.createTempFile("relayarr", ".zip")
        ZipOutputStream(Files.newOutputStream(file)).use { out ->
            for ((name, text) in entries) {
                out.putNextEntry(ZipEntry(name))
                out.write(text.toByteArray())
                out.closeEntry()
            }
        }
        return file
    }

    @Test
    fun `a Windows build's zip is unpacked, its backslashed names as folders, and nothing outside where it goes`() {
        val into = Files.createTempDirectory("relayarr-unzip")
        AppFetch.unzip(zip(mapOf("Sonarr/Sonarr.Console.exe" to "exe", "Sonarr\\bin\\lib.dll" to "dll")), into)
        assertEquals("exe", Files.readString(into.resolve("Sonarr/Sonarr.Console.exe")))
        assertEquals("dll", Files.readString(into.resolve("Sonarr/bin/lib.dll")))

        val outside = Files.createTempDirectory("relayarr-unzip")
        assertFailsWith<IOException> { AppFetch.unzip(zip(mapOf("../evil.exe" to "no")), outside.resolve("in").also(Files::createDirectories)) }
        assertFalse(Files.exists(outside.resolve("evil.exe")))
        assertFailsWith<IOException> { AppFetch.unzip(zip(mapOf("App\\..\\..\\evil.exe" to "no")), outside.resolve("in")) }
        assertFalse(Files.exists(outside.resolve("evil.exe")))
    }

    @Test
    fun `relayarr env gives settings where there's no compose file, and the process's own environment wins`() {
        val data = Files.createTempDirectory("relayarr-data")
        Files.writeString(
            data.resolve("relayarr.env"),
            "# Written by Setup\n\nSONARR_URL=http://localhost:8989\nSONARR_API_KEY = \"abc\"\nRELAYARR_NAME=From the file\nnot a setting\n",
        )
        val env = EnvFile.withFile(mapOf("RELAYARR_DATA" to data.toString(), "RELAYARR_NAME" to "From the process"))
        assertEquals("http://localhost:8989", env["SONARR_URL"])
        assertEquals("abc", env["SONARR_API_KEY"])
        assertEquals("From the process", env["RELAYARR_NAME"])
        assertFalse(env.keys.any { it.startsWith("#") || it.startsWith("not") })

        val elsewhere = Files.createTempFile("relayarr", ".env")
        Files.writeString(elsewhere, "RADARR_URL=http://localhost:7878\n")
        assertEquals("http://localhost:7878", EnvFile.withFile(mapOf("RELAYARR_DATA" to data.toString(), "RELAYARR_ENV_FILE" to elsewhere.toString()))["RADARR_URL"])
        assertEquals(emptyMap(), EnvFile.read(data.resolve("none.env")))
    }

    @Test
    fun `on Windows the apps' folders are Windows paths, under C Media unless RELAYARR_MEDIA says where`() {
        val default = Config(mapOf("RELAYARR_WINDOWS" to "1"))
        assertEquals("C:\\Media", default.appMedia)
        assertEquals("C:\\Media\\tv", default.tvFolder)
        assertEquals("C:\\Media\\movies", default.moviesFolder)
        assertEquals("C:\\Media\\usenet", default.usenetFolder)

        val chosen = Config(mapOf("RELAYARR_WINDOWS" to "1", "RELAYARR_MEDIA" to "D:/Films and TV/"))
        assertEquals("D:\\Films and TV", chosen.appMedia, "one kind of slash: Radarr refuses a root folder with both")
        assertEquals("D:\\Films and TV\\recycle\\movies", chosen.moviesRecycle)

        if (!Manifest.windows) {
            val linux = Config(emptyMap())
            assertEquals("/data/tv", linux.tvFolder)
            assertEquals("/data/usenet", linux.join("/data/", "usenet"))
        }
    }

    private val windows = Manifest.windows
    private fun runsLong() = if (windows) listOf("ping", "-n", "60", "127.0.0.1") else listOf("sleep", "60")

    @Test
    fun `an app with its own way to stop is asked that way first, and ended anyway if it doesn't`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val supervisor = Supervisor(scope)
        val dir = Files.createTempDirectory("relayarr-run")
        var asked = 0
        lateinit var process: ProcessHandle
        supervisor.start("app", Launch(runsLong(), dir, emptyMap(), dir.resolve("app.log"), askToStop = { asked++; process.destroy() }))
        withTimeout(10.seconds) { while (supervisor.state("app") !is Supervisor.State.Running) delay(10) }
        process = ProcessHandle.current().children().filter { child -> child.info().command().orElse("").lowercase().let { "ping" in it || "sleep" in it } }.findFirst().get()
        supervisor.stop("app", grace = 10.seconds)
        assertEquals(1, asked)
        assertFalse(process.isAlive)

        // One that's asked and doesn't stop is still ended, after its grace.
        supervisor.start("two", Launch(runsLong(), dir, emptyMap(), dir.resolve("two.log"), askToStop = { asked++ }))
        withTimeout(10.seconds) { while (supervisor.state("two") !is Supervisor.State.Running) delay(10) }
        val took = kotlin.time.measureTime { withTimeout(10.seconds) { supervisor.stop("two", grace = 1.seconds) } }
        assertEquals(2, asked)
        assertTrue(took < 5.seconds, "ended after its grace, in $took")
        assertEquals(Supervisor.State.Stopped, supervisor.state("two"))
        scope.cancel()
    }

    /** A copy of a long-running program, at [program]: one "left behind" from an app's own install. */
    private fun leftover(program: java.nio.file.Path): Process {
        val original = if (windows) Path.of(System.getenv("SystemRoot"), "System32", "PING.EXE") else Path.of("/bin/sleep").takeIf(Files::exists) ?: Path.of("/usr/bin/sleep")
        Files.createDirectories(program.parent)
        Files.copy(original, program)
        program.toFile().setExecutable(true)
        // macOS kills a copy of one of its own programs run from another folder (its signature no longer holds), so
        // the copy is signed again, ad hoc.
        if (System.getProperty("os.name").startsWith("Mac")) {
            val sign = ProcessBuilder("codesign", "--force", "--sign", "-", program.toString()).inheritIO().start()
            assertEquals(0, sign.waitFor(), "codesign of $program")
        }
        return ProcessBuilder(listOf(program.toString()) + if (windows) listOf("-n", "60", "127.0.0.1") else listOf("60")).start()
    }

    @Test
    fun `what an earlier Relayarr left running from an app's own install is ended before that app starts`() = runBlocking {
        val apps = Files.createTempDirectory("relayarr-apps")
        val name = if (windows) "PING.EXE" else "sleep"
        val stray = leftover(apps.resolve("sonarr-4.0.20/Sonarr/$name"))
        val someoneElses = leftover(apps.resolve("radarr-7.0.3/Radarr/$name"))
        val scope = CoroutineScope(SupervisorJob())
        val supervisor = Supervisor(scope)
        val owns: (Path, List<String>) -> Boolean = { program, _ -> program.startsWith(apps.toAbsolutePath().normalize().resolve("sonarr-4.0.20")) }
        assertEquals(listOf(stray.pid()), Supervisor.running(owns).map { it.pid() })
        supervisor.start("sonarr", Launch(runsLong(), apps, emptyMap(), apps.resolve("run.log"), owns = owns))
        withTimeout(10.seconds) { while (supervisor.state("sonarr") !is Supervisor.State.Running) delay(10) }
        assertTrue(stray.waitFor(10, java.util.concurrent.TimeUnit.SECONDS), "the leftover was ended")
        assertTrue(someoneElses.isAlive, "another app's isn't touched")
        supervisor.stop("sonarr", grace = 2.seconds)
        someoneElses.destroyForcibly()
        scope.cancel()
    }

    @Test
    fun `an app whose port another program has is refused, and says so plainly`() {
        java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { taken ->
            assertTrue(relayarr.apps.OwnApps.portTaken(taken.localPort))
        }
        val free = java.net.ServerSocket(0).use { it.localPort }
        assertFalse(relayarr.apps.OwnApps.portTaken(free))
        assertEquals(
            "Can't start SABnzbd. Another program on this PC is using port 8080. Close it, or if it's your own SABnzbd, choose I have one.",
            relayarr.apps.OwnApps.portRefusal(relayarr.apps.OwnApp.SABNZBD, mac = false),
        )
    }

    @Test
    fun `on Windows the apps end with Relayarr's process however it ends`() {
        if (!windows) return
        val javaExe = ProcessHandle.current().info().command().get()
        val relayarr = ProcessBuilder(javaExe, "-cp", System.getProperty("java.class.path"), "relayarr.EndsWithItMain")
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val said = relayarr.inputStream.bufferedReader().readLine()
        val app = said?.trim()?.toLongOrNull() ?: error("no app started: $said")
        val handle = ProcessHandle.of(app).orElseThrow()
        assertTrue(handle.isAlive)
        // As Task Manager or a crash would: no shutdown hook, nothing stopped.
        relayarr.destroyForcibly().waitFor()
        assertTrue(runCatching { handle.onExit().get(10, java.util.concurrent.TimeUnit.SECONDS) }.isSuccess, "the app ended with it")
        assertFalse(handle.isAlive)
    }

    @Test
    fun `what an app gives everyone on the PC of its data is taken away again, from what's inside too`() {
        if (!windows) return
        val folder = Files.createTempDirectory("private")
        val file = folder.resolve("inside").also { Files.createDirectory(it) }.resolve("config.xml").also { Files.writeString(it, "key") }
        fun icacls(vararg arguments: String): String = ProcessBuilder("icacls", *arguments).redirectErrorStream(true).start().let { it.inputStream.bufferedReader().readText().also { _ -> it.waitFor() } }
        val before = icacls(file.toString())
        icacls(folder.toString(), "/grant", "*S-1-1-0:(OI)(CI)M")
        assertTrue(PrivateData.openToEveryone(folder))
        assertTrue(icacls(file.toString()) != before, "the file is open too")
        runBlocking { PrivateData.keep(folder, within = 1.seconds) }
        assertFalse(PrivateData.openToEveryone(folder))
        assertEquals(before, icacls(file.toString()))
        assertFalse(PrivateData.openToEveryone(folder.resolve("none")))
    }

    @Test
    fun `an app's data is kept to Relayarr's account before the app starts, and nothing run as it can open it again`() {
        if (!Manifest.windows) return
        val folder = Files.createTempDirectory("relayarr-own").resolve("sonarr")
        Files.createDirectory(folder)
        val file = Files.writeString(folder.resolve("config.xml"), "<ApiKey>x</ApiKey>")
        fun icacls(vararg arguments: String): Int = ProcessBuilder("icacls", *arguments).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()
        // As one from before was: open to everyone here.
        assertEquals(0, icacls(folder.toString(), "/grant", "*S-1-1-0:(OI)(CI)M"))
        PrivateData.own(folder)
        for (one in listOf(folder, file)) {
            val access = PrivateData.access(one)
            assertEquals(5, access.count { it == '(' }, access)
            assertTrue(";;;WD)" !in access && ";;;BU)" !in access && ";;;OW)" in access, access)
        }
        val before = PrivateData.access(folder)
        PrivateData.own(folder)
        assertEquals(before, PrivateData.access(folder), "again, it's left as it is")
        Files.writeString(file, "changed")
        // What the app does as it starts.
        assertTrue(icacls(folder.toString(), "/grant", "*S-1-1-0:(OI)(CI)M") != 0)
        assertEquals(before, PrivateData.access(folder))
        folder.toFile().deleteRecursively()
        assertFalse(Files.exists(folder))
    }

    @Test
    fun `an app whose data someone else was let into since still starts, as long as it can't open it itself`() {
        if (!Manifest.windows) return
        val folder = Files.createTempDirectory("relayarr-own").resolve("sonarr")
        Files.createDirectory(folder)
        PrivateData.give(folder, PrivateData.owned + "(A;OICI;FR;;;BU)")
        val before = PrivateData.access(folder)
        assertTrue(";;;BU)" in before, before)
        PrivateData.own(folder)
        assertEquals(before, PrivateData.access(folder))
        // One that Relayarr can't close, with nothing that says the app can't open it, is refused still.
        val other = Files.createDirectory(folder.resolveSibling("radarr"))
        PrivateData.give(other, "D:P(A;OICI;0x1301bf;;;${PrivateData.account})(A;OICI;0x1301bf;;;OW)(A;OICI;FR;;;BU)")
        assertFailsWith<IOException> { PrivateData.own(other) }
        folder.parent.toFile().deleteRecursively()
    }

    @Test
    fun `the reset window says plainly why a password wasn't changed`() {
        val denied = ResetWindow.failureWords(java.nio.file.AccessDeniedException("C:\\Relayarr\\settings.json"))
        assertEquals("Couldn't change the password. Restart this PC, then try again.", denied)
        assertEquals("Couldn't change the password. Make sure this PC has free space, then try again. What went wrong: the disk is full", ResetWindow.failureWords(java.io.IOException("the disk is full")))
    }

    @Test
    fun `Show log opens the file the starter writes`() {
        val starter = Files.readString(Path.of("windows/relayarr.xml"))
        val setup = Files.readString(Path.of("windows/relayarr.iss"))
        // The starter names its log after the xml's id.
        assertTrue("<id>Relayarr</id>" in starter && "<logpath>%LOCALAPPDATA%\\Relayarr\\logs</logpath>" in starter)
        assertTrue("{localappdata}\\Relayarr\\logs\\relayarr.log" in setup)
    }

    @Test
    fun `a move from the service is known by its mark being taken, and the old copy is told of while it's there`() {
        val programData = Files.createTempDirectory("relayarr-programdata")
        val data = Files.createTempDirectory("relayarr-data")
        val mark = data.resolve(WindowsInstall.MARKER)
        val setup = Files.readString(Path.of("windows/relayarr.xml"))
        assertTrue("marker=\"${WindowsInstall.MARKER}\"" in setup && "<env name=\"RELAYARR_AT_SIGN_IN\" value=\"true\"/>" in setup)
        val person = WindowsInstall(mapOf("RELAYARR_AT_SIGN_IN" to "true", "LAUNCHER_RUNTIME_KEY" to "minWindowsRuntime"), data)
        Files.writeString(mark, "seen")
        person.arrived()
        assertFalse(Files.exists(mark))
        assertEquals(null, person.said())
        assertEquals(null, person.oldCopy())
        // The service's folder alone says nothing: it may be all there is of an uninstalled one's data. The move's record does.
        val kept = Files.createDirectory(programData.resolve("Relayarr"))
        assertEquals(null, person.onPage())
        assertTrue("movedfrom=\"${WindowsInstall.MOVED_FROM}\"" in setup)
        Files.writeString(data.resolve(WindowsInstall.MOVED_FROM), kept.toString())
        assertTrue(programData.resolve("Relayarr").toString() in person.oldCopy()!!)
        assertEquals(relayarr.server.Ui.esc(person.oldCopy()), person.onPage())

        // The service from before, on a version it updated itself to: told what to do, and nothing else of it is touched.
        val service = WindowsInstall(mapOf("LAUNCHER_RUNTIME_KEY" to "minWindowsRuntime"), data)
        Files.writeString(mark, "seen")
        service.arrived()
        assertTrue(Files.exists(mark))
        val address = "https://github.com/relayarr/relayarr/releases/latest/download/Relayarr-Setup.exe"
        assertEquals("Relayarr needs one update by hand. On its PC, download the newest Setup ($address), then open it. Your settings, apps and history are kept.", service.said())
        assertEquals("Relayarr needs one update by hand. On its PC, <a href=\"$address\">download the newest Setup</a>, then open it. Your settings, apps and history are kept.", service.onPage())
        assertTrue(" windows/Relayarr-Setup.exe " in Files.readString(Path.of(".github/workflows/release.yml")), "each release has it at that address")
        assertEquals(null, service.oldCopy())
        // Anywhere else, nothing.
        assertEquals(null, WindowsInstall(mapOf("LAUNCHER_RUNTIME_KEY" to "minMacRuntime"), data).said())
        assertEquals(null, WindowsInstall(emptyMap(), data).said())
    }
}

/** For the test above: Relayarr's process as far as the Job object goes, with one app; prints the app's pid, then waits. */
object EndsWithItMain {
    @JvmStatic
    fun main(args: Array<String>) {
        check(relayarr.apps.EndWithRelayarr.install())
        val app = ProcessBuilder("ping", "-n", "120", "127.0.0.1").start()
        println(app.pid())
        System.out.flush()
        Thread.sleep(120_000)
    }
}
