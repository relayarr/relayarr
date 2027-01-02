package relayarr

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.http.parameters
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import relayarr.apps.OwnApps
import relayarr.apps.Supervisor
import relayarr.arr.ApiClient
import relayarr.arr.arr
import relayarr.arr.get
import relayarr.arr.int
import relayarr.arr.str
import relayarr.pairing.Pairings
import relayarr.pairing.StateStore
import relayarr.popular.ArrSettings
import relayarr.popular.SabSettings
import relayarr.popular.apply
import relayarr.server.Admin
import relayarr.server.Connector
import relayarr.server.connector
import relayarr.settings.Account
import relayarr.settings.AppChoice
import relayarr.settings.SettingsStore
import java.nio.file.Files
import java.time.LocalTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The apps' popular settings on Relayarr's page: read live, each changed only by its own Apply, the household's once allowed. */
class PopularSettingsTest {
    /** Sonarr's or Radarr's API as far as these settings use it: profiles and custom formats, kept as it changes them. */
    class FakeArr(formats: List<JsonObject> = emptyList()) {
        val profiles = mutableMapOf(
            1 to profile(1, "Any"),
            4 to profile(4, "HD-1080p"),
        )
        val formats = formats.toMutableList()
        val changes = mutableListOf<String>()
        var refuse: String? = null
        var folders = listOf("/tv")

        fun addProfile(id: Int, name: String) { profiles[id] = profile(id, name) }

        private fun profile(id: Int, name: String) = buildJsonObject {
            put("id", id); put("name", name); put("minFormatScore", 0)
            put("formatItems", JsonArray(emptyList()))
        }

        fun score(profile: Int, format: String): Int? {
            val id = formats.firstOrNull { it["name"].str() == format }?.get("id").int()
            return profiles.getValue(profile)["formatItems"].arr().firstOrNull { it["format"].int() == id }?.get("score").int()
        }

        suspend fun MockRequestHandleScope.handle(request: HttpRequestData): HttpResponseData {
            val path = request.url.encodedPath
            val body = (request.body as? TextContent)?.text?.let { Json.parseToJsonElement(it).jsonObject }
            if (request.method != HttpMethod.Get) {
                refuse?.let { return respond("""[{"errorMessage":"$it"}]""", HttpStatusCode.BadRequest, JSON) }
                changes += "${request.method.value} $path"
            }
            return when {
                path == "/api/v3/rootfolder" -> json(buildJsonArray { folders.forEach { add(buildJsonObject { put("path", it) }) } })
                path == "/api/v3/qualityprofile" -> json(JsonArray(profiles.values.toList()))
                path.startsWith("/api/v3/qualityprofile/") && request.method == HttpMethod.Put -> {
                    val id = path.substringAfterLast('/').toInt()
                    profiles[id] = body!!
                    json(body)
                }
                path.startsWith("/api/v3/qualityprofile/") -> json(profiles.getValue(path.substringAfterLast('/').toInt()))
                path == "/api/v3/customformat" && request.method == HttpMethod.Post -> {
                    val id = (formats.maxOfOrNull { it["id"].int()!! } ?: 0) + 1
                    val made = JsonObject(body!! + ("id" to JsonPrimitive(id)))
                    formats += made
                    // The app lists a new format in every profile, scored 0.
                    for ((pid, p) in profiles.toMap()) profiles[pid] = JsonObject(p + ("formatItems" to JsonArray(p["formatItems"].arr() + buildJsonObject { put("format", id); put("name", made["name"].str()); put("score", 0) })))
                    json(made)
                }
                path == "/api/v3/customformat" -> json(JsonArray(formats))
                path == "/api/v3/system/status" || path == "/api/v1/system/status" -> json(buildJsonObject { put("version", "4.0.20.3014") })
                path == "/api/v3/series" || path == "/api/v3/movie" -> json(buildJsonArray { add(buildJsonObject { put("qualityProfileId", 4) }) })
                else -> respondError(HttpStatusCode.NotFound)
            }
        }

        fun client(): HttpClient = HttpClient(MockEngine { handle(it) })
    }

    /** SABnzbd's API as far as these settings use it: its schedule, its speed limit now, and its scheduling page. */
    class FakeSab(lines: List<String> = emptyList()) {
        var lines = lines
        var speedlimit: String? = null
        var schedulerRestarts = 0
        val calls = mutableListOf<String>()
        var locked = false
        var pageRefused = false

