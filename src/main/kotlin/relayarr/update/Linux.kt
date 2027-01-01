package relayarr.update

/** What installs Relayarr on Linux, pasted into a terminal: the latest release's own script (`linux/install-linux.sh`). */
const val LINUX_INSTALL = "curl -fsSL https://github.com/relayarr/relayarr/releases/latest/download/install-linux.sh | sh"

/** The same script, asked for something else ("link", "reset-password", "uninstall"). */
fun linuxCommand(what: String): String = "$LINUX_INSTALL -s -- $what"

/** Whether this container is one that script installed, whose image says so (`linux/build-package.sh`), and not a copy of the repository's. */
fun installedByCommand(env: Map<String, String> = System.getenv()): Boolean = env["RELAYARR_INSTALLED_BY"] == "install-linux"
