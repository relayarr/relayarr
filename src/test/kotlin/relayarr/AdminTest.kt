package relayarr

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import relayarr.apps.OwnApp
import relayarr.apps.OwnApps
import relayarr.apps.Supervisor
import relayarr.pairing.Pairings
import relayarr.pairing.StateStore
import relayarr.server.Admin
import relayarr.server.Connector
import relayarr.server.connector
import relayarr.settings.AppChoice
import relayarr.settings.IndexerSettings
import relayarr.settings.Settings
import relayarr.settings.SettingsStore
import relayarr.settings.UsenetSettings
import relayarr.update.linuxCommand
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Relayarr's own page: the account, signing in, the apps' choices, Setup and Connect, and the settings behind them. */
class AdminTest {
    private companion object {
        const val CODE = "TEST-CODE-2345"
    }

    private class Page(val client: HttpClient, val settings: SettingsStore, val connector: Connector, val dir: Path, val admin: Admin) {
        var cookie: String? = null

        /** `POST /setup.json`, as a script sends it: no cookie, no Origin. */
        suspend fun setUp(body: String): HttpResponse = client.post("/setup.json") {
            header("Content-Type", "application/json")
            setBody(body)
        }

        suspend fun get(path: String): HttpResponse = client.get(path) { cookie?.let { header("Cookie", "${Admin.COOKIE}=$it") } }

        /** Making the account sends the setup code, as the installer's link does, unless a test says otherwise. */
        suspend fun post(path: String, vararg fields: Pair<String, String>, origin: String? = null): HttpResponse =
            client.submitForm(path, parameters {
                fields.forEach { (k, v) -> append(k, v) }
                if (path == "/welcome" && fields.none { it.first == "code" }) append("code", CODE)
            }) {
                cookie?.let { header("Cookie", "${Admin.COOKIE}=$it") }
                origin?.let { header("Origin", it) }
            }.also { r -> r.headers.getAll("Set-Cookie")?.firstOrNull { it.startsWith(Admin.COOKIE + "=") }?.let { cookie = it.substringAfter('=').substringBefore(';').ifEmpty { null } } }
    }