        /** A list setting as SABnzbd 5.1.3's `OptionList.set` keeps a string: split on commas, or with none, on every space. */
        fun optionList(value: String): List<String> =
            if ('"' !in value && ',' !in value) value.split(Regex("""\s+""")).filter { it.isNotEmpty() }
            else Regex("""'.*?'|".*?"|[^'",\s][^,]*""").findAll(value).map { it.value }.toList()

        suspend fun MockRequestHandleScope.handle(request: HttpRequestData): HttpResponseData {
            val form = formOf(request)
            assertTrue("apikey" !in request.url.parameters, "the key never in the address")
            if (request.url.encodedPath == "/config/scheduling/addSchedule") {
                assertEquals("sab-key", form["apikey"])
                // As SABnzbd 5.1.3's: it strips its arguments before anything else, so without them it fails (500).
                if ("arguments" !in form) return respondError(HttpStatusCode.InternalServerError)
                if (pageRefused) return respondError(HttpStatusCode.Forbidden)
                schedulerRestarts++
                return respond("", HttpStatusCode.SeeOther, headersOf("Location", "/config/scheduling/"))
            }
            assertEquals("sab-key", form["apikey"])
            val mode = form["mode"]!!
            calls += mode
            if (locked && mode in setOf("set_config", "config")) return json(buildJsonObject { put("status", false); put("error", "Configuration locked") })
            return when (mode) {
                "get_config" -> json(buildJsonObject { put("config", buildJsonObject { put("misc", buildJsonObject { put("schedlines", JsonArray(lines.map(::JsonPrimitive))) }) }) })
                "set_config" -> {
                    assertEquals("schedlines", form["keyword"])
                    lines = optionList(form["value"]!!)
                    json(buildJsonObject { put("config", buildJsonObject {}) })
                }
                "config" -> {
                    speedlimit = form["value"]
                    json(buildJsonObject { put("status", true) })
                }
                "queue" -> json(buildJsonObject { put("queue", buildJsonObject { put("speedlimit_abs", "0") }) })
                "version" -> json(buildJsonObject { put("version", "5.1.3") })
                else -> respondError(HttpStatusCode.NotFound)
            }
        }

        fun client(): HttpClient = HttpClient(MockEngine { handle(it) })
    }

    private companion object {
        val JSON = headersOf("Content-Type", "application/json")

        /** A form as SABnzbd reads it ('+' a space). */
        fun formOf(request: HttpRequestData): Map<String, String> = ((request.body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString() ?: "")
            .split('&').filter { '=' in it }.associate { java.net.URLDecoder.decode(it.substringBefore('='), Charsets.UTF_8) to java.net.URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8) }

        fun MockRequestHandleScope.json(body: JsonElement) = respond(body.toString(), HttpStatusCode.OK, JSON)

        fun format(id: Int, name: String, implementation: String, negate: Boolean, value: JsonPrimitive) = buildJsonObject {
            put("id", id); put("name", name)
            put("specifications", buildJsonArray {
                add(buildJsonObject {
                    put("name", name); put("implementation", implementation); put("negate", negate); put("required", false)
                    put("fields", buildJsonArray { add(buildJsonObject { put("order", 0); put("name", "value"); put("label", "Value"); put("value", value) }) })
                })
            })
        }
    }

    private fun arrSettings(fake: FakeArr) = ArrSettings(ApiClient(fake.client(), "Sonarr", "http://sonarr:8989", "k"), profileId = { 4 })

    @Test
    fun `only the original language adds its format where there's none, scores it -10000, and turns off to 0`() = runBlocking {
        val fake = FakeArr()
        val settings = arrSettings(fake)
        assertFalse(settings.read(ArrSettings.Format.LANGUAGE).on)
        val done = apply("Sonarr", "language") { settings.changes(ArrSettings.Format.LANGUAGE, true) }
        assertNull(done.refused)
        assertEquals(listOf("POST /api/v3/customformat", "PUT /api/v3/qualityprofile/4"), fake.changes)
        val made = fake.formats.single()
        assertEquals("Not original language", made["name"].str())
        val spec = made["specifications"].arr().single()
        assertEquals("LanguageSpecification", spec["implementation"].str())
        assertEquals(-2, spec["fields"].arr().single()["value"].int())
        assertEquals(-10000, fake.score(4, "Not original language"))
        assertEquals(0, fake.score(1, "Not original language"), "only the profile titles get")
        val state = settings.read(ArrSettings.Format.LANGUAGE)
        assertTrue(state.on)
        assertEquals("HD-1080p", state.profile)
        // Again: nothing to change.
        assertTrue(settings.changes(ArrSettings.Format.LANGUAGE, true).isEmpty())
        // Off: its score back to 0, the format kept.
        apply("Sonarr", "language") { settings.changes(ArrSettings.Format.LANGUAGE, false) }
        assertEquals(0, fake.score(4, "Not original language"))
        assertEquals(1, fake.formats.size)
    }

