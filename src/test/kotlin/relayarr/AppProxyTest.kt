package relayarr

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.formUrlEncode
import io.ktor.http.parameters
import io.ktor.server.application.install
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.request.receiveParameters
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import relayarr.apps.OwnApp
import relayarr.apps.OwnApps
import relayarr.apps.Supervisor
import relayarr.arr.ApiClient
import relayarr.pairing.Pairings
import relayarr.pairing.StateStore
import relayarr.server.Admin
import relayarr.server.AppProxy
import relayarr.server.Connector
import relayarr.server.connector
import relayarr.settings.Account
import relayarr.settings.AppChoice
import relayarr.settings.AppLogins
import relayarr.settings.SettingsStore
import relayarr.setup.SetupMode
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The apps' own pages opened through Relayarr, each on a port of its own: entered only by the handover from Relayarr's
 * page, signed in to the app by Relayarr, WebSockets included. Relayarr and a fake Sonarr both really listen.
 */
class AppProxyTest {
    /**
     * A Sonarr as far as its pages go, really listening, at its URL base [base]: its page needs its sign-in cookie
     * (else it sends the browser to its login), its forms login takes [password], and its SignalR WebSocket echoes.
     */
    private class FakeSonarr(val base: String = "", port: Int = 0, var password: String = "their password", val username: String = "them") {
        val seen = CopyOnWriteArrayList<String>()
        var logins = 0
        lateinit var origin: String
        private fun authed(cookie: String?) = cookie?.split(";")?.map { it.trim() }?.contains("SonarrAuth=ok") == true
        val server: EmbeddedServer<*, *> = embeddedServer(Netty, port = port, host = "127.0.0.1") {
            install(WebSockets)
            routing {
                get("$base/") {
                    seen += "GET / cookie=${call.request.headers["Cookie"]}"
                    if (!authed(call.request.headers["Cookie"])) return@get call.respondRedirect("$origin$base/login?returnUrl=$base/")
                    call.respondText("<html>Sonarr's own page</html>", ContentType.Text.Html)
                }
                post("$base/login") {
                    logins++
                    val form = call.receiveParameters()
                    if (form["username"] == username && form["password"] == password) {
                        call.response.header("Set-Cookie", "SonarrAuth=ok; Path=$base/; HttpOnly")
                        call.respondRedirect("$base/")
                    } else {
                        call.respondRedirect("$base/login?returnUrl=$base/&loginFailed=true")
                    }
                }
                get("$base/initialize.json") {
                    seen += "GET initialize.json?${call.request.queryParameters.formUrlEncode()} cookie=${call.request.headers["Cookie"]}"
                    call.respondText("""{"urlBase":"$base"}""", ContentType.Application.Json)
                }
                post("$base/api/v3/command") {
                    seen += "POST command ${call.receiveText()} cookie=${call.request.headers["Cookie"]}"
                    call.respondText("""{"id":1}""", ContentType.Application.Json, HttpStatusCode.Created)
                }
                get("$base/somewhere") { call.respondRedirect("$origin$base/elsewhere?x=1") }
                webSocket("$base/signalr/messages") {
                    seen += "WS cookie=${call.request.headers["Cookie"]} query=${call.request.queryParameters["id"]}"
                    if (!authed(call.request.headers["Cookie"])) return@webSocket close(io.ktor.websocket.CloseReason(io.ktor.websocket.CloseReason.Codes.VIOLATED_POLICY, "no"))
                    for (frame in incoming) if (frame is Frame.Text) send(Frame.Text("sonarr heard: " + frame.readText()))
                }
            }
        }.also { s ->
            s.start(wait = false)
            origin = "http://127.0.0.1:" + runBlocking { s.engine.resolvedConnectors().first().port }
        }
    }

    private val stops = mutableListOf<() -> Unit>()

    @AfterTest
    fun stop() = stops.forEach { it() }

