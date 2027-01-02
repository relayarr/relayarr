package relayarr.server

/**
 * Relayarr's own page, as HTML: one layout ([layout]) around each screen, in the household's light or dark theme, teal
 * as its accent, Relayarr's mark beside its name. No scripts but the small ones each screen needs (a Test button, a
 * Copy button, a switch that applies at once, a download's progress), all inline.
 */
internal object Ui {
    fun esc(text: String?): String = text.orEmpty().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")

    /** The first run's steps, in order, as the stepper names them. */
    enum class Step(val label: String) { SIGN_IN("Sign-in"), APPS("Apps"), USENET("Usenet"), COUCHDOG("Couchdog"), QUICK("Quick settings") }

    /**
     * A page: [header] beside Relayarr's name (its name and version, once signed in), and Sign out; [step] puts the
     * first run's stepper above the body, of those in [steps]. [wide] for the home page, else a narrow column.
     */
    fun layout(
        title: String,
        body: String,
        signedIn: Boolean = false,
        script: String = "",
        step: Step? = null,
        steps: List<Step> = Step.entries,
        header: String = "",
        wide: Boolean = false,
    ): String = """<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>${esc(title)} · Relayarr</title><link rel="icon" type="image/png" href="/web/favicon.png">
<style>$CSS</style></head><body>
<header class="top"><a class="brand" href="/"><img src="/web/mark.png" alt="" width="28" height="28"><span>Relayarr</span></a>
${if (header.isNotEmpty()) """<span class="quiet">${esc(header)}</span>""" else ""}<span class="grow"></span>
${if (signedIn) """<form method="post" action="/sign-out" class="signout"><button class="link">Sign out</button></form>""" else ""}
</header>
<main class="${if (wide) "wide" else "narrow"}">${step?.let { stepper(it, steps) } ?: ""}$body</main>
${if (script.isNotEmpty()) "<script>$script</script>" else ""}
</body></html>
"""

    /** Bars for the first run's steps, the ones done and this one in the accent, and "Step 2 of 5 · Apps" under them. */
    private fun stepper(step: Step, steps: List<Step>): String {
        val bars = steps.joinToString("") { s -> """<li aria-label="${esc(s.label)}"${if (s.ordinal <= step.ordinal) " class=\"done\"" else ""}></li>""" }
        return """<div class="stepper"><ol aria-label="Steps">$bars</ol><span>Step ${steps.indexOf(step) + 1} of ${steps.size} · ${esc(step.label)}</span></div>"""
    }

    /** A status as a coloured word: [kind] is `ok`, `busy`, `warn`, `error` or `quiet`. */
    fun pill(kind: String, text: String) = """<span class="pill $kind">${esc(text)}</span>"""

    /** A small dot in a status's colour. */
    fun dot(kind: String) = """<span class="dot $kind" aria-hidden="true"></span>"""

    /** A labelled input, its [hint] under it, and what's wrong with what was given ([error]) under that, in the page's words. */
    fun field(label: String, name: String, value: String? = null, type: String = "text", hint: String? = null, attrs: String = "", error: String? = null) = """
<label class="field"><span>${esc(label)}</span><input type="$type" name="$name" value="${esc(value)}" $attrs${if (error != null) " aria-invalid=\"true\"" else ""}>${hint?.let { """<small>${esc(it)}</small>""" } ?: ""}${error?.let { """<small class="error">${esc(it)}</small>""" } ?: ""}</label>"""

    /** A labelled dropdown of [options] (value to its words), [selected] chosen, its [hint] under it. */
    fun select(label: String, name: String, options: List<Pair<String, String>>, selected: String?, hint: String? = null) = """
<label class="field"><span>${esc(label)}</span><select name="$name">${options(options, selected)}</select>${hint?.let { """<small>${esc(it)}</small>""" } ?: ""}</label>"""

    fun options(options: List<Pair<String, String>>, selected: String?) =
        options.joinToString("") { (value, words) -> """<option value="${esc(value)}"${if (value == selected) " selected" else ""}>${esc(words)}</option>""" }

