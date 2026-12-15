package app.couchdog.launcher

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import kotlin.io.path.name
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Windows' launcher (docs/app-updates.md), as `launcher-test.sh` tries the shell one: a pretend app, bundles signed with a key made
 * here, and every way a bundle can go: taken in and proved, gone back from, refused, planted, tampered with, pruned, and
 * a stop at each moment. The app is pretend ([apps]); time is the test's own ([ticker]).
 */
class LauncherTest {
    private val root = Files.createTempDirectory("launcher")
    private val home = root.resolve("home")
    private val run = root.resolve("run")
    private val bundled = root.resolve("bundled")
    private val couchdogs = keys()

    private var clock = 0L
    private val ticker = object : Ticker {
        override fun now() = clock
        override fun sleep(millis: Long) {
            clock += millis
        }
    }

    /** Each app started, in order. */
    private val started = mutableListOf<PretendApp>()

    /** What the app of each version does once it runs (staging an update, say), and the exit code it then stops with. */
    private val whenRunning = mutableMapOf<Int, () -> Int>()
    private val said = mutableListOf<String>()
    private var onSay: (String) -> Unit = {}
    private var healthChecks = 0
    private var onHealthCheck: () -> Unit = {}

    private val apps = Apps { dir, env -> PretendApp(dir, env).also { started += it } }

    /** A version of the pretend app, which, by its `behaviour`, is healthy (good), never is (never), or stops at once (crash). */
    inner class PretendApp(val dir: Path, val env: Map<String, String>) : RunningApp {
        val behaviour = Files.readString(dir.resolve("behaviour")).trim()
        val code = BundleInfo.of(dir).code ?: 0
        var ended = false
        var stopPassed = false
        override val alive get() = !ended && behaviour != "crash"

        override fun await(): Int = when {
            ended -> 137
            behaviour == "crash" -> 1
            else -> whenRunning[code]?.invoke() ?: 0
        }

        override fun await(millis: Long): Boolean {
            if (!alive) return true
            clock += millis
            return false
        }

        override fun end() {
            ended = true
        }

        override fun passStop() {
            stopPassed = true
        }
    }

    private val health = HealthCheck { dir, _ ->
        healthChecks++
        onHealthCheck()
        started.last().let { it.dir == dir && it.behaviour == "good" && it.alive }
    }

    private fun launcher(timeout: Long = 10, key: java.security.PublicKey? = couchdogs.public): Launcher = Launcher(
        Settings(app = "couchdog", home = home, run = run, bundled = bundled, healthTimeoutSeconds = timeout, runtime = 1, runtimeKey = "minWindowsRuntime"),
        Bundles("couchdog", key, runtime = 1, runtimeKey = "minWindowsRuntime"),
        apps, health, ticker,
    ) { said += it; onSay(it) }

    init {
        Files.createDirectories(bundled)
        Files.writeString(bundled.resolve("bundle.info"), info(1))
        Files.writeString(bundled.resolve("behaviour"), "good")
    }

    @Test
    fun aStagedBundleIsTakenInRunFromItsOwnCopyAndProved() {
        whenRunning[1] = { stage(2); 0 }
        whenRunning[2] = { 7 }
        assertEquals(7, launcher().run(), "it stops with the app's code")
        assertEquals(listOf(1, 2), started.map { it.code })
        val second = started[1]
        assertEquals("true", second.env["LAUNCHER_ON_TRIAL"])
        assertEquals("2", second.env["LAUNCHER_APP_CODE"])
        assertEquals("false", started[0].env["LAUNCHER_ON_TRIAL"])
        assertTrue(second.dir.startsWith(run), "it runs from its own unpacked copy: ${second.dir}")
        assertEquals(setOf("bundle.tar.gz", "bundle.sig", ".good"), names(home.resolve("versions/2")), "kept as its signed bundle only")
        assertFalse(Files.exists(home.resolve("staged")))
        assertEquals(mapOf("result" to "installed", "version" to "0.1.2", "from" to "0.1.1", "reason" to ""), outcome())
    }

