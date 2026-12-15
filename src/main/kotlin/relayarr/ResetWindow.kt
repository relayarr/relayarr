package relayarr

import com.formdev.flatlaf.FlatDarkLaf
import com.formdev.flatlaf.FlatLightLaf
import relayarr.settings.Passwords
import relayarr.settings.SettingsStore
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Desktop
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.net.URI
import javax.imageio.ImageIO
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JTextField
import javax.swing.SwingUtilities
import javax.swing.UIManager
import javax.swing.WindowConstants

/**
 * Windows' Relayarr › Reset password (the Start menu runs it elevated, so it may write Relayarr's settings): a small
 * window of its own, never a console. "Set a new password for Relayarr's admin account. Everyone signed in is signed
 * out.", the username (as it is, editable), the new password twice (any that isn't empty, as on the page); then
 * "Password changed", with Relayarr's address, Open Relayarr and Close. The running service reads the change by itself.
 * Light or dark as Windows is set.
 */
class ResetWindow(private val settings: SettingsStore, private val address: String) {
    fun show() {
        lookOf(dark())
        SwingUtilities.invokeLater { build().isVisible = true }
    }

    /** The window, built but not shown: [finished] at its second step, for its pictures. */
    internal fun build(finished: Boolean = false): JFrame {
        val frame = JFrame("Relayarr: reset password")
        frame.defaultCloseOperation = WindowConstants.DISPOSE_ON_CLOSE
        javaClass.getResourceAsStream("/web/favicon.png")?.use { frame.iconImage = ImageIO.read(it) }
        val open = JButton("Open Relayarr")
        val done = JPanel()
        // One step at a time, the window sized to it.
        fun showDone() {
            frame.contentPane.removeAll()
            frame.contentPane.add(done, BorderLayout.CENTER)
            frame.rootPane.defaultButton = open
            frame.pack()
        }

        val form = column()
        form.add(text("Set a new password for Relayarr's admin account. Everyone signed in is signed out."))
        val username = JTextField(settings.get().account?.username ?: "admin")
        val password = JPasswordField()
        val confirm = JPasswordField()
        form.add(field("Username", username))
        form.add(field("New password", password))
        form.add(field("Confirm new password", confirm))
        // Where a problem is said (an empty or mismatched password, or no administrator's say); empty until then.
        val rule = JLabel(" ").apply { font = font.deriveFont(font.size2D - 1); foreground = UIManager.getColor("Label.disabledForeground") }
        form.add(left(rule))
        val reset = JButton("Reset password")
        val cancel = JButton("Cancel").apply { addActionListener { frame.dispose() } }
        form.add(buttons(reset, cancel))
        frame.rootPane.defaultButton = reset
        reset.addActionListener {
            val problem = when {
                username.text.isBlank() -> "Give a username."
                else -> Passwords.problem(String(password.password), String(confirm.password))
            }
            if (problem != null) {
                rule.text = problem
                rule.foreground = UIManager.getColor("Component.error.focusedBorderColor") ?: Color(0xC42B1C)
                return@addActionListener
            }
            val failed = runCatching { ResetPassword(settings).apply(username.text.trim(), String(password.password)) }.exceptionOrNull()
            if (failed != null) {
                rule.text = "<html><div style='width:${WIDTH - 2 * PAD - 20}px'>${failureWords(failed)}</div></html>"
                rule.foreground = UIManager.getColor("Component.error.focusedBorderColor") ?: Color(0xC42B1C)
                frame.pack()
                return@addActionListener
            }
            showDone()
        }

        done.layout = BoxLayout(done, BoxLayout.Y_AXIS)
        done.border = BorderFactory.createEmptyBorder(PAD, PAD, PAD, PAD)
        done.add(left(JLabel("Password changed").apply { font = font.deriveFont(Font.BOLD, font.size2D + 5) }))
        done.add(Box.createVerticalStrut(GAP))
        done.add(text("Everyone who was signed in has been signed out. Sign in with your new password at:"))
        done.add(Box.createVerticalStrut(GAP))
        done.add(left(JTextField(address).apply {
            isEditable = false
            font = Font(Font.MONOSPACED, Font.PLAIN, font.size)
            maximumSize = Dimension(Int.MAX_VALUE, FIELD)
            preferredSize = Dimension(WIDTH - 2 * PAD, FIELD)
        }))
        open.apply { addActionListener { runCatching { Desktop.getDesktop().browse(URI(address)) }; frame.dispose() } }
        val close = JButton("Close").apply { addActionListener { frame.dispose() } }
        done.add(Box.createVerticalStrut(GAP))
        done.add(buttons(open, close))

        frame.contentPane.add(form, BorderLayout.CENTER)
        frame.minimumSize = Dimension(WIDTH, 0)
        frame.isResizable = false
        frame.pack()
        if (finished) showDone()
        frame.setLocationRelativeTo(null)
        return frame
    }

