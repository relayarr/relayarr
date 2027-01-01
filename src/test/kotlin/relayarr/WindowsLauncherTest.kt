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
import java.net.URLClassLoader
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
 * Relayarr under its launchers: relaunch's release unchanged, what Setup's runtime is, the service's settings,
 * and Relayarr's own side (its settings from the launcher, stopping with it, its health check).
 */
class WindowsLauncherTest {
    /**
     * relaunch's release (https://github.com/couchdog-tv/relaunch) [RELAUNCH]: its SHA256SUMS, committed as
     * launcher/relaunch.SHA256SUMS, whose own sha256 is the release asset's; relaunch.sh, the image's launcher, committed
     * unchanged as launcher/relaunch.sh; and relaunch.jar, which the build downloads and checks against the same sums
     * (build.gradle.kts, relaunchJar). Never changed here: a newer relaunch is taken whole, with its release and this sum.
     */
    @Test
    fun theLaunchersAreRelaunchsReleaseUnchanged() {
        fun sha256(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
        val sums = File("launcher/relaunch.SHA256SUMS")
        assertEquals(RELAUNCH_SUMS, sha256(sums), "launcher/relaunch.SHA256SUMS isn't relaunch $RELAUNCH's: take it again from its release")
        val listed = sums.readLines().filter { it.isNotBlank() }.associate { it.substringAfter("  ") to it.substringBefore("  ") }
        assertEquals(setOf("relaunch.sh", "relaunch.jar"), listed.keys)
        val script = File("launcher/relaunch.sh")
        assertEquals(listed["relaunch.sh"], sha256(script), "launcher/relaunch.sh isn't relaunch $RELAUNCH's: take it again from its release, never edit it here")
        assertTrue(script.readLines()[1].startsWith("# relaunch $RELAUNCH "), "launcher/relaunch.sh says it's relaunch $RELAUNCH")
    }

    private fun runtimeFile(): Map<String, String> = File("windows/runtime.txt").readLines()
        .filter { '=' in it && !it.startsWith("#") }
        .associate { it.substringBefore('=') to it.substringAfter('=').trim() }

    private val starter = File("windows/relayarr.xml").readText()

    private fun starterEnv(): Map<String, String> = Regex("<env name=\"([A-Z_]+)\" value=\"([^\"]*)\"/>").findAll(starter)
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
        assertEquals(starterEnv()["LAUNCHER_RUNTIME"], runtime, "runtime.txt and relayarr.xml name the same runtime")
        val (java, modules) = runtimes[runtime] ?: error("runtime $runtime has no line in WindowsLauncherTest.runtimes: add it")
        assertEquals(java, settings["java"], "runtime $runtime's Java")
        assertEquals(modules.split(',').toSet(), settings.getValue("modules").split(',').toSet(), "runtime $runtime's modules")
        val previous = runtimes[(runtime.toInt() - 1).toString()]
        if (previous != null) assertTrue(modules.split(',').containsAll(previous.second.split(',')), "a runtime only adds")
    }

    @Test
    fun theStarterRunsTheLauncherWithRelayarrsSettings() {
        val env = starterEnv()
        assertEquals(Launcher.APP, env["LAUNCHER_APP"])
        assertEquals(Launcher.MIN_WINDOWS_RUNTIME, env["LAUNCHER_RUNTIME_KEY"])
        assertEquals("versionCode", env["LAUNCHER_HEALTH_CODE_FIELD"])
        assertTrue(Regex("""-jar "%BASE%\\relaunch\.jar" "%BASE%\\runtime\\bin\\java\.exe" .*-jar relayarr\.jar</arguments>""").containsMatchIn(starter))
        // Relayarr reads them as the launcher passes them on, with the launcher's own.
        val launcher = assertNotNull(Launcher.fromEnv(env + mapOf("LAUNCHER_APP_CODE" to "41", "LAUNCHER_ON_TRIAL" to "true")))
        assertTrue(launcher.windows)
        assertEquals("Relayarr Setup", launcher.runtimeName)
        assertEquals(41, launcher.appCode)
        assertTrue(launcher.onTrial)
        assertEquals(1, launcher.runtime)
        assertFalse(assertNotNull(Launcher.fromEnv(env - "LAUNCHER_RUNTIME_KEY")).windows, "the image's launcher says no key")

        // Its health check asks Relayarr's own port, as relayarr.env says it (a byte order mark and all), on this PC:
        // expanded by relaunch.jar's own expand and readEnvFile. Relayarr reads the same file the same way.
        assertEquals("%LOCALAPPDATA%\\Relayarr\\relayarr.env", env["LAUNCHER_ENV_FILE"])
        val envFile = Files.createTempFile("relayarr", ".env")
        Files.write(envFile, byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "RELAYARR_PORT=18789\n".toByteArray())
        val url = env.getValue("LAUNCHER_HEALTH_URL")
        assertEquals("http://127.0.0.1:18789/health", relaunchExpand(url, relaunchReadEnvFile(envFile)))
        assertEquals("http://127.0.0.1:8789/health", relaunchExpand(url, emptyMap()))
        assertEquals("18789", EnvFile.read(envFile)["RELAYARR_PORT"])
        assertEquals("http://192.0.2.7:8789/health", relaunchExpand(url, mapOf("RELAYARR_HOST" to "192.0.2.7")))
        // The starter's own look at it, by the same settings.
        assertTrue("<port name=\"RELAYARR_PORT\">8789</port>" in starter && "<host name=\"RELAYARR_HOST\"/>" in starter)
    }