    @Test
    fun oneNeverHealthyIsGoneBackFromWithinItsTime() {
        keep(2, good = true)
        // The first time it runs it stages 3; once gone back to, it stops for good.
        whenRunning[2] = { if (started.size == 1) stage(3, behaviour = "never"); 0 }
        assertEquals(0, launcher().run())
        assertEquals(listOf(2, 3, 2), started.map { it.code })
        assertTrue(started[1].ended, "the one on trial is ended")
        assertFalse(Files.exists(home.resolve("versions/3")), "and removed")
        assertTrue(Files.exists(home.resolve("versions/2/.good")))
        assertEquals("rolled-back", outcome()["result"])
        assertEquals("0.1.3", outcome()["version"])
        assertEquals("0.1.2", outcome()["from"])
        assertEquals("it wasn't healthy within 10 seconds", outcome()["reason"])
        assertTrue(clock in 10_000L..12_000L, "within its time: $clock ms")
    }

    @Test
    fun oneThatStopsAtOnceIsGoneBackFrom() {
        whenRunning[1] = { if (started.size == 1) stage(2, behaviour = "crash"); 0 }
        assertEquals(0, launcher().run())
        assertEquals(listOf(1, 2, 1), started.map { it.code })
        assertEquals("it stopped before it was healthy", outcome()["reason"])
        assertEquals("0.1.1", outcome()["from"])
        assertFalse(Files.exists(home.resolve("versions/2")))
    }

    /** A check that takes a while counts against the trial: 6 s each, with 10 s to be healthy, ends it after two. */
    @Test
    fun theTrialIsTimeSinceItStartedChecksIncluded() {
        keep(2, behaviour = "never")
        onHealthCheck = { clock += 6_000 }
        launcher().run()
        assertEquals(2, healthChecks)
        assertEquals("it wasn't healthy within 10 seconds", outcome()["reason"])
    }

    @Test
    fun aBundleSignedWithAnotherKeyIsRefusedAndNeverUnpacked() {
        stage(2, key = keys())
        assertEquals(0, launcher().run())
        assertEquals(listOf(1), started.map { it.code })
        assertEquals("refused", outcome()["result"])
        assertEquals("", outcome()["version"], "never unpacked, so it can't say which: the app that staged it knows")
        assertEquals("its signature isn't from the key this launcher trusts", outcome()["reason"])
        assertFalse(Files.exists(home.resolve("staged")))
        assertFalse(Files.exists(home.resolve("versions/2")))
    }

    @Test
    fun anotherAppsBundleOrOneForANewerRuntimeIsRefused() {
        stage(2, name = "relayarr")
        launcher().run()
        assertEquals("it's a bundle of relayarr, not couchdog", outcome()["reason"])
        stage(3, runtime = 2)
        launcher().run()
        assertEquals("it needs runtime 2, and this one is 1", outcome()["reason"])
        assertEquals(listOf(1, 1), started.map { it.code })
        assertEquals(emptySet(), names(home.resolve("versions")))
    }

    /** One kept from a newer install (its runtime since taken back): left for when that runtime comes again. */
    @Test
    fun aKeptVersionForANewerRuntimeIsKeptNotRun() {
        keep(5, good = true, runtime = 2)
        keep(4, good = true)
        launcher().run()
        assertEquals(listOf(4), started.map { it.code })
        assertTrue(Files.exists(home.resolve("versions/5/bundle.tar.gz")))
    }

