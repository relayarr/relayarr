package relayarr.server

import java.time.Duration
import relayarr.pairing.PairingCode

/**
 * The connector's own small page (spec §5): the code to pair with, and over https its certificate's check, which the
 * person compares with what Couchdog shows; and how many Couchdogs it's paired with (never which). It says nothing
 * secret beyond the code, which is what it's for: anyone who can reach it on the household's network can read it.
 */
internal suspend fun page(connector: Connector): String {
    val (code, until) = connector.pairings.currentCode()
    val minutes = Duration.between(connector.clock.instant(), until).toMinutes().coerceAtLeast(0) + 1
    val sources = connector.sources.joinToString("") { "<li>${esc(it.name)}</li>" }.ifEmpty { "<li>None set up</li>" }
    // How many, never who or where: the page has no sign-in.
    val paired = when (val count = connector.pairings.pairings.size) {
        0 -> "Not paired with a Couchdog yet."
        1 -> "Paired with one Couchdog."
        else -> "Paired with $count Couchdogs."
    }
    val check = connector.certificateCheck?.let {
        "<p>Certificate check <b class=code>${esc(it)}</b><br><span class=quiet>Couchdog shows this too when you pair over https: it must match.</span></p>"
    } ?: ""
    return """<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<meta http-equiv="refresh" content="30"><title>Relayarr</title>
<style>
:root { color-scheme: light dark; --bg: #fafafa; --fg: #1d1d1f; --quiet: #6b6b70; }
@media (prefers-color-scheme: dark) { :root { --bg: #161618; --fg: #ececf0; --quiet: #9a9aa2; } }
body { background: var(--bg); color: var(--fg); font: 16px/1.5 system-ui, sans-serif; margin: 0 auto; max-width: 36rem; padding: 2rem 1rem; }
.code { font: 600 2.5rem/1.2 ui-monospace, monospace; letter-spacing: .1em; }
.code-dash::before { content: "\2013"; }
.quiet { color: var(--quiet); font-size: .9rem; }
ul { padding-left: 1.2rem; }
</style></head><body>
<h1>Relayarr</h1>
<p>To add it to Couchdog, enter this code there with this connector's address.</p>
<p><span class=code>${PairingCode.markup(code)}</span><br><span class=quiet>It changes every 10 minutes: this one's good for about $minutes more.</span></p>
$check
<h2>Sources</h2><ul>$sources</ul>
<p class=quiet>$paired</p>
</body></html>
"""
}

private fun esc(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

