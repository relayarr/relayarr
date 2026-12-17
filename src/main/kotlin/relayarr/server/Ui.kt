package relayarr.server

/**
 * Relayarr's own page, as HTML: one layout ([layout]) around each screen, in the household's light or dark theme, teal
 * as its accent, Relayarr's mark beside its name. No scripts but the small ones each screen needs (a Test button, a
 * Copy button, a download's progress), all inline.
 */
internal object Ui {
    fun esc(text: String?): String = text.orEmpty().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")

    /** The navigation: shown once signed in. */
    enum class Tab(val path: String, val label: String) { APPS("/apps", "Your apps"), SETUP("/setup", "Setup"), CONNECT("/connect", "Connect"), SETTINGS("/settings", "Settings") }

    fun layout(title: String, body: String, tab: Tab? = null, signedIn: Boolean = false, script: String = ""): String = """<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>${esc(title)} · Relayarr</title><link rel="icon" type="image/png" href="/web/favicon.png">
<style>$CSS</style></head><body>
<header class="top"><a class="brand" href="/"><img src="/web/mark.png" alt="" width="32" height="32"><span>Relayarr</span></a>
${if (signedIn) """<nav>${Tab.entries.joinToString("") { """<a href="${it.path}"${if (it == tab) " aria-current=\"page\"" else ""}>${it.label}</a>""" }}</nav>
<form method="post" action="/sign-out" class="signout"><button class="link">Sign out</button></form>""" else ""}
</header>
<main>$body</main>
${if (script.isNotEmpty()) "<script>$script</script>" else ""}
</body></html>
"""

    /** A status as a pill: [kind] is `ok`, `busy`, `error` or `quiet`. */
    fun pill(kind: String, text: String) = """<span class="pill $kind">${esc(text)}</span>"""

    /** A labelled input, its [hint] under it, and what's wrong with what was given ([error]) under that, in the page's words. */
    fun field(label: String, name: String, value: String? = null, type: String = "text", hint: String? = null, attrs: String = "", error: String? = null) = """
<label class="field"><span>${esc(label)}</span><input type="$type" name="$name" value="${esc(value)}" $attrs${if (error != null) " aria-invalid=\"true\"" else ""}>${hint?.let { """<small>${esc(it)}</small>""" } ?: ""}${error?.let { """<small class="error">${esc(it)}</small>""" } ?: ""}</label>"""

    /** A labelled dropdown of [options] (value to its words), [selected] chosen, its [hint] under it. */
    fun select(label: String, name: String, options: List<Pair<String, String>>, selected: String?, hint: String? = null) = """
<label class="field"><span>${esc(label)}</span><select name="$name">${options.joinToString("") { (value, words) -> """<option value="${esc(value)}"${if (value == selected) " selected" else ""}>${esc(words)}</option>""" }}</select>${hint?.let { """<small>${esc(it)}</small>""" } ?: ""}</label>"""

    fun notice(kind: String, text: String) = """<p class="notice $kind">${esc(text)}</p>"""