    /**
     * Planted in the data folder, never run: a version unpacked there (newest, marked good), one signed with another key,
     * and a kept one whose bundle was changed after it was checked. Each is said and removed; the newest signed one runs.
     */
    @Test
    fun nothingPlantedInTheDataFolderRuns() {
        keep(3, good = true)
        keep(6, good = true)
        Files.write(home.resolve("versions/6/bundle.tar.gz"), byteArrayOf(1, 2, 3), java.nio.file.StandardOpenOption.APPEND)
        keep(7, good = true, key = keys())
        val unpacked = Files.createDirectories(home.resolve("versions/8"))
        Files.writeString(unpacked.resolve("bundle.info"), info(8))
        Files.writeString(unpacked.resolve("behaviour"), "good")
        Files.writeString(unpacked.resolve(".good"), "")
        launcher().run()
        assertEquals(listOf(3), started.map { it.code })
        assertEquals(setOf("3"), names(home.resolve("versions")))
        val refused = said.filter { it.startsWith("refused") }
        assertEquals(3, refused.size, refused.toString())
        assertContains(refused[0], "versions${java.io.File.separator}8 was removed: it has no bundle.tar.gz and bundle.sig")
        assertContains(refused[1], "7 was removed: its signature isn't from the key this launcher trusts")
        assertContains(refused[2], "6 was removed: its signature isn't from the key this launcher trusts")
    }

    @Test
    fun whatAStopOrAPowerCutLeftIsTidied() {
        Files.createDirectories(home.resolve("versions/.in-4"))
        Files.writeString(home.resolve(".download.123.tar.gz"), "part")
        Files.createDirectories(home.resolve(".staging.456"))
        Files.createDirectories(run.resolve("old-start/app"))
        launcher().run()
        assertEquals(emptySet(), names(home.resolve("versions")))
        assertEquals(setOf("versions", "launcher.lock"), names(home))
        assertFalse(Files.exists(run.resolve("old-start")))
    }

    /** The newest good version and the one before it are kept; older ones go, and so do those before a newer install. */
    @Test
    fun olderVersionsArePruned() {
        keep(2, good = true)
        keep(3, good = true)
        keep(4)
        launcher().run()
        assertEquals(setOf("3", "4"), names(home.resolve("versions")))
        Files.writeString(bundled.resolve("bundle.info"), info(9))
        launcher().run()
        assertEquals(setOf("4"), names(home.resolve("versions")), "the newest good one before what Setup installed")
    }

    @Test
    fun aStopBeforeTheAppStartsEndsTheLauncherThere() {
        stage(2)
        val launcher = launcher()
        onSay = { if (it.startsWith("took in")) launcher.stop() }
        assertEquals(Launcher.STOPPED, launcher.run())
        assertEquals(emptyList(), started, "nothing is started")
        assertTrue(Files.exists(home.resolve("versions/2/bundle.tar.gz")), "what was taken in stays")
    }

    @Test
    fun aStopDuringTheTrialIsPassedOnAndNeitherProvesNorRemovesIt() {
        keep(2, behaviour = "never")
        val launcher = launcher()
        onHealthCheck = { launcher.stop() }
        launcher.run()
        assertTrue(started.single().stopPassed)
        assertFalse(started.single().ended, "stopped, not ended")
        assertTrue(Files.exists(home.resolve("versions/2/bundle.tar.gz")), "tried again next start")
        assertFalse(Files.exists(home.resolve("versions/2/.good")))
        assertFalse(Files.exists(home.resolve("outcome")))
    }

    /** With the key unreadable nothing kept can be checked: what Setup installed runs, and nothing kept is removed. */
    @Test
    fun anUnreadableKeyRunsWhatWasInstalledAndRemovesNothing() {
        keep(2, good = true)
        launcher(key = null).run()
        assertEquals(listOf(1), started.map { it.code })
        assertTrue(Files.exists(home.resolve("versions/2/bundle.tar.gz")))
    }

    @Test
    fun theSettingsAreTheEnvironmentsAndTheCommandItsArguments() {
        val key = root.resolve("key.pem").also { Files.writeString(it, pem(couchdogs)) }
        val env = mapOf(
            "LAUNCHER_APP" to "couchdog", "LAUNCHER_HOME" to home.toString(), "LAUNCHER_BUNDLED" to bundled.toString(),
            "LAUNCHER_PUBLIC_KEY" to key.toString(), "LAUNCHER_HEALTH_URL" to "http://127.0.0.1:1/health",
        )
        assertNotNull(launcher(env, listOf("java", "-jar", "app.jar")))
        assertEquals("no command to start the app with: pass it after the jar", assertFailsWith<IllegalArgumentException> { launcher(env, emptyList()) }.message)
        assertEquals("LAUNCHER_HOME isn't set", assertFailsWith<IllegalArgumentException> { launcher(env - "LAUNCHER_HOME", listOf("x")) }.message)
    }

