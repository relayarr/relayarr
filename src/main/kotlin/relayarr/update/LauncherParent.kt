package relayarr.update

import org.slf4j.LoggerFactory
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Under the launcher on Windows and on a Mac, relaunch.jar (the same rules as Couchdog's own): Relayarr stops, cleanly, when the
 * launcher asks or is gone.
 * - **Asks**: the launcher runs it with its standard input a pipe (`LAUNCHER_STOP=stdin`) and closes it to ask it to
 *   stop, then waits for it. That pipe also closes when the launcher ends any other way (killed, crashed).
 * - **Gone**: a backstop, the launcher's process itself, should the input not be the launcher's. The input is what's
 *   relied on: it's what makes the launcher wait for Relayarr's shutdown before it ends, and so the service's stop.
 * So stopping never depends on a Ctrl+C reaching Relayarr, and no Relayarr outlives its launcher holding the port, its
 * run folder, the runtime's java.exe and the apps for the next start or Setup.
 *
 * [stop] runs the JVM's shutdown (the hook that asks each app to stop, and Ktor's), once. True when it's watching.
 */
internal fun stopWithLauncher(
    env: Map<String, String>,
    /** Whether the launcher is relaunch.jar (Windows, a Mac), not the image's relaunch.sh, which only sends signals. */
    jar: Boolean,
    parent: ProcessHandle? = ProcessHandle.current().parent().orElse(null),
    input: InputStream = System.`in`,
    stop: () -> Unit = { Thread({ Runtime.getRuntime().exit(0) }, "launcher-gone").start() },
): Boolean {
    if (!jar || env["LAUNCHER_APP_DIR"].isNullOrBlank()) return false
    val stopped = AtomicBoolean(false)
    fun stopOnce(why: String) {
        if (stopped.compareAndSet(false, true)) {
            log.info("{}, so Relayarr stops", why)
            stop()
        }
    }
    if (env["LAUNCHER_STOP"] == "stdin") {
        Thread({
            try {
                val buffer = ByteArray(256)
                while (input.read(buffer) != -1) Unit
            } catch (e: java.io.IOException) {
                // Closed: the same as its end.
            }
            stopOnce("The launcher asked Relayarr to stop (its input ended)")
        }, "launcher-stop").apply { isDaemon = true }.start()
    }
    parent?.onExit()?.thenRun { stopOnce("The launcher (process ${parent.pid()}) has ended") }
    return true
}

private val log = LoggerFactory.getLogger("relayarr.update.LauncherParent")