    @Test
    fun `the household's own equivalent format is found by what it matches, whatever its name, and reused`() = runBlocking {
        val fake = FakeArr(listOf(
            format(7, "Foreign dubs", "LanguageSpecification", true, JsonPrimitive(-2)),
            format(8, "HEVC please", "ReleaseTitleSpecification", false, JsonPrimitive("\\b(x265|HEVC)\\b")),
            format(9, "x265", "ReleaseTitleSpecification", true, JsonPrimitive("x265")),
            format(10, "English", "LanguageSpecification", false, JsonPrimitive(1)),
        ))
        val settings = arrSettings(fake)
        apply("Sonarr", "language") { settings.changes(ArrSettings.Format.LANGUAGE, true) }
        apply("Sonarr", "x265") { settings.changes(ArrSettings.Format.X265, true) }
        assertTrue(fake.changes.none { it.startsWith("POST") }, "no format added: ${fake.changes}")
        assertEquals(-10000, fake.score(4, "Foreign dubs"))
        assertEquals(ArrSettings.X265_SCORE, fake.score(4, "HEVC please"))
        assertNull(fake.score(4, "x265"), "a negated title format isn't the same thing")
    }

    @Test
    fun `x265 adds its format beside one of another meaning that has the name, and a refusal is said in the app's words`() = runBlocking {
        val fake = FakeArr(listOf(format(3, "x265", "ReleaseTitleSpecification", true, JsonPrimitive("x265"))))
        val settings = arrSettings(fake)
        apply("Sonarr", "x265") { settings.changes(ArrSettings.Format.X265, true) }
        assertEquals("x265 (Relayarr)", fake.formats.last()["name"].str())
        assertEquals(ArrSettings.X265_SCORE, fake.score(4, "x265 (Relayarr)"))
        assertTrue(settings.read(ArrSettings.Format.X265).on)

        val refusing = FakeArr().apply { refuse = "Must be unique" }
        val refused = apply("Sonarr", "x265") { arrSettings(refusing).changes(ArrSettings.Format.X265, true) }
        assertEquals("Must be unique", refused.refused)
        assertEquals("Couldn't save. Sonarr says: Must be unique.", refused.said())
    }

    private fun sabSettings(fake: FakeSab, hour: Int = 12) = SabSettings(ApiClient(fake.client(), "SABnzbd", "http://sab:8080", ""), "sab-key") { LocalTime.of(hour, 0) }

    @Test
    fun `SABnzbd's speed limit is kept as its schedule's speed lines, loaded at once, the household's other lines kept`() = runBlocking {
        val fake = FakeSab(listOf("1 30 2 1234567 pause", "1 0 9 12345 speedlimit 50%"))
        val sab = sabSettings(fake, hour = 12)
        val before = sab.read()
        assertEquals(listOf("1 0 9 12345 speedlimit 50%"), before.speed.custom, "a schedule of its own shape is shown as it is")
        val done = apply("SABnzbd", "speed") { sab.speedChanges(5.0, 23, 7) }
        assertNull(done.refused)
        assertEquals(listOf("1 30 2 1234567 pause", "1 0 23 1234567 speedlimit 0", "1 0 7 1234567 speedlimit 5M"), fake.lines)
        assertEquals(1, fake.schedulerRestarts, "SABnzbd loads the new schedule now")
        assertEquals("5M", fake.speedlimit, "at noon, limited")
        val after = sab.read().speed
        assertEquals(5.0, after.limit)
        assertEquals(23, after.fullFrom)
        assertEquals(7, after.fullUntil)
        assertTrue(after.custom.isEmpty())
        // At night it's at full speed at once.
        apply("SABnzbd", "speed") { sabSettings(fake, hour = 2).speedChanges(2.5, 23, 7) }
        assertEquals("0", fake.speedlimit)
        // No window: one line, all day. No limit: no speed lines at all.
        apply("SABnzbd", "speed") { sab.speedChanges(8.0, null, null) }
        assertEquals(listOf("1 30 2 1234567 pause", "1 0 0 1234567 speedlimit 8M"), fake.lines)
        // One line alone stays one line, never its words.
        fake.lines = emptyList()
        apply("SABnzbd", "speed") { sab.speedChanges(8.0, null, null) }
        assertEquals(listOf("1 0 0 1234567 speedlimit 8M"), fake.lines)
        fake.lines = listOf("1 30 2 1234567 pause", "1 0 0 1234567 speedlimit 8M")
        assertEquals(8.0, sab.read().speed.limit)
        apply("SABnzbd", "speed") { sab.speedChanges(null, null, null) }
        assertEquals(listOf("1 30 2 1234567 pause"), fake.lines)
        assertEquals("0", fake.speedlimit)
        assertNull(sab.read().speed.limit)
    }

