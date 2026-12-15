package relayarr

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import relayarr.pairing.Pairings
import relayarr.pairing.StateStore
import relayarr.server.Connector
import relayarr.server.connector
import relayarr.update.Launcher
import relayarr.update.UpdateList
import relayarr.update.stopWithLauncher
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Relayarr under Windows' launcher: Couchdog's launcher copied unchanged, what Setup's runtime is, the service's
 * settings, and Relayarr's own side (its settings from the launcher, stopping with it, its health check).
 */
class WindowsLauncherTest {
    /**
     * The launcher's sources and their tests, as Couchdog has them at [COUCHDOG_COMMIT] (Couchdog's
     * `server/src/launcher/` and `server/src/test/kotlin/app/couchdog/launcher/`). They're never changed here: a fix
     * goes to Couchdog's first, and is copied whole, with this commit and these sums, so the two launchers never drift
     * apart unnoticed.
     */
    private val vendored = mapOf(
        "src/launcher/kotlin/app/couchdog/launcher/Bundles.kt" to "0aa067c1de02e0ae220202b3980c64aa41154ff74adcc8da3a8d35f442d4bd95",
        "src/launcher/kotlin/app/couchdog/launcher/Launcher.kt" to "a16a14d64d42a4b9a3e08a18a93270badc1401453d82d34ca1c74adab1fc6cae",
        "src/launcher/kotlin/app/couchdog/launcher/Main.kt" to "2232089b1c496733eb7a4c16831e6dfb22ad8bff8a5b9240621e7bf0b955f864",
        "src/test/kotlin/app/couchdog/launcher/LauncherTest.kt" to "18018852405dede3111830df72a823e8b1f8e59d65440ff9e3a89fb4d694296e",
    )

    @Test
    fun theLauncherIsCouchdogsUnchanged() {
        for ((path, sum) in vendored) {
            val bytes = File(path).readBytes()
            val its = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            assertEquals(sum, its, "$path isn't Couchdog's at $COUCHDOG_COMMIT: copy it again from there, never edit it here")
        }
        val sources = File("src/launcher/kotlin/app/couchdog/launcher").list()!!.toSet()
        assertEquals(setOf("Bundles.kt", "Launcher.kt", "Main.kt"), sources, "nothing of Relayarr's own among the launcher's sources")
    }

    private fun runtimeFile(): Map<String, String> = File("windows/runtime.txt").readLines()
        .filter { '=' in it && !it.startsWith("#") }
        .associate { it.substringBefore('=') to it.substringAfter('=').trim() }

    private val service = File("windows/relayarr-service.xml").readText()

    private fun serviceEnv(): Map<String, String> = Regex("<env name=\"([A-Z_]+)\" value=\"([^\"]*)\"/>").findAll(service)
        .associate { it.groupValues[1] to it.groupValues[2] }

    /**
     * Each Windows runtime's Java and modules, as Setups of it were made: changing them in runtime.txt without a new
     * runtime fails here, as installs on that runtime would then be offered bundles their Java can't run. A new runtime
     * adds its line, and only adds to what it had.
     */
    private val runtimes = mapOf(
        "1" to ("25" to "java.base,java.desktop,java.instrument,java.logging,java.management,java.naming,jdk.charsets,jdk.crypto.ec,jdk.jfr,jdk.localedata,jdk.net,jdk.unsupported,jdk.zipfs"),
    )

    @Test
    fun theRuntimesModulesChangeOnlyWithItsNumber() {
        val settings = runtimeFile()
        val runtime = settings.getValue("runtime")
        assertEquals(serviceEnv()["LAUNCHER_RUNTIME"], runtime, "runtime.txt and relayarr-service.xml name the same runtime")
        val (java, modules) = runtimes[runtime] ?: error("runtime $runtime has no line in WindowsLauncherTest.runtimes: add it")
        assertEquals(java, settings["java"], "runtime $runtime's Java")
        assertEquals(modules.split(',').toSet(), settings.getValue("modules").split(',').toSet(), "runtime $runtime's modules")
        val previous = runtimes[(runtime.toInt() - 1).toString()]
        if (previous != null) assertTrue(modules.split(',').containsAll(previous.second.split(',')), "a runtime only adds")
    }