    /** The health check's port: the environment's, else the app's own settings file's, else the default. */
    @Test
    fun theHealthUrlTakesThePortFromWhereTheAppDoes() {
        val url = "http://127.0.0.1:\${PORT:-8787}/health"
        assertEquals("http://127.0.0.1:8787/health", expand(url, emptyMap(), emptyMap()))
        assertEquals("http://127.0.0.1:9000/health", expand(url, emptyMap(), mapOf("PORT" to "9000")))
        assertEquals("http://127.0.0.1:9100/health", expand(url, mapOf("PORT" to "9100"), mapOf("PORT" to "9000")))
        val file = root.resolve("couchdog.env").also { Files.writeString(it, "# a comment\nPORT = \"9000\"\nOTHER=x=y\n") }
        assertEquals(mapOf("PORT" to "9000", "OTHER" to "x=y"), readEnvFile(file))
        // Saved as "UTF-8 with BOM" (Notepad's option, PowerShell 5.1's UTF8), its first line still counts, as the server reads it.
        val bom = root.resolve("bom.env").also { Files.write(it, "﻿PORT=9000\nNAME='a b'\n".toByteArray()) }
        assertEquals(mapOf("PORT" to "9000", "NAME" to "a b"), readEnvFile(bom))
    }

    /**
     * Only the version on trial proves itself: an answer from anything else on the port (a server left from before, a
     * second install), 2xx or not, doesn't, and the launcher asks for the code it's trying.
     */
    @Test
    fun theHealthCheckIsTheVersionOnTrials() {
        var answer = """{"ok":true,"versionCode":9800,"versionName":"0.1.9800"}"""
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/health") { exchange ->
            val bytes = answer.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/health"
            val byCode = UrlHealth("versionCode") { url }
            assertFalse(byCode.healthy(root, 9801), "another version answering")
            assertTrue(byCode.healthy(root, 9800))
            answer = """{"ok":true,"versionCode": 98010}"""
            assertFalse(byCode.healthy(root, 9801), "a code that only starts the same")
            assertTrue(UrlHealth { url }.healthy(root, 9801), "without the setting, any 2xx")
            assertFalse(UrlHealth("versionCode") { "http://127.0.0.1:1/health" }.healthy(root, 9801), "nothing listening")
        } finally {
            server.stop(0)
        }
        val asked = mutableListOf<Int?>()
        keep(2)
        Launcher(
            Settings(app = "couchdog", home = home, run = run, bundled = bundled, healthTimeoutSeconds = 10, runtime = 1, runtimeKey = "minWindowsRuntime"),
            Bundles("couchdog", couchdogs.public, runtime = 1, runtimeKey = "minWindowsRuntime"),
            apps, { _, code -> asked += code; true }, ticker,
        ) {}.run()
        assertEquals(listOf<Int?>(2), asked)
    }

    @Test
    fun aBundleUnpacksAsGnuTarAndPaxNameItsFiles() {
        val long = "web/" + "a".repeat(120) + ".wasm"
        val paxed = "web/" + "b".repeat(130) + ".js"
        val tar = tarGz(
            listOf(
                Entry("./web/", type = '5'),
                Entry("././@LongLink", long.toByteArray(), type = 'L'),
                Entry(long.take(100), "wasm".toByteArray()),
                Entry("PaxHeaders/x", paxRecord("path", paxed), type = 'x'),
                Entry("short", "js".toByteArray()),
                Entry("./bundle.info", "name=couchdog\n".toByteArray()),
            ),
        )
        val into = root.resolve("unpacked")
        Tar.unpack(ByteArrayInputStream(tar), into)
        assertEquals("wasm", Files.readString(into.resolve(long)))
        assertEquals("js", Files.readString(into.resolve(paxed)))
        assertEquals("name=couchdog\n", Files.readString(into.resolve("bundle.info")))
    }

    @Test
    fun aBundleThatLeadsOutOrHoldsALinkIsRefused() {
        for (entry in listOf(Entry("../outside", "x".toByteArray()), Entry("web/../../outside", "x".toByteArray()), Entry("C:/outside", "x".toByteArray()), Entry("link", type = '2'))) {
            val into = root.resolve("refused-${entry.name.hashCode()}")
            assertFailsWith<Tar.Refused>(entry.name) { Tar.unpack(ByteArrayInputStream(tarGz(listOf(entry))), into) }
        }
        assertFalse(Files.exists(root.resolve("outside")))
    }

    /** The real thing: the app's own process, in its folder, with the launcher's settings, ended at once when asked. */
    @Test
    fun anAppIsStartedInItsFolderWithItsSettingsAndEnded() {
        val javaExe = ProcessHandle.current().info().command().get()
        val out = root.resolve("env.txt")
        val dir = Files.createDirectories(root.resolve("app"))
        val classPath = listOf(Sleeper::class.java, Unit::class.java)
            .joinToString(java.io.File.pathSeparator) { Path.of(it.protectionDomain.codeSource.location.toURI()).toString() }
        val app = Processes(listOf(javaExe, "-cp", classPath, Sleeper::class.java.name, out.toString()))
            .start(dir, mapOf("LAUNCHER_ON_TRIAL" to "true"))
        try {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            // Read once its line is whole: the file is there before what's written into it.
            while (!(Files.exists(out) && Files.readString(out).endsWith("\n")) && System.nanoTime() < until) Thread.sleep(50)
            assertEquals("true ${dir.toRealPath()}", Files.readString(out).trim())
            assertTrue(app.alive)
        } finally {
            // Ended even when a check fails, so its process doesn't outlive the test.
            app.end()
        }
        assertTrue(app.await(10_000), "ended")
    }

    /** A second launcher on the same home waits for the first, and starts nothing beside it. */
    @Test
    fun oneLauncherPerHome() {
        Files.createDirectories(home)
        java.nio.channels.FileChannel.open(home.resolve("launcher.lock"), java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE).use { held ->
            held.lock().use {
                assertEquals(Launcher.BUSY, launcher().run())
                assertEquals(emptyList(), started)
                assertTrue(clock >= 60_000, "it waited for the other first: $clock ms")
            }
        }
        assertEquals(0, launcher().run(), "and runs once the other has gone")
        assertEquals(listOf(1), started.map { it.code })
    }

    /** A stop passed on: the real app's input is closed, it stops by itself, and the launcher has waited for it. */
    @Test
    fun aStopIsPassedOnThroughTheAppsInput() {
        val javaExe = ProcessHandle.current().info().command().get()
        val out = root.resolve("stdin.txt")
        val classPath = listOf(Sleeper::class.java, Unit::class.java)
            .joinToString(java.io.File.pathSeparator) { Path.of(it.protectionDomain.codeSource.location.toURI()).toString() }
        val app = Processes(listOf(javaExe, "-cp", classPath, Sleeper::class.java.name, out.toString(), "stdin"))
            .start(Files.createDirectories(root.resolve("app2")), emptyMap())
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (!(Files.exists(out) && Files.readString(out).endsWith("\n")) && System.nanoTime() < until) Thread.sleep(50)
        assertContains(Files.readString(out), "stop=stdin")
        app.passStop()
        assertFalse(app.alive, "stopped by the time passStop returns")
        if (System.getProperty("os.name").startsWith("Windows")) {
            assertContains(Files.readString(out), "input ended", message = "by its input, not ended at once")
        }
    }

    // What the tests set up.

    private fun info(code: Int, name: String = "couchdog", runtime: Int = 1) =
        "name=$name\ncode=$code\nversion=0.1.$code\nminRuntime=1\nminWindowsRuntime=$runtime\n"

    private fun bundle(code: Int, behaviour: String = "good", name: String = "couchdog", runtime: Int = 1) = tarGz(
        listOf(
            Entry("./bundle.info", info(code, name, runtime).toByteArray()),
            Entry("./behaviour", behaviour.toByteArray()),
            Entry("./couchbot-server.jar", ByteArray(3000) { it.toByte() }),
        ),
    )

    /** A bundle staged as an app stages it: a folder renamed into place. */
    private fun stage(code: Int, behaviour: String = "good", key: KeyPair = couchdogs, name: String = "couchdog", runtime: Int = 1) {
        val staging = Files.createDirectories(home.resolve(".staging.$code"))
        write(staging, bundle(code, behaviour, name, runtime), key)
        Files.move(staging, home.resolve("staged"))
    }

    /** A version kept as the launcher keeps one. */
    private fun keep(code: Int, good: Boolean = false, behaviour: String = "good", key: KeyPair = couchdogs, runtime: Int = 1) {
        val dir = Files.createDirectories(home.resolve("versions/$code"))
        write(dir, bundle(code, behaviour, runtime = runtime), key)
        if (good) Files.writeString(dir.resolve(".good"), "")
    }

    private fun write(dir: Path, bundle: ByteArray, key: KeyPair) {
        Files.write(dir.resolve("bundle.tar.gz"), bundle)
        Files.writeString(dir.resolve("bundle.sig"), sign(bundle, key))
    }

    private fun outcome(): Map<String, String> =
        BundleInfo.parse(Files.readAllLines(home.resolve("outcome"))).filterKeys { it != "at" }

    private fun names(dir: Path): Set<String> = if (!Files.isDirectory(dir)) emptySet() else Files.list(dir).use { s -> s.map { it.name }.toList().toSet() }

    private fun keys(): KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    private fun sign(bytes: ByteArray, keys: KeyPair): String = Base64.getEncoder().encodeToString(
        Signature.getInstance("SHA256withRSA").run {
            initSign(keys.private)
            update(bytes)
            sign()
        },
    )

    private fun pem(keys: KeyPair) =
        "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(keys.public.encoded) + "\n-----END PUBLIC KEY-----\n"

    private class Entry(val name: String, val content: ByteArray = ByteArray(0), val type: Char = '0')

    private fun paxRecord(key: String, value: String): ByteArray {
        val body = " $key=$value\n"
        var length = body.length + 1
        while ((length.toString() + body).length != length) length = (length.toString() + body).length
        return (length.toString() + body).toByteArray()
    }

    /** A gzipped tar of [entries], ustar headers as `tar -czf` writes them. */
    private fun tarGz(entries: List<Entry>): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { gz ->
            for (entry in entries) {
                val header = ByteArray(512)
                fun put(at: Int, text: String) = text.toByteArray().copyInto(header, at)
                put(0, entry.name.take(100))
                put(100, "0000644")
                put(108, "0000000")
                put(116, "0000000")
                put(124, "%011o".format(entry.content.size))
                put(136, "00000000000")
                header[156] = entry.type.code.toByte()
                put(257, "ustar\u000000")
                "        ".toByteArray().copyInto(header, 148)
                put(148, "%06o".format(header.sumOf { it.toInt() and 0xff }) + "\u0000 ")
                gz.write(header)
                gz.write(entry.content)
                gz.write(ByteArray((512 - entry.content.size % 512) % 512))
            }
            gz.write(ByteArray(1024))
        }
        return out.toByteArray()
    }
}

/** The app in [LauncherTest.anAppIsStartedInItsFolderWithItsSettingsAndEnded]: says what it was given, then waits. */
object Sleeper {
    @JvmStatic
    fun main(args: Array<String>) {
        if (args.getOrNull(1) == "stdin") {
            // Stops when its input ends, as Couchdog's server does under the launcher.
            Files.writeString(Path.of(args[0]), "stop=${System.getenv("LAUNCHER_STOP")}\n")
            while (System.`in`.read() != -1) Unit
            Files.writeString(Path.of(args[0]), "input ended\n", java.nio.file.StandardOpenOption.APPEND)
            return
        }
        Files.writeString(Path.of(args[0]), "${System.getenv("LAUNCHER_ON_TRIAL")} ${Path.of("").toRealPath()}\n")
        Thread.sleep(120_000)
    }
}
