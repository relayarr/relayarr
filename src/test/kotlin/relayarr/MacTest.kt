package relayarr

import relayarr.apps.Manifest
import relayarr.apps.OwnApp
import relayarr.apps.OwnApps
import relayarr.setup.MacLibrary
import relayarr.update.Launcher
import relayarr.update.MAC_INSTALL
import relayarr.update.UpdateList
import relayarr.update.keepMacAwake
import relayarr.update.macCommand
import relayarr.update.startMacLogAfresh
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Relayarr on a Mac: its builds, its folders, its launch agent and runtime, and a library that isn't there. */
class MacTest {
    @Test
    fun `each app has a Mac build, and SABnzbd its source on Python of its own, run without a menu bar icon`() {
        assertEquals("macos-arm64", Manifest.platformOf("Mac OS X", "aarch64"))
        for (name in listOf("sonarr", "radarr", "prowlarr")) {
            val build = assertNotNull(Manifest.apps.getValue(name).builds["macos-arm64"], name)
            assertTrue("osx" in build.urls.single() && "arm64" in build.urls.single(), name)
        }
        val sabnzbd = Manifest.apps.getValue("sabnzbd")
        val mac = assertNotNull(sabnzbd.builds["macos-arm64"])
        assertEquals(sabnzbd.forPlatform("linux-x64")?.urls, mac.urls, "the same source as on Linux")
        assertEquals("python/bin/python3.14", mac.python)
        assertTrue("sabnzbd.FOUNDATION = False" in mac.files.getValue(assertNotNull(mac.run)))
        // What it unpacks with is where it looks for it, each a file by itself.
        assertEquals(
            setOf("SABnzbd-5.1.3/macos/par2/par2", "SABnzbd-5.1.3/macos/unrar/arm64/unrar", "SABnzbd-5.1.3/macos/7zip/7zz"),
            mac.parts.filter { it.file != null && !it.file!!.endsWith(".txt") }.map { "${it.into}/${it.file}" }.toSet(),
        )
        for (build in Manifest.apps.values.mapNotNull { it.builds["macos-arm64"] }) assertTrue(Regex("[0-9a-f]{64}").matches(build.tree), "$build")
    }

    @Test
    fun `its library is the folder given, else Media in the home folder, and nothing there is given to another user`() {
        val home = System.getProperty("user.home")
        val usual = Config(mapOf("RELAYARR_MAC" to "1"))
        if (!Manifest.windows) {
            assertEquals("$home/Media/tv", usual.tvFolder)
            assertEquals(Path.of(home, "Media"), usual.media)
            val given = Config(mapOf("RELAYARR_MAC" to "1", "RELAYARR_MEDIA" to "/Volumes/Big Drive/Media/"))
            assertEquals("/Volumes/Big Drive/Media/movies", given.moviesFolder)
            assertEquals("/Volumes/Big Drive/Media/recycle", given.recycleFolder)
        }
        assertNull(usual.puid)
        assertNull(usual.pgid)
    }

    private val plist = File("mac/io.github.relayarr.relayarr.plist").readText()
    private fun agent(key: String) = Regex("<key>$key</key>\\s*<string>([^<]*)</string>").find(plist)?.groupValues?.get(1)

    /** As WindowsLauncherTest's: a runtime's Java and modules change only with its number, and a new one only adds. */
    private val runtimes = mapOf(
        "1" to ("25" to "java.base,java.desktop,java.instrument,java.logging,java.management,java.naming,jdk.charsets,jdk.crypto.ec,jdk.jfr,jdk.localedata,jdk.net,jdk.unsupported,jdk.zipfs"),
    )

    @Test
    fun `the runtime's modules change only with its number`() {
        val settings = File("mac/runtime.txt").readLines().filter { '=' in it && !it.startsWith("#") }.associate { it.substringBefore('=') to it.substringAfter('=').trim() }
        val runtime = settings.getValue("runtime")
        assertEquals(agent("LAUNCHER_RUNTIME"), runtime, "runtime.txt and the launch agent name the same runtime")
        val (java, modules) = runtimes[runtime] ?: error("runtime $runtime has no line in MacTest.runtimes: add it")
        assertEquals(java, settings["java"])
        assertEquals(modules.split(',').toSet(), settings.getValue("modules").split(',').toSet())
        val previous = runtimes[(runtime.toInt() - 1).toString()]
        if (previous != null) assertTrue(modules.split(',').containsAll(previous.second.split(',')), "a runtime only adds")
    }