    @Test
    fun theServiceRunsTheLauncherWithRelayarrsSettings() {
        val env = serviceEnv()
        assertEquals(Launcher.APP, env["LAUNCHER_APP"])
        assertEquals(Launcher.MIN_WINDOWS_RUNTIME, env["LAUNCHER_RUNTIME_KEY"])
        assertEquals("versionCode", env["LAUNCHER_HEALTH_CODE_FIELD"])
        assertTrue(Regex("""-jar "%BASE%\\app-launcher\.jar" "%BASE%\\runtime\\bin\\java\.exe" .*-jar relayarr\.jar</arguments>""").containsMatchIn(service))
        assertTrue("<stopparentprocessfirst>true</stopparentprocessfirst>" in service)
        // Relayarr reads them as the launcher passes them on, with the launcher's own.
        val launcher = assertNotNull(Launcher.fromEnv(env + mapOf("LAUNCHER_APP_CODE" to "41", "LAUNCHER_ON_TRIAL" to "true")))
        assertTrue(launcher.windows)
        assertEquals("Relayarr Setup", launcher.runtimeName)
        assertEquals(41, launcher.appCode)
        assertTrue(launcher.onTrial)
        assertEquals(1, launcher.runtime)
        assertFalse(assertNotNull(Launcher.fromEnv(env - "LAUNCHER_RUNTIME_KEY")).windows, "the image's launcher says no key")

        // Its health check asks Relayarr's own port, as relayarr.env says it (a byte order mark and all), on this PC.
        val envFile = Files.createTempFile("relayarr", ".env")
        Files.write(envFile, byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "RELAYARR_PORT=18789\nRELAYARR_MEDIA=D:\\Media\n".toByteArray())
        val url = env.getValue("LAUNCHER_HEALTH_URL")
        assertEquals("http://127.0.0.1:18789/health", app.couchdog.launcher.expand(url, emptyMap(), app.couchdog.launcher.readEnvFile(envFile)))
        assertEquals("http://127.0.0.1:8789/health", app.couchdog.launcher.expand(url, emptyMap(), emptyMap()))
        // Relayarr reads the same file the same way.
        assertEquals("18789", EnvFile.read(envFile)["RELAYARR_PORT"])
    }

    @Test
    fun theRuntimeABundleNeedsIsItsLaunchersKind() {
        val bundle = UpdateList.Bundle("/b.tar.gz", 1, "00", "sig", minRuntime = 3, minWindowsRuntime = 2)
        val image = Launcher(Path.of("home"), 1, Path.of("key.pem"), 5, false)
        val windows = image.copy(runtimeKey = Launcher.MIN_WINDOWS_RUNTIME)
        assertEquals(3, image.needs(bundle))
        assertEquals(2, windows.needs(bundle))
        assertEquals(Int.MAX_VALUE, windows.needs(bundle.copy(minWindowsRuntime = null)), "a list that doesn't say: a newer Setup")
    }

    @Test
    fun itsHealthCheckNamesItsOwnCode() = testApplication {
        val dir = Files.createTempDirectory("relayarr")
        application { connector(Connector(Pairings(StateStore(dir), { emptyList() }, emptyMap()), emptyList())) }
        val response = client.get("/health")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("{\"app\":\"relayarr\",\"versionCode\":${ReleaseCheck.thisCode ?: 0}}", response.bodyAsText())
    }

