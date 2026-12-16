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

/**
 * Relayarr's page with sample data, for pictures of it: run with the test classes on the class path
 * (`relayarr.ConnectPagePictures 8789`), sign in as `admin` with `a long password`, and open `/connect`. Everything it
 * keeps is in a new temporary folder; its code is the same each run, and its certificate check the spec's example.
 */
object ConnectPagePictures {
    @JvmStatic
    fun main(args: Array<String>) {
        val port = args.getOrNull(0)?.toInt() ?: Config.DEFAULT_PORT
        val dir = Files.createTempDirectory("relayarr-pictures")
        val settings = SettingsStore(dir)
        settings.update { it.copy(account = Account.of("admin", "a long password")) }
        val sources = listOf(FakeSource(), FakeSource("films", "movie"))
        val random = SecureRandom.getInstance("SHA1PRNG").apply { setSeed(1L) }
        val pairings = Pairings(StateStore(dir), sources, random = random)
        val connector = Connector(pairings, sources, certificateCheck = "4OYMIQUY", pairingPage = Admin.PAIRING_PAGE)
        val scope = CoroutineScope(SupervisorJob())
        val apps = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })
        val own = OwnApps(emptySet(), dir, apps, Supervisor(scope), "python3", scope = scope)
        val log = relayarr.events.EventLog(dir.resolve("events"))
        val events = relayarr.events.Events(log, relayarr.events.Delivery(log, scope), { emptyList() }, relayarr.source.PathMap(), relayarr.events.Seen(dir))
        val core = Core(Config(mapOf("RELAYARR_DATA" to dir.toString())), null, null, sources, relayarr.setup.Setup(emptyList(), relayarr.setup.SetupMode.PLAN),
            relayarr.events.HistoryCatchUp(emptyList(), events, dir), events, emptyList(), null)
        val admin = Admin(settings, connector, own, emptyMap(), apps, runtime = { core }, setupCode = relayarr.server.SetupCode(dir, "SAMPLE-CODE-2345"))
        embeddedServer(Netty, port = port) { connector(connector, page = false) { with(admin) { routes() } } }.start(wait = true)
    }
}