    private fun withPage(
        env: Map<String, String> = emptyMap(),
        platform: Admin.Platform = Admin.Platform.CONTAINER,
        apps: HttpClient = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) }),
        setup: relayarr.setup.Setup = relayarr.setup.Setup(emptyList()),
        retry: () -> Unit = {},
        release: ReleaseCheck.Release? = null,
        certificateCheck: String? = null,
        run: Set<OwnApp> = emptySet(),
        recheck: suspend () -> Unit = {},
        couchdogHere: relayarr.pairing.CouchdogHere.Found? = null,
        homeAddress: String? = null,
        block: suspend Page.() -> Unit,
    ) = testApplication {
        val dir = Files.createTempDirectory("relayarr-page")
        val settings = SettingsStore(dir)
        val sources = listOf(FakeSource())
        val pairings = Pairings(StateStore(dir), sources)
        val connector = Connector(pairings, sources, certificateCheck, pairingPage = Admin.PAIRING_PAGE)
        val scope = CoroutineScope(SupervisorJob())
        val own = OwnApps(run, dir, apps, Supervisor(scope), "python3", scope = scope)
        val events = eventsOf(dir)
        val core = Core(Config(env + ("RELAYARR_DATA" to dir.toString())), null, null, sources, setup,
            relayarr.events.HistoryCatchUp(emptyList(), events, dir), events, emptyList(), null)
        val admin = Admin(settings, connector, own, env, apps, runtime = { core }, platform = platform, setupCode = relayarr.server.SetupCode(dir, CODE), retry = retry, recheck = recheck,
            release = { release }, couchdogHere = { host -> couchdogHere?.takeIf { relayarr.pairing.CouchdogHere.isThisComputer(host, { listOf(java.net.InetAddress.getByName("192.0.2.7")) }, { listOf("den-pc") }) } }, homeAddress = { homeAddress }, releaseCheckOn = { settings.get().releaseCheck ?: true })
        application { connector(connector, page = false) { with(admin) { routes() } } }
        // No following redirects: where each answer sends the browser is what's checked.
        Page(createClient { followRedirects = false }, settings, connector, dir, admin).block()
    }

    private fun eventsOf(dir: Path): relayarr.events.Events {
        val log = relayarr.events.EventLog(dir.resolve("events"))
        val delivery = relayarr.events.Delivery(log, CoroutineScope(SupervisorJob()))
        return relayarr.events.Events(log, delivery, { emptyList() }, relayarr.source.PathMap(), relayarr.events.Seen(dir))
    }

    @Test
    fun `settings stand for an environment, each one given on the page winning`() {
        val env = mapOf("RELAYARR_RUN" to "all", "SONARR_URL" to "http://sonarr:8989", "SONARR_API_KEY" to "theirs", "INDEXER" to "NZBgeek", "INDEXER_API_KEY" to "old")
        val settings = Settings(
            name = "Basement",
            apps = mapOf("sonarr" to AppChoice(AppChoice.MINE, "http://nas:8989", "k1"), "radarr" to AppChoice(AppChoice.OWN, "http://was:7878", "k2")),
            usenet = UsenetSettings("news.example.com", 563, true, "me", "pw", 20),
            indexers = listOf(IndexerSettings("NZBgeek", "new"), IndexerSettings("Generic Newznab", "g", "https://ix.example")),
        )
        val config = Config(settings.asEnv(env))
        assertEquals("Basement", config.name)
        assertEquals(setOf(OwnApp.RADARR, OwnApp.PROWLARR, OwnApp.SABNZBD), config.run, "Sonarr is theirs now; the rest as before")
        assertEquals("http://nas:8989", config.sonarr?.url)
        assertNull(config.radarr, "Relayarr's own Radarr: given by Relayarr, never the address it had before")
        assertEquals("news.example.com", config.usenet?.host)
        assertEquals(20, config.usenet?.connections)
        assertEquals(listOf("NZBgeek" to "new", "Generic Newznab" to "g"), config.indexers.map { it.name to it.apiKey })
        assertEquals("https://ix.example", config.indexers[1].url)
        // Nothing set on the page: the environment as it is.
        assertEquals(Config(env).run, Config(Settings().asEnv(env)).run)
        assertEquals("Relayarr", Config(emptyMap()).name)
        assertEquals("x".repeat(40), Config(mapOf("RELAYARR_NAME" to "x".repeat(50))).name, "at most 40")
        // An app found whose key couldn't be read: not used until it's given, and said.
        val keyless = Config(mapOf("SONARR_URL" to "http://sonarr:8989"))
        assertNull(keyless.sonarr)
        assertEquals(listOf(OwnApp.SONARR), keyless.keyless)
    }

    @Test
    fun `settings are kept owner-only, read again when the file changes beside it, and told when they change`() {
        val dir = Files.createTempDirectory("relayarr-settings")
        val store = SettingsStore(dir)
        val told = mutableListOf<Settings>()
        store.onChange = { told += it }
        store.update { it.copy(name = "One") }
        assertEquals("One", SettingsStore(dir).get().name)
        if (!System.getProperty("os.name").startsWith("Windows")) {
            assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve("settings.json"))))
        }
        // reset-password, run beside the running Relayarr, writes the file: read again, and told.
        Thread.sleep(20)
        ResetPassword(SettingsStore(dir)).apply("admin", "a long password")
        Files.setLastModifiedTime(dir.resolve("settings.json"), java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 1000))
        assertEquals("admin", store.get().account?.username)
        assertTrue(store.get().account!!.matches("a long password"))
        assertFalse(store.get().account!!.matches("another password"))
        assertEquals(listOf("One", "One"), told.map { it.name })
        assertTrue(told.last().account != null)
        // Signing in and out changes nothing Relayarr runs on: not told.
        val token = store.newSession()
        store.signOut(token)
        assertEquals(2, told.size)
    }

    private fun HttpResponse.to(): String? = headers["Location"]

    /** Spec 5, "So it can be checked": the digits of [code] in [page]'s text, with only tags or whitespace between them, and no digit right before or after. */
    private fun assertShowsCode(page: String, code: String) {
        val between = """(?:\s|<[^>]*>)*"""
        val shown = Regex("""(?<!\d)""" + code.toList().joinToString(between) + """(?!\d)""")
        assertTrue(shown.containsMatchIn(page), "the page doesn't show the code $code as text: $page")
    }

    /** One app's row on the home page. */
    private fun row(page: String, app: String) = page.substringAfter("<div class=\"approw\" data-app=\"$app\">").substringBefore("<div class=\"approw\"").substringBefore("</section>")

    /** The household's apps, all answering: Sonarr, Radarr and Prowlarr their version, SABnzbd its own; nothing at "nothing". */
    private val answering = HttpClient(MockEngine { request ->
        if (request.url.host == "nothing") throw java.io.IOException("no route")
        respond("""{"version":"4.0.20.3014","queue":{}}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
    })

    @Test
    fun `the first visit makes the account, which then signs in, and nothing else opens without it`() = withPage {
        assertEquals("/welcome", get("/").to())
        assertEquals("/welcome", get("/connect").to(), "no page before the account")
        assertTrue("Create your sign-in" in get("/welcome?code=$CODE").bodyAsText(), "from the installer's link: the form")
        // The page's own rule and its own words on a short password, never the browser's bubble (no validation of its own).
        val form = get("/welcome?code=$CODE").bodyAsText()
        assertTrue("<form method=\"post\" class=\"stack\" novalidate>" in form && "minlength" !in form)
        assertTrue("Step 1 of 5 · Sign-in" in form, "the first run's steps")
        // Any password but an empty one; what's wrong is said under its field.
        val empty = post("/welcome", "username" to "me", "password" to "", "confirm" to "")
        assertEquals(HttpStatusCode.BadRequest, empty.status)
        assertTrue("<small class=\"error\">Enter a password.</small>" in empty.bodyAsText())
        assertTrue("<small class=\"error\">Choose a username.</small>" in post("/welcome", "username" to "", "password" to "pw", "confirm" to "pw").bodyAsText())
        assertTrue("aren&#39;t the same" in post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "another one!").bodyAsText())
        assertEquals(null, relayarr.settings.Passwords.problem("pw", "pw"), "a short password does")
        val made = post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
        assertEquals("/apps", made.to())
        assertTrue(cookie != null, "signed in at once")
        val setCookie = made.headers.getAll("Set-Cookie")!!.first { it.startsWith(Admin.COOKIE) }
        assertTrue("HttpOnly" in setCookie && "SameSite=Strict" in setCookie, setCookie)
        assertEquals(HttpStatusCode.OK, get("/apps").status)
        // Made once: a second welcome can't replace it.
        val first = cookie
        cookie = null
        assertEquals("/", post("/welcome", "username" to "thief", "password" to "a long password", "confirm" to "a long password").to())
        assertEquals("me", settings.get().account?.username)
        assertEquals("/sign-in", get("/apps").to())
        assertEquals(HttpStatusCode.Unauthorized, post("/sign-in", "username" to "me", "password" to "wrong password").status)
        assertEquals("/", post("/sign-in", "username" to "Me", "password" to "a long password").to(), "the username's case doesn't matter")
        assertEquals(HttpStatusCode.OK, get("/connect").status)
        assertTrue(first != cookie)
        post("/sign-out")
        assertEquals("/sign-in", get("/connect").to(), "signed out")
    }

    @Test
    fun `the first run walks its five steps to the home page, which opens from then on`() = withPage(apps = answering) {
        post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
        assertEquals(false, settings.get().firstRunDone)
        assertEquals("/apps", get("/").to())
        assertEquals("/setup", post("/apps", "sonarr.mode" to "own", "radarr.mode" to "own", "prowlarr.mode" to "own", "sabnzbd.mode" to "own").to())
        val downloads = get("/setup").bodyAsText()
        assertTrue("Step 3 of 5 · Usenet" in downloads && "href=\"/apps\">Back</a>" in downloads, downloads)
        assertEquals("/connect", post("/setup", "usenet.host" to "news.example.com", "usenet.port" to "563", "usenet.connections" to "20", "indexers" to "1", "indexer.name" to "NZBgeek", "indexer.apiKey" to "k").to())
        val connect = get("/connect").bodyAsText()
        assertTrue("Step 4 of 5 · Couchdog" in connect && "href=\"/quick\">Continue</a>" in connect, connect)
        assertTrue("In Couchdog, go to <b>You › This Couchdog › Sources</b>. Choose <b>Add a source</b>, then <b>" in connect && "<b>Add content sources</b> page" in connect, connect)
        val quick = get("/quick").bodyAsText()
        assertTrue("Step 5 of 5 · Quick settings" in quick && "action=\"/quick/done\"" in quick, quick)
        assertEquals("/", post("/quick/done").to())
        assertEquals(true, settings.get().firstRunDone)
        val home = get("/")
        assertEquals(HttpStatusCode.OK, home.status)
        val page = home.bodyAsText()
        assertTrue(listOf("id=\"apps\"", "id=\"couchdog\"", "id=\"quick\"", "id=\"relayarr\"").all { it in page }, page)
        assertTrue("Step " !in page && "Not connected" in page)
        // An install from before the first run's steps counts as done.
        settings.update { it.copy(firstRunDone = null) }
        assertEquals(HttpStatusCode.OK, get("/").status)
        // Disconnect, with nothing connected, changes nothing, and says it's done.
        assertEquals("/?saved=disconnected#couchdog", post("/couchdog/disconnect").to())
        assertTrue("Disconnected. Couchdog no longer gets shows and movies from here." in get("/?saved=disconnected").bodyAsText())
    }

    @Test
    fun `the Usenet step can be skipped, by its button or by leaving something blank, and either says what that leaves`() = withPage(apps = answering) {
        post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
        post("/apps", "sonarr.mode" to "own", "radarr.mode" to "own", "prowlarr.mode" to "own", "sabnzbd.mode" to "own")
        val said = "can't download anything until you add a Usenet provider and an indexer."
        val step = get("/setup").bodyAsText()
        assertTrue("Skip for now" in step && "Save and continue" in step && said in step && "You need two accounts on other websites. They usually cost money." in step, step)
        assertTrue("action=\"/setup/later\"" in step, "a form of its own, so Enter still saves")
        // The button: what was typed is not kept.
        assertEquals("/connect?saved=later", post("/setup/later").to())
        assertNull(settings.get().usenet)
        val later = get("/connect?saved=later").bodyAsText()
        assertTrue(said in later.replace("&#39;", "'"), later)
        // Next with nothing given does the same, and says so.
        assertEquals("/connect?saved=later", post("/setup", "usenet.host" to "", "usenet.port" to "563").to())
        // With a provider alone, only the indexer's missing; with both, no notice.
        assertEquals("/connect?saved=later", post("/setup", "usenet.host" to "news.example.com", "usenet.port" to "563").to())
        assertTrue("Relayarr can&#39;t download anything until you add an indexer." in get("/connect?saved=later").bodyAsText())
        assertEquals("/connect", post("/setup", "usenet.host" to "news.example.com", "usenet.port" to "563", "indexers" to "1", "indexer.name" to "NZBgeek", "indexer.apiKey" to "k").to())
        assertTrue("can't download anything" !in get("/connect?saved=later").bodyAsText(), "nothing's missing")
    }

    @Test
    fun `the Usenet step asks only for an indexer, and can be skipped, when only Prowlarr is Relayarr's`() = withPage(run = setOf(OwnApp.PROWLARR)) {
        post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
        post("/apps", "sonarr.mode" to "own", "radarr.mode" to "own", "prowlarr.mode" to "own", "sabnzbd.mode" to "mine")
        val step = get("/setup").bodyAsText()
        assertTrue("Skip for now" in step && "action=\"/setup/later\"" in step && "Indexers" in step, step)
        assertTrue("You need an account on another website." in step && "Compare indexers" in step && "Compare providers" !in step, step)
    }

    @Test
    fun `a bad folder mapping doesn't stop Relayarr, and its home page says which value it ignored and why`() =
        withPage(env = mapOf("RELAYARR_PATHS" to "/tv=/data/tv,movies=/data/movies")) {
            post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
            settings.update { it.copy(firstRunDone = true) }
            val page = get("/").bodyAsText()
            assertTrue("couldn&#39;t be read, so it&#39;s ignored" in page || "couldn't be read, so it's ignored" in page, page)
            assertFalse("RELAYARR_" in page, "names no variable")
            assertTrue("movies=/data/movies" in page && ("isn&#39;t /app/folder=/couchdog/folder" in page || "isn't /app/folder=/couchdog/folder" in page), page)
        }

    @Test
    fun `the home page says what Relayarr's SABnzbd and Prowlarr still need before anything downloads, until it's given`() =
        withPage(run = setOf(OwnApp.SABNZBD, OwnApp.PROWLARR)) {
            post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
            settings.update { it.copy(firstRunDone = true) }
            val before = get("/").bodyAsText()
            assertTrue("Can&#39;t download anything yet. Add a Usenet provider." in before, before)
            assertTrue("Can&#39;t find anything to download yet. Add an indexer." in before)
            assertTrue("href=\"/setup\">Add provider</a>" in before)
            // Saved without its API key, it isn't one Prowlarr can search: said as the Connect page does.
            settings.update { it.copy(indexers = listOf(IndexerSettings("NZBgeek", ""))) }
            val keyless = get("/").bodyAsText()
            assertTrue("Enter the API key for NZBgeek." in keyless && "NZBgeek (needs its API key)" in keyless && "Add an indexer." !in keyless, keyless)
            settings.update { it.copy(usenet = UsenetSettings("news.example.com", 563, true, "me", "pw", 20), indexers = listOf(IndexerSettings("NZBgeek", "k"))) }
            val after = get("/").bodyAsText()
            assertFalse("Add provider" in after || "Add indexer" in after, after)
        }

    @Test
    fun `opening the home page reads the apps again first, at most every 30 seconds`() {
        var rechecks = 0
        withPage(recheck = { rechecks++ }) {
            post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
            settings.update { it.copy(firstRunDone = true) }
            assertEquals(HttpStatusCode.OK, get("/").status)
            assertEquals(1, rechecks)
            get("/")
            assertEquals(1, rechecks, "not again so soon")
        }
    }

    @Test
    fun `the home page has no such banner where the household's own SABnzbd and Prowlarr do the downloading`() = withPage {
        post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
        settings.update { it.copy(firstRunDone = true) }
        val page = get("/").bodyAsText()
        assertFalse("no Usenet provider yet" in page || "no indexers yet" in page, page)
    }

    @Test
    fun `the password is changed on its own page, from the home page's Relayarr section`() = withPage {
        post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
        settings.update { it.copy(firstRunDone = true) }
        assertTrue("href=\"/settings/password\">Change</a>" in get("/").bodyAsText())
        assertTrue("Signed in as <b>me</b>" in get("/settings/password").bodyAsText())
        val wrong = post("/settings/password", "current" to "wrong", "password" to "a newer password", "confirm" to "a newer password")
        assertEquals(HttpStatusCode.BadRequest, wrong.status)
        assertTrue("Your current password isn&#39;t right." in wrong.bodyAsText())
        assertEquals("/?saved=password#relayarr", post("/settings/password", "current" to "a long password", "password" to "a newer password", "confirm" to "a newer password").to())
        assertTrue("Password changed." in get("/?saved=password").bodyAsText())
    }

    @Test
    fun `signing in slows down after five wrong tries in a minute`() = withPage {
        post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
        cookie = null
        repeat(5) { assertEquals(HttpStatusCode.Unauthorized, post("/sign-in", "username" to "me", "password" to "guess $it").status) }
        assertEquals(HttpStatusCode.TooManyRequests, post("/sign-in", "username" to "me", "password" to "a long password").status)
    }

    @Test
    fun `a form from another site is refused`() = withPage {
        val refused = post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password", origin = "http://evil.example")
        assertEquals(HttpStatusCode.Forbidden, refused.status)
        assertNull(settings.get().account)
        // A browser on the page sends its own origin, or none (the test client sends no Host to compare it with).
        post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
        assertEquals(HttpStatusCode.Forbidden, post("/settings/name", "name" to "Hijacked", origin = "http://evil.example").status)
        assertNull(settings.get().name)
    }

    @Test
    fun `forgot password says how, for where Relayarr runs, and only that`() {
        withPage {
            post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
            cookie = null
            val page = get("/sign-in").bodyAsText()
            assertTrue("docker compose exec relayarr relayarr reset-password" in page)
            assertTrue("Start menu" !in page)
            assertTrue("Copy" in page)
        }
        withPage(platform = Admin.Platform.LINUX_COMMAND) {
            val asked = get("/welcome").bodyAsText()
            assertTrue(linuxCommand("link") in asked && "docker compose" !in asked, asked)
            post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
            cookie = null
            val page = get("/sign-in").bodyAsText()
            assertTrue(linuxCommand("reset-password") in page && "docker compose" !in page, page)
        }
        withPage(platform = Admin.Platform.WINDOWS) {
            post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
            cookie = null
            val page = get("/sign-in").bodyAsText()
            assertTrue("Open the Start menu and choose Relayarr › Reset password" in page)
            assertTrue("docker" !in page)
        }
        withPage(platform = Admin.Platform.MAC) {
            post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
            cookie = null
            val page = get("/sign-in").bodyAsText()
            assertTrue("install-mac.sh | sh -s -- reset-password" in page)
            assertTrue("docker" !in page && "Start menu" !in page)
        }
    }

    @Test
    fun `your apps are preset from what the installer found, Continue tests the household's own, and saving keeps each choice`() = withPage(
        env = mapOf("SONARR_URL" to "http://sonarr:8989", "SONARR_API_KEY" to "found", "SONARR_FOUND" to "Docker container sonarr"),
        apps = answering,
    ) {
        post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
        val page = get("/apps").bodyAsText()
        assertTrue("Found at sonarr:8989</div>" in page, page)
        assertTrue("Step 2 of 5 · Apps" in page)
        assertTrue("Not found on this computer" in page)
        assertTrue("""value="mine" checked>I have one""" in page.substringAfter("data-app=\"sonarr\"").substringBefore("data-app=\"radarr\""), "found: I have one")
        assertTrue("""value="own" checked>Install it""" in page.substringAfter("data-app=\"radarr\"").substringBefore("data-app=\"prowlarr\""), "not found: Install it")
        assertTrue("found" !in page.substringAfter("name=\"sonarr.apiKey\"").substringBefore(">"), "the key is never shown")
        // One of the household's that doesn't answer: the step stays, said why, and nothing is saved.
        val blocked = post("/apps", "sonarr.mode" to "mine", "sonarr.url" to "http://sonarr:8989", "radarr.mode" to "mine", "radarr.url" to "http://nothing:7878", "radarr.apiKey" to "k")
        assertEquals(HttpStatusCode.BadRequest, blocked.status)
        assertTrue("Can&#39;t use your Radarr yet. Check its address and API key, or choose Install it." in blocked.bodyAsText(), blocked.bodyAsText())
        assertEquals(emptyMap(), settings.get().apps)
        val saved = post(
            "/apps",
            "sonarr.mode" to "mine", "sonarr.url" to "http://sonarr:8989/", "sonarr.apiKey" to "",
            "radarr.mode" to "own", "prowlarr.mode" to "own", "sabnzbd.mode" to "mine", "sabnzbd.url" to "http://sab:8080", "sabnzbd.apiKey" to "sabkey",
        )
        assertEquals("/setup", saved.to(), "Relayarr installs Prowlarr: the downloads step is next")
        val apps = settings.get().apps
        assertEquals(AppChoice(AppChoice.MINE, "http://sonarr:8989", "found"), apps["sonarr"], "a blank key keeps the one found")
        assertEquals(AppChoice.OWN, apps["radarr"]?.mode)
        assertEquals(AppChoice(AppChoice.MINE, "http://sab:8080", "sabkey"), apps["sabnzbd"])
        // Switched to Relayarr's own: the household's address and key are kept, to copy its setup from.
        post("/apps", "sabnzbd.mode" to "own")
        assertEquals(AppChoice(AppChoice.OWN, "http://sab:8080", "sabkey"), settings.get().apps["sabnzbd"])
        assertEquals("/connect", get("/").to(), "in the first run, once the apps are chosen: the Couchdog step")
        // With none of the downloading apps Relayarr's own, the downloads step is skipped.
        assertEquals("/connect", post("/apps", "prowlarr.mode" to "mine", "prowlarr.url" to "http://prowlarr:9696", "prowlarr.apiKey" to "k", "sabnzbd.mode" to "mine").to())
        // After the first run, Save goes home.
        settings.update { it.copy(firstRunDone = true) }
        assertEquals("/?saved=apps", post("/apps", "radarr.mode" to "own").to())
        assertTrue("Step " !in get("/apps").bodyAsText(), "no steps once the first run is done")
    }



    @Test
    fun `setup keeps the provider and indexers, a blank password or key keeping the one saved`() = withPage {
        post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
        post("/setup", "usenet.host" to "news.example.com", "usenet.port" to "563", "usenet.ssl" to "on", "usenet.username" to "me", "usenet.password" to "pw",
            "usenet.connections" to "20", "indexers" to "1", "indexer.name" to "NZBgeek", "indexer.apiKey" to "k1", "indexer.url" to "")
        post("/setup", "usenet.host" to "news.example.com", "usenet.port" to "563", "usenet.username" to "me", "usenet.password" to "", "usenet.connections" to "500",
            "indexers" to "1", "indexer.name" to "NZBgeek", "indexer.apiKey" to "", "indexer.url" to "",
            "indexer.name" to "Generic Newznab", "indexer.apiKey" to "k2", "indexer.url" to "https://ix.example")
        val s = settings.get()
        assertEquals(UsenetSettings("news.example.com", 563, false, "me", "pw", 100), s.usenet, "SSL off as unticked; connections at most 100; the password kept")
        assertEquals(listOf(IndexerSettings("NZBgeek", "k1"), IndexerSettings("Generic Newznab", "k2", "https://ix.example")), s.indexers)
        val page = get("/setup").bodyAsText()
        assertTrue("pw" !in page.substringAfter("<main").replace("password", ""), "never shown again")
        assertTrue("k1" !in page && "k2" !in page)
    }

    @Test
    fun `a saved key or password is never sent to an address it wasn't saved for, and the page asks for one`() = withPage(apps = answering) {
        post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
        // An app of one's own: its key, then a new address with the key left blank.
        post("/apps", "sonarr.mode" to "mine", "sonarr.url" to "http://sonarr:8989", "sonarr.apiKey" to "sonarr-key")
        post("/apps", "sonarr.mode" to "mine", "sonarr.url" to "http://sonarr:8989", "sonarr.apiKey" to "")
        assertEquals("sonarr-key", settings.get().apps["sonarr"]?.apiKey, "kept for the same address")
        val moved = post("/apps", "sonarr.mode" to "mine", "sonarr.url" to "http://elsewhere:8989", "sonarr.apiKey" to "")
        assertEquals(HttpStatusCode.BadRequest, moved.status, "not taken to the new one, so there's no key to test with")
        assertTrue("Enter Sonarr&#39;s API key." in moved.bodyAsText())
        assertEquals("http://sonarr:8989", settings.get().apps["sonarr"]?.url)
        // The provider's password and an indexer's key, the same way.
        post("/setup", "usenet.host" to "news.example.com", "usenet.port" to "563", "usenet.username" to "me", "usenet.password" to "pw", "usenet.connections" to "20",
            "indexers" to "1", "indexer.name" to "Generic Newznab", "indexer.apiKey" to "k", "indexer.url" to "https://ix.example")
        post("/setup", "usenet.host" to "news.other.example", "usenet.port" to "563", "usenet.username" to "me", "usenet.password" to "", "usenet.connections" to "20",
            "indexers" to "1", "indexer.name" to "Generic Newznab", "indexer.apiKey" to "", "indexer.url" to "https://other.example")
        val s = settings.get()
        assertEquals(null, s.usenet?.password)
        assertEquals(listOf(IndexerSettings("Generic Newznab", "", "https://other.example")), s.indexers)
        assertEquals("[]", s.asEnv(emptyMap())["RELAYARR_INDEXERS"], "one waiting for its key isn't given to Prowlarr")
    }

    @Test
    fun `a newer Relayarr shows on its page with its link, and looking for one can be turned off`() = withPage(
        release = ReleaseCheck.Release("0.2.0", "https://github.com/relayarr/relayarr/releases/tag/v0.2.0"),
    ) {
        post("/welcome", "username" to "me", "password" to "pw", "confirm" to "pw")
        settings.update { it.copy(firstRunDone = true) }
        val page = get("/").bodyAsText()
        assertTrue("0.2.0 is available. <a href=\"https://github.com/relayarr/relayarr/releases/tag/v0.2.0\">What's new</a>" in page, page.substringAfter("id=\"relayarr\""))
        assertTrue("aria-label=\"Look for updates\" checked" in page, "on unless turned off")
        assertEquals("/#relayarr", post("/settings/releases").to())
        assertEquals(false, settings.get().releaseCheck)
        assertTrue("aria-label=\"Look for updates\" checked" !in get("/").bodyAsText())
        post("/settings/releases", "releaseCheck" to "on")
        assertEquals(true, settings.get().releaseCheck)
        assertEquals("/#relayarr", get("/settings").to(), "the old Settings tab is the home page's Relayarr section")
    }

    @Test
    fun `the setup page explains providers and indexers, with neutral links, and tests each box apart`() = withPage(
        apps = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) }),
    ) {
        post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
        val page = get("/setup").bodyAsText()
        // Neither of Relayarr's own apps runs here: nothing to give, said in each box.
        assertTrue("Your own SABnzbd downloads for Relayarr" in page)
        val test = post("/setup/test-usenet", "host" to "", "port" to "563")
        assertEquals("""{"ok":false,"said":"Enter the server's address first."}""", test.bodyAsText())
        assertTrue("Choose the indexer first." in post("/setup/test-indexer", "name" to "").bodyAsText())
        assertTrue("Can't test NZBgeek until Prowlarr is running." in post("/setup/test-indexer", "name" to "NZBgeek", "apiKey" to "k").bodyAsText())
    }

    @Test
    fun `a household's app is tested by its key, and said plainly when it turns it down`() = withPage(
        apps = HttpClient(MockEngine { request ->
            when (request.headers["X-Api-Key"]) {
                "good" -> respond("""{"version":"4.0.20.3014"}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
                else -> respond("", HttpStatusCode.Unauthorized)
            }
        }),
    ) {
        post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
        assertEquals("""{"ok":true,"said":"Connected to Sonarr 4.0.20.3014."}""", post("/apps/test", "app" to "sonarr", "url" to "http://sonarr:8989", "apiKey" to "good").bodyAsText())
        assertTrue("Sonarr didn't accept the API key. It's in Sonarr under Settings › General › Security › API Key." in post("/apps/test", "app" to "sonarr", "url" to "http://sonarr:8989", "apiKey" to "bad").bodyAsText())
        assertTrue("Enter the whole address, like http://192.168.1.20:8989." in post("/apps/test", "app" to "sonarr", "url" to "sonarr:8989", "apiKey" to "good").bodyAsText())
    }

    @Test
    fun `connect shows the code behind the sign-in, and the name is set in settings, at most 40 characters`() = withPage {
        post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
        val code = connector.pairings.currentCode().first
        val page = get("/connect").bodyAsText()
        assertShowsCode(page, code)
        assertTrue("This Couchdog › Sources" in page)
        cookie = null
        assertTrue("<span>${code.take(3)}</span>" !in get("/connect").bodyAsText(), "never without signing in")
        post("/sign-in", "username" to "me", "password" to "a long password")
        assertEquals(HttpStatusCode.BadRequest, post("/settings/name", "name" to "x".repeat(41)).status)
        post("/settings/name", "name" to "Basement")
        assertEquals("Basement", settings.get().name)
        // A new password signs everyone else out.
        val before = cookie
        assertEquals(HttpStatusCode.BadRequest, post("/settings/password", "current" to "wrong", "password" to "a newer password", "confirm" to "a newer password").status)
        post("/settings/password", "current" to "a long password", "password" to "a newer password", "confirm" to "a newer password")
        assertTrue(settings.get().account!!.matches("a newer password"))
        val mine = cookie
        cookie = before
        assertEquals("/sign-in", get("/connect").to())
        cookie = mine
        assertEquals(HttpStatusCode.OK, get("/connect").status)
    }

    @Test
    fun `the handshake's pairing page is Connect, showing the code as text to who signs in, and sending anyone else to sign in`() = withPage(certificateCheck = "4OYMIQUY", homeAddress = "192.0.2.7") {
        val handshake = client.get("/couchdog/source").bodyAsText()
        Schemas.check("handshake.json", handshake)
        val pairing = kotlinx.serialization.json.Json.parseToJsonElement(handshake).let { it as kotlinx.serialization.json.JsonObject }["pairing"].toString()
        assertEquals("""{"page":"/connect","said":"Sign in to Relayarr's page. The pairing code is under Couchdog."}""", pairing)
        post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
        val code = connector.pairings.currentCode().first
        val page = get("/connect").bodyAsText()
        // In the page as text, not only drawn by its script (spec 5: only tags and whitespace between its digits, no digit beside it);
        // its dash is drawn, not text.
        assertShowsCode(page, code)
        assertTrue("""<span>${code.take(3)}</span><span class="code-dash" aria-hidden="true"></span><span>${code.drop(3)}</span>""" in page, page)
        assertTrue("data-minutes hidden>" in page, "how long it lasts, only near its end")
        // With HTTPS on, the certificate's check beside it (spec §5, step 1). The conformance kit can't sign in to see any of this.
        assertTrue("Make sure it's <b class=\"mono\">4OYMIQUY</b>" in page, page)
        // After the first run, the code is on the home page, and Connect goes there.
        settings.update { it.copy(firstRunDone = true) }
        assertEquals("/#couchdog", get("/connect").to())
        val home = get("/").bodyAsText()
        assertShowsCode(home, code)
        assertTrue("""<span class="code-dash" aria-hidden="true"></span>""" in home, home)
        cookie = null
        // Signed out: a browser is sent to sign in, a script told 401; never a 403, never a 200 showing something else.
        assertEquals("/sign-in", get("/connect").to())
        assertEquals(HttpStatusCode.Unauthorized, client.get("/connect") { header("Accept", "application/json") }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/connect/code") { header("Accept", "application/json") }.status)
        assertTrue("4OYMIQUY" !in get("/connect").bodyAsText() && "<span>${code.take(3)}</span>" !in get("/connect").bodyAsText())
    }

    @Test
    fun `an app that refused its indexer's key shows it as its state, with the one fix, its own words kept below`() {
        val refusing = object : relayarr.setup.Recipe, relayarr.setup.Owned {
            override val app = "Prowlarr"
            override suspend fun steps() = listOf(relayarr.setup.Step("add the indexer NZBgeek") {
                throw relayarr.arr.ApiException("Prowlarr", 400, "Indexer returned result for RSS URL, Credentials appears to be invalid. Response: Invalid API Key")
            })
        }
        val setup = relayarr.setup.Setup(listOf(refusing), retryEvery = kotlin.time.Duration.ZERO, attempts = 1)
        kotlinx.coroutines.runBlocking { setup.run() }
        withPage(
            setup = setup,
            apps = HttpClient(MockEngine { respond("""{"version":"3.1.0.5799"}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json")) }),
        ) {
            post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
            post("/apps", "prowlarr.mode" to "mine", "prowlarr.url" to "http://prowlarr:9696", "prowlarr.apiKey" to "k", "sonarr.mode" to "own", "radarr.mode" to "own", "sabnzbd.mode" to "own")
            settings.update { it.copy(firstRunDone = true) }
            val page = get("/").bodyAsText()
            val row = row(page, "prowlarr")
            assertTrue("Wrong indexer API key" in row, row)
            assertTrue("Working" !in row, "never working while it refused")
            // The banner at the top: one sentence, and the one fix.
            val banner = page.substringBefore("<div class=\"cols\">")
            assertTrue("Can&#39;t search NZBgeek. It didn&#39;t accept the API key." in banner, banner)
            assertTrue("href=\"/setup?fix=indexer:NZBgeek#indexers\">Change API key</a>" in banner, banner)
            // The app's own words, kept on its row, under a disclosure.
            assertTrue("<summary>What Prowlarr says</summary>" in row && "Credentials appears to be invalid" in row.substringAfter("<details"))
            assertTrue("Credentials appears to be invalid" !in banner)
        }
    }

    @Test
    fun `the household's app lacking what Relayarr needs says so in a few words, and Set up puts in only that`() {
        val added = mutableListOf<String>()
        val theirs = object : relayarr.setup.Recipe {
            override val app = "Radarr"
            override suspend fun steps() = listOfNotNull(
                relayarr.setup.Step("add the webhook", need = "its link to Relayarr") { added += "webhook" }.takeIf { "webhook" !in added },
                relayarr.setup.Step("add SABnzbd as its download client", need = "its link to SABnzbd") { added += "sab" }.takeIf { "sab" !in added },
                relayarr.setup.Step("use hardlinks") { added += "hardlinks" },
            )
        }
        val setup = relayarr.setup.Setup(listOf(theirs), retryEvery = kotlin.time.Duration.ZERO, attempts = 1)
        kotlinx.coroutines.runBlocking { setup.run() }
        assertTrue(added.isEmpty(), "never changed by itself")
        withPage(
            setup = setup,
            apps = HttpClient(MockEngine { respond("""{"version":"5.14.0.9383"}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json")) }),
        ) {
            post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
            post("/apps", "radarr.mode" to "mine", "radarr.url" to "http://radarr:7878", "radarr.apiKey" to "k", "sonarr.mode" to "own", "prowlarr.mode" to "own", "sabnzbd.mode" to "own")
            settings.update { it.copy(firstRunDone = true) }
            val page = get("/").bodyAsText()
            val banner = page.substringBefore("<div class=\"cols\">")
            assertTrue("Your Radarr isn&#39;t set up for Relayarr yet." in banner, banner)
            assertTrue("action=\"/apps/radarr/repair\"><button class=\"primary\">Set up</button>" in banner, banner)
            assertTrue("Needs setup" in row(page, "radarr"))
            val done = post("/apps/radarr/repair")
            assertEquals("/?saved=added&app=radarr", done.headers["Location"])
            assertEquals(listOf("webhook", "sab"), added, "only what's needed")
            assertTrue("Radarr is set up." in get("/?saved=added&app=radarr").bodyAsText())
        }
    }

    @Test
    fun `the household's SABnzbd without Radarr's category says which to add there`() {
        val refusing = object : relayarr.setup.Recipe, relayarr.setup.Owned {
            override val app = "Radarr"
            override suspend fun steps() = listOf(relayarr.setup.Step("add SABnzbd at 192.0.2.4:8080 as its download client") {
                throw relayarr.arr.ApiException("Radarr", 400, "Category does not exist")
            })
        }
        val setup = relayarr.setup.Setup(listOf(refusing), retryEvery = kotlin.time.Duration.ZERO, attempts = 1)
        kotlinx.coroutines.runBlocking { setup.run() }
        withPage(
            setup = setup,
            apps = HttpClient(MockEngine { respond("""{"version":"7.0.3.10918"}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json")) }),
        ) {
            post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
            post("/apps", "radarr.mode" to "mine", "radarr.url" to "http://radarr:7878", "radarr.apiKey" to "k", "sonarr.mode" to "own", "prowlarr.mode" to "own", "sabnzbd.mode" to "own")
            settings.update { it.copy(firstRunDone = true) }
            val page = get("/").bodyAsText()
            val banner = page.substringBefore("<div class=\"cols\">")
            assertTrue("Radarr can&#39;t download yet. In your SABnzbd, open Config › Categories and add one named movies." in banner, banner)
            assertTrue("action=\"/apps/retry\"><button>Try again</button>" in banner, banner)
            assertTrue("Setup incomplete" in row(page, "radarr"))
        }
    }

    @Test
    fun `a key turned down is Wrong API key, no answer is Can't connect, and setup left incomplete is tried again from the banner`() {
        val failing = object : relayarr.setup.Recipe, relayarr.setup.Owned {
            override val app = "Prowlarr"
            override suspend fun steps(): List<relayarr.setup.Step> = throw java.io.IOException("not answering")
        }
        val setup = relayarr.setup.Setup(listOf(failing), retryEvery = kotlin.time.Duration.ZERO, attempts = 1)
        kotlinx.coroutines.runBlocking { setup.run() }
        withPage(
            setup = setup,
            apps = HttpClient(MockEngine { request ->
                when {
                    request.url.host == "nothing" -> throw java.io.IOException("no route")
                    request.headers["X-Api-Key"] == "good" -> respond("""{"version":"3.1.0.5799"}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
                    else -> respond("", HttpStatusCode.Unauthorized)
                }
            }),
        ) {
            post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
            val refused = post("/apps", "radarr.mode" to "mine", "radarr.url" to "http://radarr:7878", "radarr.apiKey" to "wrong",
                "sonarr.mode" to "mine", "sonarr.url" to "http://nothing:8989", "sonarr.apiKey" to "k",
                "prowlarr.mode" to "mine", "prowlarr.url" to "http://prowlarr:9696", "prowlarr.apiKey" to "good", "sabnzbd.mode" to "own")
            assertEquals(HttpStatusCode.BadRequest, refused.status)
            assertTrue("Can&#39;t use your Sonarr and Radarr yet. Check their addresses and API keys, or choose Install it." in refused.bodyAsText())
            assertTrue("Radarr didn&#39;t accept the API key." in refused.bodyAsText(), "each app's own result under its Test button")
            // Saved before, and stopped answering since: the home page says so.
            settings.update {
                it.copy(
                    firstRunDone = true,
                    apps = mapOf(
                        "radarr" to AppChoice(AppChoice.MINE, "http://radarr:7878", "wrong"),
                        "sonarr" to AppChoice(AppChoice.MINE, "http://nothing:8989", "k"),
                        "prowlarr" to AppChoice(AppChoice.MINE, "http://prowlarr:9696", "good"),
                        "sabnzbd" to AppChoice(AppChoice.OWN),
                    ),
                )
            }
            val page = get("/").bodyAsText()
            val banner = page.substringBefore("<div class=\"cols\">")
            assertTrue("Wrong API key" in row(page, "radarr") && "Can&#39;t connect" !in row(page, "radarr"), row(page, "radarr"))
            assertTrue("href=\"/apps#radarr\">Change API key</a>" in banner, banner)
            assertTrue("Can&#39;t connect" in row(page, "sonarr") && "href=\"/apps#sonarr\">Check address</a>" in banner, row(page, "sonarr"))
            assertTrue("Can&#39;t reach your Sonarr. Check that it&#39;s running and the address is right." in banner, banner)
            assertTrue("Setup incomplete" in row(page, "prowlarr"), row(page, "prowlarr"))
            assertTrue("Couldn&#39;t finish setting up Prowlarr." in banner && "action=\"/apps/retry\"><button>Try again</button>" in banner, banner)
            assertTrue("<summary>What Prowlarr says</summary>" in row(page, "prowlarr"))
            assertEquals("/?saved=retried", post("/apps/retry").headers["Location"])
        }
    }

    @Test
    fun `making the account needs the setup code, asked for when the link didn't carry it, tried a limited number of times, used once`() = withPage {
        val asked = get("/welcome").bodyAsText()
        assertTrue("Enter the setup code" in asked && "Step " !in asked, asked)
        assertTrue("docker compose logs relayarr" in asked)
        assertTrue("Create your sign-in" !in asked)
        assertEquals(HttpStatusCode.Unauthorized, get("/welcome?code=WRONG-CODE-0000").status)
        // Typed with spaces or in lower case, it's the same code.
        assertTrue("Create your sign-in" in get("/welcome?code=test code 2345".replace(" ", "%20")).bodyAsText())
        // Making it without the code, or with a wrong one: refused, and nothing made.
        assertEquals(HttpStatusCode.Unauthorized, post("/welcome", "code" to "", "username" to "me", "password" to "a long password", "confirm" to "a long password").status)
        assertEquals(HttpStatusCode.Unauthorized, post("/welcome", "code" to "WRONG", "username" to "me", "password" to "a long password", "confirm" to "a long password").status)
        assertNull(settings.get().account)
        // Its own limit: ten wrong in an hour, and this client waits, even with the right one.
        repeat(7) { get("/welcome?code=WRONG-$it") }
        assertEquals(HttpStatusCode.TooManyRequests, get("/welcome?code=$CODE").status)
        assertEquals(HttpStatusCode.TooManyRequests, post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password").status)
    }

    @Test
    fun `the setup code is the installer's when given, else made and kept owner-only, and gone once the account exists`() {
        val dir = Files.createTempDirectory("relayarr-code")
        assertEquals("ABCD-EFGH-JKMN", relayarr.server.SetupCode(dir, "abcd-efgh-jkmn").code)
        val made = relayarr.server.SetupCode(dir, null)
        assertTrue(Regex("[A-HJ-NP-Z2-9]{4}-[A-HJ-NP-Z2-9]{4}-[A-HJ-NP-Z2-9]{4}").matches(made.code), made.code)
        assertEquals(made.code, relayarr.server.SetupCode(dir, null).code, "the same at the next start")
        assertTrue(made.matches(made.code.lowercase().replace("-", " ")))
        assertFalse(made.matches(""))
        made.used()
        assertFalse(Files.exists(dir.resolve("setup-code")))
        withPage {
            post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
            assertEquals("/", get("/welcome?code=$CODE").to(), "used: the account exists")
        }
    }

    @Test
    fun `wrong tries are counted for each client and username apart`() {
        val clock = TestClock()
        val limit = relayarr.server.TryLimit(5, java.time.Duration.ofMinutes(1), clock)
        repeat(5) { limit.failed("10.0.0.9 me") }
        assertTrue(limit.blocked("10.0.0.9 me"))
        assertFalse(limit.blocked("10.0.0.2 me"), "the household's own device isn't held up by another's guessing")
        assertFalse(limit.blocked("10.0.0.9 someone"))
        clock.advance(java.time.Duration.ofMinutes(2))
        assertFalse(limit.blocked("10.0.0.9 me"), "a minute on")
        // A client trying ever-new usernames: what's past the window is let go, never kept for good.
        repeat(1000) { limit.failed("10.0.0.9 user$it") }
        assertEquals(1000, limit.keys)
        clock.advance(java.time.Duration.ofMinutes(2))
        limit.failed("10.0.0.9 one more")
        assertEquals(1, limit.keys)
    }

    @Test
    fun `a saved key is only ever sent to the address it was saved with`() {
        val asked = mutableListOf<String>()
        withPage(
            env = mapOf("SONARR_URL" to "http://sonarr:8989", "SONARR_API_KEY" to "found-key"),
            apps = HttpClient(MockEngine { request ->
                asked += "${request.url.host} ${request.headers["X-Api-Key"]}"
                respond("""{"version":"4"}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
            }),
        ) {
            post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
            assertTrue("\"ok\":true" in post("/apps/test", "app" to "sonarr", "url" to "http://sonarr:8989/", "apiKey" to "").bodyAsText())
            val elsewhere = post("/apps/test", "app" to "sonarr", "url" to "http://evil.example:8989", "apiKey" to "").bodyAsText()
            assertTrue("Enter Sonarr's API key for this address." in elsewhere, elsewhere)
            assertEquals(listOf("sonarr found-key"), asked, "never to evil.example")
            // An indexer's saved key likewise: only for that indexer at its own address.
            post("/setup", "indexers" to "1", "indexer.name" to "Generic Newznab", "indexer.apiKey" to "ix-key", "indexer.url" to "https://ix.example")
            val other = post("/setup/test-indexer", "name" to "Generic Newznab", "apiKey" to "", "url" to "https://evil.example").bodyAsText()
            assertTrue("Enter the indexer's API key." in other, other)
            assertTrue(asked.none { "evil" in it })
        }
    }

    @Test
    fun `SABnzbd is tested with its key in a form, never in the address`() = kotlinx.coroutines.runBlocking {
        val seen = mutableListOf<io.ktor.client.request.HttpRequestData>()
        val checks = relayarr.server.Checks(HttpClient(MockEngine { request ->
            seen += request
            val form = (request.body as io.ktor.http.content.OutgoingContent.ByteArrayContent).bytes().decodeToString()
            respond(if ("mode=version" in form) """{"version":"5.1.3"}""" else """{"queue":{}}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }))
        assertEquals(relayarr.server.Checked(true, "Connected to SABnzbd 5.1.3."), checks.app(OwnApp.SABNZBD, "http://sab:8080", "sab-key"))
        assertTrue(seen.all { it.method == io.ktor.http.HttpMethod.Post && "sab-key" !in it.url.toString() }, seen.map { it.url }.toString())
    }

    @Test
    fun `try again runs setup inside the core's work, so a rebuild ends it`() {
        var retried = 0
        withPage(retry = { retried++ }) {
            post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
            post("/apps/retry")
            assertEquals(1, retried, "through the runtime, never a scope of its own")
        }
    }

    @Test
    fun `HTTPS is on by default on 8790 for Couchdog, the page stays on plain 8789, and each port is advertised with its tls`() {
        val config = Config(emptyMap())
        assertEquals(8789, config.port)
        assertEquals(8790, config.httpsPort)
        assertEquals(mapOf(8789 to false, 8790 to true), relayarr.discovery.Advertise.portsOf(config))
        assertNull(Config(mapOf("RELAYARR_HTTPS_PORT" to "off")).httpsPort)
        assertEquals(mapOf(8789 to false), relayarr.discovery.Advertise.portsOf(Config(mapOf("RELAYARR_HTTPS_PORT" to "off"))))
        assertEquals(18790, Config(mapOf("RELAYARR_HTTPS_PORT" to "18790")).httpsPort)
        kotlin.test.assertFailsWith<IllegalStateException> { Config(mapOf("RELAYARR_HTTPS_PORT" to "yes")) }
        // Published both, as compose does: no longer refused.
        Config(mapOf("RELAYARR_PUBLISH" to "8789:8789"))
    }

    @Test
    fun `connect gives one address, the HTTPS one as published, for a Couchdog anywhere at home`() = withPage(env = mapOf("RELAYARR_PUBLISH_HTTPS" to "18790:8790"), certificateCheck = "4OYMIQUY", homeAddress = "192.0.2.7") {
        post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
        val page = get("/connect").bodyAsText()
        assertTrue("<code id=\"address\">https://192.0.2.7:18790</code>" in page, "never localhost, which is another computer's own")
        assertTrue("4OYMIQUY" in page && "http://localhost:" !in page, page)
        // Opened from another device, at the name it's reached by.
        val there = client.get("/connect") { header("Cookie", "${Admin.COOKIE}=$cookie"); header("Host", "nas.example:8789") }.bodyAsText()
        assertTrue("<code id=\"address\">https://nas.example:18790</code>" in there, there)
    }

    @Test
    fun `opened at localhost where its home address can't be told, connect gives the address for a Couchdog here, and says so`() = withPage(certificateCheck = "4OYMIQUY") {
        post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
        val page = get("/connect").bodyAsText()
        assertTrue("<code id=\"address\">http://localhost:" in page && "If yours is on another one, open this page there" in page, page)
        assertTrue("4OYMIQUY" !in page, "no certificate over plain HTTP")
    }

    @Test
    fun `a Couchdog on this computer is opened at its Sources, by the name this page was reached by, or at its own setup`() {
        withPage(couchdogHere = relayarr.pairing.CouchdogHere.Found(8787, settingUp = false)) {
            post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
            val page = get("/connect").bodyAsText()
            assertTrue("href=\"http://localhost:8787/you/sources\"" in page && ">Open Couchdog</a>" in page && "Choose <b>Add a source</b>" in page && "setting Couchdog up" !in page, page)
            suspend fun at(host: String, vararg more: Pair<String, String>) = client.get("/connect") {
                header("Cookie", "${Admin.COOKIE}=$cookie"); header("Host", "$host:8789"); more.forEach { (k, v) -> header(k, v) }
            }.bodyAsText()
            for (own in listOf("192.0.2.7", "den-pc", "DEN-PC.local")) assertTrue("href=\"http://$own:8787/you/sources\"" in at(own), "$own: localhost would be that device's own")
            // A proxy's own name or address is another computer, where nobody looked.
            for (proxy in listOf(at("nas.example"), at("192.0.2.8"), at("192.0.2.7", "X-Forwarded-For" to "192.0.2.9"))) {
                assertTrue("Open Couchdog</a>" !in proxy && "Choose <b>Add a source</b>" in proxy, proxy)
            }
        }
        withPage(couchdogHere = relayarr.pairing.CouchdogHere.Found(8787, settingUp = true)) {
            post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
            val page = get("/connect").bodyAsText()
            assertTrue("href=\"http://localhost:8787/\"" in page && "<b>Add content sources</b> page" in page && "Choose <b>Add a source</b>" !in page, page)
            // What an open page asks, to load again once Couchdog has been set up.
            assertTrue("data-here=\"setting-up\"" in page && "\"here\":\"setting-up\"" in get("/connect/code").bodyAsText(), page)
        }
    }

    @Test
    fun `with none of the apps on this computer, the apps step says it installs them, with a way to use one elsewhere`() = withPage {
        post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
        val page = get("/apps").bodyAsText()
        assertTrue("Relayarr will install them" in page && "type=\"radio\"" !in page, page)
        assertTrue("value=\"mine\"" in get("/apps?choose=1").bodyAsText(), "the choice, asked for")
        // What the page itself sends.
        val sent = Regex("""name="(\w+\.mode)" value="(\w+)"""").findAll(page).map { it.groupValues[1] to it.groupValues[2] }.toList()
        assertEquals("/setup", post("/apps", *sent.toTypedArray()).to())
        assertEquals(OwnApp.entries.associate { it.key to AppChoice.OWN }, settings.get().apps.mapValues { it.value.mode })
    }

    @Test
    fun `with the household's own SABnzbd and Prowlarr there's no Usenet step, and the steps count without it`() = withPage(apps = answering) {
        post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
        assertEquals("/connect", post("/apps", "sonarr.mode" to "own", "radarr.mode" to "own", "prowlarr.mode" to "mine", "prowlarr.url" to "http://prowlarr:9696", "prowlarr.apiKey" to "k",
            "sabnzbd.mode" to "mine", "sabnzbd.url" to "http://sabnzbd:8080", "sabnzbd.apiKey" to "k").to())
        assertTrue("Step 3 of 4 · Couchdog" in get("/connect").bodyAsText())
    }

    @Test
    fun `with HTTPS off the Connect page gives no HTTPS address, even with a published port compose passes`() =
        withPage(env = mapOf("RELAYARR_HTTPS" to "off", "RELAYARR_PUBLISH_HTTPS" to "8790:8790")) {
            post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
            val page = get("/connect").bodyAsText()
            assertTrue("https://" !in page, page)
            assertTrue("<code id=\"address\">http://localhost" in page)
        }

    @Test
    fun `the published and listening ports are read in long and short form, said at start, and a mismatch warned of`() {
        assertEquals(8790, Config.hostPortOf("8790:8790"))
        assertEquals(18790, Config.hostPortOf("127.0.0.1:18790:8790"))
        assertEquals(18790, Config.hostPortOf("0.0.0.0:18790:8790/tcp"))
        assertEquals(8790, Config.containerPortOf("127.0.0.1:18790:8790"))
        assertNull(Config.hostPortOf(null))
        assertEquals(18790, Config(mapOf("RELAYARR_PUBLISH_HTTPS" to "127.0.0.1:18790:8790")).httpsPublishedPort)
        assertNull(Config(mapOf("RELAYARR_HTTPS" to "off", "RELAYARR_PUBLISH_HTTPS" to "8790:8790")).httpsPublishedPort)
        // In step: nothing to warn of; the address the page will give, said.
        val fine = Config(mapOf("RELAYARR_PUBLISH" to "8789:8789", "RELAYARR_PUBLISH_HTTPS" to "8790:8790")).portsSaid()
        assertTrue(fine.none { it.first }, "$fine")
        assertTrue(fine.any { "https://<this machine>:8790" in it.second })
        // RELAYARR_HTTPS_PORT moved without the published port: warned, naming both.
        val apart = Config(mapOf("RELAYARR_HTTPS_PORT" to "8443", "RELAYARR_PUBLISH_HTTPS" to "8790:8790")).portsSaid()
        assertTrue(apart.any { it.first && "container port 8790, but HTTPS listens on 8443" in it.second }, "$apart")
        // An old .env publishing HTTPS as RELAYARR_PUBLISH: the page's port isn't what's published there.
        val old = Config(mapOf("RELAYARR_PUBLISH" to "8790:8790")).portsSaid()
        assertTrue(old.any { it.first && "RELAYARR_PUBLISH publishes container port 8790, but Relayarr's page listens on 8789" in it.second }, "$old")
        assertEquals(mapOf(8789 to false), relayarr.discovery.Advertise.portsOf(Config(mapOf("RELAYARR_HTTPS" to "off"))))
    }

    /** A whole unattended setup: Relayarr installs all four, with a provider, two indexers and Quick settings. */
    private fun unattended(code: String = CODE, password: String = "a long password") = """
        {"code": "$code", "account": {"username": "admin", "password": "$password"}, "name": "Den",
         "run": ["sonarr", "radarr", "prowlarr", "sabnzbd"],
         "usenet": {"host": "127.0.0.1", "port": 1, "ssl": false, "username": "me", "password": "usenet-secret", "connections": 4},
         "indexers": [{"name": "Generic Newznab", "url": "https://ix.example", "apiKey": "ix-secret"}, {"name": "NZBgeek", "apiKey": "geek-secret"}],
         "quick": {"sabnzbd": {"removefailed": true, "speed": {"limit": 5, "scheduled": true, "fullFrom": 1, "fullUntil": 7}}, "sonarr": {"x265": true, "profile": ""}}}
    """.trimIndent()

    /** An indexer at ix.example turning down its key, as Newznab does. */
    private val indexerRefusing = HttpClient(MockEngine { request ->
        if (request.url.host == "ix.example") respond("""<error code="100" description="Incorrect user credentials"/>""", HttpStatusCode.OK)
        else respond("""{"version":"4.0.20.3014","queue":{}}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
    })

    @Test
    fun `setup json does the first run in one call, and the page then opens on the home page`() = withPage(apps = indexerRefusing) {
        val root = org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as ch.qos.logback.classic.Logger
        val logged = ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>().apply { start() }
        root.addAppender(logged)
        val made = try { setUp(unattended()) } finally { root.detachAppender(logged) }
        assertEquals(HttpStatusCode.OK, made.status)
        val answer = relayarr.protocol.ProtocolJson.parseToJsonElement(made.bodyAsText()).jsonObject
        assertEquals("made", answer["account"]!!.jsonPrimitive.content)
        assertEquals(OwnApp.entries.associate { it.key to "fetching" }, answer["apps"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content })
        assertEquals(false, answer["usenet"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "the provider's test, said")
        val (ix, geek) = answer["indexers"]!!.jsonArray.map { it.jsonObject }
        assertEquals("Generic Newznab didn't accept the API key.", ix["said"]!!.jsonPrimitive.content)
        assertEquals(false, geek["tested"]!!.jsonPrimitive.boolean, "Prowlarr isn't running yet to test it")
        assertEquals(mapOf("removefailed" to "waiting", "speed" to "waiting"), answer["quick"]!!.jsonObject["sabnzbd"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content })
        // Saved as the page's steps save it, the first run done.
        val s = settings.get()
        assertEquals("admin", s.account?.username)
        assertTrue(s.account!!.matches("a long password"))
        assertEquals("Den", s.name)
        assertEquals(OwnApp.entries.associate { it.key to AppChoice(AppChoice.OWN) }, s.apps)
        assertEquals(UsenetSettings("127.0.0.1", 1, false, "me", "usenet-secret", 4), s.usenet)
        assertEquals(listOf(IndexerSettings("Generic Newznab", "ix-secret", "https://ix.example"), IndexerSettings("NZBgeek", "geek-secret")), s.indexers)
        assertEquals(true, s.firstRunDone)
        assertFalse(Files.exists(dir.resolve("setup-code")), "the code is used")
        // The Quick settings wait for their apps, in the fields their forms take.
        val waiting = Files.readString(dir.resolve("quick-waiting.json"))
        assertTrue("\"fullFrom\":\"1\"" in waiting && "\"choice\":\"on\"" in waiting, waiting)
        // Signing in opens the home page.
        post("/sign-in", "username" to "admin", "password" to "a long password")
        assertEquals(HttpStatusCode.OK, get("/").status)
        assertTrue("id=\"quick\"" in get("/").bodyAsText())
        // No password or key is in the answer or the log.
        val log = logged.list.joinToString("\n") { it.formattedMessage }
        assertTrue("Set up by POST /setup.json" in log, log)
        listOf("a long password", "usenet-secret", "ix-secret", "geek-secret").forEach { assertTrue(it !in made.bodyAsText() && it !in log, it) }
    }

    @Test
    fun `setup json needs the setup code, counted with the page's, and is refused once an account exists`() = withPage {
        assertEquals(HttpStatusCode.Unauthorized, setUp("""{"account": {"username": "admin", "password": "pw"}}""").status)
        assertEquals(HttpStatusCode.Unauthorized, setUp(unattended(code = "WRONG-CODE-0000")).status)
        assertEquals(HttpStatusCode.BadRequest, setUp("not json").status)
        assertNull(settings.get().account)
        // Wrong codes count toward the page's limit, and the page's toward its.
        repeat(8) { get("/welcome?code=WRONG-$it") }
        assertEquals(HttpStatusCode.TooManyRequests, setUp(unattended()).status)
        assertEquals(HttpStatusCode.TooManyRequests, get("/welcome?code=$CODE").status)
    }

    @Test
    fun `setup json is refused once the page made the account`() = withPage {
        post("/welcome", "username" to "me", "password" to "a long password", "confirm" to "a long password")
        val refused = setUp(unattended())
        assertEquals(HttpStatusCode.Conflict, refused.status)
        assertEquals("me", settings.get().account?.username)
    }

    @Test
    fun `a field setup json can't use is a 422 naming it, with nothing saved`() = withPage(apps = answering) {
        fun body(extra: String) = """{"code": "$CODE", "account": {"username": "admin", "password": "pw"}$extra}"""
        suspend fun field(extra: String): String {
            val r = setUp(body(extra))
            assertEquals(HttpStatusCode.UnprocessableEntity, r.status, extra)
            return relayarr.protocol.ProtocolJson.parseToJsonElement(r.bodyAsText()).jsonObject["field"]!!.jsonPrimitive.content
        }
        assertEquals("colour", field(""", "colour": "blue""""))
        val empty = setUp("""{"code": "$CODE", "account": {"username": "admin", "password": ""}}""")
        assertEquals(HttpStatusCode.UnprocessableEntity, empty.status)
        assertTrue("\"field\":\"account.password\"" in empty.bodyAsText())
        assertEquals("run[0]", field(""", "run": ["lidarr"]"""))
        assertEquals("apps.sonarr", field(""", "run": ["sonarr"], "apps": {"sonarr": {"url": "http://sonarr:8989", "apiKey": "k"}}"""))
        assertEquals("apps.radarr.url", field(""", "apps": {"radarr": {"url": "radarr:7878", "apiKey": "k"}}"""))
        assertEquals("usenet", field(""", "apps": {"sabnzbd": {"url": "http://sab:8080", "apiKey": "k"}}, "usenet": {"host": "news.example.com"}"""))
        assertEquals("usenet.port", field(""", "run": ["sabnzbd"], "usenet": {"host": "news.example.com", "port": 0}"""))
        assertEquals("indexers[0].apiKey", field(""", "run": ["prowlarr"], "indexers": [{"name": "NZBgeek"}]"""))
        assertEquals("quick.sonarr.bitrate", field(""", "quick": {"sonarr": {"bitrate": true}}"""))
        assertEquals("quick.sabnzbd.speed", field(""", "quick": {"sabnzbd": {"speed": {"limit": 5, "scheduled": true}}}"""))
        // The household's own app, tested as Continue tests it: one that doesn't answer is said, and nothing saved.
        assertEquals("apps.sonarr", field(""", "apps": {"sonarr": {"url": "http://nothing:8989", "apiKey": "k"}}"""))
        assertNull(settings.get().account)
        assertFalse(Files.exists(dir.resolve("quick-waiting.json")))
    }

    @Test
    fun `the same setup json sent again is answered the same and changes nothing, and any other is too late`() = withPage(apps = indexerRefusing) {
        val first = setUp(unattended())
        val before = settings.get()
        val again = setUp(unattended())
        assertEquals(HttpStatusCode.OK, again.status)
        assertEquals(first.bodyAsText(), again.bodyAsText())
        assertEquals(before, settings.get(), "nothing changed")
        assertEquals(HttpStatusCode.Conflict, setUp(unattended(password = "another password")).status)
        // Pretty-printed or not, it's the same body.
        assertEquals(HttpStatusCode.OK, setUp(unattended().replace("\n", " ").replace("  ", " ")).status)
    }

    @Test
    fun `quick settings for the household's own app allow Relayarr to change it, and wait until it uses it`() {
        val asked = mutableListOf<String>()
        withPage(
            env = mapOf("SABNZBD_URL" to "http://sab:8080", "SABNZBD_API_KEY" to "sab-key"),
            apps = HttpClient(MockEngine { request ->
                val mode = request.url.parameters["mode"] ?: (request.body as? io.ktor.client.request.forms.FormDataContent)?.formData?.get("mode")
                asked += mode.orEmpty()
                respond(
                    when (mode) {
                        "get_config" -> """{"config":{"misc":{"schedlines":[]}}}"""
                        else -> """{"version":"4.5.1","queue":{},"status":true}"""
                    },
                    HttpStatusCode.OK, headersOf("Content-Type", "application/json"),
                )
            }),
        ) {
            val made = setUp("""{"code": "$CODE", "account": {"username": "admin", "password": "pw"}, "apps": {"sabnzbd": {"url": "http://sab:8080", "apiKey": "sab-key"}}, "quick": {"sabnzbd": {"removefailed": true}}}""")
            assertEquals(HttpStatusCode.OK, made.status, made.bodyAsText())
            assertEquals("connected", relayarr.protocol.ProtocolJson.parseToJsonElement(made.bodyAsText()).jsonObject["apps"]!!.jsonObject["sabnzbd"]!!.jsonPrimitive.content)
            assertEquals(setOf("sabnzbd"), settings.get().allowed)
            // An app Relayarr installs waits to be set up; the household's is used at once.
            admin.applyWaiting("SABnzbd")
            assertTrue(Files.exists(dir.resolve("quick-waiting.json")), "not one Relayarr installed")
            admin.applyWaiting()
            assertFalse(Files.exists(dir.resolve("quick-waiting.json")))
            assertTrue(asked.any { it.startsWith("set_config") }, asked.toString())
        }
    }


    @Test
    fun `setup json keeps what the installer found for an app it installs, and counts other bodies for the account against the limit`() = withPage(
        env = mapOf("SABNZBD_URL" to "http://sab:8080", "SABNZBD_API_KEY" to "found-key"),
    ) {
        assertEquals(HttpStatusCode.OK, setUp("""{"code": "$CODE", "account": {"username": "admin", "password": "pw"}, "run": ["sabnzbd"]}""").status)
        assertEquals(AppChoice(AppChoice.OWN, "http://sab:8080", "found-key"), settings.get().apps["sabnzbd"], "kept, to copy its provider from")
        repeat(10) { assertEquals(HttpStatusCode.Conflict, setUp("""{"code": "$CODE", "account": {"username": "admin", "password": "guess $it"}}""").status) }
        assertEquals(HttpStatusCode.TooManyRequests, setUp("""{"code": "$CODE", "account": {"username": "admin", "password": "guess"}}""").status)
    }

    @Test
    fun `a waiting quick setting the app didn't answer for waits for the next time`() {
        var answering = false
        withPage(
            env = mapOf("SABNZBD_URL" to "http://sab:8080", "SABNZBD_API_KEY" to "sab-key"),
            apps = HttpClient(MockEngine { request ->
                if (!answering && request.url.host == "sab" && (request.body as? io.ktor.client.request.forms.FormDataContent)?.formData?.get("mode") == "get_config") throw java.io.IOException("no route")
                respond(
                    if ((request.body as? io.ktor.client.request.forms.FormDataContent)?.formData?.get("mode") == "get_config") """{"config":{"misc":{"schedlines":[]}}}""" else """{"version":"4.5.1","queue":{},"status":true}""",
                    HttpStatusCode.OK, headersOf("Content-Type", "application/json"),
                )
            }),
        ) {
            assertEquals(HttpStatusCode.OK, setUp("""{"code": "$CODE", "account": {"username": "admin", "password": "pw"}, "apps": {"sabnzbd": {"url": "http://sab:8080", "apiKey": "sab-key"}}, "quick": {"sabnzbd": {"removefailed": true}}}""").status)
            admin.applyWaiting()
            assertTrue(Files.exists(dir.resolve("quick-waiting.json")), "kept: SABnzbd didn't answer")
            answering = true
            admin.applyWaiting()
            assertFalse(Files.exists(dir.resolve("quick-waiting.json")))
        }
    }

}