    private const val CSS = """
:root { color-scheme: light dark; --bg: #f6f7f8; --card: #fff; --fg: #15171a; --quiet: #5f6670; --line: #dfe3e8;
  --accent: #14b8a6; --accent-fg: #fff; --link: #0f766e; --ok: #0f766e; --ok-bg: #d5f5ef; --busy: #2f5fb3; --busy-bg: #dde8fb;
  --error: #b42318; --error-bg: #fde4e1; --warn: #8a4b00; --warn-bg: #fdecc8; --quiet-bg: #eceff2; --field: #fff; }
@media (prefers-color-scheme: dark) { :root { --bg: #111315; --card: #1a1d20; --fg: #eceef0; --quiet: #9aa2ab; --line: #2c3136;
  --link: #5eead4; --ok: #5eead4; --ok-bg: #12342f; --busy: #9cbcf5; --busy-bg: #1c2b45; --error: #ff9b8f; --error-bg: #3d1a17; --warn: #f5c26b; --warn-bg: #3a2a10;
  --quiet-bg: #23272b; --field: #121416; } }
* { box-sizing: border-box; }
body { background: var(--bg); color: var(--fg); font: 16px/1.5 system-ui, -apple-system, "Segoe UI", sans-serif; margin: 0; }
a { color: var(--link); }
.top { display: flex; align-items: center; gap: 1.5rem; flex-wrap: wrap; padding: .75rem 1rem; border-bottom: 1px solid var(--line); background: var(--card); }
.brand { display: flex; align-items: center; gap: .5rem; color: var(--fg); text-decoration: none; font-weight: 650; font-size: 1.1rem; }
nav { display: flex; gap: .25rem; flex-wrap: wrap; flex: 1; }
nav a { color: var(--quiet); text-decoration: none; padding: .35rem .7rem; border-radius: .5rem; }
nav a[aria-current] { color: var(--fg); background: var(--quiet-bg); font-weight: 600; }
.signout { margin: 0; }
@media (max-width: 600px) { .top { gap: .25rem 1rem; } nav { order: 3; flex: 1 0 100%; flex-wrap: nowrap; overflow-x: auto; margin: 0 -.5rem; }
  .signout { margin-left: auto; } }
main { max-width: 44rem; margin: 0 auto; padding: 1.5rem 1rem 4rem; }
h1 { font-size: 1.6rem; margin: .5rem 0 .25rem; }
h2 { font-size: 1.15rem; margin: 0 0 .25rem; }
.lead { color: var(--quiet); margin: 0 0 1.5rem; }
.card { background: var(--card); border: 1px solid var(--line); border-radius: .75rem; padding: 1rem 1.1rem; margin: 0 0 1rem; }
.status { margin: .1rem 0 .4rem; color: var(--quiet); }
.problem { display: flex; flex-direction: column; align-items: flex-start; gap: .4rem; margin: .5rem 0; }
.problem p { margin: 0; }
.pill { display: inline-block; font-size: .8rem; font-weight: 600; padding: .1rem .55rem; border-radius: 1rem; }
.pill.ok { color: var(--ok); background: var(--ok-bg); } .pill.busy { color: var(--busy); background: var(--busy-bg); }
.pill.error { color: var(--error); background: var(--error-bg); } .pill.warn { color: var(--warn); background: var(--warn-bg); }
.state { margin: 0 0 .5rem; } .pill.quiet { color: var(--quiet); background: var(--quiet-bg); }
.choice { display: flex; gap: .5rem; flex-wrap: wrap; margin: .5rem 0; }
.choice label { display: flex; align-items: center; gap: .4rem; border: 1px solid var(--line); border-radius: .5rem; padding: .4rem .75rem; cursor: pointer; }
.choice label:has(input:checked) { border-color: var(--accent); box-shadow: 0 0 0 1px var(--accent) inset; }
.field { display: flex; flex-direction: column; gap: .2rem; margin: .6rem 0; }
.field span { font-size: .9rem; font-weight: 600; }
.field small { color: var(--quiet); }
.field small.error { color: var(--error); font-weight: 600; }
.field input[aria-invalid="true"] { border-color: var(--error); }
.row { display: flex; gap: .75rem; flex-wrap: wrap; } .row > * { flex: 1 1 10rem; }
input[type=text], input[type=password], input[type=number], input[type=url], select { font: inherit; color: var(--fg); background: var(--field);
  border: 1px solid var(--line); border-radius: .5rem; padding: .45rem .6rem; width: 100%; }
input:focus-visible, select:focus-visible, button:focus-visible, a:focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }
button, .button { font: inherit; font-weight: 600; border-radius: .5rem; padding: .45rem .95rem; cursor: pointer; border: 1px solid var(--line);
  background: var(--card); color: var(--fg); text-decoration: none; display: inline-block; }
button.primary { background: var(--accent); border-color: var(--accent); color: #052e2a; }
button.link { background: none; border: none; color: var(--link); padding: 0; font-weight: 500; }
.actions { display: flex; gap: .75rem; align-items: center; margin-top: 1.25rem; }
.tested { margin: .5rem 0 0; font-size: .95rem; } .tested.ok { color: var(--ok); } .tested.error { color: var(--error); }
.notice { border-radius: .5rem; padding: .6rem .8rem; margin: 0 0 1rem; } .notice.ok { background: var(--ok-bg); color: var(--ok); }
.notice.error { background: var(--error-bg); color: var(--error); } .notice.quiet { background: var(--quiet-bg); }
.code { font: 650 2.6rem/1.2 ui-monospace, "Cascadia Mono", Menlo, monospace; letter-spacing: .12em; margin: .25rem 0; }
.mono { font-family: ui-monospace, "Cascadia Mono", Menlo, monospace; }
.copy { display: flex; gap: .5rem; align-items: center; flex-wrap: wrap; } .copy code { background: var(--quiet-bg); padding: .35rem .55rem; border-radius: .4rem; overflow-wrap: anywhere; }
progress { width: 100%; height: .5rem; accent-color: var(--accent); }
details summary { cursor: pointer; color: var(--link); }
ol.steps { padding-left: 1.25rem; } ol.steps li { margin: .35rem 0; }
.narrow { max-width: 24rem; margin: 2rem auto; }
.open { display: flex; align-items: center; gap: .3rem .6rem; flex-wrap: wrap; margin: .5rem 0; }
.quiet { color: var(--quiet); }
.group { font-size: 1.3rem; margin: 2rem 0 .25rem; }
.setting { border-top: 1px solid var(--line); padding: .85rem 0 .25rem; } .setting:first-of-type { border-top: none; }
.setting h3 { font-size: 1rem; margin: 0; } .setting .now { margin: .15rem 0; } .setting .quiet { font-size: .92rem; margin: .15rem 0 .4rem; }
.setting .actions { margin-top: .6rem; }
label.check { display: flex; align-items: center; gap: .45rem; flex-wrap: wrap; margin: .35rem 0; }
label.check select { width: auto; }
.choices { display: flex; gap: .25rem 1.25rem; flex-wrap: wrap; }
.nowrap { white-space: nowrap; }
"""
}