    @Test
    fun `removing failed downloads is a nightly line in SABnzbd's schedule, and a refusal is said`() = runBlocking {
        val fake = FakeSab()
        val sab = sabSettings(fake)
        assertFalse(sab.read().removeFailed)
        apply("SABnzbd", "removefailed") { sab.removeFailedChanges(true) }
        assertEquals(listOf("1 0 4 1234567 remove_failed"), fake.lines)
        assertTrue(sab.read().removeFailed)
        assertTrue(sab.removeFailedChanges(true).isEmpty())
        apply("SABnzbd", "removefailed") { sab.removeFailedChanges(false) }
        assertTrue(fake.lines.isEmpty())
        // Its scheduling page refusing to load it: saved, and said so.
        fake.pageRefused = true
        val unloaded = apply("SABnzbd", "removefailed") { sab.removeFailedChanges(true) }
        assertEquals(listOf("1 0 4 1234567 remove_failed"), fake.lines)
        assertTrue(unloaded.refused!!.startsWith("it saved the new schedule but didn't load it"), unloaded.refused)
        assertTrue("takes effect once SABnzbd restarts" in unloaded.refused!!)
        fake.pageRefused = false
        fake.lines = emptyList()
        fake.locked = true
        val refused = apply("SABnzbd", "removefailed") { sab.removeFailedChanges(true) }
        assertEquals("Configuration locked", refused.refused)
    }

    // -- On the page ---------------------------------------------------------------------------------------------------

    private class Page(val client: HttpClient, val settings: SettingsStore) {
        var cookie: String? = null
        suspend fun get(path: String): HttpResponse = client.get(path) { header("Cookie", "${Admin.COOKIE}=$cookie") }
        suspend fun post(path: String, vararg fields: Pair<String, String>): HttpResponse =
            client.submitForm(path, parameters { fields.forEach { (k, v) -> append(k, v) } }) { header("Cookie", "${Admin.COOKIE}=$cookie") }
    }