    /** Relayarr as it runs: its page on [page], each app on its own port from [apps], and a browser's requests to them. */
    private inner class Relayarr(val page: Int, val apps: Int, val settings: SettingsStore, val dir: Path, val fake: FakeSonarr?) {
        val client = HttpClient(OkHttp) {
            followRedirects = false
            install(io.ktor.client.plugins.websocket.WebSockets)
        }
        var cookie: String? = null
        val pageAt = "http://127.0.0.1:$page"
        val sonarrAt = "http://127.0.0.1:$apps"
        val logins get() = AppLogins(dir)

        fun signIn() { cookie = settings.newSession() }

        suspend fun get(url: String, appCookie: String? = null, accept: String = "text/html"): HttpResponse = client.get(url) {
            header("Cookie", listOfNotNull(cookie?.let { "${Admin.COOKIE}=$it" }, appCookie?.let { "${AppProxy.cookieOf(OwnApp.SONARR)}=$it" }).joinToString("; "))
            header("Accept", accept)
        }

        suspend fun post(path: String, vararg fields: Pair<String, String>): HttpResponse =
            client.submitForm(pageAt + path, parameters { fields.forEach { (k, v) -> append(k, v) } }) {
                header("Cookie", "${Admin.COOKIE}=$cookie")
                header("Origin", pageAt)
            }

        /** "Open Sonarr" on Relayarr's page, then the handover on Sonarr's port: the cookie of Sonarr's port. */
        suspend fun open(): String {
            val handover = get("$pageAt/open/sonarr").headers["Location"]!!
            assertTrue(handover.startsWith("$sonarrAt${AppProxy.ENTER}?token="), handover)
            val entered = get(handover)
            val set = entered.headers.getAll("Set-Cookie")!!.single { it.startsWith(AppProxy.cookieOf(OwnApp.SONARR) + "=") }
            assertTrue("HttpOnly" in set && "SameSite=Strict" in set && "Path=/" in set, set)
            return set.substringAfter('=').substringBefore(';')
        }
    }

    private fun freePorts(count: Int): Int {
        repeat(50) {
            val first = (20000..60000).random()
            val ok = (first until first + count).all { p -> runCatching { java.net.ServerSocket(p, 1, java.net.InetAddress.getByName("127.0.0.1")).close() }.isSuccess }
            if (ok) return first
        }
        error("no free ports")
    }

