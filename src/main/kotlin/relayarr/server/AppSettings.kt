package relayarr.server

import io.ktor.client.HttpClient
import io.ktor.http.Parameters
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import relayarr.Core
import relayarr.apps.OwnApp
import relayarr.apps.OwnApps
import relayarr.arr.AddProfile
import relayarr.arr.ApiClient
import relayarr.arr.arr
import relayarr.arr.get
import relayarr.arr.str
import relayarr.popular.Applied
import relayarr.popular.ArrSettings
import relayarr.popular.SabSettings
import relayarr.popular.apply
import relayarr.popular.reason
import relayarr.server.Ui.esc
import relayarr.setup.ArrRecipe
import relayarr.setup.SetupMode
import kotlin.time.Duration.Companion.seconds

/**
 * The apps' popular settings, on the Settings tab: each shows its value as read from the app now, and is changed only
 * when its own Apply is pressed, never by Relayarr by itself (Jacob's call). That holds for the household's apps too,
 * whatever `RELAYARR_SETUP` says of the rest, except while it's [SetupMode.PLAN] or [SetupMode.OFF]: then Apply says
 * what it would change, and changes nothing. The apps Relayarr runs itself get the same settings.
 */
internal class AppSettings(
    private val http: HttpClient,
    private val own: OwnApps,
    private val runtime: () -> Core,
    /** The profile the titles Relayarr adds to the household's [OwnApp] get, as chosen here: "" for Automatic. */
    private val saveProfile: (OwnApp, String) -> Unit,
    /**
     * The profile chosen for [OwnApp] now, by name (null for Automatic), as saved this moment: the core is rebuilt
     * for a new choice in the background, so the page shown after choosing goes by this.
     */
    private val chosenNow: (OwnApp) -> String? = { null },
) {
    /** Whether Apply only plans for [app]: one of the household's, while setup only plans or is off. */
    fun plans(app: OwnApp): Boolean = !own.runs(app) && runtime().config.setup in setOf(SetupMode.PLAN, SetupMode.OFF)

    /** Whether what Relayarr adds to [app] gets Relayarr's own profile: the same rule as the core's ([relayarr.Runtime]). */
    private fun owns(app: OwnApp): Boolean = runtime().config.setup.owns || own.runs(app)

    private fun arrClient(app: OwnApp): ApiClient? = when (app) {
        OwnApp.SONARR -> runtime().sonarr
        OwnApp.RADARR -> runtime().radarr
        else -> null
    }

    private fun sab(): SabSettings? = runtime().config.sabnzbd?.let { SabSettings(ApiClient(http, "SABnzbd", it.url, ""), it.apiKey) }

    private fun chosenProfile(app: OwnApp): String? = chosenNow(app)

    /** Pickers made here, where the core has none for the choice now: kept, with their cache, by app and choice. */
    private val pickers = java.util.concurrent.ConcurrentHashMap<Triple<OwnApp, String, Boolean>, AddProfile>()

    /**
     * The profile the titles Relayarr adds to [app] get: the core's own [AddProfile] (its pick kept, so the library is
     * read only as often as adding reads it), or, while the core is being rebuilt for a new choice, one for that choice.
     */
    private fun picker(app: OwnApp, client: ApiClient): AddProfile {
        val core = if (app == OwnApp.RADARR) runtime().profiles.films else runtime().profiles.shows
        val chosen = chosenProfile(app)
        if (core != null && core.chosen == chosen) return core
        return pickers.getOrPut(Triple(app, chosen.orEmpty(), owns(app))) {
            AddProfile(client, if (app == OwnApp.RADARR) "/api/v3/movie" else "/api/v3/series", owns = owns(app), chosen = chosen)
        }
    }

    private fun arr(app: OwnApp, client: ApiClient) = ArrSettings(client) { picker(app, client).id() }

    /** Applies [setting] of [app] as [form] gives it (or plans it), and says how it went. */
    suspend fun apply(app: OwnApp, setting: String, form: Parameters): Applied {
        val plan = plans(app)
        val result = when (app) {
            OwnApp.SONARR, OwnApp.RADARR -> {
                val client = arrClient(app) ?: return Applied(app.title, setting, emptyList(), plan, refused = "Relayarr doesn't use a ${app.title} now")
                if (setting == PROFILE) {
                    if (owns(app)) return Applied(app.title, setting, emptyList(), false, refused = "Relayarr's own ${app.title} keeps its own profile")
                    val picked = form["profile"]?.trim().orEmpty()
                    saveProfile(app, picked)
                    return Applied(app.title, setting, listOf(if (picked.isEmpty()) "give what it adds the profile most of your titles use" else "give what it adds the profile \"$picked\""), planned = false)
                }
                val format = ArrSettings.Format.entries.firstOrNull { it.key == setting } ?: return Applied(app.title, setting, emptyList(), plan, refused = "there's no such setting")
                // Only an explicit On or Off changes it: the household's own score stays unless one is picked.
                when (form["choice"]) {
                    "on" -> apply(app.title, setting, plan) { arr(app, client).changes(format, true) }
                    "off" -> apply(app.title, setting, plan) { arr(app, client).changes(format, false) }
                    "keep" -> Applied(app.title, setting, emptyList(), plan, kept = "Your own score stays as it is, so nothing was changed. Pick On or Off to change it.")
                    else -> Applied(app.title, setting, emptyList(), plan, kept = "Nothing was changed: pick On or Off first.")
                }
            }
            OwnApp.SABNZBD -> {
                val sab = sab() ?: return Applied(app.title, setting, emptyList(), plan, refused = "Relayarr doesn't use a SABnzbd now")
                when (setting) {
                    SPEED -> {
                        val limit = form["limit"]?.trim()?.replace(',', '.')?.toDoubleOrNull()?.takeIf { it > 0 }
                        val scheduled = form["scheduled"] != null
                        val from = form["fullFrom"]?.toIntOrNull()?.takeIf { scheduled && it in HOURS }
                        val until = form["fullUntil"]?.toIntOrNull()?.takeIf { scheduled && it in HOURS }
                        // A speed schedule of the household's own shape is replaced only when that's asked for.
                        val keeps = form["replace"] == null && runCatching { sab.read().speed.custom.isNotEmpty() }.getOrDefault(false)
                        if (keeps) Applied(app.title, setting, emptyList(), plan, kept = "Your own speed schedule is kept, so nothing was changed. Tick Replace to use this limit instead.")
                        else apply(app.title, setting, plan) { sab.speedChanges(limit, from, until) }
                    }
                    REMOVE_FAILED -> apply(app.title, setting, plan) { sab.removeFailedChanges(form["on"] != null) }
                    else -> Applied(app.title, setting, emptyList(), plan, refused = "there's no such setting")
                }
            }
            OwnApp.PROWLARR -> Applied(app.title, setting, emptyList(), plan, refused = "there's no such setting")
        }
        if (!result.planned && result.changes.isNotEmpty()) log.info("{}: applied from Relayarr's page: {}", app.title, result.changes.joinToString("; "))
        result.refused?.let { log.info("{} refused a setting applied from Relayarr's page: {}", app.title, it) }
        return result
    }

    /** The section: a card for each app Relayarr uses that has popular settings, each read from the app now. */
    suspend fun section(applied: Applied?): String = coroutineScope {
        val apps = listOfNotNull(
            OwnApp.SONARR.takeIf { arrClient(it) != null },
            OwnApp.RADARR.takeIf { arrClient(it) != null },
            OwnApp.SABNZBD.takeIf { runtime().config.sabnzbd != null },
        )
        if (apps.isEmpty()) {
            return@coroutineScope """<h2 class="group" id="apps">Your apps' settings</h2><section class="card"><p class="quiet">Once Relayarr uses Sonarr, Radarr or SABnzbd (<a href="/apps">Your apps</a>), their most-asked-for settings are here.</p></section>"""
        }
        val cards = apps.map { app -> async { withTimeoutOrNull(READ) { card(app, applied?.takeIf { it.app == app.title }) } ?: unread(app, "it didn't answer in time", applied) } }
        """<h2 class="group" id="apps">Your apps' settings</h2>
<p class="quiet">Each shows what the app has now. Nothing changes until you press its Apply.</p>
${cards.map { it.await() }.joinToString("")}"""
    }

    private fun unread(app: OwnApp, why: String, applied: Applied?) = """
<section class="card" id="${app.key}-settings"><h2>${app.title}</h2>${applied?.takeIf { it.app == app.title }?.let(::notice) ?: ""}<p class="tested error">Relayarr couldn't read ${app.title}'s settings: ${esc(why)}.</p></section>"""

    private suspend fun card(app: OwnApp, applied: Applied?): String = try {
        val body = when (app) {
            OwnApp.SONARR, OwnApp.RADARR -> arrCard(app, arrClient(app)!!)
            else -> sabCard(sab()!!)
        }
        val whose = if (own.runs(app)) "Relayarr's own" else "Yours"
        """
<section class="card" id="${app.key}-settings">
<h2>${app.title} <span class="pill quiet">$whose</span></h2>
${if (plans(app)) """<p class="quiet">Relayarr only plans changes to your ${app.title} (<code>RELAYARR_SETUP=${runtime().config.setup.name.lowercase()}</code>): Apply says what it would change, and changes nothing.</p>""" else ""}
${applied?.let(::notice) ?: ""}
$body
</section>"""
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        unread(app, reason(e), applied)
    }

    private fun notice(applied: Applied) = Ui.notice(
        when {
            applied.refused != null -> "error"
            applied.planned -> "quiet"
            else -> "ok"
        },
        applied.said(),
    ).replace("<p class=\"notice", "<p data-applied=\"${esc(applied.setting)}\" class=\"notice")

    private suspend fun arrCard(app: OwnApp, client: ApiClient): String {
        val profiles = client.get("/api/v3/qualityprofile").arr()
        // Worked out once for the card: its formats are read in this profile.
        val picked = picker(app, client).id()
        val pickedName = profiles.firstOrNull { it["id"].toString() == picked.toString() }?.get("name").str().orEmpty()
        val titles = if (app == OwnApp.RADARR) "films" else "shows"
        val settings = ArrSettings(client) { picked }
        val profileRow = if (owns(app)) {
            setting(app, PROFILE, "Quality profile for new $titles", "<b>${esc(pickedName)}</b>", esc(if (own.runs(app)) "Relayarr's own ${app.title} gives what it adds Relayarr's own profile." else "With RELAYARR_SETUP=own, what Relayarr adds gets Relayarr's own profile."), null)
        } else {
            val chosen = chosenProfile(app).orEmpty()
            val names = profiles.mapNotNull { it["name"].str() }.filter { it != ArrRecipe.PROFILE }
            val options = listOf("" to "Automatic: the one most of your $titles use") + names.map { it to it }
            val selected = names.firstOrNull { it.equals(chosen, ignoreCase = true) } ?: ""
            setting(app, PROFILE, "Quality profile for new $titles", "<b>${esc(pickedName)}</b>${if (selected.isEmpty()) " (Automatic)" else ""}",
                esc("The $titles Relayarr adds to your ${app.title} get this profile. The settings below are scored in it."),
                """<select name="profile" aria-label="Quality profile">${options.joinToString("") { (v, w) -> """<option value="${esc(v)}"${if (v == selected) " selected" else ""}>${esc(w)}</option>""" }}</select>""")
        }
        val formats = ArrSettings.Format.entries.map { format ->
            val state = settings.read(format)
            val profile = "<span class=\"nowrap\">&quot;${esc(state.profile)}&quot;</span>"
            val now = when {
                state.own -> "Your own score (${state.score})"
                state.on -> "On"
                else -> "Off"
            } + (state.format?.let { " · the custom format &quot;${esc(it)}&quot;, scored ${state.score} in $profile" } ?: " · no custom format for it yet")
            val hint = when (format) {
                ArrSettings.Format.LANGUAGE -> "Turns down releases in any language but the title's own (a dubbed film, say). On adds the custom format &quot;${format.formatName}&quot; where there's none like it, and scores it ${ArrSettings.LANGUAGE_SCORE} in $profile; Off scores it 0."
                ArrSettings.Format.X265 -> "Among releases otherwise alike, prefers x265 (HEVC), which is often half the size. On adds the custom format &quot;${format.formatName}&quot; where there's none like it, and scores it +${ArrSettings.X265_SCORE} in $profile; Off scores it 0."
            }
            fun choice(value: String, words: String, checked: Boolean) = """<label class="check"><input type="radio" name="choice" value="$value"${if (checked) " checked" else ""}> $words</label>"""
            val controls = """<div class="choices">""" + (if (state.own) choice("keep", "Keep your own score (${state.score})", true) else "") +
                choice("on", "On", state.on) + choice("off", "Off", !state.on && !state.own) + "</div>"
            setting(app, format.key, format.title, now, hint, controls)
        }.joinToString("")
        return profileRow + formats
    }

    private suspend fun sabCard(sab: SabSettings): String {
        val state = sab.read()
        val speed = state.speed
        val now = when {
            speed.custom.isNotEmpty() -> "Your own speed schedule: ${speed.custom.joinToString("; ", transform = SabSettings::describe)}"
            speed.limit == null && speed.nowBytes > 0 -> "${SabSettings.mb(speed.nowBytes / BYTES_PER_MB)} MB/s for now (not kept across a restart)"
            speed.limit == null -> "No limit"
            speed.fullFrom != null && speed.fullUntil != null -> "${SabSettings.mb(speed.limit)} MB/s, full speed from ${SabSettings.hour(speed.fullFrom)} until ${SabSettings.hour(speed.fullUntil)}"
            else -> "${SabSettings.mb(speed.limit)} MB/s at all hours"
        }
        val scheduled = speed.fullFrom != null
        fun hours(name: String, chosen: Int) = """<select name="$name" aria-label="$name">${HOURS.joinToString("") { h -> """<option value="$h"${if (h == chosen) " selected" else ""}>${SabSettings.hour(h)}</option>""" }}</select>"""
        val speedForm = """
<div class="row"><label class="field"><span>Limit, in MB/s</span><input type="number" name="limit" min="0" step="0.1" value="${speed.limit?.let(SabSettings::mb).orEmpty()}" placeholder="No limit"></label></div>
<label class="check"><input type="checkbox" name="scheduled"${if (scheduled) " checked" else ""}> Full speed from ${hours("fullFrom", speed.fullFrom ?: NIGHT_FROM)} until ${hours("fullUntil", speed.fullUntil ?: NIGHT_UNTIL)}</label>${if (speed.custom.isNotEmpty()) """
<label class="check"><input type="checkbox" name="replace"> Replace your speed schedule with this</label>""" else ""}"""
        return setting(OwnApp.SABNZBD, SPEED, "Download speed limit", esc(now),
            esc("${if (speed.custom.isNotEmpty()) "Your speed schedule stays unless you tick Replace. " else ""}Leave it blank for no limit. Kept as speed lines in SABnzbd's own schedule, so it holds after a restart."), speedForm) +
            setting(OwnApp.SABNZBD, REMOVE_FAILED, "Remove failed downloads automatically", if (state.removeFailed) "On" else "Off",
                esc("Every night at ${SabSettings.hour(SabSettings.CLEAN_AT)}, SABnzbd removes failed downloads and their files from its history, long after Sonarr and Radarr have seen them fail and looked for another."),
                """<label class="check"><input type="checkbox" name="on"${if (state.removeFailed) " checked" else ""}> On</label>""")
    }

    /** One setting: its [title], its value [now] and what it does ([hint]), both HTML, and its form ([controls], then Apply), or none. */
    private fun setting(app: OwnApp, key: String, title: String, now: String, hint: String, controls: String?) = """
<form method="post" action="/settings/app/${app.key}/$key#${app.key}-settings" class="setting" data-setting="${app.key}.$key" novalidate>
<h3>${esc(title)}</h3>
<p class="now">Now: <span data-now>$now</span></p>
<p class="quiet">$hint</p>
${controls?.let { "$it\n<div class=\"actions\"><button class=\"primary\">Apply</button></div>" } ?: ""}
</form>"""

    companion object {
        private val log = LoggerFactory.getLogger(AppSettings::class.java)
        const val PROFILE = "profile"
        const val SPEED = "speed"
        const val REMOVE_FAILED = "removefailed"
        private val READ = 6.seconds
        private val HOURS = 0..23
        private const val NIGHT_FROM = 1
        private const val NIGHT_UNTIL = 7
        private const val BYTES_PER_MB = 1_000_000.0
    }
}
