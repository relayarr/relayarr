package relayarr

import relayarr.settings.SettingsStore
import java.nio.file.Files
import javax.swing.SwingUtilities

/**
 * Windows' reset-password window shown as it is for pictures of it, light or dark, at its form or done: run with the
 * jar and the test classes on the class path (`relayarr.ResetWindowPictures done dark`), and take the window by its
 * title, "Relayarr: reset password". It stays up until closed. For the pull request's pictures, taken on a desktop of
 * their own so nobody's screen shows it.
 */
object ResetWindowPictures {
    @JvmStatic
    fun main(args: Array<String>) {
        val finished = args.getOrNull(0) == "done"
        val dark = args.getOrNull(1) == "dark"
        val data = Files.createTempDirectory("relayarr-reset")
        ResetPassword(SettingsStore(data)).apply("admin", "a password")
        ResetWindow.lookOf(dark)
        SwingUtilities.invokeLater { ResetWindow(SettingsStore(data), "http://localhost:8789").build(finished).isVisible = true }
    }
}