    private fun relayarr(sonarr: FakeSonarr?, ownApps: Set<OwnApp> = emptySet(), dataDir: Path? = null, appsPort: String? = null, block: suspend Relayarr.() -> Unit) {
        sonarr?.let { s -> stops += { s.server.stop(0, 0) } }
        val dir = dataDir ?: Files.createTempDirectory("relayarr-proxy")
        val settings = SettingsStore(dir)
        val url = sonarr?.let { it.origin + it.base }
        settings.update { it.copy(account = Account.of("me", "a long password"), apps = if (OwnApp.SONARR in ownApps) mapOf("sonarr" to AppChoice(AppChoice.OWN)) else mapOf("sonarr" to AppChoice(AppChoice.MINE, url, "k"))) }
        val sources = listOf(FakeSource())
        val connector = Connector(Pairings(StateStore(dir), sources), sources, pairingPage = Admin.PAIRING_PAGE)
        val scope = CoroutineScope(SupervisorJob())
        val http = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })
        val own = OwnApps(ownApps, dir, http, Supervisor(scope), "python3", scope = scope)
        val log = relayarr.events.EventLog(dir.resolve("events"))
        val events = relayarr.events.Events(log, relayarr.events.Delivery(log, scope), { emptyList() }, relayarr.source.PathMap(), relayarr.events.Seen(dir))
        val first = freePorts(5)
        val env = buildMap {
            put("RELAYARR_DATA", dir.toString()); put("RELAYARR_SETUP", SetupMode.ADOPT.name); put("RELAYARR_HTTPS", "off")
            put("RELAYARR_PORT", first.toString()); put("RELAYARR_APPS_PORT", appsPort ?: (first + 1).toString())
            if (OwnApp.SONARR in ownApps) { put("SONARR_URL", OwnApp.SONARR.url); put("SONARR_API_KEY", own.key(OwnApp.SONARR)) } else { put("SONARR_URL", url!!); put("SONARR_API_KEY", "k") }
        }
        val config = Config(env)
        val core = Core(config, ApiClient(http, "Sonarr", env.getValue("SONARR_URL"), "k"), null, sources, relayarr.setup.Setup(emptyList(), SetupMode.ADOPT),
            relayarr.events.HistoryCatchUp(emptyList(), events, dir), events, emptyList(), null)
        val admin = Admin(settings, connector, own, env, http, runtime = { core }, setupCode = relayarr.server.SetupCode(dir, "TEST-CODE-2345"))
        val server = embeddedServer(Netty, applicationEnvironment(), configure = {
            connector { port = first; host = "127.0.0.1" }
            for (p in config.appPorts.values) connector { port = p; host = "127.0.0.1" }
        }) {
            with(admin) { appPorts() }
            connector(connector, page = false) { with(admin) { routes() } }
        }.start(wait = false)
        stops += { server.stop(0, 0) }
        runBlocking { Relayarr(first, first + 1, settings, dir, sonarr).block() }
    }

    @Test
    fun `the apps open on ports of their own, from the first after Relayarr's page, over HTTPS too while it's on`() {
        assertEquals(mapOf(OwnApp.SONARR to 8791, OwnApp.RADARR to 8792, OwnApp.PROWLARR to 8793, OwnApp.SABNZBD to 8794), Config(emptyMap()).appPorts)
        assertEquals(mapOf(OwnApp.SONARR to 8795, OwnApp.RADARR to 8796, OwnApp.PROWLARR to 8797, OwnApp.SABNZBD to 8798), Config(emptyMap()).appHttpsPorts)
        assertEquals(emptyMap(), Config(mapOf("RELAYARR_HTTPS" to "off")).appHttpsPorts, "HTTPS off: none")
        assertEquals(9100, Config(mapOf("RELAYARR_APPS_PORT" to "9100")).appPorts[OwnApp.SONARR])
        assertEquals(9103, Config(mapOf("RELAYARR_APPS_PORT" to "9100")).appPorts[OwnApp.SABNZBD])
        assertEquals(emptyMap(), Config(mapOf("RELAYARR_APPS_PORT" to "off")).appPorts)
        kotlin.test.assertFailsWith<IllegalStateException> { Config(mapOf("RELAYARR_APPS_PORT" to "sonarr")) }
        assertTrue(Config(emptyMap()).portsSaid().any { "Sonarr 8791, Radarr 8792, Prowlarr 8793, SABnzbd 8794 over plain HTTP; Sonarr 8795" in it.second })
    }

    @Test
    fun `Relayarr's own cookie is never a sign-in on an app's port, and signed out of Relayarr nothing opens`() = relayarr(FakeSonarr()) {
        val sonarr = fake!!
        assertEquals("/sign-in", get("$pageAt/open/sonarr").headers["Location"], "signed out: sign in first")
        signIn()
        // Cookies ignore ports: Relayarr's reaches Sonarr's port too, and opens nothing there.
        assertEquals("$pageAt/open/sonarr", get("$sonarrAt/").headers["Location"])
        assertEquals(HttpStatusCode.Unauthorized, get("$sonarrAt/initialize.json", accept = "application/json").status)
        assertEquals(HttpStatusCode.Unauthorized, get("$sonarrAt/signalr/messages?id=1", accept = "*/*").status)
        // A handover token is used once, and only on its own app's port.
        val handover = get("$pageAt/open/sonarr").headers["Location"]!!
        assertNotNull(get(handover).headers["Set-Cookie"])
        assertNull(get(handover).headers["Set-Cookie"], "used once")
        assertEquals("$pageAt/open/sonarr", get(handover).headers["Location"])
        assertEquals("$pageAt/open/sonarr", get("$sonarrAt${AppProxy.ENTER}?token=made-up").headers["Location"])
        assertTrue(sonarr.seen.isEmpty(), "Sonarr was never asked: ${sonarr.seen}")
    }

    @Test
    fun `the first time Relayarr asks for the household's app's sign-in on its own page, keeps it for the session, and the app's cookie stays with Relayarr`() = relayarr(FakeSonarr()) {
        val sonarr = fake!!
        signIn()
        val app = open()
        val asked = get("$sonarrAt/", app).headers["Location"]
        assertEquals("$pageAt/app-sign-in/sonarr", asked)
        val form = get(asked!!).bodyAsText()
        assertTrue("Sign in to Sonarr" in form && "name=\"save\"" in form)
        assertTrue("If you change Sonarr's password, the saved one stops working: Relayarr asks again here, and you enter the new one." in form)

        val wrong = post("/app-sign-in/sonarr", "username" to "them", "password" to "nope")
        assertEquals(HttpStatusCode.Unauthorized, wrong.status)
        assertTrue("Sonarr turned down that username and password." in wrong.bodyAsText())
        assertEquals("/open/sonarr", post("/app-sign-in/sonarr", "username" to "them", "password" to "their password").headers["Location"])
        assertNull(logins.get("sonarr", sonarr.origin), "not saved: this session only")

        val opened = get("$sonarrAt/", app)
        assertEquals(HttpStatusCode.OK, opened.status)
        assertEquals("<html>Sonarr's own page</html>", opened.bodyAsText())
        assertNull(opened.headers["Set-Cookie"], "the app's cookie is never handed to the browser")
        assertEquals("GET / cookie=SonarrAuth=ok", sonarr.seen.last(), "only the app's own cookie, never Relayarr's or its port's")

        // Signing out of Relayarr ends the app port's session too.
        post("/sign-out")
        assertEquals("$pageAt/open/sonarr", get("$sonarrAt/", app).headers["Location"])
    }

    @Test
    fun `a saved password signs in by itself, is forgotten on Your apps, and one the app turns down is forgotten and asked for again`() = relayarr(FakeSonarr()) {
        val sonarr = fake!!
        signIn()
        post("/app-sign-in/sonarr", "username" to "them", "password" to "their password", "save" to "on")
        assertEquals("their password", logins.get("sonarr", sonarr.origin)?.password)
        assertNull(logins.get("sonarr", "http://elsewhere:8989"), "kept only for that address")
        val apps = get("$pageAt/apps").bodyAsText()
        val card = apps.substringAfter("data-app=\"sonarr\"").substringBefore("</section>")
        assertTrue("""href="/open/sonarr"""" in card && "Relayarr signs in with your saved password." in card, card)
        assertTrue("their password" !in apps, "never shown again")

        signIn()
        assertEquals(HttpStatusCode.OK, get("$sonarrAt/", open()).status, "a new session signs in by itself")

        // Sonarr's password changed: the saved one is turned down, forgotten, and asked for again.
        sonarr.password = "a new one"
        signIn()
        val asked = get("$sonarrAt/", open()).headers["Location"]!!
        assertEquals("$pageAt/app-sign-in/sonarr?refused=1", asked)
        assertTrue("turned down the password Relayarr had for it" in get(asked).bodyAsText())
        assertNull(logins.get("sonarr", sonarr.origin))

        post("/app-sign-in/sonarr", "username" to "them", "password" to "a new one", "save" to "on")
        assertNotNull(logins.get("sonarr", sonarr.origin))
        assertEquals("/apps?forgot=sonarr", post("/apps/forget-password", "app" to "sonarr").headers["Location"])
        assertNull(logins.get("sonarr", sonarr.origin))
        assertTrue("Relayarr forgot Sonarr&#39;s saved password." in get("$pageAt/apps?forgot=sonarr").bodyAsText())
        assertEquals("$pageAt/app-sign-in/sonarr", get("$sonarrAt/", open()).headers["Location"], "forgotten for this session too")
    }

    @Test
    fun `requests pass through as they are, redirects come back on the app's port, and each port is its own origin`() = relayarr(FakeSonarr()) {
        val sonarr = fake!!
        signIn()
        post("/app-sign-in/sonarr", "username" to "them", "password" to "their password")
        val app = open()
        assertEquals("""{"urlBase":""}""", get("$sonarrAt/initialize.json?t=5&a=b%20c", app, accept = "application/json").bodyAsText())
        assertTrue(sonarr.seen.any { it.startsWith("GET initialize.json?t=5&a=b+c cookie=SonarrAuth=ok") }, "${sonarr.seen}")
        suspend fun command(origin: String) = client.post("$sonarrAt/api/v3/command") {
            header("Cookie", "${Admin.COOKIE}=$cookie; ${AppProxy.cookieOf(OwnApp.SONARR)}=$app")
            header("Origin", origin)
            contentType(ContentType.Application.Json)
            setBody("""{"name":"RefreshSeries"}""")
        }
        assertEquals(HttpStatusCode.Created, command(sonarrAt).status, "from Sonarr's own page")
        assertTrue(sonarr.seen.contains("""POST command {"name":"RefreshSeries"} cookie=SonarrAuth=ok"""), "${sonarr.seen}")
        assertEquals(HttpStatusCode.Forbidden, command(pageAt).status, "from Relayarr's page: another origin")
        assertEquals(HttpStatusCode.Forbidden, command("http://evil.example").status)
        assertEquals("/elsewhere?x=1", get("$sonarrAt/somewhere", app).headers["Location"], "the app's own address made the app port's")
        // And the other way: Sonarr's page posting to Relayarr's is another origin, refused.
        val forged = client.submitForm("$pageAt/settings/name", parameters { append("name", "Hijacked") }) {
            header("Cookie", "${Admin.COOKIE}=$cookie")
            header("Origin", sonarrAt)
        }
        assertEquals(HttpStatusCode.Forbidden, forged.status)
        assertTrue(settings.get().name == null)
    }

    @Test
    fun `Sonarr's SignalR WebSocket works on its port, with the app's sign-in, from its own page only`() = relayarr(FakeSonarr()) {
        val sonarr = fake!!
        signIn()
        post("/app-sign-in/sonarr", "username" to "them", "password" to "their password")
        val app = open()
        var heard: String? = null
        client.webSocket("ws://127.0.0.1:$apps/signalr/messages?id=abc", request = {
            header("Cookie", "${Admin.COOKIE}=$cookie; ${AppProxy.cookieOf(OwnApp.SONARR)}=$app")
            header("Origin", sonarrAt)
        }) {
            send(Frame.Text("""{"protocol":"json","version":1}"""))
            heard = (incoming.receive() as Frame.Text).readText()
        }
        assertEquals("""sonarr heard: {"protocol":"json","version":1}""", heard)
        assertTrue(sonarr.seen.contains("WS cookie=SonarrAuth=ok query=abc"), "${sonarr.seen}")
        val fromElsewhere = runCatching {
            client.webSocket("ws://127.0.0.1:$apps/signalr/messages?id=abc", request = {
                header("Cookie", "${AppProxy.cookieOf(OwnApp.SONARR)}=$app")
                header("Origin", pageAt)
            }) { incoming.receive() }
        }
        assertTrue(fromElsewhere.isFailure, "another origin's WebSocket is refused")
    }

    @Test
    fun `a household app at a URL base of its own opens as it is, nothing about it changed`() = relayarr(FakeSonarr(base = "/sonarr")) {
        val sonarr = fake!!
        signIn()
        post("/app-sign-in/sonarr", "username" to "them", "password" to "their password")
        val handover = get("$pageAt/open/sonarr").headers["Location"]!!
        val entered = get(handover)
        assertEquals("/sonarr/", entered.headers["Location"], "opened at its own base")
        val app = entered.headers.getAll("Set-Cookie")!!.single().substringAfter('=').substringBefore(';')
        assertEquals("<html>Sonarr's own page</html>", get("$sonarrAt/sonarr/", app).bodyAsText())
        assertEquals(1, sonarr.logins)
    }

    @Test
    fun `with no ports for the apps, there's nothing to open`() = relayarr(FakeSonarr(), appsPort = "off") {
        signIn()
        assertFalse("/open/sonarr" in get("$pageAt/apps").bodyAsText())
        assertEquals("/apps", get("$pageAt/open/sonarr").headers["Location"])
    }

    @Test
    fun `an app Relayarr runs is signed in to with the sign-in Relayarr made, and its login is never seen`() {
        // Relayarr's own Sonarr listens at its own port: tried only where that port is free here.
        val free = runCatching { java.net.ServerSocket(OwnApp.SONARR.port, 1, java.net.InetAddress.getByName("127.0.0.1")).close() }.isSuccess
        org.junit.Assume.assumeTrue("port ${OwnApp.SONARR.port} is free", free)
        val dir = Files.createTempDirectory("relayarr-own-password")
        val password = OwnApps(setOf(OwnApp.SONARR), dir, HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) }), Supervisor(CoroutineScope(SupervisorJob())), "python3").password(OwnApp.SONARR)
        val sonarr = FakeSonarr(port = OwnApp.SONARR.port, password = password, username = OwnApps.USERNAME)
        relayarr(sonarr, ownApps = setOf(OwnApp.SONARR), dataDir = dir) {
            signIn()
            val opened = get("$sonarrAt/", open())
            assertEquals(HttpStatusCode.OK, opened.status, opened.headers["Location"])
            assertEquals("<html>Sonarr's own page</html>", opened.bodyAsText())
            assertEquals(1, sonarr.logins)
        }
    }
}
