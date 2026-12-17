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
import relayarr.setup.SetupMode
import java.nio.file.Files
import java.time.LocalTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The apps' popular settings on Relayarr's page: read live, each changed only by its own Apply, planned in plan mode. */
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

    private fun arrSettings(fake: FakeArr) = ArrSettings(ApiClient(fake.client(), "Sonarr", "http://sonarr:8989", "k")) { 4 }

    @Test
    fun `only the original language adds its format where there's none, scores it -10000, and turns off to 0`() = runBlocking {
        val fake = FakeArr()
        val settings = arrSettings(fake)
        assertFalse(settings.read(ArrSettings.Format.LANGUAGE).on)
        val done = apply("Sonarr", "language", plan = false) { settings.changes(ArrSettings.Format.LANGUAGE, true) }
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
        apply("Sonarr", "language", plan = false) { settings.changes(ArrSettings.Format.LANGUAGE, false) }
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
        apply("Sonarr", "language", plan = false) { settings.changes(ArrSettings.Format.LANGUAGE, true) }
        apply("Sonarr", "x265", plan = false) { settings.changes(ArrSettings.Format.X265, true) }
        assertTrue(fake.changes.none { it.startsWith("POST") }, "no format added: ${fake.changes}")
        assertEquals(-10000, fake.score(4, "Foreign dubs"))
        assertEquals(ArrSettings.X265_SCORE, fake.score(4, "HEVC please"))
        assertNull(fake.score(4, "x265"), "a negated title format isn't the same thing")
    }

    @Test
    fun `x265 adds its format beside one of another meaning that has the name, and a refusal is said in the app's words`() = runBlocking {
        val fake = FakeArr(listOf(format(3, "x265", "ReleaseTitleSpecification", true, JsonPrimitive("x265"))))
        val settings = arrSettings(fake)
        apply("Sonarr", "x265", plan = false) { settings.changes(ArrSettings.Format.X265, true) }
        assertEquals("x265 (Relayarr)", fake.formats.last()["name"].str())
        assertEquals(ArrSettings.X265_SCORE, fake.score(4, "x265 (Relayarr)"))
        assertTrue(settings.read(ArrSettings.Format.X265).on)

        val refusing = FakeArr().apply { refuse = "Must be unique" }
        val refused = apply("Sonarr", "x265", plan = false) { arrSettings(refusing).changes(ArrSettings.Format.X265, true) }
        assertEquals("Must be unique", refused.refused)
        assertEquals("Sonarr refused: Must be unique", refused.said())
    }

    @Test
    fun `planning says what Apply would change and changes nothing`() = runBlocking {
        val fake = FakeArr()
        val planned = apply("Sonarr", "language", plan = true) { arrSettings(fake).changes(ArrSettings.Format.LANGUAGE, true) }
        assertTrue(planned.planned)
        assertEquals(listOf("add the custom format \"Not original language\"", "score \"Not original language\" -10000 in the profile \"HD-1080p\""), planned.changes)
        assertTrue(fake.changes.isEmpty())
        assertTrue(planned.said().startsWith("Plan only, so nothing was changed."))
        val sab = FakeSab()
        val sabPlan = apply("SABnzbd", "speed", plan = true) { SabSettings(ApiClient(sab.client(), "SABnzbd", "http://sab:8080", ""), "sab-key").speedChanges(5.0, null, null) }
        assertEquals(listOf("limit downloads to 5 MB/s at all hours"), sabPlan.changes)
        assertTrue("set_config" !in sab.calls && "config" !in sab.calls && sab.schedulerRestarts == 0)
    }

    private fun sabSettings(fake: FakeSab, hour: Int = 12) = SabSettings(ApiClient(fake.client(), "SABnzbd", "http://sab:8080", ""), "sab-key") { LocalTime.of(hour, 0) }

    @Test
    fun `SABnzbd's speed limit is kept as its schedule's speed lines, loaded at once, the household's other lines kept`() = runBlocking {
        val fake = FakeSab(listOf("1 30 2 1234567 pause", "1 0 9 12345 speedlimit 50%"))
        val sab = sabSettings(fake, hour = 12)
        val before = sab.read()
        assertEquals(listOf("1 0 9 12345 speedlimit 50%"), before.speed.custom, "a schedule of its own shape is shown as it is")
        val done = apply("SABnzbd", "speed", plan = false) { sab.speedChanges(5.0, 23, 7) }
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
        apply("SABnzbd", "speed", plan = false) { sabSettings(fake, hour = 2).speedChanges(2.5, 23, 7) }
        assertEquals("0", fake.speedlimit)
        // No window: one line, all day. No limit: no speed lines at all.
        apply("SABnzbd", "speed", plan = false) { sab.speedChanges(8.0, null, null) }
        assertEquals(listOf("1 30 2 1234567 pause", "1 0 0 1234567 speedlimit 8M"), fake.lines)
        // One line alone stays one line, never its words.
        fake.lines = emptyList()
        apply("SABnzbd", "speed", plan = false) { sab.speedChanges(8.0, null, null) }
        assertEquals(listOf("1 0 0 1234567 speedlimit 8M"), fake.lines)
        fake.lines = listOf("1 30 2 1234567 pause", "1 0 0 1234567 speedlimit 8M")
        assertEquals(8.0, sab.read().speed.limit)
        apply("SABnzbd", "speed", plan = false) { sab.speedChanges(null, null, null) }
        assertEquals(listOf("1 30 2 1234567 pause"), fake.lines)
        assertEquals("0", fake.speedlimit)
        assertNull(sab.read().speed.limit)
    }

    @Test
    fun `removing failed downloads is a nightly line in SABnzbd's schedule, and a refusal is said`() = runBlocking {
        val fake = FakeSab()
        val sab = sabSettings(fake)
        assertFalse(sab.read().removeFailed)
        apply("SABnzbd", "removefailed", plan = false) { sab.removeFailedChanges(true) }
        assertEquals(listOf("1 0 4 1234567 remove_failed"), fake.lines)
        assertTrue(sab.read().removeFailed)
        assertTrue(sab.removeFailedChanges(true).isEmpty())
        apply("SABnzbd", "removefailed", plan = false) { sab.removeFailedChanges(false) }
        assertTrue(fake.lines.isEmpty())
        // Its scheduling page refusing to load it: saved, and said so.
        fake.pageRefused = true
        val unloaded = apply("SABnzbd", "removefailed", plan = false) { sab.removeFailedChanges(true) }
        assertEquals(listOf("1 0 4 1234567 remove_failed"), fake.lines)
        assertTrue(unloaded.refused!!.startsWith("it saved the new schedule but didn't load it"), unloaded.refused)
        assertTrue("takes effect once SABnzbd restarts" in unloaded.refused!!)
        fake.pageRefused = false
        fake.lines = emptyList()
        fake.locked = true
        val refused = apply("SABnzbd", "removefailed", plan = false) { sab.removeFailedChanges(true) }
        assertEquals("Configuration locked", refused.refused)
    }

    // -- On the page ---------------------------------------------------------------------------------------------------

    private class Page(val client: HttpClient, val settings: SettingsStore) {
        var cookie: String? = null
        suspend fun get(path: String): HttpResponse = client.get(path) { header("Cookie", "${Admin.COOKIE}=$cookie") }
        suspend fun post(path: String, vararg fields: Pair<String, String>): HttpResponse =
            client.submitForm(path, parameters { fields.forEach { (k, v) -> append(k, v) } }) { header("Cookie", "${Admin.COOKIE}=$cookie") }
    }

    private fun withPage(mode: SetupMode, arr: FakeArr, sab: FakeSab, block: suspend Page.() -> Unit) = testApplication {
        val dir = Files.createTempDirectory("relayarr-popular")
        val settings = SettingsStore(dir)
        settings.update { it.copy(account = Account.of("me", "a long password"), apps = mapOf("sonarr" to AppChoice(AppChoice.MINE, "http://sonarr:8989", "k"))) }
        val sources = listOf(FakeSource())
        val connector = Connector(Pairings(StateStore(dir), sources), sources, pairingPage = Admin.PAIRING_PAGE)
        val scope = CoroutineScope(SupervisorJob())
        val apps = HttpClient(MockEngine { request ->
            if (request.url.host == "sab") with(sab) { handle(request) } else with(arr) { handle(request) }
        })
        val own = OwnApps(emptySet(), dir, apps, Supervisor(scope), "python3", scope = scope)
        val log = relayarr.events.EventLog(dir.resolve("events"))
        val events = relayarr.events.Events(log, relayarr.events.Delivery(log, scope), { emptyList() }, relayarr.source.PathMap(), relayarr.events.Seen(dir))
        val env = mapOf("RELAYARR_DATA" to dir.toString(), "RELAYARR_SETUP" to mode.name, "SONARR_URL" to "http://sonarr:8989", "SONARR_API_KEY" to "k",
            "SABNZBD_URL" to "http://sab:8080", "SABNZBD_API_KEY" to "sab-key")
        val core = Core(Config(env), ApiClient(apps, "Sonarr", "http://sonarr:8989", "k"), null, sources, relayarr.setup.Setup(emptyList(), mode),
            relayarr.events.HistoryCatchUp(emptyList(), events, dir), events, emptyList(), null)
        val admin = Admin(settings, connector, own, env, apps, runtime = { core }, setupCode = relayarr.server.SetupCode(dir, "TEST-CODE-2345"))
        application { connector(connector, page = false) { with(admin) { routes() } } }
        val page = Page(createClient { followRedirects = false }, settings)
        page.cookie = settings.newSession()
        page.block()
    }

    private fun String.setting(key: String) = substringAfter("data-setting=\"$key\"", "").substringBefore("</form>")

    @Test
    fun `the Settings tab shows each app's settings as they are now, and Apply changes one and shows it read again`() =
        withPage(SetupMode.ADOPT, FakeArr(), FakeSab()) {
            val page = get("/settings").bodyAsText()
            assertTrue("Your apps' settings" in page)
            assertTrue("Now: <span data-now>Off · no custom format for it yet</span>" in page.setting("sonarr.language"), page.setting("sonarr.language"))
            assertTrue("<b>HD-1080p</b> (Automatic)" in page.setting("sonarr.profile"), "Automatic, as the profile most of its shows use")
            assertTrue("No limit" in page.setting("sabnzbd.speed"))
            assertTrue("Off" in page.setting("sabnzbd.removefailed"))
            assertTrue("radarr." !in page, "only the apps Relayarr uses")

            val applied = post("/settings/app/sonarr/language", "choice" to "on")
            assertEquals(HttpStatusCode.OK, applied.status)
            val after = applied.bodyAsText()
            assertTrue("Done: Add the custom format" in after, after.substringAfter("sonarr-settings").take(800))
            assertTrue("Now: <span data-now>On · the custom format &quot;Not original language&quot;, scored -10000 in <span class=\"nowrap\">&quot;HD-1080p&quot;</span></span>" in after.setting("sonarr.language"))

            post("/settings/app/sabnzbd/speed", "limit" to "4", "scheduled" to "on", "fullFrom" to "1", "fullUntil" to "7")
            assertTrue("4 MB/s, full speed from 01:00 until 07:00" in get("/settings").bodyAsText().setting("sabnzbd.speed"))
        }

    @Test
    fun `in plan mode Apply says what it would change of the household's apps, and changes nothing`() {
        val arr = FakeArr()
        val sab = FakeSab()
        withPage(SetupMode.PLAN, arr, sab) {
            val page = get("/settings").bodyAsText()
            assertTrue("Relayarr only plans changes to your Sonarr (<code>RELAYARR_SETUP=plan</code>)" in page)
            val planned = post("/settings/app/sonarr/language", "choice" to "on").bodyAsText()
            assertTrue("Plan only, so nothing was changed. Applying would add the custom format &quot;Not original language&quot;" in planned, planned.substringAfter("sonarr-settings").take(800))
            post("/settings/app/sabnzbd/speed", "limit" to "4")
            post("/settings/app/sabnzbd/removefailed", "on" to "on")
            assertTrue(arr.changes.isEmpty(), "${arr.changes}")
            assertTrue(sab.calls.none { it in setOf("set_config", "config") } && sab.schedulerRestarts == 0, "${sab.calls}")
        }
    }

    @Test
    fun `the profile for new titles is chosen with its own Apply, kept as the page's choice`() = withPage(SetupMode.PLAN, FakeArr(), FakeSab()) {
        assertNull(settings.get().apps["sonarr"]?.profile)
        post("/settings/app/sonarr/profile", "profile" to "Any")
        assertEquals("Any", settings.get().apps["sonarr"]?.profile, "Relayarr's own setting: applied in plan mode too")
        assertEquals("http://sonarr:8989", settings.get().apps["sonarr"]?.url, "the rest of the choice as it was")
        post("/settings/app/sonarr/profile", "profile" to "")
        assertEquals("", settings.get().apps["sonarr"]?.profile, "Automatic")
    }

    @Test
    fun `a score of the household's own is shown as theirs, kept by an untouched Apply, and changed only by an explicit On or Off`() {
        val arr = FakeArr(listOf(format(3, "No HEVC here", "ReleaseTitleSpecification", false, JsonPrimitive("\\b(x265|HEVC)\\b"))))
        arr.profiles[4] = JsonObject(arr.profiles.getValue(4) + ("formatItems" to buildJsonArray { add(buildJsonObject { put("format", 3); put("name", "No HEVC here"); put("score", -10000) }) }))
        withPage(SetupMode.ADOPT, arr, FakeSab()) {
            val row = get("/settings").bodyAsText().setting("sonarr.x265")
            assertTrue("Now: <span data-now>Your own score (-10000)" in row, row)
            assertTrue("""value="keep" checked> Keep your own score (-10000)""" in row, row)
            val kept = post("/settings/app/sonarr/x265", "choice" to "keep").bodyAsText()
            assertTrue("Your own score stays as it is, so nothing was changed. Pick On or Off to change it." in kept, kept.substringAfter("sonarr-settings").take(600))
            assertTrue(arr.changes.isEmpty(), "never reset by an Apply that picked nothing: ${arr.changes}")
            assertTrue("Nothing was changed: pick On or Off first." in post("/settings/app/sonarr/x265").bodyAsText())
            assertTrue(arr.changes.isEmpty(), "nor by one with no choice at all")
            post("/settings/app/sonarr/x265", "choice" to "off")
            assertEquals(0, arr.score(4, "No HEVC here"), "Off, picked: 0")
            post("/settings/app/sonarr/x265", "choice" to "on")
            assertEquals(ArrSettings.X265_SCORE, arr.score(4, "No HEVC here"))
        }
    }

    @Test
    fun `a speed schedule of the household's own is described, and kept by an Apply that doesn't ask to replace it`() {
        val sab = FakeSab(listOf("1 30 2 1234567 pause", "1 0 9 12345 speedlimit 50%", "0 0 18 67 speedlimit 2M"))
        withPage(SetupMode.ADOPT, FakeArr(), sab) {
            val row = get("/settings").bodyAsText().setting("sabnzbd.speed")
            assertTrue("Your own speed schedule: 50% from 09:00, Mon–Fri; 2 MB/s from 18:00, Sat–Sun (turned off)" in row, row)
            assertTrue("name=\"replace\"" in row)
            val kept = post("/settings/app/sabnzbd/speed", "limit" to "5").bodyAsText()
            assertTrue("Your own speed schedule is kept, so nothing was changed. Tick Replace to use this limit instead." in kept)
            assertTrue(row.indexOf("Your speed schedule stays unless you tick Replace.") < row.indexOf("Leave it blank for no limit."), "Replace said first")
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
    fun `with RELAYARR_SETUP=own the household's Sonarr has Relayarr's profile, as titles do, and no picker`() = withPage(SetupMode.OWN, FakeArr().apply { addProfile(7, relayarr.setup.ArrRecipe.PROFILE) }, FakeSab()) {
        val page = get("/settings").bodyAsText()
        val row = page.setting("sonarr.profile")
        assertTrue("<b>Relayarr HD-1080p</b>" in row && "<select" !in row, row)
        assertTrue("in <span class=\"nowrap\">&quot;Relayarr HD-1080p&quot;</span>" in page.setting("sonarr.language"))
    }

    @Test
    fun `a profile is chosen for Relayarr's own Sonarr too, and kept for what it adds`() =
        withPage(SetupMode.OWN, FakeArr().apply { addProfile(7, relayarr.setup.ArrRecipe.PROFILE_1080); addProfile(8, relayarr.setup.ArrRecipe.PROFILE_4K) }, FakeSab()) {
            val r = post("/settings/app/sonarr/profile", "profile" to relayarr.setup.ArrRecipe.PROFILE_4K)
            assertTrue(r.status.value < 400, "${r.status}")
            assertEquals(relayarr.setup.ArrRecipe.PROFILE_4K, settings.get().apps.getValue("sonarr").profile)
        }

    @Test
    fun `the page after choosing a profile shows the new one at once, the formats read in it`() = withPage(SetupMode.ADOPT, FakeArr(), FakeSab()) {
        val after = post("/settings/app/sonarr/profile", "profile" to "Any").bodyAsText()
        assertTrue("Now: <span data-now><b>Any</b></span>" in after.setting("sonarr.profile"), after.setting("sonarr.profile"))
        assertTrue("in <span class=\"nowrap\">&quot;Any&quot;</span>" in after.setting("sonarr.language"))
    }

    @Test
    fun `an app's refusal shows its reason beside the setting`() {
        val arr = FakeArr().apply { refuse = "Profile is in use" }
        withPage(SetupMode.ADOPT, arr, FakeSab()) {
            val r = post("/settings/app/sonarr/x265", "choice" to "on")
            assertEquals(HttpStatusCode.UnprocessableEntity, r.status)
            assertTrue("Sonarr refused: Profile is in use" in r.bodyAsText())
        }
    }
}
