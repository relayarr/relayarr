package relayarr

import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path

/**
 * How Setup installed Relayarr on a Windows PC: for a person, run as them from when they sign in (`windows/relayarr.xml`
 * says so), or as the Windows service it was before, which takes new versions too until Setup is run there again.
 */
internal class WindowsInstall(private val env: Map<String, String>) {
    private val atSignIn = env["RELAYARR_AT_SIGN_IN"] == "true"

    /** The Windows service from before, updated since to a Relayarr that knows better: it can't move itself, as only an administrator may. */
    private val stillAService = !atSignIn && !env["LAUNCHER_RUNTIME_KEY"].isNullOrBlank() && env["LAUNCHER_RUNTIME_KEY"] == relayarr.update.Launcher.MIN_WINDOWS_RUNTIME

    /**
     * A move from the service leaves this in the data it copied (`starter\Mover.cs`), and keeps the old install until it's
     * gone: that Relayarr started, and on that data. Before anything else, so nothing that waits for it waits longer.
     */
    fun arrived(data: Path) {
        if (!atSignIn || !Files.deleteIfExists(data.resolve(MARKER))) return
        log.info("Relayarr runs as the person who signs in to this PC from now on, not as a Windows service. The old copy of its data is in {}", oldData)
    }

    /** What its sources' health and its page say while it's still a service. */
    fun said(): String? = if (!stillAService) null else
        "Relayarr is still a Windows service on its PC. Download the newest Relayarr Setup from ${ReleaseCheck.DOWNLOAD} and run it there: " +
            "Relayarr then runs as you, and keeps its settings, apps and history."

    /** What its page says of the service's data, while that's still there: it's never deleted for them. */
    fun oldCopy(): String? = oldData.takeIf { atSignIn && Files.isDirectory(it) }?.let {
        "An old copy of Relayarr's data is in $it. When everything looks right, you can delete that folder."
    }

    private val oldData: Path get() = Path.of(env["ProgramData"] ?: "C:\\ProgramData", "Relayarr")

    companion object {
        const val MARKER = "moved-to-sign-in"
        private val log = LoggerFactory.getLogger(WindowsInstall::class.java)
    }
}
