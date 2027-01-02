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
import relayarr.arr.NewTitles
import relayarr.arr.arr
import relayarr.arr.get
import relayarr.arr.int
import relayarr.arr.str
import relayarr.popular.Applied
import relayarr.popular.ArrSettings
import relayarr.popular.SabSettings
import relayarr.popular.apply
import relayarr.popular.reason
import relayarr.server.Ui.esc
import relayarr.settings.AppChoice
import relayarr.setup.ArrRecipe
import relayarr.source.PathMap
import kotlin.time.Duration.Companion.seconds

/**
 * The apps' popular settings, Quick settings on the home page and the first run's last step: each shows its value as
 * read from the app now, and is changed only when it's changed there, never by Relayarr by itself. The household's own apps get the same
 * settings, locked until they allow Relayarr to change that app ([allowed]): a change here overwrites what they set
 * there. Which profile what Relayarr adds gets, and which folder, is Relayarr's own choice, never locked.
 */
internal class AppSettings(
    private val http: HttpClient,
    private val own: OwnApps,
    private val runtime: () -> Core,
    /** Keeps what's chosen here of Relayarr's own for [OwnApp]: the profile what it adds gets ("" for Automatic), and the folder. */
    private val save: (OwnApp, (AppChoice) -> AppChoice) -> Unit,
    /** The folder chosen for new titles in the household's [OwnApp] now, as [chosenNow] is for the profile. */
    private val folderNow: (OwnApp) -> String? = { null },
    /**
     * The profile chosen for [OwnApp] now, by name (null for Automatic), as saved this moment: the core is rebuilt
     * for a new choice in the background, so the page shown after choosing goes by this.
     */
    private val chosenNow: (OwnApp) -> String? = { null },
    /** Whether the household allowed Relayarr to change their own [OwnApp] from here. */
    private val allowed: (OwnApp) -> Boolean = { false },
) {
    /** Whether [app]'s settings can't be changed here: one of the household's they haven't allowed Relayarr to change. */
    fun locked(app: OwnApp): Boolean = !own.runs(app) && !allowed(app)

    /** Whether what Relayarr adds to [app] gets Relayarr's own profile: the same rule as the core's ([relayarr.Runtime]). */
    private fun owns(app: OwnApp): Boolean = own.runs(app)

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

    /** [app]'s switches, scored in the profile its titles get, and in an app Relayarr owns, in Relayarr's other profile too. */
    private fun arr(app: OwnApp, client: ApiClient) = ArrSettings(client, { picker(app, client).id() }) {
        if (!owns(app)) emptyList()
        else client.get("/api/v3/qualityprofile").arr().filter { p -> ArrRecipe.PROFILES.any { it.name == p["name"].str() } }.mapNotNull { it["id"].int() }
    }

    /** Applies [setting] of [app] as [form] gives it, and says how it went. */
    suspend fun apply(app: OwnApp, setting: String, form: Parameters): Applied {
        if (setting != PROFILE && setting != FOLDER && locked(app)) return Applied(app.title, setting, emptyList(), kept = "Nothing was changed. First, allow changes to your ${app.title}.")
        val result = when (app) {
            OwnApp.SONARR, OwnApp.RADARR -> {
                val client = arrClient(app) ?: return Applied(app.title, setting, emptyList(), cannot = "${app.title} isn't set up.")
                if (setting == PROFILE) {
                    val picked = form["profile"]?.trim().orEmpty()
                    save(app) { it.copy(profile = picked) }
                    return Applied(app.title, setting, listOf(if (picked.isEmpty()) "give what it adds the profile most of your titles use" else "give what it adds the profile \"$picked\""))
                }
                if (setting == FOLDER) {
                    val picked = form["folder"]?.trim().orEmpty()
                    if (own.runs(app) || picked !in NewTitles(client, PathMap()).folders().all) return Applied(app.title, setting, emptyList(), cannot = "${app.title} has no folder $picked.")
                    save(app) { it.copy(folder = picked) }
                    return Applied(app.title, setting, listOf("put new titles in $picked"))
                }
                val format = ArrSettings.Format.entries.firstOrNull { it.key == setting } ?: return Applied(app.title, setting, emptyList(), cannot = "${app.title} has no such setting.")
                // A rule the household made itself is changed in its own app: a switch sent anyway leaves it as it is.
                if (form["choice"] == null && arr(app, client).read(format).own) {
                    return Applied(app.title, setting, emptyList(), kept = "Your ${app.title} has its own rule for this, so nothing was changed. Change it in ${app.title}.")
                }
                when (form["choice"] ?: if (form["on"] != null) "on" else "off") {
                    "on" -> apply(app.title, setting) { arr(app, client).changes(format, true) }
                    "off" -> apply(app.title, setting) { arr(app, client).changes(format, false) }
                    "keep" -> Applied(app.title, setting, emptyList(), kept = "Your own score stays as it is, so nothing was changed. Choose On or Off to change it.")
                    else -> Applied(app.title, setting, emptyList(), kept = "Nothing was changed. Choose On or Off first.")
                }
            }
            OwnApp.SABNZBD -> {
                val sab = sab() ?: return Applied(app.title, setting, emptyList(), cannot = "SABnzbd isn't set up.")
                when (setting) {
                    SPEED -> {
                        val limit = form["limit"]?.trim()?.replace(',', '.')?.toDoubleOrNull()?.takeIf { it > 0 }
                        val scheduled = form["scheduled"] != null
                        val from = form["fullFrom"]?.toIntOrNull()?.takeIf { scheduled && it in HOURS }
                        val until = form["fullUntil"]?.toIntOrNull()?.takeIf { scheduled && it in HOURS }
                        // A speed schedule of the household's own shape is replaced only when that's asked for.
                        val keeps = form["replace"] == null && runCatching { sab.read().speed.custom.isNotEmpty() }.getOrDefault(false)
                        if (keeps) Applied(app.title, setting, emptyList(), kept = "Your SABnzbd has its own speed schedule, so nothing was changed. Change it in SABnzbd.")
                        else apply(app.title, setting) { sab.speedChanges(limit, from, until) }
                    }
                    REMOVE_FAILED -> apply(app.title, setting) { sab.removeFailedChanges(form["on"] != null) }
                    else -> Applied(app.title, setting, emptyList(), cannot = "${app.title} has no such setting.")
                }
            }
            OwnApp.PROWLARR -> Applied(app.title, setting, emptyList(), cannot = "${app.title} has no such setting.")
        }
        if (result.changes.isNotEmpty()) log.info("{}: applied from Relayarr's page: {}", app.title, result.changes.joinToString("; "))
        result.refused?.let { log.info("{} refused a setting applied from Relayarr's page: {}", app.title, it) }
        return result
    }

    /**
     * Quick settings: Finding (a box for each of Sonarr and Radarr in use, as Shows and Movies) and Downloading
     * (SABnzbd), each value read from the app now. A setting the household set up its own way in its own app is
     * named there ([open] its page), never shown as a switch. Each control applies on its own, at once.
     */
    suspend fun section(applied: Applied?, open: (OwnApp) -> String? = { null }): String = coroutineScope {
        // An app Relayarr is still fetching or starting has no settings to read yet: its box comes once it runs.
        val ready = { app: OwnApp -> !installing(app) }
        val finders = listOfNotNull(OwnApp.SONARR.takeIf { arrClient(it) != null }, OwnApp.RADARR.takeIf { arrClient(it) != null }).filter(ready)
        val sab = OwnApp.SABNZBD.takeIf { runtime().config.sabnzbd != null && ready(it) }
        if (finders.isEmpty() && sab == null) {
            if (OwnApp.entries.any(::installing)) return@coroutineScope ""
            return@coroutineScope """<p class="quiet">Settings appear here once you've added your apps.</p>"""
        }
        val boxes = finders.map { app -> async { withTimeoutOrNull(READ) { arrBox(app, applied, open) } ?: unread(app, relayarr.popular.NO_ANSWER) } }
        val downloading = sab?.let { async { withTimeoutOrNull(READ) { sabRows(applied, open) } ?: unread(it, relayarr.popular.NO_ANSWER) } }
        val finding = boxes.map { it.await() }.joinToString("")
        val more = { apps: List<OwnApp> -> apps.mapNotNull { a -> open(a)?.let { """<a href="${esc(it)}" target="_blank" rel="noopener">${a.title}</a>""" } } }
        """<div class="grid2">
<div>${if (finding.isNotEmpty()) """<p class="group">Finding</p>$finding${more(finders).takeIf { it.isNotEmpty() }?.let { """<p class="quiet">More options in ${it.joinToString(" and ")}.</p>""" } ?: ""}""" else ""}</div>
<div>${downloading?.let { """<p class="group">Downloading</p>${it.await()}${more(listOf(OwnApp.SABNZBD)).firstOrNull()?.let { l -> """<p class="quiet">More options in $l.</p>""" } ?: ""}""" } ?: ""}</div>
</div>"""
    }

    /** Whether [app] is one Relayarr runs and is still fetching, unpacking or starting. */
    private fun installing(app: OwnApp): Boolean = own.runs(app) && own.status(app).let {
        it is OwnApps.Status.Downloading || it is OwnApps.Status.Unpacking || it == OwnApps.Status.Starting
    }

    /** [app]'s settings unread because of [e]: one Relayarr runs that doesn't answer yet is starting, not a problem. */
    private fun unread(app: OwnApp, e: Exception): String =
        if (own.runs(app) && e is java.io.IOException) """<p class="quiet">${app.title} is starting. Its settings appear here once it's running.</p>"""
        else unread(app, reason(e))

    private fun unread(app: OwnApp, why: String) = """<p class="tested error">Can't show ${app.title}'s settings. ${esc(relayarr.popular.saidBy(app.title, why))}</p>"""

    /** What an Apply said, under its row: only when it didn't simply do what was asked. */
    private fun said(applied: Applied?, app: OwnApp, key: String): String {
        val a = applied?.takeIf { it.app == app.title && it.setting == key } ?: return """<p class="said tested" data-said></p>"""
        val kind = if (a.failed) "error" else "ok"
        return """<p class="said tested $kind" data-said>${esc(a.said())}</p>"""
    }

    /** One setting's form: posted on its own when changed ([AppSettings.apply]), its rows inside. */
    private fun form(app: OwnApp, key: String, rows: String, applied: Applied?) =
        """<form method="post" action="/settings/app/${app.key}/$key#quick" class="setting" data-setting="${app.key}.$key" novalidate>$rows${said(applied, app, key)}<noscript><button>Save</button></noscript></form>"""

    private fun setIn(app: OwnApp, open: (OwnApp) -> String?) =
        open(app)?.let { """<a href="${esc(it)}" target="_blank" rel="noopener">Set in ${app.title}</a>""" } ?: """<span class="quiet">Set in ${app.title}</span>"""

    /** Over a locked app's switches ([locked]): what a change does there, and the button that allows it, once. */
    private fun allowRow(app: OwnApp, locked: Boolean) = if (!locked) "" else
        """<div class="setrow allow"><div class="quiet">Changes here overwrite your ${app.title}'s settings.</div><div class="control"><form method="post" action="/settings/allow/${app.key}"><button>Allow</button></form></div></div>"""

    private suspend fun arrBox(app: OwnApp, applied: Applied?, open: (OwnApp) -> String?): String = try {
        val client = arrClient(app)!!
        val profiles = client.get("/api/v3/qualityprofile").arr()
        val picked = picker(app, client).id()
        val pickedName = profiles.firstOrNull { it["id"].toString() == picked.toString() }?.get("name").str().orEmpty()
        val titles = if (app == OwnApp.RADARR) "movies" else "shows"
        val settings = ArrSettings(client, profileId = { picked })
        val lock = locked(app)
        val ours = ArrRecipe.PROFILES.map { it.name }.toSet()
        val profileRow = if (owns(app)) {
            // Relayarr's two, in plain words, then any the household made in that app (not the ones it came with).
            val theirs = profiles.mapNotNull { it["name"].str() }.filter { it !in ours && it !in ArrRecipe.STOCK_PROFILES }
            val options = ArrRecipe.PROFILES.filter { own -> profiles.any { it["name"].str() == own.name } }.map { it.name to it.said } + theirs.map { it to it }
            val selected = options.firstOrNull { it.first.equals(pickedName, ignoreCase = true) }?.first ?: ArrRecipe.PROFILE_1080
            form(app, PROFILE, Ui.row("Quality", "Profiles you make in ${app.title} appear here too.",
                """<select name="profile" aria-label="Quality for new $titles">${Ui.options(options, selected)}</select>"""), applied)
        } else {
            val chosen = chosenProfile(app).orEmpty()
            val names = profiles.mapNotNull { it["name"].str() }.filter { it !in ours }
            val options = listOf("" to "Automatic ($pickedName)".takeIf { chosen.isEmpty() }.orEmpty().ifEmpty { "Automatic" }) + names.map { it to it }
            val selected = names.firstOrNull { it.equals(chosen, ignoreCase = true) } ?: ""
            form(app, PROFILE, Ui.row("Profile", "Automatic chooses the one most of your $titles use.",
                """<select name="profile" aria-label="Profile for new $titles">${Ui.options(options, selected)}</select>"""), applied)
        }
        // Of their own folders, which one new titles go in: Relayarr's own apps have the one chosen for them.
        val folders = if (own.runs(app)) null else NewTitles(client, PathMap(), picked = folderNow(app)).folders().takeIf { it.all.size > 1 }
        val folderRow = folders?.let {
            form(app, FOLDER, Ui.row("Folder", "Where new $titles go.",
                """<select name="folder" aria-label="Folder for new $titles">${Ui.options(it.all.map { f -> f to f }, it.used)}</select>"""), applied)
        }.orEmpty()
        val states = ArrSettings.Format.entries.associateWith { settings.read(it) }
        val formats = ArrSettings.Format.entries.joinToString("") { format ->
            val state = states.getValue(format)
            val (title, hint) = when (format) {
                ArrSettings.Format.LANGUAGE -> "Only the original language" to "Skips dubbed copies."
                ArrSettings.Format.X265 -> "Prefer smaller files" to "Chooses a smaller file (x265) when copies are otherwise alike."
            }
            if (state.own) {
                Ui.row(title, "Your ${app.title} has its own rule for this.", setIn(app, open))
            } else {
                form(app, format.key, Ui.row(title, hint, Ui.switch("on", state.on, "$title, $titles", disabled = lock)), applied)
            }
        }
        val whose = if (own.runs(app)) "${app.title}, installed by Relayarr" else "your ${app.title}"
        """<div class="box" id="${app.key}-settings"><h4>${if (app == OwnApp.RADARR) "Movies" else "Shows"} <span>· $whose</span></h4>$folderRow$profileRow${allowRow(app, lock)}$formats</div>"""
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        """<div class="box" id="${app.key}-settings"><h4>${if (app == OwnApp.RADARR) "Movies" else "Shows"}</h4>${unread(app, e)}</div>"""
    }

    private suspend fun sabRows(applied: Applied?, open: (OwnApp) -> String?): String = try {
        val state = sab()!!.read()
        val speed = state.speed
        val lock = locked(OwnApp.SABNZBD)
        val speedRows = if (speed.custom.isNotEmpty()) {
            Ui.row("Speed limit", "Your SABnzbd has its own speed schedule.", setIn(OwnApp.SABNZBD, open))
        } else {
            fun hours(name: String, chosen: Int) = """<select name="$name" aria-label="${if (name == "fullFrom") "From" else "Until"}"${if (lock) " disabled" else ""}>${Ui.options(HOURS.map { "$it" to SabSettings.hour(it) }, "$chosen")}</select>"""
            val scheduled = speed.fullFrom != null && speed.limit != null
            form(OwnApp.SABNZBD, SPEED,
                Ui.row("Speed limit", "Blank for no limit.", """<input type="number" name="limit" min="0" step="0.1" value="${speed.limit?.let(SabSettings::mb).orEmpty()}" placeholder="None" aria-label="Speed limit in MB/s"${if (lock) " disabled" else ""}><span class="quiet">MB/s</span>""") +
                    Ui.row("Full speed at night", "From ${hours("fullFrom", speed.fullFrom ?: NIGHT_FROM)} until ${hours("fullUntil", speed.fullUntil ?: NIGHT_UNTIL)}. Only matters with a limit.", Ui.switch("scheduled", scheduled, "Full speed at night", disabled = lock)),
                applied)
        }
        allowRow(OwnApp.SABNZBD, lock) + speedRows + form(OwnApp.SABNZBD, REMOVE_FAILED, Ui.row("Clear failed downloads", "Removes them each night.", Ui.switch("on", state.removeFailed, "Clear failed downloads", disabled = lock)), applied)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        unread(OwnApp.SABNZBD, e)
    }

    companion object {
        private val log = LoggerFactory.getLogger(AppSettings::class.java)
        const val PROFILE = "profile"
        const val FOLDER = "folder"
        const val SPEED = "speed"
        const val REMOVE_FAILED = "removefailed"
        private val READ = 6.seconds
        private val HOURS = 0..23
        private const val NIGHT_FROM = 1
        private const val NIGHT_UNTIL = 7
        private const val BYTES_PER_MB = 1_000_000.0
    }
}