    private fun column() = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        border = BorderFactory.createEmptyBorder(PAD, PAD, PAD, PAD)
    }

    private fun text(words: String) = left(JLabel("<html><div style='width:${WIDTH - 2 * PAD - 20}px'>$words</div></html>"))

    private fun field(label: String, input: JComponent): JComponent = JPanel(BorderLayout(0, 4)).apply {
        isOpaque = false
        border = BorderFactory.createEmptyBorder(GAP, 0, 0, 0)
        add(JLabel(label).also { it.labelFor = input }, BorderLayout.NORTH)
        add(input.apply { preferredSize = Dimension(WIDTH - 2 * PAD, FIELD) }, BorderLayout.CENTER)
        alignmentX = 0f
        maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height)
    }

    private fun left(component: JComponent): JComponent = component.apply { alignmentX = 0f }

    private fun buttons(primary: JButton, secondary: JButton): JComponent = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 0)).apply {
        isOpaque = false
        border = BorderFactory.createEmptyBorder(GAP + 6, 0, 0, 0)
        primary.putClientProperty("JButton.buttonType", "default")
        add(primary)
        add(secondary)
        alignmentX = 0f
        maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height)
    }

    companion object {
        private const val WIDTH = 480
        private const val PAD = 28
        private const val GAP = 12
        private const val FIELD = 34
        private const val ARC = 8
        private val ACCENT = Color(0x0067C0)
        private val ACCENT_HOVER = Color(0x1975C5)

        /** FlatLaf's light or dark look, with rounder corners as Windows 11 draws them. */
        internal fun lookOf(dark: Boolean) {
            if (dark) FlatDarkLaf.setup() else FlatLightLaf.setup()
            UIManager.put("Component.arc", ARC)
            UIManager.put("Button.arc", ARC)
            UIManager.put("TextComponent.arc", ARC)
            // Windows' own accent for the button that does it.
            UIManager.put("Button.default.background", ACCENT)
            UIManager.put("Button.default.foreground", Color.WHITE)
            UIManager.put("Button.default.focusedBackground", ACCENT)
            UIManager.put("Button.default.hoverBackground", ACCENT_HOVER)
            UIManager.put("Button.default.borderColor", ACCENT)
            UIManager.put("Button.default.focusedBorderColor", ACCENT)
        }

        /** Windows set to dark for apps (`AppsUseLightTheme` 0), or `RELAYARR_THEME=dark`. */
        fun dark(): Boolean {
            System.getenv("RELAYARR_THEME")?.let { return it.equals("dark", ignoreCase = true) }
            return runCatching {
                val out = ProcessBuilder("reg", "query", "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize", "/v", "AppsUseLightTheme")
                    .redirectErrorStream(true).start().inputStream.bufferedReader().readText()
                Regex("AppsUseLightTheme\\s+REG_DWORD\\s+0x0").containsMatchIn(out)
            }.getOrDefault(false)
        }

        /**
         * Why the password wasn't changed, said plainly: most often, the window was opened without an administrator's
         * say (Relayarr's settings are the service's and Administrators' alone), so nothing could be written.
         */
        fun failureWords(failed: Throwable): String {
            val denied = generateSequence(failed) { it.cause }.any {
                it is java.nio.file.AccessDeniedException || it is SecurityException || it.message.orEmpty().contains("denied", ignoreCase = true)
            }
            return if (denied) {
                "The password wasn't changed: this window can't change Relayarr's settings without an administrator's say. " +
                    "Open the Start menu, choose Relayarr › Reset password, and choose Yes when Windows asks."
            } else {
                "The password wasn't changed: ${failed.message ?: failed.javaClass.simpleName}"
            }
        }

        /** Relayarr's page on this PC, to sign in at: its plain port. */
        fun pageAddress(config: Config): String = "http://localhost:${config.port}"
    }
}