    private fun withPage(allowed: Boolean, arr: FakeArr, sab: FakeSab, run: Set<relayarr.apps.OwnApp> = emptySet(), down: Boolean = false, block: suspend Page.() -> Unit) = testApplication {
        val dir = Files.createTempDirectory("relayarr-popular")
        val settings = SettingsStore(dir)
        settings.update { it.copy(account = Account.of("me", "a long password"), apps = mapOf("sonarr" to AppChoice(AppChoice.MINE, "http://sonarr:8989", "k")),
            allowed = if (allowed) setOf("sonarr", "sabnzbd") else emptySet()) }
        val sources = listOf(FakeSource())
        val connector = Connector(Pairings(StateStore(dir), sources), sources, pairingPage = Admin.PAIRING_PAGE)
        val scope = CoroutineScope(SupervisorJob())
        val apps = HttpClient(MockEngine { request ->
            if (down && request.url.host != "sab") throw java.net.ConnectException("Connection refused")
            if (request.url.host == "sab") with(sab) { handle(request) } else with(arr) { handle(request) }
        })
        val supervisor = Supervisor(scope)
        val own = OwnApps(run, dir, apps, supervisor, "python3", scope = scope).also { o -> run.forEach(o::started) }
        // An app Relayarr runs that answers is running: a stand-in process under its name, so its box shows.
        if (!down) {
            val waits = if (System.getProperty("os.name").startsWith("Windows")) listOf("ping", "-n", "60", "127.0.0.1") else listOf("sleep", "60")
            run.forEach { app -> supervisor.start(app.key) { relayarr.apps.Launch(waits, dir, emptyMap(), dir.resolve("${app.key}.log")) } }
            kotlinx.coroutines.withTimeout(10_000) { while (run.any { supervisor.state(it.key) !is relayarr.apps.Supervisor.State.Running }) kotlinx.coroutines.delay(10) }
        }
        val log = relayarr.events.EventLog(dir.resolve("events"))
        val events = relayarr.events.Events(log, relayarr.events.Delivery(log, scope), { emptyList() }, relayarr.source.PathMap(), relayarr.events.Seen(dir))
        val env = mapOf("RELAYARR_DATA" to dir.toString(), "SONARR_URL" to "http://sonarr:8989", "SONARR_API_KEY" to "k",
            "SABNZBD_URL" to "http://sab:8080", "SABNZBD_API_KEY" to "sab-key")
        val core = Core(Config(env), ApiClient(apps, "Sonarr", "http://sonarr:8989", "k"), null, sources, relayarr.setup.Setup(emptyList()),
            relayarr.events.HistoryCatchUp(emptyList(), events, dir), events, emptyList(), null)
        val admin = Admin(settings, connector, own, env, apps, runtime = { core }, setupCode = relayarr.server.SetupCode(dir, "TEST-CODE-2345"))
        application { connector(connector, page = false) { with(admin) { routes() } } }
        val page = Page(createClient { followRedirects = false }, settings)
        page.cookie = settings.newSession()
        try { page.block() } finally { run.forEach { supervisor.stop(it.key) } }
    }

    private fun String.setting(key: String) = substringAfter("data-setting=\"$key\"", "").substringBefore("</form>")

