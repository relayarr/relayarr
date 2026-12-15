package relayarr

import relayarr.settings.Account
import relayarr.settings.Passwords
import relayarr.settings.SettingsStore
import java.io.Console
import java.io.PrintStream

/**
 * `relayarr reset-password` (`docker compose exec relayarr relayarr reset-password`): a new password for the page's
 * account, typed on the machine Relayarr runs on, which is what makes it safe without the old one. The username can be
 * changed too. Everyone signed in is signed out. The running Relayarr picks it up by itself.
 */
class ResetPassword(private val settings: SettingsStore) {
    /** Asks on [console] (or standard input, without one) and says on [out]; the exit code. */
    fun run(console: Console?, out: PrintStream): Int {
        val reader = System.`in`.bufferedReader()
        fun line(prompt: String): String? = console?.readLine(prompt) ?: run { out.print(prompt); out.flush(); reader.readLine() }
        fun secret(prompt: String): String? = console?.readPassword(prompt)?.let(::String) ?: line(prompt)
        val current = settings.get().account
        out.println("Set a new password for Relayarr's account. Everyone signed in is signed out.")
        val username = line("Username [${current?.username ?: "admin"}]: ")?.trim()?.ifEmpty { null } ?: current?.username ?: "admin"
        while (true) {
            val password = secret("New password: ") ?: return 1
            val again = secret("Confirm new password: ") ?: return 1
            val problem = Passwords.problem(password, again)
            if (problem != null) {
                out.println(problem)
                continue
            }
            return apply(username, password).let {
                out.println("Password changed. Sign in on Relayarr's page with it.")
                0
            }
        }
    }

    /** Sets [username] and [password], signing everyone out. */
    fun apply(username: String, password: String) {
        settings.update { it.copy(account = Account.of(username, password)) }
    }
}
