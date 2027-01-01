package relayarr.update

import kotlinx.coroutines.delay
import org.slf4j.LoggerFactory
import java.io.IOException
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * What the launcher Relayarr runs under says, in its environment (relaunch, https://github.com/couchdog-tv/relaunch:
 * `launcher/relaunch.sh` in the image, `relaunch.jar` under Windows' service and a Mac's launch agent; how they work is in relaunch's README): the
 * folder bundles are staged in ([home]), its runtime's number and which kind it is ([runtimeKey]), the key bundles are
 * checked with, and the version it runs ([appCode], [onTrial] while that version hasn't been healthy here yet). Null
 * where there's no launcher (`LAUNCHER_HOME` unset): the jar run by hand. Relayarr can't update itself there.
 */
data class Launcher(
    val home: Path,
    val runtime: Int,
    val publicKey: Path,
    val appCode: Int?,
    val onTrial: Boolean,
    /**
     * The `bundle.info` key, and the list's, naming the runtime a bundle needs under this launcher
     * (`LAUNCHER_RUNTIME_KEY`): `minRuntime`, the image's, `minWindowsRuntime`, what Windows' Setup installs, or
     * `minMacRuntime`, what a Mac's installer does.
     */
    val runtimeKey: String = MIN_RUNTIME,
) {
    /** Under Windows' service, whose runtime is what Setup installed. */
    val windows: Boolean get() = runtimeKey == MIN_WINDOWS_RUNTIME

    /** Under a Mac's launch agent, whose runtime is what the installer put there. */
    val mac: Boolean get() = runtimeKey == MIN_MAC_RUNTIME

    /** What a newer runtime is, in words: Windows' Setup, a Mac's installer, or the image. */
    val runtimeName: String get() = if (windows) "Relayarr Setup" else if (mac) "install" else "image"

    /** The runtime [bundle] needs here; a list that doesn't say Windows' or a Mac's is taken as needing a newer install. */
    fun needs(bundle: UpdateList.Bundle): Int = when {
        windows -> bundle.minWindowsRuntime ?: Int.MAX_VALUE
        mac -> bundle.minMacRuntime ?: Int.MAX_VALUE
        else -> bundle.minRuntime
    }

    /**
     * Whether this version has proved itself here: it wasn't on trial as it started, or the launcher has since marked it
     * good (`versions/<code>/.good`, written once its health check passed). On a Mac, one just installed over another isn't
     * on trial, but its installer may go back from it too, and keeps the one before as `program.old` until this one answers
     * (`mac/install.sh`). It does that within 5 minutes or never: [INSTALL_OVER] after this started ([upFor]), what's there was
     * left by an install cut short, and holds nothing up.
     */
    fun trusted(upFor: Duration = ManagementFactory.getRuntimeMXBean().uptime.milliseconds): Boolean =
        !(mac && upFor < INSTALL_OVER && Files.exists(home.resolveSibling("program.old"))) && provedToLauncher()

    private fun provedToLauncher(): Boolean = !onTrial || appCode == null || Files.exists(home.resolve("versions").resolve(appCode.toString()).resolve(".good"))

    /**
     * Waits until [trusted]: before a change an older Relayarr couldn't live with (an app's data moved to a newer
     * version), so a version the launcher goes back from leaves nothing behind it.
     */
    suspend fun awaitTrusted(what: String) {
        if (trusted()) return
        log.info("{} waits until this Relayarr has started well (the launcher, or a Mac's installer, may still go back from it)", what)
        while (!trusted()) delay(TRUST_LOOK)
    }

    /** What the launcher wrote of the last bundle it was given, or null. */
    fun outcome(): Outcome? = Outcome.read(home.resolve(OUTCOME))

    /** What the launcher wrote of a bundle (`outcome` in its folder): installed, rolled-back or refused, and why. */
    data class Outcome(val result: String, val version: String, val from: String, val reason: String, val at: Instant) {
        companion object {
            fun read(file: Path): Outcome? = try {
                val lines = Files.readAllLines(file).associate { it.substringBefore('=') to it.substringAfter('=', "") }
                lines["at"]?.toLongOrNull()?.let { at ->
                    Outcome(lines["result"].orEmpty(), lines["version"].orEmpty(), lines["from"].orEmpty(), lines["reason"].orEmpty(), Instant.ofEpochSecond(at))
                }
            } catch (e: IOException) {
                null
            }
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(Launcher::class.java)
        private val TRUST_LOOK = 2.seconds
        private val INSTALL_OVER = 10.minutes

        /** This app's name in its bundles' `bundle.info`, and the launcher's `LAUNCHER_APP`. */
        const val APP = "relayarr"

        /** Where the app stages a bundle, and where the launcher says what came of one. */
        const val STAGED = "staged"
        const val OUTCOME = "outcome"
        const val MIN_RUNTIME = "minRuntime"
        const val MIN_WINDOWS_RUNTIME = "minWindowsRuntime"
        const val MIN_MAC_RUNTIME = "minMacRuntime"

        fun fromEnv(env: Map<String, String>): Launcher? {
            val home = env["LAUNCHER_HOME"]?.takeIf { it.isNotBlank() } ?: return null
            if (env["LAUNCHER_APP"]?.let { it != APP } == true) return null
            return Launcher(
                home = Path.of(home),
                runtime = env["LAUNCHER_RUNTIME"]?.trim()?.toIntOrNull() ?: 0,
                publicKey = Path.of(env["LAUNCHER_PUBLIC_KEY"]?.takeIf { it.isNotBlank() } ?: return null),
                appCode = env["LAUNCHER_APP_CODE"]?.trim()?.toIntOrNull(),
                onTrial = env["LAUNCHER_ON_TRIAL"]?.trim() == "true",
                runtimeKey = env["LAUNCHER_RUNTIME_KEY"]?.trim()?.takeIf { it.isNotEmpty() } ?: MIN_RUNTIME,
            )
        }
    }
}