    /** Relayarr stops once the launcher that started it has ended, or asks (its input ends): on Windows, under a launcher only. */
    @Test
    fun relayarrStopsWithItsLauncher() {
        val javaExe = ProcessHandle.current().info().command().get()
        fun briefProcess() = ProcessBuilder(javaExe, "-version").redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        val env = mapOf("LAUNCHER_APP_DIR" to "C:\\ProgramData\\Relayarr\\launcher\\run\\1\\app")

        val stopped = CountDownLatch(1)
        assertTrue(stopWithLauncher(env, windows = true, parent = briefProcess().toHandle()) { stopped.countDown() })
        assertTrue(stopped.await(30, TimeUnit.SECONDS), "stopped once its launcher ended")

        // Asked by the launcher: its input ends. Once, though the launcher then ends too.
        val pipe = java.io.PipedOutputStream()
        val input = java.io.PipedInputStream(pipe)
        var stops = 0
        val asked = CountDownLatch(1)
        val launcher = briefProcess()
        assertTrue(stopWithLauncher(env + ("LAUNCHER_STOP" to "stdin"), windows = true, parent = launcher.toHandle(), input = input) { stops++; asked.countDown() })
        pipe.write("anything the launcher writes is no stop\n".toByteArray())
        pipe.close()
        assertTrue(asked.await(30, TimeUnit.SECONDS), "stopped once its input ended")
        launcher.toHandle().onExit().get(30, TimeUnit.SECONDS)
        assertEquals(1, stops, "stopped once")

        assertFalse(stopWithLauncher(env, windows = false, parent = ProcessHandle.current()) { error("not in the image") })
        assertFalse(stopWithLauncher(emptyMap(), windows = true, parent = ProcessHandle.current()) { error("not without a launcher") })
    }

    /** A real process: its input, a pipe from this one, closed as the launcher closes it; it stops through its shutdown. */
    @Test
    fun aRealRelayarrStopsWhenItsInputCloses() {
        val javaExe = ProcessHandle.current().info().command().get()
        val probe = ProcessBuilder(javaExe, "-cp", System.getProperty("java.class.path"), StdinStopProbe::class.java.name)
            .redirectErrorStream(true)
        probe.environment().putAll(mapOf("LAUNCHER_STOP" to "stdin", "LAUNCHER_APP_DIR" to "C:\\ProgramData\\Relayarr\\launcher\\run\\1\\app"))
        val process = probe.start()
        val output = process.inputStream.bufferedReader()
        assertEquals("watching", output.readLine())
        process.outputStream.write("anything the launcher writes is no stop\n".toByteArray())
        process.outputStream.flush()
        Thread.sleep(500)
        assertTrue(process.isAlive, "writing to it is no stop")
        process.outputStream.close()
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "stopped once its input closed")
        assertEquals(0, process.exitValue())
        val said = output.readText()
        assertTrue("so Relayarr stops" in said && "stopped cleanly" in said && "never asked" !in said, said)
    }

    /**
     * Windows' Start menu Reset password runs the Relayarr Setup installed, which the service may have updated itself
     * past: writing settings.json, it keeps what it doesn't know, at the top and inside what it knows.
     */
    @Test
    fun anOlderRelayarrWritingSettingsKeepsWhatANewerOneHas() {
        val dir = Files.createTempDirectory("relayarr")
        val store = relayarr.settings.SettingsStore(dir)
        store.update { it.copy(account = relayarr.settings.Account.of("admin", "old password")) }
        val file = dir.resolve("settings.json")
        val newer = Json.parseToJsonElement(Files.readString(file)).jsonObject.let { top ->
            JsonObject(top + ("comingLater" to JsonPrimitive("kept")) + ("account" to JsonObject(top.getValue("account").jsonObject + ("twoFactor" to JsonPrimitive(true)))))
        }
        Files.writeString(file, newer.toString())
        val reset = relayarr.settings.SettingsStore(dir)
        reset.update { it.copy(account = relayarr.settings.Account.of("admin", "new password")) }
        val written = Json.parseToJsonElement(Files.readString(file)).jsonObject
        assertEquals(JsonPrimitive("kept"), written["comingLater"])
        assertEquals(JsonPrimitive(true), written.getValue("account").jsonObject["twoFactor"])
        val account = reset.get().account!!
        assertEquals(relayarr.settings.Passwords.hash("new password", account.salt), account.hash, "and the password is the new one")
    }

    private companion object {
        const val COUCHDOG_COMMIT = "7c5eadc4f860e04e0d5a745ecc5d417b456054b7"
    }
}