    /** What a cut-off Setup is put right from is checked against the key every release is signed with. */
    @Test
    fun theUpdaterTrustsTheUpdateKey() {
        val pem = File("launcher/update-key.pem").readLines().filterNot { it.startsWith("-----") }.joinToString("")
        val key = java.security.KeyFactory.getInstance("RSA")
            .generatePublic(java.security.spec.X509EncodedKeySpec(java.util.Base64.getDecoder().decode(pem))) as java.security.interfaces.RSAPublicKey
        val script = File("windows/update.ps1").readText()
        fun pinned(name: String) = java.math.BigInteger(1, java.util.Base64.getDecoder().decode(assertNotNull(Regex("\\\$Signing$name = '([^']+)'").find(script)).groupValues[1]))
        assertEquals(key.modulus, pinned("Modulus"))
        assertEquals(key.publicExponent, pinned("Exponent"))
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
        assertTrue(stopWithLauncher(env, jar = true, parent = briefProcess().toHandle()) { stopped.countDown() })
        assertTrue(stopped.await(30, TimeUnit.SECONDS), "stopped once its launcher ended")

        // Asked by the launcher: its input ends. Once, though the launcher then ends too.
        val pipe = java.io.PipedOutputStream()
        val input = java.io.PipedInputStream(pipe)
        var stops = 0
        val asked = CountDownLatch(1)
        val launcher = briefProcess()
        assertTrue(stopWithLauncher(env + ("LAUNCHER_STOP" to "stdin"), jar = true, parent = launcher.toHandle(), input = input) { stops++; asked.countDown() })
        pipe.write("anything the launcher writes is no stop\n".toByteArray())
        pipe.close()
        assertTrue(asked.await(30, TimeUnit.SECONDS), "stopped once its input ended")
        launcher.toHandle().onExit().get(30, TimeUnit.SECONDS)
        assertEquals(1, stops, "stopped once")

        assertFalse(stopWithLauncher(env, jar = false, parent = ProcessHandle.current()) { error("not in the image") })
        assertFalse(stopWithLauncher(emptyMap(), jar = true, parent = ProcessHandle.current()) { error("not without a launcher") })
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

    /**
     * relaunch.jar, as the build downloaded and checked it (build.gradle.kts, relaunchJar), on a class loader of its own
     * over the platform's: its own Kotlin standard library, never mixed with the tests'.
     */
    private val relaunch: Class<*> by lazy {
        val jar = File(System.getProperty("relaunch.jar") ?: error("no relaunch.jar: run the tests through Gradle, which downloads it"))
        URLClassLoader(arrayOf(jar.toURI().toURL()), ClassLoader.getPlatformClassLoader()).loadClass("tv.couchdog.relaunch.MainKt")
    }

    private fun relaunchExpand(text: String, file: Map<String, String>): String =
        relaunch.getMethod("expand", String::class.java, Map::class.java, Map::class.java).invoke(null, text, emptyMap<String, String>(), file) as String

    @Suppress("UNCHECKED_CAST")
    private fun relaunchReadEnvFile(file: Path): Map<String, String> =
        relaunch.getMethod("readEnvFile", Path::class.java).invoke(null, file) as Map<String, String>

    private companion object {
        const val RELAUNCH = "1.0.0"

        /** The sha256 of relaunch [RELAUNCH]'s SHA256SUMS, as its release says it. */
        const val RELAUNCH_SUMS = "fb6450548f3633f4c1e9e27699b07e95652dcb594c54bdba52d7bf3c34cbcf22"
    }
}
