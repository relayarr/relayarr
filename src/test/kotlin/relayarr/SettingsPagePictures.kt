package relayarr

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import relayarr.apps.OwnApp
import relayarr.apps.OwnApps
import relayarr.apps.Supervisor
import relayarr.arr.ApiClient
import relayarr.pairing.PairedSource
import relayarr.pairing.Pairing
import relayarr.pairing.Pairings
import relayarr.pairing.StateStore
import relayarr.protocol.PathSpace
import relayarr.popular.ArrSettings
import relayarr.server.Admin
import relayarr.server.Connector
import relayarr.server.connector
import relayarr.settings.Account
import relayarr.settings.AppChoice
import relayarr.settings.SettingsStore
import java.nio.file.Files

/**
 * Relayarr's page with sample apps, for pictures of its Settings tab and app cards: run with the test classes on the
 * class path (`relayarr.SettingsPagePictures 8789`), sign in as `admin` with `a long password`. Its Sonarr is the
 * household's (with a format already on), its Radarr Relayarr's own, its SABnzbd the household's with a speed limit at
 * night; all of them kept in memory ([PopularSettingsTest.FakeArr], [PopularSettingsTest.FakeSab]). The apps open on
 * the ports after it (Sonarr's 2 after it, then Radarr's, Prowlarr's and SABnzbd's).
 *
 * After the port, any of: `folder-waiting` (movies' folder changed to one Couchdog wasn't connected with), `folder-hidden` (nor with the old one), `follows` (with either: a Couchdog that says when its folders change), `locked` (the household's apps not allowed to be changed yet), `refusing` (its Radarr refuses every change), `own-schedule`
 * (its SABnzbd has a speed schedule of its own shape), `own-score` (its Sonarr's x265 format has a score of the household's own), and `sonarr=<address> key=<API key>` for a real Sonarr in
 * place of the sample one, to try opening it through Relayarr.
 */
