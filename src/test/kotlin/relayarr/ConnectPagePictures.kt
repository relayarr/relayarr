package relayarr

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import relayarr.apps.OwnApps
import relayarr.apps.Supervisor
import relayarr.pairing.Pairings
import relayarr.pairing.StateStore
import relayarr.server.Admin
import relayarr.server.Connector
import relayarr.server.connector
import relayarr.settings.Account
import relayarr.settings.SettingsStore
import java.nio.file.Files
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking

/**
 * Relayarr's page with sample data, for pictures of it: run with the test classes on the class path
 * (`relayarr.ConnectPagePictures 8789`), sign in as `admin` with `a long password`, and open `/connect`. Everything it
 * keeps is in a new temporary folder; its code is the same each run, and its certificate check the spec's example.
 *
 * After the port, any of: `first-run` (nobody's sign-in yet: start at `/welcome?code=SAMPLE-CODE-2345`, and walk the steps),
 * `found` (the installer found a Sonarr and a SABnzbd, without its API key), `couchdog` (one on this computer, to open) and
 * `ending` (the code's last two minutes).
 */
object ConnectPagePictures {
    @JvmStatic
    fun main(args: Array<String>) {
        val port = args.getOrNull(0)?.toInt() ?: Config.DEFAULT_PORT
        val dir = Files.createTempDirectory("relayarr-pictures")
        val settings = SettingsStore(dir)
        if ("first-run" !in args) settings.update { it.copy(account = Account.of("admin", "a long password")) }
        val sources = listOf(FakeSource(), FakeSource("films", "movie"))
        var ahead = Duration.ZERO
        val clock = object : Clock() {
            override fun getZone() = ZoneOffset.UTC
            override fun withZone(zone: ZoneId?) = this
            override fun instant(): Instant = Instant.now().plus(ahead)
        }
        val random = SecureRandom.getInstance("SHA1PRNG").apply { setSeed(1L) }
        val pairings = Pairings(StateStore(dir), sources, random = random, clock = clock)
        val connector = Connector(pairings, sources, certificateCheck = "4OYMIQUY", pairingPage = Admin.PAIRING_PAGE, clock = clock)
        if ("ending" in args) { runBlocking { pairings.currentCode() }; ahead = Duration.ofMinutes(8).plusSeconds(30) }
        val scope = CoroutineScope(SupervisorJob())
        val apps = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })
        val own = OwnApps(emptySet(), dir, apps, Supervisor(scope), "python3", scope = scope)
        val log = relayarr.events.EventLog(dir.resolve("events"))
        val events = relayarr.events.Events(log, relayarr.events.Delivery(log, scope), { emptyList() }, relayarr.source.PathMap(), relayarr.events.Seen(dir))
        val core = Core(Config(mapOf("RELAYARR_DATA" to dir.toString())), null, null, sources, relayarr.setup.Setup(emptyList()),
            relayarr.events.HistoryCatchUp(emptyList(), events, dir), events, emptyList(), null)
        val env = if ("found" in args) mapOf("SONARR_URL" to "http://localhost:8989", "SONARR_API_KEY" to "k", "SABNZBD_URL" to "http://localhost:8080") else emptyMap()
        val here = relayarr.pairing.CouchdogHere.Found(8787, settingUp = false).takeIf { "couchdog" in args }
        val admin = Admin(settings, connector, own, env, apps, runtime = { core }, platform = Admin.Platform.WINDOWS, setupCode = relayarr.server.SetupCode(dir, "SAMPLE-CODE-2345"),
            couchdogHere = { here }, homeAddress = { "192.0.2.7" })
        // This computer alone, so no firewall asks about it.
        embeddedServer(Netty, port = port, host = "127.0.0.1") { connector(connector, page = false) { with(admin) { routes() } } }.start(wait = true)
    }
}
