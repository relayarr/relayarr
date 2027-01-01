package relayarr

import org.slf4j.LoggerFactory
import relayarr.server.Ui
import java.nio.file.Files
import java.nio.file.Path

/**
 * How Setup installed Relayarr on a Windows PC: for a person, run as them from when they sign in (`windows/relayarr.xml`
 * says so), or as the Windows service it was before, which takes new versions too until Setup is run there again.
 */
internal class WindowsInstall(private val env: Map<String, String>, private val data: Path) {
    private val atSignIn = env["RELAYARR_AT_SIGN_IN"] == "true"

    /** The Windows service from before, updated since to a Relayarr that knows better: it can't move itself, as only an administrator may. */
    private val stillAService = !atSignIn && !env["LAUNCHER_RUNTIME_KEY"].isNullOrBlank() && env["LAUNCHER_RUNTIME_KEY"] == relayarr.update.Launcher.MIN_WINDOWS_RUNTIME

    /**
     * A move from the service leaves this in the data it copied (`starter\Mover.cs`), and keeps the old install until it's
     * gone: that Relayarr started, and on that data. Before anything else, so nothing that waits for it waits longer.
     */
    fun arrived() {
        if (!atSignIn || !Files.deleteIfExists(data.resolve(MARKER))) return
        log.info("Relayarr runs as the person who signs in to this PC from now on, not as a Windows service. The old copy of its data is in {}", movedFrom())
    }

    /** What its sources' health says while it's still a service: words alone, so the address is among them. */
    fun said(): String? = if (stillAService) byHand("download the newest Setup (${ReleaseCheck.WINDOWS_SETUP})") else null

    /** What its page says of how it's installed, as HTML: the same, with a link, or where the old copy of its data is. */
    fun onPage(): String? =
        if (stillAService) byHand("""<a href="${ReleaseCheck.WINDOWS_SETUP}">download the newest Setup</a>""") else oldCopy()?.let(Ui::esc)

    private fun byHand(download: String) =
        "Relayarr needs one update by hand. On its PC, $download, then open it. Your settings, apps and history are kept."

    /**
     * What its page says of the service's data, while that's still there: it's never deleted for them. Only of the folder the
     * move says it copied this data from: any other there may be all there is of someone's Relayarr.
     */
    fun oldCopy(): String? = movedFrom()?.takeIf { atSignIn && Files.isDirectory(it) }?.let {
        "An old copy of Relayarr's data is in $it. When everything looks right, you can delete that folder."
    }

    private fun movedFrom(): Path? = runCatching { Path.of(Files.readString(data.resolve(MOVED_FROM)).trim()) }.getOrNull()

    companion object {
        const val MARKER = "moved-to-sign-in"

        /** Left in the data for good by a move: where it was copied from. */
        const val MOVED_FROM = "moved-from"
        private val log = LoggerFactory.getLogger(WindowsInstall::class.java)
    }
}