object SettingsPagePictures {
    @JvmStatic
    fun main(args: Array<String>) {
        val port = args.getOrNull(0)?.toInt() ?: Config.DEFAULT_PORT
        val locked = "locked" in args
        val realSonarr = args.firstOrNull { it.startsWith("sonarr=") }?.substringAfter('=')
        val sonarrUrl = realSonarr ?: "http://sonarr:8989"
        val sonarrKey = args.firstOrNull { it.startsWith("key=") }?.substringAfter('=') ?: "k"
        val dir = Files.createTempDirectory("relayarr-pictures")
        val settings = SettingsStore(dir)
        settings.update {
            it.copy(
                account = Account.of("admin", "a long password"),
                allowed = if (locked) emptySet() else setOf("sonarr", "prowlarr", "sabnzbd"),
                apps = mapOf(
                    "sonarr" to AppChoice(AppChoice.MINE, sonarrUrl, sonarrKey),
                    "radarr" to AppChoice(AppChoice.OWN),
                    "prowlarr" to AppChoice(AppChoice.MINE, "http://prowlarr:9696", "k"),
                    "sabnzbd" to AppChoice(AppChoice.MINE, "http://sabnzbd:8080", "sab-key"),
                ),
            )
        }
        val sonarr = PopularSettingsTest.FakeArr()
        val radarr = PopularSettingsTest.FakeArr().apply {
            addProfile(7, relayarr.setup.ArrRecipe.PROFILE)
            if ("refusing" in args) refuse = "Database is locked"
        }
        val sab = PopularSettingsTest.FakeSab(
            if ("own-schedule" in args) listOf("1 30 2 1234567 pause", "1 0 9 12345 speedlimit 50%", "1 0 18 12345 speedlimit 100%")
            else listOf("1 0 1 1234567 speedlimit 0", "1 0 7 1234567 speedlimit 4M"),
        )
        val apps = HttpClient(MockEngine { request ->
            when (request.url.host) {
                "sabnzbd" -> with(sab) { handle(request) }
                "127.0.0.1" -> with(radarr) { handle(request) }
                else -> with(sonarr) { handle(request) }
            }
        })
        val sonarrHttp = if (realSonarr != null) HttpClient(io.ktor.client.engine.okhttp.OkHttp) else apps
        if (realSonarr == null) runBlocking { ArrSettings(ApiClient(apps, "Sonarr", sonarrUrl, "k"), profileId = { 4 }).changes(ArrSettings.Format.X265, true).forEach { it.run() } }
        if ("own-score" in args) {
            // The household's own score on that format: x265 turned down.
            val p = sonarr.profiles.getValue(4)
            sonarr.profiles[4] = kotlinx.serialization.json.JsonObject(p + ("formatItems" to kotlinx.serialization.json.JsonArray(p["formatItems"].let { it as kotlinx.serialization.json.JsonArray }.map { item ->
                kotlinx.serialization.json.JsonObject((item as kotlinx.serialization.json.JsonObject) + ("score" to kotlinx.serialization.json.JsonPrimitive(-10000)))
            })))
        }
        // "folder-waiting", "folder-hidden": movies' folder changed to one Couchdog, connected here, wasn't connected with.
        val folder = "folder-waiting" in args || "folder-hidden" in args
        val store = StateStore(dir)
        if (folder) {
            val paired = PairedSource("films", "films", "films-1", listOf(if ("folder-hidden" in args) "E:\\Films" else "C:\\Media\\movies"))
            store.save(store.load().copy(pairings = listOf(Pairing("sample", "http://192.0.2.1:8787", null, null, "-", "-", "2026-01-01T00:00:00Z", PathSpace("library", paired.roots), listOf(paired)))))
        }
        val roots = HttpClient(MockEngine { respond("""[{"path":"C:\\Media\\movies"},{"path":"D:\\Movies"}]""", HttpStatusCode.OK, headersOf("Content-Type", "application/json")) })
        val changed = ApiClient(roots, "Radarr", OwnApp.RADARR.url, "k")
        val waiting = relayarr.arr.NewTitles(changed, relayarr.source.PathMap(), "D:\\Movies", without = { Pairings(store, emptyList()).without("films", it) }, follows = { "follows" in args })
        val films = if (folder) relayarr.arr.RadarrFilms(changed, relayarr.source.PathMap(), newTitles = waiting) else FakeSource("films", "movie")
        val sources = listOf(FakeSource(), films)
        val connector = Connector(Pairings(store, sources), sources, pairingPage = Admin.PAIRING_PAGE)
        val scope = CoroutineScope(SupervisorJob())
        val own = OwnApps(setOf(OwnApp.RADARR), dir, apps, Supervisor(scope), "python3", scope = scope)
        val log = relayarr.events.EventLog(dir.resolve("events"))
        val events = relayarr.events.Events(log, relayarr.events.Delivery(log, scope), { emptyList() }, relayarr.source.PathMap(), relayarr.events.Seen(dir))
        val env = mapOf(
            "RELAYARR_DATA" to dir.toString(), "RELAYARR_PORT" to port.toString(), "RELAYARR_HTTPS" to "off",
            "RELAYARR_APPS_PORT" to (port + 2).toString(),
            "SONARR_URL" to sonarrUrl, "SONARR_API_KEY" to sonarrKey, "PROWLARR_URL" to "http://prowlarr:9696", "PROWLARR_API_KEY" to "k",
            "SABNZBD_URL" to "http://sabnzbd:8080", "SABNZBD_API_KEY" to "sab-key",
        )
        val config = Config(env)
        val core = Core(config, ApiClient(sonarrHttp, "Sonarr", sonarrUrl, sonarrKey), ApiClient(apps, "Radarr", OwnApp.RADARR.url, "k"), sources,
            relayarr.setup.Setup(emptyList()), relayarr.events.HistoryCatchUp(emptyList(), events, dir), events, emptyList(), null)
        val admin = Admin(settings, connector, own, env, apps, runtime = { core }, setupCode = relayarr.server.SetupCode(dir, "SAMPLE-CODE-2345"))
        embeddedServer(Netty, applicationEnvironment(), configure = {
            // This computer alone, so no firewall asks about it.
            for (listens in listOf(port) + config.appPorts.values) connector { host = "127.0.0.1"; this.port = listens }
        }) {
            with(admin) { appPorts() }
            connector(connector, page = false) { with(admin) { routes() } }
        }.start(wait = true)
    }
}
