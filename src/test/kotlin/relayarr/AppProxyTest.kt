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
import kotlinx.coroutines.async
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
        val loginCount = java.util.concurrent.atomic.AtomicInteger()
        val logins: Int get() = loginCount.get()
        /** Its login answering this instead (an app starting, a proxy in front of it): null for its login as it is. */
        @Volatile var loginAnswers: HttpStatusCode? = null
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
                    loginCount.incrementAndGet()
                    loginAnswers?.let { return@post call.respondText("Service Unavailable", status = it) }
                    // Slow enough that requests at once would meet each other here.
                    kotlinx.coroutines.delay(50)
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
            // Relayarr's own certificate, over HTTPS: trusted here, as Couchdog trusts it by its check.
            engine {
                config {
                    val trustAll = object : javax.net.ssl.X509TrustManager {
                        override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) = Unit
                        override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) = Unit
                        override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = emptyArray()
                    }
                    val ssl = javax.net.ssl.SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustAll), java.security.SecureRandom()) }
                    sslSocketFactory(ssl.socketFactory, trustAll)
                    hostnameVerifier { _, _ -> true }
                }
            }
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

    private fun relayarr(
        sonarr: FakeSonarr?,
        ownApps: Set<OwnApp> = emptySet(),
        dataDir: Path? = null,
        appsPort: String? = null,
        https: Boolean = false,
        appsHttpsPort: String? = null,
        block: suspend Relayarr.() -> Unit,
    ) {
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
        // Its page, then the apps' plain ports, Couchdog's HTTPS, and the apps' HTTPS ports.
        val first = freePorts(10)
        val env = buildMap {
            put("RELAYARR_DATA", dir.toString()); put("RELAYARR_SETUP", SetupMode.ADOPT.name); put("RELAYARR_HOST", "127.0.0.1")
            put("RELAYARR_PORT", first.toString()); put("RELAYARR_APPS_PORT", appsPort ?: (first + 1).toString())
            if (https) {
                put("RELAYARR_HTTPS_PORT", (first + 5).toString()); put("RELAYARR_PUBLISH_HTTPS", "${first + 5}:${first + 5}")
                put("RELAYARR_APPS_HTTPS_PORT", appsHttpsPort ?: (first + 6).toString())
            } else {
                put("RELAYARR_HTTPS", "off")
            }
            if (OwnApp.SONARR in ownApps) { put("SONARR_URL", OwnApp.SONARR.url); put("SONARR_API_KEY", own.key(OwnApp.SONARR)) } else { put("SONARR_URL", url!!); put("SONARR_API_KEY", "k") }
        }
        val config = Config(env)
        val core = Core(config, ApiClient(http, "Sonarr", env.getValue("SONARR_URL"), "k"), null, sources, relayarr.setup.Setup(emptyList(), SetupMode.ADOPT),
            relayarr.events.HistoryCatchUp(emptyList(), events, dir), events, emptyList(), null)
        val admin = Admin(settings, connector, own, env, http, runtime = { core }, setupCode = relayarr.server.SetupCode(dir, "TEST-CODE-2345"))
        // Relayarr's own listeners and routes, as Main sets them up.
        val tls = if (https) relayarr.pairing.Tls(dir) else null
        val server = embeddedServer(Netty, applicationEnvironment(), configure = { listeners(config, tls) }) { serve(admin, connector) }.start(wait = false)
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

    @Test
    fun `an app that doesn't answer its login keeps the saved password, and says it didn't answer`() = relayarr(FakeSonarr()) {
        val sonarr = fake!!
        signIn()
        post("/app-sign-in/sonarr", "username" to "them", "password" to "their password", "save" to "on")
        for (status in listOf(HttpStatusCode.ServiceUnavailable, HttpStatusCode.BadGateway, HttpStatusCode.NotFound, HttpStatusCode.InternalServerError)) {
            sonarr.loginAnswers = status
            signIn()
            val r = get("$sonarrAt/", open())
            assertEquals(HttpStatusCode.BadGateway, r.status, "$status")
            assertTrue("Sonarr didn't answer as it should (it answered HTTP ${status.value}): it may be starting or updating." in r.bodyAsText(), r.bodyAsText())
            assertEquals("their password", logins.get("sonarr", sonarr.origin)?.password, "kept through $status")
        }
        // And typed on the form, it's said as not answering, not as a wrong password.
        val typed = post("/app-sign-in/sonarr", "username" to "them", "password" to "their password")
        assertEquals(HttpStatusCode.BadGateway, typed.status)
        assertTrue("didn&#39;t answer as it should" in typed.bodyAsText() || "didn't answer as it should" in typed.bodyAsText())
        sonarr.loginAnswers = null
        signIn()
        assertEquals(HttpStatusCode.OK, get("$sonarrAt/", open()).status, "back, it signs in with the password it kept")
    }

    @Test
    fun `requests at once on a new session sign in once, under one lock`() = relayarr(FakeSonarr()) {
        val sonarr = fake!!
        signIn()
        post("/app-sign-in/sonarr", "username" to "them", "password" to "their password", "save" to "on")
        signIn()
        val app = open()
        val before = sonarr.logins
        val answers = kotlinx.coroutines.coroutineScope { val scope = this
            (1..20).map { scope.async(kotlinx.coroutines.Dispatchers.IO) { get("$sonarrAt/initialize.json", app, accept = "application/json").status } }.map { it.await() }
        }
        assertTrue(answers.all { it == HttpStatusCode.OK }, "$answers")
        assertEquals(1, sonarr.logins - before, "one sign-in for them all")
        // A wrong saved password, tried by requests at once: turned down once, never once each.
        sonarr.password = "changed"
        signIn()
        val app2 = open()
        val tried = sonarr.logins
        kotlinx.coroutines.coroutineScope { val scope = this
            (1..10).map { scope.async(kotlinx.coroutines.Dispatchers.IO) { get("$sonarrAt/initialize.json", app2, accept = "application/json").status } }.map { it.await() }
        }
        assertEquals(1, sonarr.logins - tried, "the refused password tried once")
        assertNull(logins.get("sonarr", sonarr.origin))
    }

    @Test
    fun `a request target that isn't a path of this host's is refused, never sent on with the app's sign-in`() = relayarr(FakeSonarr()) {
        val sonarr = fake!!
        signIn()
        post("/app-sign-in/sonarr", "username" to "them", "password" to "their password")
        val app = open()
        get("$sonarrAt/", app)
        val seen = sonarr.seen.size
        for (target in listOf("@evil.example/x", "http://evil.example/x", "//evil.example/x")) {
            val status = java.net.Socket("127.0.0.1", apps).use { socket ->
                socket.getOutputStream().write("GET $target HTTP/1.1\r\nHost: 127.0.0.1:$apps\r\nCookie: ${AppProxy.cookieOf(OwnApp.SONARR)}=$app\r\nConnection: close\r\n\r\n".toByteArray())
                socket.getInputStream().bufferedReader().readLine()
            }
            assertTrue(status.startsWith("HTTP/1.1 400"), "$target: $status")
        }
        assertEquals(seen, sonarr.seen.size, "Sonarr was asked nothing more")
        // A query with a bare key passes as it is.
        get("$sonarrAt/initialize.json?abc&t=5", app, accept = "application/json")
        assertTrue(sonarr.seen.last().startsWith("GET initialize.json?abc=&t=5") || sonarr.seen.last().startsWith("GET initialize.json?abc&t=5"), sonarr.seen.last())
    }

    @Test
    fun `another port of this host may link to an app's port but not fetch from it`() = relayarr(FakeSonarr()) {
        signIn()
        post("/app-sign-in/sonarr", "username" to "them", "password" to "their password")
        val app = open()
        suspend fun fetch(site: String, mode: String) = client.get("$sonarrAt/initialize.json") {
            header("Cookie", "${AppProxy.cookieOf(OwnApp.SONARR)}=$app"); header("Sec-Fetch-Site", site); header("Sec-Fetch-Mode", mode)
        }.status
        assertEquals(HttpStatusCode.Forbidden, fetch("same-site", "cors"))
        assertEquals(HttpStatusCode.Forbidden, fetch("same-site", "no-cors"))
        assertEquals(HttpStatusCode.Forbidden, fetch("cross-site", "no-cors"))
        assertEquals(HttpStatusCode.OK, fetch("same-origin", "cors"))
        assertEquals(HttpStatusCode.OK, fetch("same-site", "navigate"), "a link from Relayarr's page")
        // Relayarr's Open fetched from elsewhere hands out nothing: it goes to Your apps.
        val opened = client.get("$pageAt/open/sonarr") { header("Cookie", "${Admin.COOKIE}=$cookie"); header("Sec-Fetch-Site", "same-site"); header("Sec-Fetch-Mode", "no-cors") }
        assertEquals("/apps", opened.headers["Location"])
        // Nor framed from there: a frame's load is a navigation, but not a page's.
        suspend fun framed(dest: String) = client.get("$sonarrAt/") {
            header("Cookie", "${AppProxy.cookieOf(OwnApp.SONARR)}=$app"); header("Sec-Fetch-Site", "same-site"); header("Sec-Fetch-Mode", "navigate"); header("Sec-Fetch-Dest", dest)
        }
        assertEquals(HttpStatusCode.Forbidden, framed("iframe").status)
        assertEquals(HttpStatusCode.Forbidden, framed("frame").status)
        val page = framed("document")
        assertEquals(HttpStatusCode.OK, page.status)
        // And every answer on an app's port says it's framed by itself alone, Relayarr's own included.
        assertEquals("SAMEORIGIN", page.headers["X-Frame-Options"])
        assertEquals("frame-ancestors 'self'", page.headers["Content-Security-Policy"])
        val own = get("$sonarrAt/")
        assertEquals("SAMEORIGIN", own.headers["X-Frame-Options"], "Relayarr's redirect too")
        assertEquals("frame-ancestors 'self'", own.headers["Content-Security-Policy"])
    }

    @Test
    fun `a Relayarr session that ends, by a new password, ends the app port's too`() = relayarr(FakeSonarr()) {
        signIn()
        post("/app-sign-in/sonarr", "username" to "them", "password" to "their password")
        val app = open()
        assertEquals(HttpStatusCode.OK, get("$sonarrAt/", app).status)
        settings.update { it.copy(account = Account.of("me", "a new password")) }
        assertEquals("$pageAt/open/sonarr", get("$sonarrAt/", app).headers["Location"])
    }

    @Test
    fun `over HTTPS the app opens on its HTTPS port with a Secure cookie, and never on a plain one`() = relayarr(FakeSonarr(), https = true) {
        signIn()
        post("/app-sign-in/sonarr", "username" to "them", "password" to "their password")
        val handover = get("https://127.0.0.1:${page + 5}/open/sonarr").headers["Location"]!!
        assertTrue(handover.startsWith("https://127.0.0.1:${page + 6}${AppProxy.ENTER}?token="), handover)
        val entered = get(handover)
        val set = entered.headers.getAll("Set-Cookie")!!.single()
        assertTrue("Secure" in set && "SameSite=Strict" in set, set)
        val app = set.substringAfter('=').substringBefore(';')
        assertEquals("<html>Sonarr's own page</html>", get("https://127.0.0.1:${page + 6}/", app).bodyAsText())
        // From the plain page, its plain port.
        assertTrue(get("$pageAt/open/sonarr").headers["Location"]!!.startsWith("$sonarrAt${AppProxy.ENTER}"))
    }

    @Test
    fun `with the apps' HTTPS ports off, a page reached over HTTPS says so rather than open them over plain HTTP`() = relayarr(FakeSonarr(), https = true, appsHttpsPort = "off") {
        signIn()
        assertEquals("/apps", get("https://127.0.0.1:${page + 5}/open/sonarr").headers["Location"])
        val card = get("https://127.0.0.1:${page + 5}/apps").bodyAsText().substringAfter("data-app=\"sonarr\"").substringBefore("</section>")
        assertTrue("Over HTTPS, Relayarr opens Sonarr only over HTTPS" in card && "/open/sonarr" !in card, card)
        assertTrue("/open/sonarr" in get("$pageAt/apps").bodyAsText(), "over plain HTTP, its plain port")
    }

    @Test
    fun `Open links to the apps' ports as published, and a published range that doesn't match is warned of`() {
        val config = Config(mapOf("RELAYARR_PUBLISH_APPS" to "18791-18794:8791-8794", "RELAYARR_PUBLISH_APPS_HTTPS" to "127.0.0.1:28795-28798:8795-8798"))
        assertEquals(18791, config.appPortsPublished[OwnApp.SONARR])
        assertEquals(18794, config.appPortsPublished[OwnApp.SABNZBD])
        assertEquals(28796, config.appHttpsPortsPublished[OwnApp.RADARR])
        assertEquals(8791, Config(emptyMap()).appPortsPublished[OwnApp.SONARR])
        val moved = Config(mapOf("RELAYARR_APPS_PORT" to "9791", "RELAYARR_PUBLISH_APPS" to "8791-8794:8791-8794")).portsSaid()
        assertTrue(moved.any { it.first && "RELAYARR_PUBLISH_APPS publishes container ports from 8791, but the apps' pages listen from 9791" in it.second }, "$moved")
    }

    @Test
    fun `after a restart the app's port sends the browser back through Open, which takes it as the navigation it is`() = relayarr(FakeSonarr()) {
        signIn()
        post("/app-sign-in/sonarr", "username" to "them", "password" to "their password", "save" to "on")
        open()
        // Relayarr restarted: its app port sessions were in memory, so the tab's cookie is one it doesn't know.
        suspend fun navigate(url: String, appCookie: String? = null) = client.get(url) {
            header("Cookie", listOfNotNull("${Admin.COOKIE}=$cookie", appCookie?.let { "${AppProxy.cookieOf(OwnApp.SONARR)}=$it" }).joinToString("; "))
            header("Accept", "text/html"); header("Sec-Fetch-Site", "same-site"); header("Sec-Fetch-Mode", "navigate"); header("Sec-Fetch-Dest", "document")
        }
        val back = navigate("$sonarrAt/", appCookie = "from-before-the-restart").headers["Location"]!!
        assertEquals("$pageAt/open/sonarr", back)
        // The chain went through the app's port, so Open sees same-site: a navigation, so it opens.
        val handover = navigate(back).headers["Location"]!!
        assertTrue(handover.startsWith("$sonarrAt${AppProxy.ENTER}?token="), handover)
        val entered = navigate(handover)
        val app = entered.headers.getAll("Set-Cookie")!!.single().substringAfter('=').substringBefore(';')
        assertEquals("<html>Sonarr's own page</html>", navigate("$sonarrAt/", app).bodyAsText())
        // A token used up (a slow first load) goes back through Open the same way.
        assertEquals("$pageAt/open/sonarr", navigate(handover).headers["Location"])
    }

    @Test
    fun `Relayarr's own app turning its sign-in down is tried once for requests at once`() {
        val free = runCatching { java.net.ServerSocket(OwnApp.SONARR.port, 1, java.net.InetAddress.getByName("127.0.0.1")).close() }.isSuccess
        org.junit.Assume.assumeTrue("port ${OwnApp.SONARR.port} is free", free)
        // A Sonarr whose account isn't the one Relayarr made for it.
        val sonarr = FakeSonarr(port = OwnApp.SONARR.port, password = "not the one Relayarr made", username = OwnApps.USERNAME)
        relayarr(sonarr, ownApps = setOf(OwnApp.SONARR)) {
            signIn()
            val app = open()
            val answers = kotlinx.coroutines.coroutineScope { val scope = this
                (1..10).map { scope.async(kotlinx.coroutines.Dispatchers.IO) { get("$sonarrAt/initialize.json", app, accept = "application/json").status } }.map { it.await() }
            }
            assertTrue(answers.all { it == HttpStatusCode.Unauthorized }, "$answers")
            assertEquals(1, sonarr.logins, "one try, its answer shared")
        }
    }
}
