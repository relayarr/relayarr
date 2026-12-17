package relayarr

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import relayarr.apps.OwnApp
import relayarr.apps.OwnApps
import relayarr.apps.Supervisor
import relayarr.arr.ApiClient
import relayarr.pairing.Pairings
import relayarr.pairing.StateStore
import relayarr.popular.ArrSettings
import relayarr.server.Admin
import relayarr.server.Connector
import relayarr.server.connector
import relayarr.settings.Account
import relayarr.settings.AppChoice
import relayarr.settings.SettingsStore
import relayarr.setup.SetupMode
import java.nio.file.Files

/**
 * Relayarr's page with sample apps, for pictures of its Settings tab and app cards: run with the test classes on the
 * class path (`relayarr.SettingsPagePictures 8789`), sign in as `admin` with `a long password`. Its Sonarr is the
 * household's (with a format already on), its Radarr Relayarr's own, its SABnzbd the household's with a speed limit at
 * night; all of them kept in memory ([PopularSettingsTest.FakeArr], [PopularSettingsTest.FakeSab]). After the port, any of:
 * `plan` (RELAYARR_SETUP=plan), `refusing` (its Radarr refuses every change), `own-schedule` (its SABnzbd has a speed
 * schedule of its own shape), `own-score` (its Sonarr's x265 format has a score of the household's own).
 */
object SettingsPagePictures {
    @JvmStatic
    fun main(args: Array<String>) {
        val port = args.getOrNull(0)?.toInt() ?: Config.DEFAULT_PORT
        val mode = if ("plan" in args) SetupMode.PLAN else SetupMode.ADOPT
        val dir = Files.createTempDirectory("relayarr-pictures")
        val settings = SettingsStore(dir)
        settings.update {
            it.copy(
                account = Account.of("admin", "a long password"),
                apps = mapOf(
                    "sonarr" to AppChoice(AppChoice.MINE, "http://sonarr:8989", "k"),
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
        runBlocking { ArrSettings(ApiClient(apps, "Sonarr", "http://sonarr:8989", "k")) { 4 }.changes(ArrSettings.Format.X265, true).forEach { it.run() } }
        if ("own-score" in args) {
            // The household's own score on that format: x265 turned down.
            val p = sonarr.profiles.getValue(4)
            sonarr.profiles[4] = kotlinx.serialization.json.JsonObject(p + ("formatItems" to kotlinx.serialization.json.JsonArray(p["formatItems"].let { it as kotlinx.serialization.json.JsonArray }.map { item ->
                kotlinx.serialization.json.JsonObject((item as kotlinx.serialization.json.JsonObject) + ("score" to kotlinx.serialization.json.JsonPrimitive(-10000)))
            })))
        }
        val sources = listOf(FakeSource(), FakeSource("films", "movie"))
        val connector = Connector(Pairings(StateStore(dir), sources), sources, pairingPage = Admin.PAIRING_PAGE)
        val scope = CoroutineScope(SupervisorJob())
        val own = OwnApps(setOf(OwnApp.RADARR), dir, apps, Supervisor(scope), "python3", scope = scope)
        val log = relayarr.events.EventLog(dir.resolve("events"))
        val events = relayarr.events.Events(log, relayarr.events.Delivery(log, scope), { emptyList() }, relayarr.source.PathMap(), relayarr.events.Seen(dir))
        val env = mapOf("RELAYARR_DATA" to dir.toString(), "RELAYARR_SETUP" to mode.name, "SABNZBD_URL" to "http://sabnzbd:8080", "SABNZBD_API_KEY" to "sab-key")
        val core = Core(Config(env), ApiClient(apps, "Sonarr", "http://sonarr:8989", "k"), ApiClient(apps, "Radarr", OwnApp.RADARR.url, "k"), sources,
            relayarr.setup.Setup(emptyList(), mode), relayarr.events.HistoryCatchUp(emptyList(), events, dir), events, emptyList(), null)
        val admin = Admin(settings, connector, own, env, apps, runtime = { core }, setupCode = relayarr.server.SetupCode(dir, "SAMPLE-CODE-2345"))
        embeddedServer(Netty, port = port) { connector(connector, page = false) { with(admin) { routes() } } }.start(wait = true)
    }
}
