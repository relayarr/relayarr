package relayarr.update

import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/** What installs Relayarr on a Mac, pasted into Terminal: the latest release's own script (`mac/install-mac.sh`). */
const val MAC_INSTALL = "curl -fsSL https://github.com/relayarr/relayarr/releases/latest/download/install-mac.sh | sh"

/** The same script, asked for something else ("reset-password", "uninstall"). */
fun macCommand(what: String): String = "$MAC_INSTALL -s -- $what"

/**
 * Keeps an installed Mac from going to sleep while Relayarr runs and it's plugged in, as nothing would download then (a
 * Mac sleeps after a while by default). macOS's own `caffeinate`, which ends with this process; the screen still sleeps,
 * and a Mac on its battery does too.
 */
internal fun keepMacAwake(start: (List<String>) -> Unit = ::startQuietly) {
    try {
        start(listOf("/usr/bin/caffeinate", "-s", "-w", "${ProcessHandle.current().pid()}"))
    } catch (e: IOException) {
        LoggerFactory.getLogger("relayarr.update.Mac").warn("Couldn't keep this Mac awake: {}", e.message)
    }
}

private fun startQuietly(command: List<String>) {
    ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
}

/** An installed Mac's log, which launchd only ever adds to: once it's big, kept as `service.log.1` and started afresh. */
internal fun startMacLogAfresh(data: Path, most: Long = MOST_LOG) {
    val log = data.resolve("logs/service.log")
    try {
        if (!Files.isRegularFile(log) || Files.size(log) < most) return
        Files.copy(log, log.resolveSibling("service.log.1"), StandardCopyOption.REPLACE_EXISTING)
        // Emptied, never replaced: launchd keeps it open, and writes at its end wherever that is.
        FileChannel.open(log, StandardOpenOption.WRITE).use { it.truncate(0) }
    } catch (e: IOException) {
        LoggerFactory.getLogger("relayarr.update.Mac").warn("Couldn't start the log afresh: {}", e.message)
    }
}

private const val MOST_LOG = 10L * 1024 * 1024