    /** A switch: a checkbox drawn as one, named [name], labelled [label] for screen readers. */
    fun switch(name: String, on: Boolean, label: String, disabled: Boolean = false, attrs: String = "") =
        """<input type="checkbox" class="switch" role="switch" name="${esc(name)}" aria-label="${esc(label)}"${if (on) " checked" else ""}${if (disabled) " disabled" else ""}${if (attrs.isNotEmpty()) " $attrs" else ""}>"""

    /** One setting's row: its [title] and what it does ([hint], HTML) on the left, its [control] (HTML) on the right. */
    fun row(title: String, hint: String, control: String) =
        """<div class="setrow"><div><div class="title">${esc(title)}</div><div class="quiet">$hint</div></div><div class="control">$control</div></div>"""

    fun notice(kind: String, text: String) = """<p class="notice $kind">${esc(text)}</p>"""

    private const val CSS = """
:root { color-scheme: light dark; --bg: #f6f7f8; --card: #fff; --fg: #15171a; --quiet: #5f6670; --line: #e3e6ea; --soft: #eceff2; --edge: #858d96;
  --accent: #14b8a6; --accent-fg: #052e2a; --on: #0f766e; --on-fg: #fff; --link: #0f766e; --ok: #0f766e; --busy: #2f5fb3; --error: #b42318; --error-bg: #fde4e1;
  --warn: #8a4b00; --warn-bg: #fdecc8; --idle: #858d96; --field: #fff; }
@media (prefers-color-scheme: dark) { :root { --bg: #111315; --card: #1e2226; --fg: #eceef0; --quiet: #a3abb4; --line: #444c54; --soft: #2b3035; --edge: #7b848e;
  --on: #14b8a6; --on-fg: #052e2a;
  --link: #5eead4; --ok: #5eead4; --busy: #9cbcf5; --error: #ff9b8f; --error-bg: #3d1a17; --warn: #f5c26b; --warn-bg: #3a2a10; --idle: #7b848e; --field: #121416; } }
* { box-sizing: border-box; }
[hidden] { display: none !important; }
body { background: var(--bg); color: var(--fg); font: 16px/1.5 system-ui, -apple-system, "Segoe UI", sans-serif; margin: 0; }
a { color: var(--link); }
.top { display: flex; align-items: center; gap: .6rem; padding: .8rem 1.5rem; border-bottom: 1px solid var(--line); background: var(--card); flex-wrap: wrap; }
.brand { display: flex; align-items: center; gap: .6rem; color: var(--fg); text-decoration: none; font-weight: 650; font-size: 1.1rem; }
.grow { flex: 1; } .signout { margin: 0; }
main { margin: 0 auto; padding: 1.75rem 1.25rem 3.5rem; display: flex; flex-direction: column; gap: 1.25rem; }
main.narrow { max-width: 40rem; } main.wide { max-width: 70rem; }
h1 { font-size: 1.6rem; margin: 0; } h2 { font-size: 1.15rem; margin: 0 0 .25rem; } h3 { font-size: 1rem; margin: 0; }
.lead { color: var(--quiet); margin: -.5rem 0 0; }
.card { background: var(--card); border: 1px solid var(--line); border-radius: .9rem; padding: 1.25rem 1.4rem; display: flex; flex-direction: column; gap: .9rem; }
.card > * { margin: 0; }
.cols { display: flex; flex-wrap: wrap; gap: 1.25rem; align-items: flex-start; } .cols > .main { flex: 999 1 34rem; min-width: 0; } .cols > .side { flex: 1 1 18rem; }
.grid2 { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(26rem, 100%), 1fr)); gap: 0 3rem; }
.pair { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(13rem, 100%), 1fr)); gap: .75rem; }
.stepper { display: flex; flex-direction: column; gap: .5rem; } .stepper ol { list-style: none; margin: 0; padding: 0; display: flex; gap: .4rem; }
.stepper li { flex: 1 1 0; height: 4px; border-radius: 2px; background: var(--line); } .stepper li.done { background: var(--on); }
.stepper span { font-size: .9rem; font-weight: 600; color: var(--quiet); }
.list { border: 1px solid var(--line); border-radius: .7rem; } .list > .item { padding: .9rem 1rem; display: flex; flex-direction: column; gap: .6rem; }
.list > .item + .item { border-top: 1px solid var(--line); }
.line { display: flex; align-items: center; gap: .75rem; flex-wrap: wrap; } .line > .what { flex: 999 1 12rem; min-width: 0; }
.approw { display: flex; align-items: center; gap: .85rem; flex-wrap: wrap; padding: .75rem 0; } .approw + .approw { border-top: 1px solid var(--soft); }
.approw > .what { flex: 1 1 14rem; min-width: 0; }
.name { font-weight: 650; } .name span { font-weight: 400; color: var(--quiet); }
.dot { width: .6rem; height: .6rem; border-radius: 50%; flex: none; background: var(--idle); }
.dot.ok { background: var(--ok); } .dot.busy { background: var(--busy); } .dot.warn { background: var(--warn); } .dot.error { background: var(--error); }
.pill { font-size: .9rem; font-weight: 600; } .pill.ok { color: var(--ok); } .pill.busy { color: var(--busy); } .pill.warn { color: var(--warn); }
.pill.error { color: var(--error); } .pill.quiet { color: var(--quiet); }
.seg { display: flex; gap: 2px; padding: 3px; background: var(--soft); border-radius: .55rem; flex: 1 1 auto; }
.seg label { flex: 1 1 0; text-align: center; white-space: nowrap; font-size: .9rem; font-weight: 600; padding: .4rem .8rem; border-radius: .4rem; color: var(--quiet); cursor: pointer; }
.seg input { position: absolute; opacity: 0; pointer-events: none; }
.seg label:has(input:checked) { background: var(--on); color: var(--on-fg); }
.seg label:has(input:focus-visible) { outline: 2px solid var(--on); outline-offset: 1px; }
.field { display: flex; flex-direction: column; gap: .2rem; } .field span { font-size: .9rem; font-weight: 600; }
.field small { color: var(--quiet); } .field small.error { color: var(--error); font-weight: 600; } .field input[aria-invalid="true"] { border-color: var(--error); }
input[type=text], input[type=password], input[type=number], input[type=url], select { font: inherit; color: var(--fg); background: var(--field);
  border: 1px solid var(--edge); border-radius: .5rem; padding: .5rem .65rem; width: 100%; }
.control select { width: auto; max-width: 13rem; font-size: .9rem; padding: .35rem .5rem; } .control input[type=number] { width: 5rem; font-size: .9rem; padding: .35rem .5rem; }
input:focus-visible, select:focus-visible, button:focus-visible, a:focus-visible { outline: 2px solid var(--on); outline-offset: 2px; }
button, .button { font: inherit; font-weight: 600; font-size: .95rem; border-radius: .5rem; padding: .5rem 1rem; cursor: pointer; border: 1px solid var(--edge);
  background: var(--card); color: var(--fg); text-decoration: none; display: inline-block; }
button.primary, .button.primary { background: var(--accent); border-color: var(--accent); color: var(--accent-fg); }
button.link { background: none; border: none; color: var(--link); padding: 0; font-weight: 600; }
.actions { display: flex; gap: .75rem; align-items: center; justify-content: space-between; flex-wrap: wrap; }
.tested { margin: 0; font-size: .92rem; } .tested.ok { color: var(--ok); } .tested.error { color: var(--error); }
.notice { border-radius: .6rem; padding: .7rem .9rem; margin: 0; } .notice.ok { background: var(--soft); color: var(--ok); }
.notice.error { background: var(--error-bg); color: var(--error); } .notice.warn { background: var(--warn-bg); color: var(--warn); } .notice.quiet { background: var(--soft); }
.banner { display: flex; align-items: center; gap: .75rem; flex-wrap: wrap; } .banner > span { flex: 1 1 18rem; font-weight: 600; }
.pairing { display: flex; flex-direction: column; align-items: center; gap: .75rem; padding: .75rem 0; } .pairing > * { margin: 0; } .pairing .line { justify-content: center; }
.code { user-select: all; -webkit-user-select: all; cursor: text; white-space: nowrap; font: 650 clamp(2.4rem, 13vw, 4rem)/1.15 ui-monospace, "Cascadia Mono", Menlo, monospace; letter-spacing: .12em; }
.code-dash::before { content: "-"; }
.side .code { font-size: clamp(2.4rem, 11vw, 2.9rem); }
.mono { font-family: ui-monospace, "Cascadia Mono", Menlo, monospace; }
.copy { display: flex; gap: .5rem; align-items: center; flex-wrap: wrap; } code { background: var(--soft); padding: .15rem .4rem; border-radius: .35rem; overflow-wrap: anywhere; }
progress { width: 100%; height: .5rem; accent-color: var(--on); }
.check input { accent-color: var(--on); }
.plain { margin: -.35rem 0 0; padding-left: 1.2rem; color: var(--quiet); } .plain b { color: var(--fg); }
::placeholder { color: var(--quiet); opacity: 1; }
details > * + * { margin: .6rem 0 0; } details summary { cursor: pointer; color: var(--link); }
.quiet { color: var(--quiet); font-size: .92rem; }
.group { font-size: .8rem; font-weight: 700; text-transform: uppercase; letter-spacing: .06em; color: var(--quiet); margin: .5rem 0 0; }
.box { border: 1px solid var(--line); border-radius: .75rem; padding: .75rem 1rem .25rem; margin-top: .75rem; }
.box h4 { margin: 0; font-size: .95rem; } .box h4 span { font-weight: 400; color: var(--quiet); }
.setrow { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: .25rem .75rem; align-items: center; padding: .75rem 0; border-top: 1px solid var(--soft); }
.box h4 + .setrow, .group + .setrow, .setrow:first-child { border-top: none; }
.setrow .quiet select { width: auto; display: inline-block; font-size: .9rem; padding: .1rem .3rem; margin: .15rem 0; }
.setrow .title { font-weight: 600; } .setrow .control { display: flex; align-items: center; gap: .4rem; justify-content: flex-end; flex-wrap: wrap; }
.setrow .said { grid-column: 1 / -1; margin: 0; font-size: .9rem; } .setrow .said:empty { display: none; }
.switch { appearance: none; width: 2.75rem; height: 1.6rem; border-radius: .8rem; background: var(--idle); position: relative; cursor: pointer; margin: 0; flex: none; transition: background .15s; }
.switch::after { content: ""; position: absolute; top: .2rem; left: .2rem; width: 1.2rem; height: 1.2rem; border-radius: 50%; background: #fff; box-shadow: 0 1px 2px rgba(0,0,0,.3); transition: left .15s; }
.switch:checked { background: var(--on); } .switch:checked::after { left: 1.35rem; background: var(--on-fg); } .switch:disabled { opacity: .5; cursor: default; }
@media (prefers-reduced-motion: reduce) { .switch, .switch::after { transition: none; } }
.stack { display: flex; flex-direction: column; gap: .9rem; margin: 0; } .stack > * { margin: 0; }
fieldset { border: none; margin: 0; padding: 0; min-width: 0; }
.list > fieldset.item { padding: .9rem 1rem; }
.check { display: flex; align-items: center; gap: .5rem; font-weight: 600; font-size: .95rem; }
.grid3 { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(19rem, 100%), 1fr)); gap: 0 3rem; } .grid3 > * { margin: 0; }
.grid3 .setrow { border-top: none; } .setrow .control input[type=text] { width: 12rem; font-size: .9rem; padding: .35rem .5rem; }
/* A field and its button take most of a third: there it goes under its title, the field as wide as it's left. */
.grid3 .setrow:has(input[type=text]) { grid-template-columns: minmax(0, 1fr); } .grid3 .setrow:has(input[type=text]) .control { justify-content: flex-start; flex-wrap: nowrap; }
.grid3 .setrow:has(input[type=text]) .control input[type=text] { flex: 1 1 auto; width: auto; min-width: 0; }
/* On a phone a picker leaves its hint a word a line: it goes under its title too. */
@media (max-width: 34rem) { .setrow:has(> .control select) { grid-template-columns: minmax(0, 1fr); } .setrow:has(> .control select) .control { justify-content: flex-start; } }
.from { display: flex; flex-direction: column; gap: .3rem; border-top: 1px solid var(--soft); padding-top: .9rem; }
.approw .full { flex-basis: 100%; order: 9; }
.installing progress { flex: 1 1 8rem; width: auto; } .installing .what { flex: 0 0 6rem; }
"""
}