    @Test
    fun `Quick settings show each app's settings as they are now, and each applies at once and says how it went`() =
        withPage(true, FakeArr(), FakeSab()) {
            val page = get("/").bodyAsText()
            assertTrue("Shows <span>· your Sonarr</span>" in page, page.substringAfter("id=\"quick\"").take(1500))
            assertTrue("aria-label=\"Only the original language, shows\">" in page.setting("sonarr.language"), page.setting("sonarr.language"))
            assertTrue("""<option value="" selected>Automatic (HD-1080p)</option>""" in page.setting("sonarr.profile"), "Automatic, as the profile most of its shows use")
            assertTrue("placeholder=\"None\"" in page.setting("sabnzbd.speed") && "value=\"\"" in page.setting("sabnzbd.speed"), "no limit")
            assertTrue("aria-label=\"Clear failed downloads\">" in page.setting("sabnzbd.removefailed"), "off")
            assertTrue("radarr." !in page && "Movies" !in page.substringAfter("id=\"quick\""), "only the apps Relayarr uses")
            assertTrue("<noscript><button>Save</button></noscript>" in page.setting("sonarr.language"), "a Save button without the page's script")

            // From the page's script: a sentence.
            val applied = client.submitForm("/settings/app/sonarr/language", parameters { append("on", "on") }) {
                header("Cookie", "${Admin.COOKIE}=$cookie"); header("Accept", "application/json")
            }
            assertEquals(HttpStatusCode.OK, applied.status)
            assertTrue(applied.bodyAsText().startsWith("""{"ok":true,"said":"Saved.""""), applied.bodyAsText())
            assertTrue("aria-label=\"Only the original language, shows\" checked" in get("/").bodyAsText().setting("sonarr.language"), "read again: on")
            // Without it: the page again, how it went under the setting.
            val after = post("/settings/app/sonarr/language").bodyAsText()
            assertTrue("<p class=\"said tested ok\" data-said>Saved." in after.setting("sonarr.language"), after.setting("sonarr.language"))
            assertTrue("aria-label=\"Only the original language, shows\" checked" !in after.setting("sonarr.language"), "a form sent without the switch turns it off")

            post("/settings/app/sabnzbd/speed", "limit" to "4", "scheduled" to "on", "fullFrom" to "1", "fullUntil" to "7")
            val speed = get("/").bodyAsText().setting("sabnzbd.speed")
            assertTrue("value=\"4\"" in speed && "aria-label=\"Full speed at night\" checked" in speed, speed)
        }

    @Test
    fun `the household's own app is locked until they allow Relayarr to change it, once`() {
        val arr = FakeArr()
        val sab = FakeSab()
        withPage(false, arr, sab) {
            val page = get("/").bodyAsText()
            assertTrue("Changes here overwrite your Sonarr&#39;s settings." in page || "Changes here overwrite your Sonarr's settings." in page, page.substringAfter("sonarr-settings").take(800))
            assertTrue("action=\"/settings/allow/sonarr\"" in page && "action=\"/settings/allow/sabnzbd\"" in page)
            assertTrue("disabled" in page.setting("sonarr.language") && "disabled" in page.setting("sabnzbd.removefailed"))
            assertTrue("disabled" !in page.setting("sonarr.profile"), "which profile Relayarr's titles get is never locked")
            val kept = post("/settings/app/sonarr/language", "on" to "on").bodyAsText()
            assertTrue("Nothing was changed. First, allow changes to your Sonarr." in kept, kept.substringAfter("sonarr-settings").take(800))
            post("/settings/app/sabnzbd/removefailed", "on" to "on")
            assertTrue(arr.changes.isEmpty(), "${arr.changes}")
            assertTrue(sab.calls.none { it in setOf("set_config", "config") } && sab.schedulerRestarts == 0, "${sab.calls}")

            assertEquals(HttpStatusCode.Found, post("/settings/allow/sonarr").status)
            assertEquals(setOf("sonarr"), settings.get().allowed)
            val after = get("/").bodyAsText()
            assertTrue("action=\"/settings/allow/sonarr\"" !in after && "disabled" !in after.setting("sonarr.language"))
            assertTrue("disabled" in after.setting("sabnzbd.removefailed"), "each app allowed on its own")
            post("/settings/app/sonarr/language", "on" to "on")
            assertTrue(arr.changes.isNotEmpty(), "allowed, a switch changes their Sonarr")

            // Their Sonarr at another address is another app: asked again.
            post("/apps", "sonarr.mode" to "mine", "sonarr.url" to "http://sonarr:8989", "sonarr.apiKey" to "k", "radarr.mode" to "none", "prowlarr.mode" to "none", "sabnzbd.mode" to "mine", "sabnzbd.url" to "http://sab:8080", "sabnzbd.apiKey" to "sab-key")
            assertEquals(setOf("sonarr"), settings.get().allowed, "the same Sonarr stays allowed")
            post("/apps", "sonarr.mode" to "mine", "sonarr.url" to "http://sonarr2:8989", "sonarr.apiKey" to "k", "radarr.mode" to "none", "prowlarr.mode" to "none", "sabnzbd.mode" to "mine", "sabnzbd.url" to "http://sab:8080", "sabnzbd.apiKey" to "sab-key")
            assertEquals("http://sonarr2:8989", settings.get().apps["sonarr"]?.url)
            assertTrue(settings.get().allowed.isEmpty(), "another Sonarr is locked again")
        }
    }

    @Test
    fun `the profile for new titles is chosen with its own Apply, kept as the page's choice`() = withPage(false, FakeArr(), FakeSab()) {
        assertNull(settings.get().apps["sonarr"]?.profile)
        post("/settings/app/sonarr/profile", "profile" to "Any")
        assertEquals("Any", settings.get().apps["sonarr"]?.profile, "Relayarr's own setting: applied while their Sonarr is locked too")
        assertEquals("http://sonarr:8989", settings.get().apps["sonarr"]?.url, "the rest of the choice as it was")
        post("/settings/app/sonarr/profile", "profile" to "")
        assertEquals("", settings.get().apps["sonarr"]?.profile, "Automatic")
    }

    @Test
    fun `with several folders in their own app, the page says which new titles go in, and lets them pick`() {
        val arr = FakeArr()
        withPage(false, arr, FakeSab()) {
            assertTrue("sonarr.folder" !in get("/").bodyAsText(), "nothing to pick from one")
            arr.folders = listOf("/tv", "/more/tv")
            assertTrue("""<option value="/tv" selected>""" in get("/").bodyAsText().setting("sonarr.folder"))
            post("/settings/app/sonarr/folder", "folder" to "/more/tv")
            assertEquals("/more/tv", settings.get().apps["sonarr"]?.folder, "Relayarr's own setting: while their Sonarr is locked too")
            assertTrue("""<option value="/more/tv" selected>""" in get("/").bodyAsText().setting("sonarr.folder"))
            post("/settings/app/sonarr/folder", "folder" to "/elsewhere")
            assertEquals("/more/tv", settings.get().apps["sonarr"]?.folder, "only one it has")
            assertTrue(arr.changes.isEmpty(), "nothing changes in their Sonarr")
        }
    }

    @Test
    fun `a rule the household made itself is named in its own app, and left as it is by a switch sent anyway`() {
        val arr = FakeArr(listOf(format(3, "No HEVC here", "ReleaseTitleSpecification", false, JsonPrimitive("\\b(x265|HEVC)\\b"))))
        arr.profiles[4] = JsonObject(arr.profiles.getValue(4) + ("formatItems" to buildJsonArray { add(buildJsonObject { put("format", 3); put("name", "No HEVC here"); put("score", -10000) }) }))
        withPage(true, arr, FakeSab()) {
            val page = get("/").bodyAsText()
            assertEquals("", page.setting("sonarr.x265"), "no switch for it")
            assertTrue("Your Sonarr has its own rule for this." in page.substringAfter("Prefer smaller files"), page.substringAfter("id=\"quick\"").take(2500))
            val kept = client.submitForm("/settings/app/sonarr/x265", parameters { append("on", "on") }) {
                header("Cookie", "${Admin.COOKIE}=$cookie"); header("Accept", "application/json")
            }.bodyAsText()
            assertEquals("""{"ok":true,"said":"Your Sonarr has its own rule for this, so nothing was changed. Change it in Sonarr."}""", kept)
            assertTrue(arr.changes.isEmpty(), "never reset by a switch sent anyway: ${arr.changes}")
            // An explicit choice still changes it.
            post("/settings/app/sonarr/x265", "choice" to "off")
            assertEquals(0, arr.score(4, "No HEVC here"), "Off, picked: 0")
            post("/settings/app/sonarr/x265", "choice" to "on")
            assertEquals(ArrSettings.X265_SCORE, arr.score(4, "No HEVC here"))
        }
    }

    @Test
    fun `a speed schedule of the household's own is named in SABnzbd, and kept by a limit sent anyway`() {
        val sab = FakeSab(listOf("1 30 2 1234567 pause", "1 0 9 12345 speedlimit 50%", "0 0 18 67 speedlimit 2M"))
        withPage(true, FakeArr(), sab) {
            val page = get("/").bodyAsText()
            assertEquals("", page.setting("sabnzbd.speed"), "no speed controls")
            assertTrue("Your SABnzbd has its own speed schedule." in page)
            val kept = client.submitForm("/settings/app/sabnzbd/speed", parameters { append("limit", "5") }) {
                header("Cookie", "${Admin.COOKIE}=$cookie"); header("Accept", "application/json")
            }.bodyAsText()
            assertTrue("Your SABnzbd has its own speed schedule, so nothing was changed. Change it in SABnzbd." in kept)
            assertEquals(listOf("1 30 2 1234567 pause", "1 0 9 12345 speedlimit 50%", "0 0 18 67 speedlimit 2M"), sab.lines, "untouched")
            post("/settings/app/sabnzbd/speed", "limit" to "3", "replace" to "on")
            assertEquals(listOf("1 30 2 1234567 pause", "1 0 0 1234567 speedlimit 3M"), sab.lines)
        }
    }

    @Test
    fun `x265 is matched only by a plain positive pattern for it`() {
        assertTrue(ArrSettings.findsX265("""[xh][ ._-]?265|\bHEVC(\b|\d)"""))
        assertTrue(ArrSettings.findsX265("""\b(x265|HEVC)\b"""))
        assertTrue(ArrSettings.findsX265("""(?i)h\.?265"""))
        assertFalse(ArrSettings.findsX265("""^(?!.*(x265|HEVC))"""), "a negative lookahead means the opposite")
        assertFalse(ArrSettings.findsX265("""(?<!x)265"""))
        assertFalse(ArrSettings.findsX265("""x264"""))
        assertFalse(ArrSettings.findsX265(""".*"""), "matching everything isn't about x265")
        assertFalse(ArrSettings.findsX265("""265("""), "a pattern that isn't one")
    }

    @Test
    fun `in the Sonarr Relayarr installed, its quality is one of Relayarr's two in plain words, or one the household made there`() =
        withPage(false, FakeArr().apply { addProfile(7, relayarr.setup.ArrRecipe.PROFILE_1080); addProfile(8, relayarr.setup.ArrRecipe.PROFILE_4K); addProfile(9, "Kids") }, FakeSab(), run = setOf(relayarr.apps.OwnApp.SONARR)) {
            val row = get("/").bodyAsText().setting("sonarr.profile")
            assertTrue("aria-label=\"Quality for new shows\"" in row, row)
            assertTrue(""">1080p</option>""" in row && """>4K when there is one</option>""" in row, row)
            assertTrue("""<option value="Kids">Kids</option>""" in row, "the household's own, by name")
            assertTrue("Relayarr HD-1080p</option>" !in row, "Relayarr's own never by its name")
            assertTrue(""">HD-1080p</option>""" !in row && """>Any</option>""" !in row, "never the ones Sonarr came with: $row")
        }

    @Test
    fun `in an app Relayarr owns a switch is scored in both its profiles, so choosing the other keeps it`() {
        val arr = FakeArr().apply { addProfile(7, relayarr.setup.ArrRecipe.PROFILE_1080); addProfile(8, relayarr.setup.ArrRecipe.PROFILE_4K) }
        withPage(false, arr, FakeSab(), run = setOf(relayarr.apps.OwnApp.SONARR)) {
            assertTrue(post("/settings/app/sonarr/language", "on" to "on").status.value < 400)
            assertEquals(-10000, arr.score(7, "Not original language"))
            assertEquals(-10000, arr.score(8, "Not original language"), "Relayarr's other profile follows")
            assertEquals(0, arr.score(4, "Not original language"), "never a profile of the household's")
            post("/settings/app/sonarr/profile", "profile" to relayarr.setup.ArrRecipe.PROFILE_4K)
            assertTrue(post("/settings/app/sonarr/language").status.value < 400)
            assertEquals(0, arr.score(8, "Not original language"))
            assertEquals(0, arr.score(7, "Not original language"), "switched off from the 4K profile, off in 1080p too")
        }
    }

    @Test
    fun `a profile is chosen for Relayarr's own Sonarr too, and kept for what it adds`() =
        withPage(false, FakeArr().apply { addProfile(7, relayarr.setup.ArrRecipe.PROFILE_1080); addProfile(8, relayarr.setup.ArrRecipe.PROFILE_4K) }, FakeSab(), run = setOf(relayarr.apps.OwnApp.SONARR)) {
            val r = post("/settings/app/sonarr/profile", "profile" to relayarr.setup.ArrRecipe.PROFILE_4K)
            assertTrue(r.status.value < 400, "${r.status}")
            assertEquals(relayarr.setup.ArrRecipe.PROFILE_4K, settings.get().apps.getValue("sonarr").profile)
        }

    @Test
    fun `the page after choosing a profile shows the new one at once`() = withPage(true, FakeArr(), FakeSab()) {
        val after = post("/settings/app/sonarr/profile", "profile" to "Any").bodyAsText()
        assertTrue("""<option value="Any" selected>Any</option>""" in after.setting("sonarr.profile"), after.setting("sonarr.profile"))
    }

    @Test
    fun `an app Relayarr is still starting has no settings yet, and the household's that doesn't answer is said so`() {
        withPage(false, FakeArr(), FakeSab(), run = setOf(relayarr.apps.OwnApp.SONARR), down = true) {
            val page = get("/").bodyAsText()
            assertTrue("data-setting=\"sonarr." !in page && "couldn&#39;t read Sonarr" !in page, "its box comes once it runs")
            assertTrue("data-setting=\"sabnzbd.speed\"" in page, "the others' are there meanwhile")
        }
        withPage(true, FakeArr(), FakeSab(), down = true) {
            val page = get("/").bodyAsText()
            assertTrue("class=\"tested error\">Can't show Sonarr's settings." in page, "the household's Sonarr is said not to answer")
        }
    }

    @Test
    fun `an app's refusal shows its reason beside the setting`() {
        val arr = FakeArr().apply { refuse = "Profile is in use" }
        withPage(true, arr, FakeSab()) {
            val r = post("/settings/app/sonarr/x265", "choice" to "on")
            assertEquals(HttpStatusCode.UnprocessableEntity, r.status)
            assertTrue("Couldn&#39;t save. Sonarr says: Profile is in use." in r.bodyAsText())
        }
    }
}