    @Test
    fun `the launch agent's launcher is a Mac's, and takes a bundle by the Mac runtime it needs`() {
        val env = Regex("<key>([A-Z_]+)</key>\\s*<string>([^<]*)</string>").findAll(plist).associate { it.groupValues[1] to it.groupValues[2] }
        assertEquals(Launcher.APP, env["LAUNCHER_APP"])
        assertEquals("versionCode", env["LAUNCHER_HEALTH_CODE_FIELD"])
        val launcher = assertNotNull(Launcher.fromEnv(env + ("LAUNCHER_APP_CODE" to "41")))
        assertTrue(launcher.mac && !launcher.windows)
        val bundle = UpdateList.Bundle("/b.tar.gz", 1, "00", "sig", minRuntime = 3, minWindowsRuntime = 2, minMacRuntime = 1)
        assertEquals(1, launcher.needs(bundle))
        assertEquals(Int.MAX_VALUE, launcher.needs(bundle.copy(minMacRuntime = null)), "a list that doesn't say: install again")
    }

    @Test
    fun `the install script checks with the key the launcher does, and is the command the page gives`() {
        val script = File("mac/install-mac.sh").readText()
        assertTrue(File("launcher/update-key.pem").readText().trim() in script, "mac/install-mac.sh has launcher/update-key.pem")
        assertTrue("#   $MAC_INSTALL\n" in script)
        assertTrue(script.trimEnd().endsWith("\nmain \"$@\""), "cut short, it runs nothing")
        assertEquals("$MAC_INSTALL -s -- reset-password", macCommand("reset-password"))
    }

    @Test
    fun `a library that can't be used is said, and again once it can, never with two goes at once`() {
        val media = Files.createTempDirectory("relayarr-library")
        val library = MacLibrary(patience = 300.milliseconds)
        library.prepare(media) { throw IOException("Operation not permitted") }
        assertEquals(MacLibrary.said(media), library.problem)
        library.prepare(media) {}
        assertNull(library.problem)

        // macOS holds it until someone answers its question.
        val answered = CountDownLatch(1)
        val goes = AtomicInteger()
        repeat(2) { library.prepare(media) { goes.incrementAndGet(); answered.await() } }
        assertEquals(MacLibrary.said(media), library.problem)
        assertEquals(1, goes.get())
        answered.countDown()
        MacLibrary(5.seconds).prepare(media) {}
        library.prepare(media) {}
        assertNull(library.problem)
        // A setting that's wrong is still an error of its own.
        assertFailsWith<IllegalArgumentException> { library.prepare(media) { require(false) { "not in the library" } } }
    }

    @Test
    fun `it keeps the Mac awake for as long as it runs, and a big log is started afresh`() {
        var ran = emptyList<String>()
        keepMacAwake { ran = it }
        assertEquals(listOf("/usr/bin/caffeinate", "-s", "-w", "${ProcessHandle.current().pid()}"), ran)
        keepMacAwake { throw IOException("no caffeinate") }

        val data = Files.createTempDirectory("relayarr-log")
        startMacLogAfresh(data, most = 5)
        val log = Files.createDirectories(data.resolve("logs")).resolve("service.log")
        Files.writeString(log, "1234")
        startMacLogAfresh(data, most = 5)
        assertEquals("1234", Files.readString(log))
        Files.writeString(log, "123456")
        startMacLogAfresh(data, most = 5)
        assertEquals(0, Files.size(log))
        assertEquals("123456", Files.readString(log.resolveSibling("service.log.1")))
    }

    @Test
    fun `an app whose port another program has is said to be on this Mac`() {
        assertTrue("on this Mac" in OwnApps.portRefusal(OwnApp.SABNZBD, mac = true))
    }
}
