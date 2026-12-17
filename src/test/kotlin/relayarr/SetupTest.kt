package relayarr

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import relayarr.arr.ApiClient
import relayarr.arr.arr
import relayarr.arr.bool
import relayarr.arr.get
import relayarr.arr.int
import relayarr.arr.str
import relayarr.setup.ArrRecipe
import relayarr.setup.HookTarget
import relayarr.setup.Indexer
import relayarr.setup.ProwlarrRecipe
import relayarr.setup.PushedTo
import relayarr.setup.SabTarget
import relayarr.setup.SabnzbdFile
import relayarr.setup.SabnzbdIni
import relayarr.setup.SabnzbdRecipe
import relayarr.setup.Owned
import relayarr.setup.Recipe
import relayarr.setup.Secrets
import relayarr.setup.Setup
import relayarr.setup.SetUpRecord
import relayarr.setup.Step
import relayarr.setup.said
import relayarr.setup.field
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Setting the apps up from outside: each recipe against an app kept in memory (its lists and settings, with the
 * pinned images' own answers to start from), run until nothing's left to do, and run again doing nothing.
 */
class SetupTest {
    /** An app's API, kept in memory: lists by path (GET, POST adds with an id, PUT by id replaces), settings objects. */
    private class FakeApp(
        lists: Map<String, List<JsonElement>>,
        val objects: MutableMap<String, JsonElement> = mutableMapOf(),
        /** Paths it refuses to add to, as an app that checks what it's given and says no. */
        private val refuses: Set<String> = emptySet(),
        name: String = "Sonarr",
    ) {
        /** Paths whose changes fail for now (503), as an app still starting. */
        val failing = mutableSetOf<String>()
        /** How many times it refused. */
        var refused = 0
        val lists = lists.mapValues { it.value.toMutableList() }.toMutableMap()
        val changes = mutableListOf<String>()
        /** The paths read, in order. */
        val reads = mutableListOf<String>()

        val client = ApiClient(HttpClient(MockEngine { request -> answer(request) }), name, "http://app", "key")

        private fun badProfile(request: HttpRequestData, list: String): Boolean {
            val formats = lists["/customformat"] ?: return false
            if (list != "/qualityprofile") return false
            return body(request)["formatItems"].arr().mapNotNull { it["format"].int() }.toSet() != formats.mapNotNull { it["id"].int() }.toSet()
        }

        private fun body(request: HttpRequestData): JsonObject =
            Json.parseToJsonElement((request.body as TextContent).text).jsonObject

        fun io.ktor.client.engine.mock.MockRequestHandleScope.answer(request: HttpRequestData) = run {
            val path = request.url.encodedPath.removePrefix("/api/v3").removePrefix("/api/v1")
            val parts = path.trim('/').split('/')
            val list = "/" + parts.first()
            fun ok(json: JsonElement) = respond(json.toString(), HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
            fun refuseProfile() = respond(
                """[{"propertyName":"FormatItems","errorMessage":"All Custom Formats and no extra ones need to be present inside your Profile!"}]""",
                HttpStatusCode.BadRequest, headersOf("Content-Type", "application/json"),
            ).also { refused++ }
            when (request.method) {
                HttpMethod.Get -> reads.add(path).let { objects[path]?.let(::ok) } ?: lists[path]?.let { ok(JsonArray(it)) }
                    ?: parts.getOrNull(1)?.toIntOrNull()?.let { id -> lists[list]?.firstOrNull { it["id"].int() == id } }?.let(::ok)
                    ?: respondError(HttpStatusCode.NotFound)
                HttpMethod.Post if path in failing -> respondError(HttpStatusCode.ServiceUnavailable)
                HttpMethod.Put if list in failing -> respondError(HttpStatusCode.ServiceUnavailable)
                HttpMethod.Post if path in refuses -> respond(
                    """[{"propertyName":"","errorMessage":"Unable to connect to indexer"}]""", HttpStatusCode.BadRequest,
                    headersOf("Content-Type", "application/json"),
                ).also { refused++ }
                // As Sonarr and Radarr check a profile: every custom format there is, and no other.
                HttpMethod.Post if badProfile(request, list) -> refuseProfile()
                HttpMethod.Put if badProfile(request, list) -> refuseProfile()
                HttpMethod.Post -> {
                    val items = lists.getOrPut(list) { mutableListOf() }
                    val made = JsonObject(body(request) + ("id" to JsonPrimitive((items.maxOfOrNull { it["id"].int() ?: 0 } ?: 0) + 1)))
                    items += made
                    changes += "POST $path"
                    ok(made)
                }
                HttpMethod.Put -> {
                    val made = body(request)
                    if (path in objects || path !in lists && parts.size == 1) {
                        objects[path] = made
                    } else {
                        val items = lists.getValue(list)
                        items[items.indexOfFirst { it["id"].int() == parts[1].toInt() }] = made
                    }
                    changes += "PUT $path"
                    ok(made)
                }
                HttpMethod.Delete if parts.size == 2 && list in lists -> {
                    lists.getValue(list).removeIf { it["id"].int() == parts[1].toInt() }
                    changes += "DELETE $path"
                    ok(JsonObject(emptyMap()))
                }
                else -> respondError(HttpStatusCode.MethodNotAllowed)
            }
        }
    }

    private fun resource(path: String) = javaClass.getResource("/$path")!!.readText()
    private fun list(path: String) = Json.parseToJsonElement(resource(path)).arr()

    private val sabSchema = Json.parseToJsonElement(
        """[{"name":"","implementation":"Sabnzbd","configContract":"SabnzbdSettings","enable":false,"fields":[
        |{"name":"host","value":"localhost"},{"name":"port","value":8080},{"name":"useSsl","value":false},{"name":"apiKey"},
        |{"name":"tvCategory","value":"tv"},{"name":"movieCategory","value":"movies"}]}]""".trimMargin(),
    ).arr()

    /** Sonarr as the pinned image starts: its profiles, no root folder, format or download client, no recycle bin. */
    private fun freshSonarr() = FakeApp(
        mapOf(
            "/rootfolder" to emptyList(),
            "/customformat" to emptyList(),
            "/qualityprofile" to list("sonarr/qualityprofile.json"),
            "/downloadclient" to emptyList(),
        ),
        mutableMapOf(
            "/config/mediamanagement" to Json.parseToJsonElement("""{"id":1,"copyUsingHardlinks":true,"recycleBin":"","recycleBinCleanupDays":7}"""),
            "/downloadclient/schema" to JsonArray(sabSchema),
        ),
    )

    private val sab = SabTarget("sabnzbd", 8080, false, "sabkey")

    /** [recipe] as one Relayarr installed ([Owned]), as Relayarr wraps the apps it runs ([relayarr.apps.OwnApps.once]). */
    private fun owned(recipe: Recipe): Recipe = if (recipe is Owned) recipe else object : Recipe by recipe, Owned {}

    /** Sets up [recipe] as one Relayarr installed. */
    private suspend fun settle(recipe: Recipe) = Setup(listOf(owned(recipe)), retryEvery = kotlin.time.Duration.ZERO, attempts = 1).run()

    /** A setup of the household's own [recipe]: only checked, and changed only by a repair. */
    private fun household(recipe: Recipe) = Setup(listOf(recipe), retryEvery = kotlin.time.Duration.ZERO, attempts = 1)

    private fun recipe(app: FakeApp, owns: Boolean = true, avoidOpus: Boolean = false, secrets: Secrets = Secrets(), sab: SabTarget? = this.sab) =
        ArrRecipe(app.client, films = false, "/data/tv", "/data/recycle/tv", sab, owns, avoidOpus, secrets)

    /** What the app answers in place of its keys, as Sonarr, Radarr and Prowlarr do. */
    private fun FakeApp.maskKeys(list: String) = lists.getValue(list).replaceAll { item ->
        JsonObject(item.jsonObject + ("fields" to JsonArray(item["fields"].arr().map { f ->
            if (f["name"].str() == "apiKey") JsonObject(f.jsonObject + ("value" to JsonPrimitive("********"))) else f
        })))
    }

    @Test
    fun `Relayarr's own Sonarr is set to the recipe, and a second start changes nothing`() = runTest {
        val app = freshSonarr()
        val secrets = Secrets()
        settle(recipe(app, true, avoidOpus = true, secrets = secrets))
        assertEquals(listOf("/data/tv"), app.lists.getValue("/rootfolder").map { it["path"].str() })
        val profiles = app.lists.getValue("/qualityprofile")
        val hd = profiles.single { it["name"].str() == ArrRecipe.PROFILE }
        assertEquals(1002, hd["cutoff"].int(), "WEB 1080p")
        assertEquals(true, hd["upgradeAllowed"].bool())
        val allowed = hd["items"].arr().filter { it["allowed"].bool() == true }.map { it["quality"]["name"].str() ?: it["name"].str() }
        assertEquals(
            listOf("SDTV", "WEB 480p", "DVD", "Bluray-480p", "Bluray-576p", "HDTV-720p", "HDTV-1080p", "WEB 720p", "Bluray-720p", "WEB 1080p", "Bluray-1080p"),
            allowed,
        )
        // The Opus format, scored in Relayarr's profiles alone: the others are as the app made them.
        val opus = app.lists.getValue("/customformat").single { it["name"].str() == "Relayarr Opus audio" }
        val uhd = profiles.single { it["name"].str() == ArrRecipe.PROFILE_4K }
        for (own in listOf(hd, uhd)) assertEquals(-10000, own["formatItems"].arr().single { it["format"].int() == opus["id"].int() }["score"].int())
        assertTrue(profiles.filter { p -> ArrRecipe.PROFILES.none { it.name == p["name"].str() } }.all { it["formatItems"].arr().isEmpty() })
        val client = app.lists.getValue("/downloadclient").single()
        assertEquals("Relayarr SABnzbd", client["name"].str())
        assertEquals("sabnzbd", client.field("host").str())
        assertEquals("tv", client.field("tvCategory").str())
        assertEquals("/data/recycle/tv", app.client.get("/api/v3/config/mediamanagement")["recycleBin"].str())

        app.maskKeys("/downloadclient")
        app.changes.clear()
        val again = recipe(app, true, avoidOpus = true, secrets = secrets)
        assertEquals(emptyList(), again.steps().map { it.what })
        settle(again)
        assertEquals(emptyList(), app.changes)
    }

    @Test
    fun `a key changed in env is set again, though the app answers it masked`() = runTest {
        val app = freshSonarr()
        val secrets = Secrets()
        val record = SetUpRecord(secrets = secrets)
        own(record, recipe(app, true, secrets = secrets)).run()
        app.maskKeys("/downloadclient")
        val rotated = recipe(app, true, secrets = secrets, sab = sab.copy(apiKey = "newkey"))
        assertEquals(listOf("set SABnzbd's apiKey"), rotated.steps().map { it.what })
        // Relayarr's own value changed: set again, though it was set up before.
        own(record, rotated).run()
        assertEquals("newkey", app.lists.getValue("/downloadclient").single().field("apiKey").str())
        app.maskKeys("/downloadclient")
        assertEquals(emptyList(), rotated.steps().map { it.what })
    }

    @Test
    fun `a setting changed by hand is left as it is, in an app Relayarr installed once it's set up, and in the household's`() = runTest {
        val app = freshSonarr()
        val record = SetUpRecord()
        own(record, recipe(app)).run()
        app.client.put("/api/v3/config/mediamanagement", JsonObject(app.client.get("/api/v3/config/mediamanagement").jsonObject + ("recycleBinCleanupDays" to JsonPrimitive(30))))
        // The household's own: a preference is never Relayarr's business there.
        assertEquals(emptyList(), recipe(app, owns = false).steps().map { it.what })
        // Owning, the recipe sees it, and setup, once it's set up, leaves it.
        assertEquals(listOf("keep deleted files in /data/recycle/tv for 7 days"), recipe(app).steps().map { it.what })
        app.changes.clear()
        val later = own(record, recipe(app))
        later.run()
        assertEquals(emptyList(), app.changes)
        assertEquals(30, app.client.get("/api/v3/config/mediamanagement")["recycleBinCleanupDays"].int())
        assertEquals(emptyList(), later.repairsOf("Sonarr"), "a preference: never a repair")
    }

    /** A setup of Relayarr's own [recipes] with [record], as each start makes one. */
    private fun own(record: SetUpRecord, vararg recipes: Recipe) =
        Setup(recipes.map(::owned), retryEvery = kotlin.time.Duration.ZERO, attempts = 1, record = record)

    @Test
    fun `the first setup of Relayarr's own Sonarr has both its profiles, and only the original language and x265 on in each`() = runTest {
        val app = freshSonarr()
        own(SetUpRecord(), recipe(app)).run()
        val profiles = app.lists.getValue("/qualityprofile")
        val uhd = profiles.single { it["name"].str() == ArrRecipe.PROFILE_4K }
        assertEquals(1003, uhd["cutoff"].int(), "WEB 2160p")
        val allowed = uhd["items"].arr().filter { it["allowed"].bool() == true }.map { it["quality"]["name"].str() ?: it["name"].str() }
        assertEquals(
            listOf("SDTV", "WEB 480p", "DVD", "Bluray-480p", "Bluray-576p", "HDTV-720p", "HDTV-1080p", "WEB 720p", "Bluray-720p", "WEB 1080p", "Bluray-1080p",
                "HDTV-2160p", "WEB 2160p", "Bluray-2160p"),
            allowed,
            "2160p first, else 1080p and lower; never a remux",
        )
        val formats = app.lists.getValue("/customformat")
        val language = formats.single { relayarr.popular.ArrSettings.Format.LANGUAGE.matches(it) }["id"].int()
        val x265 = formats.single { relayarr.popular.ArrSettings.Format.X265.matches(it) }["id"].int()
        for (name in ArrRecipe.PROFILES.map { it.name }) {
            val items = profiles.single { it["name"].str() == name }["formatItems"].arr()
            assertEquals(relayarr.popular.ArrSettings.LANGUAGE_SCORE, items.single { it["format"].int() == language }["score"].int(), name)
            assertEquals(relayarr.popular.ArrSettings.X265_SCORE, items.single { it["format"].int() == x265 }["score"].int(), name)
        }
        assertEquals(listOf("1080p", "4K when there is one"), ArrRecipe.PROFILES.map { it.said })
    }

    @Test
    fun `once set up, a preference changed in the app is neither put back nor said, and nothing is written`() = runTest {
        val app = freshSonarr()
        val secrets = Secrets()
        val record = SetUpRecord(secrets = secrets)
        own(record, recipe(app, true, secrets = secrets)).run()
        // The household's own choices: x265 off in the 1080p profile, its cutoff Blu-ray, hardlinks off, the 4K profile gone.
        val profiles = app.lists.getValue("/qualityprofile")
        val hd = profiles.indexOfFirst { it["name"].str() == ArrRecipe.PROFILE_1080 }
        val x265 = app.lists.getValue("/customformat").single { relayarr.popular.ArrSettings.Format.X265.matches(it) }["id"].int()
        profiles[hd] = JsonObject(profiles[hd].jsonObject + ("cutoff" to JsonPrimitive(7)) + ("formatItems" to JsonArray(profiles[hd]["formatItems"].arr().map {
            if (it["format"].int() == x265) JsonObject(it.jsonObject + ("score" to JsonPrimitive(0))) else it
        })))
        profiles.removeIf { it["name"].str() == ArrRecipe.PROFILE_4K }
        app.objects["/config/mediamanagement"] = JsonObject(app.objects.getValue("/config/mediamanagement").jsonObject + ("copyUsingHardlinks" to JsonPrimitive(false)))
        app.maskKeys("/downloadclient")
        app.changes.clear()
        val later = own(record, recipe(app, true, secrets = secrets))
        later.run()
        assertEquals(emptyList(), app.changes)
        assertEquals(emptyList(), later.repairsOf("Sonarr"))
        assertEquals(emptyList(), later.problemsFor("shows"))
        assertTrue(later.repair("Sonarr"), "nothing it needs is off")
        assertEquals(emptyList(), app.changes, "a repair puts back only what Relayarr needs")
    }

    @Test
    fun `what Relayarr needs, removed in the app, is said to need a repair, and the repair puts it back`() = runTest {
        val app = freshSonarr()
        val secrets = Secrets()
        val record = SetUpRecord(secrets = secrets)
        own(record, recipe(app, true, secrets = secrets)).run()
        app.lists.getValue("/downloadclient").clear()
        app.objects["/config/mediamanagement"] = JsonObject(app.objects.getValue("/config/mediamanagement").jsonObject + ("recycleBinCleanupDays" to JsonPrimitive(30)))
        app.changes.clear()
        val later = own(record, recipe(app, true, secrets = secrets))
        later.run()
        assertEquals(emptyList(), app.changes, "never put back by itself")
        assertEquals(listOf("its link to SABnzbd"), later.repairsOf("Sonarr"))
        assertEquals(listOf("Sonarr needs a repair on Relayarr's page."), later.problemsFor("shows"))
        assertEquals(emptyList(), later.problemsFor("films").filter { "Sonarr" in it })
        assertTrue(later.repair("Sonarr"))
        assertEquals("Relayarr SABnzbd", app.lists.getValue("/downloadclient").single()["name"].str())
        assertEquals(30, app.client.get("/api/v3/config/mediamanagement")["recycleBinCleanupDays"].int(), "a preference stays as it was changed")
        assertEquals(emptyList(), later.repairsOf("Sonarr"))
        assertEquals(emptyList(), later.problemsFor("shows"))
    }

    @Test
    fun `what a later Relayarr sets up that was never set up before is set up by itself`() = runTest {
        val app = householdSonarr()
        val secrets = Secrets()
        val record = SetUpRecord(secrets = secrets)
        own(record, recipe(app, true, secrets = secrets)).run()
        app.objects["/config/mediamanagement"] = JsonObject(app.objects.getValue("/config/mediamanagement").jsonObject + ("copyUsingHardlinks" to JsonPrimitive(false)))
        app.maskKeys("/downloadclient")
        app.changes.clear()
        // The same app, now with a webhook to Relayarr, which the recipe had none of before.
        val hook = HookTarget("http://127.0.0.1:8789/hooks", "hooksecret")
        val later = own(record, ArrRecipe(app.client, films = false, "/data/tv", "/data/recycle/tv", sab, true, secrets = secrets, hook = hook))
        later.run()
        assertEquals(listOf("POST /notification"), app.changes)
        assertEquals(false, app.client.get("/api/v3/config/mediamanagement")["copyUsingHardlinks"].bool())
        assertEquals(emptyList(), later.repairsOf("Sonarr"))
    }

    @Test
    fun `an install from before the record is kept as it is, and only what's new since is added`() = runTest {
        val dir = Files.createTempDirectory("relayarr-upgrade")
        val app = freshSonarr()
        // An earlier Relayarr set it up, its 1080p profile and all, then the household changed it.
        settleWithout4k(app)
        app.objects["/config/mediamanagement"] = JsonObject(app.objects.getValue("/config/mediamanagement").jsonObject + ("recycleBinCleanupDays" to JsonPrimitive(30)))
        app.lists.getValue("/downloadclient").clear()
        Secrets(dir).set("Sonarr:sabnzbd:apiKey", "sabkey")
        app.changes.clear()
        val setup = own(SetUpRecord(dir, Secrets(dir)), recipe(app))
        setup.run()
        assertEquals(listOf("POST /qualityprofile"), app.changes, "Relayarr's 4K profile alone, which it never had")
        assertEquals(ArrRecipe.PROFILE_4K, app.lists.getValue("/qualityprofile").last()["name"].str())
        assertEquals(30, app.client.get("/api/v3/config/mediamanagement")["recycleBinCleanupDays"].int())
        assertEquals(listOf("its link to SABnzbd"), setup.repairsOf("Sonarr"))
        assertTrue(Files.exists(dir.resolve("setup.json")))
        // A fresh install: no record and no secrets, so a first setup.
        val fresh = Files.createTempDirectory("relayarr-fresh")
        val another = freshSonarr()
        own(SetUpRecord(fresh, Secrets(fresh)), recipe(another)).run()
        assertEquals(1, another.lists.getValue("/downloadclient").size)
    }

    /** [app] as an earlier Relayarr left it: everything but the 4K profile and the popular settings. */
    private suspend fun settleWithout4k(app: FakeApp) {
        settle(recipe(app))
        app.lists.getValue("/qualityprofile").removeIf { it["name"].str() == ArrRecipe.PROFILE_4K }
    }

    @Test
    fun `the household's own Sonarr is never changed by a run, and a repair edits nothing of theirs`() = runTest {
        val app = freshSonarr()
        // The household's own: a root folder elsewhere, no recycle bin, hardlinks off, its own download client.
        app.lists.getValue("/rootfolder") += Json.parseToJsonElement("""{"id":1,"path":"/tv"}""")
        app.lists.getValue("/downloadclient") += Json.parseToJsonElement("""{"id":1,"name":"NZBGet","implementation":"Nzbget","enable":true,"fields":[]}""")
        app.client.put("/api/v3/config/mediamanagement", Json.parseToJsonElement("""{"id":1,"copyUsingHardlinks":false,"recycleBin":"","recycleBinCleanupDays":0}"""))
        val before = app.lists.getValue("/qualityprofile").toList()
        val settingsBefore = app.client.get("/api/v3/config/mediamanagement")
        app.changes.clear()

        // Avoiding Opus is Relayarr's own profile's business alone: the household's profiles are theirs. Its root
        // folder and download client are theirs too: Relayarr adds one only where there's none at all.
        val theirs = recipe(app, owns = false, avoidOpus = true)
        assertEquals(emptyList(), theirs.steps().map { it.what })
        val setup = household(theirs)
        setup.run()
        assertFalse(setup.installed("Sonarr"))
        assertEquals(emptyList(), setup.repairsOf("Sonarr"))
        assertEquals(emptyList(), setup.problemsFor("shows"))
        assertTrue(setup.repair("Sonarr"))
        // Theirs as they were: root folders, download clients, settings, every profile of theirs.
        assertEquals(listOf("/tv"), app.lists.getValue("/rootfolder").map { it["path"].str() })
        assertEquals(listOf("NZBGet"), app.lists.getValue("/downloadclient").map { it["name"].str() })
        assertEquals(settingsBefore, app.client.get("/api/v3/config/mediamanagement"))
        assertEquals(before, app.lists.getValue("/qualityprofile"))
        assertEquals(emptyList(), app.lists.getValue("/customformat"))
        assertEquals(emptyList(), app.changes)
    }

    @Test
    fun `what the household's own Sonarr lacks is listed, never added by a run, and a repair adds only that, as Relayarr's`() = runTest {
        val app = householdSonarr()
        val recipe = ArrRecipe(app.client, films = false, "/data/tv", "/data/recycle/tv", sab, owns = false, avoidOpus = true, hook = HookTarget("http://relayarr:8789/hooks", "hooksecret"))
        val setup = household(recipe)
        setup.run()
        assertEquals(emptyList(), app.changes, "a run changes nothing in the household's app")
        assertEquals(listOf("its library folder", "its link to SABnzbd", "its link to Relayarr"), setup.repairsOf("Sonarr"))
        assertEquals(listOf("Sonarr needs setting up on Relayarr's page."), setup.problemsFor("shows"))
        assertTrue(setup.repair("Sonarr"), "${setup.detailsOf("Sonarr")}")
        // Only what it needs: no profile, format or media-management setting.
        assertEquals(listOf("POST /rootfolder", "POST /downloadclient", "POST /notification"), app.changes)
        assertEquals("Relayarr SABnzbd", app.lists.getValue("/downloadclient").single()["name"].str())
        assertEquals(listOf("Relayarr"), app.lists.getValue("/notification").map { it["name"].str() })
        assertEquals(emptyList(), setup.repairsOf("Sonarr"))
        assertEquals(emptyList(), setup.problemsFor("shows"))
    }

    @Test
    fun `the household's profile for what Relayarr adds is worked out at setup, so an add reads no library`() = runTest {
        val app = freshSonarr()
        val theirs = app.lists.getValue("/qualityprofile").first()["id"].int()
        app.lists["/series"] = mutableListOf(Json.parseToJsonElement("""{"id":1,"qualityProfileId":$theirs}"""))
        val picker = relayarr.arr.AddProfile(app.client, "/api/v3/series", owns = false)
        household(ArrRecipe(app.client, films = false, "/data/tv", "/data/recycle/tv", sab, owns = false, addProfile = picker)).run()
        assertEquals(1, app.reads.count { it == "/series" }, "${app.reads}")
        assertEquals(emptyList(), app.changes)
        app.reads.clear()
        assertEquals(theirs, picker.id())
        assertFalse("/series" in app.reads, "${app.reads}")
    }

    @Test
    fun `the format as Sonarr answers it, with labels and help of its own, is the recipe's`() = runTest {
        val app = freshSonarr()
        val recipe = recipe(app, true, avoidOpus = true)
        settle(recipe)
        app.lists.getValue("/customformat").replaceAll { format ->
            JsonObject(format.jsonObject + ("specifications" to JsonArray(format["specifications"].arr().map { spec ->
                JsonObject(spec.jsonObject + ("implementationName" to JsonPrimitive("Release Title")) + ("fields" to JsonArray(spec["fields"].arr().map { f ->
                    JsonObject(f.jsonObject + ("label" to JsonPrimitive("Regular Expression")) + ("order" to JsonPrimitive(0)))
                })))
            })))
        }
        app.maskKeys("/downloadclient")
        assertEquals(emptyList(), recipe.steps().map { it.what })
    }

    @Test
    fun `Radarr's profile upgrades until WEB 1080p, never remuxes or disc images`() {
        val radarr = list("radarr/qualityprofile.json").first { it["name"].str() == "HD-1080p" }.jsonObject
        val hd = ArrRecipe.hdProfile(radarr)
        assertEquals(1002, hd["cutoff"].int())
        val allowed = hd["items"].arr().filter { it["allowed"].bool() == true }.map { it["quality"]["name"].str() ?: it["name"].str() }
        assertFalse(listOf("Remux-1080p", "BR-DISK", "CAM", "TELESYNC", "DVD-R", "Bluray-2160p").any { it in allowed })
        assertTrue(listOf("WEB 1080p", "Bluray-1080p", "HDTV-720p", "DVD", "SDTV").all { it in allowed })
        assertEquals(hd, ArrRecipe.hdProfile(hd))
    }

    private fun prowlarr(apps: List<JsonElement> = emptyList(), refuses: Set<String> = emptySet()) = FakeApp(
        mapOf("/applications" to apps, "/indexer" to emptyList(), "/appprofile" to listOf(Json.parseToJsonElement("""{"id":1,"name":"Standard"}"""))),
        mutableMapOf(
            "/applications/schema" to Json.parseToJsonElement(
                """[{"implementation":"Sonarr","syncLevel":"fullSync","fields":[{"name":"prowlarrUrl"},{"name":"baseUrl"},{"name":"apiKey"}]},
                |{"implementation":"Radarr","syncLevel":"fullSync","fields":[{"name":"prowlarrUrl"},{"name":"baseUrl"},{"name":"apiKey"}]}]""".trimMargin(),
            ),
            "/indexer/schema" to Json.parseToJsonElement("""[{"name":"NZBgeek","fields":[{"name":"baseUrl","value":"https://api.nzbgeek.info"},{"name":"apiKey"}]}]"""),
        ),
        refuses,
        name = "Prowlarr",
    )

    private val pushedTo = listOf(PushedTo("Sonarr", "http://sonarr:8989", "s"), PushedTo("Radarr", "http://radarr:7878", "r"))

    @Test
    fun `Prowlarr pushes to Sonarr and Radarr, and takes the household's indexer`() = runTest {
        val prowlarr = prowlarr()
        val secrets = Secrets()
        val recipe = ProwlarrRecipe(prowlarr.client, "http://prowlarr:9696", pushedTo, listOf(Indexer("nzbgeek", "k")), true, secrets)
        settle(recipe)
        val pushed = prowlarr.lists.getValue("/applications")
        assertEquals(listOf("Relayarr Sonarr", "Relayarr Radarr"), pushed.map { it["name"].str() })
        assertEquals(listOf("http://sonarr:8989", "http://radarr:7878"), pushed.map { it.field("baseUrl").str() })
        assertTrue(pushed.all { it.field("prowlarrUrl").str() == "http://prowlarr:9696" && it["syncLevel"].str() == "fullSync" })
        val indexer = prowlarr.lists.getValue("/indexer").single()
        assertEquals("k", indexer.field("apiKey").str())
        assertEquals("https://api.nzbgeek.info", indexer.field("baseUrl").str())
        prowlarr.maskKeys("/applications")
        prowlarr.maskKeys("/indexer")
        assertEquals(emptyList(), recipe.steps().map { it.what })
    }

    @Test
    fun `the household's Prowlarr that already pushes to a Sonarr, at whatever address, is given no second one`() = runTest {
        val theirs = Json.parseToJsonElement(
            """{"id":1,"name":"Sonarr","implementation":"Sonarr","syncLevel":"fullSync","fields":[{"name":"prowlarrUrl","value":"http://localhost:9696"},{"name":"baseUrl","value":"http://192.168.1.10:8989"},{"name":"apiKey","value":"********"}]}""",
        )
        val prowlarr = prowlarr(listOf(theirs))
        val recipe = ProwlarrRecipe(prowlarr.client, "http://prowlarr:9696", pushedTo, emptyList(), owns = false)
        assertEquals(listOf("add Radarr at http://radarr:7878, to push indexers to"), recipe.steps().map { it.what })
        val setup = household(recipe)
        setup.run()
        assertEquals(emptyList(), prowlarr.changes, "a run changes nothing in the household's app")
        assertEquals(listOf("its connection to Radarr"), setup.repairsOf("Prowlarr"))
        assertTrue(setup.repair("Prowlarr"), "${setup.detailsOf("Prowlarr")}")
        assertEquals(listOf("POST /applications"), prowlarr.changes)
        assertEquals(theirs, prowlarr.lists.getValue("/applications").first())
        assertEquals("Relayarr Radarr", prowlarr.lists.getValue("/applications").last()["name"].str())
    }

    @Test
    fun `an app tried again while it doesn't answer yet is waited for, and no longer once it answers or the tries run out`() = runTest {
        var answering = false
        val seen = mutableListOf<Boolean>()
        lateinit var setup: Setup
        val recipe = object : Recipe, Owned {
            override val app = "Radarr"
            override suspend fun steps(): List<Step> {
                seen += setup.waitingFor("Radarr")
                if (!answering) { answering = seen.size == 2; throw java.io.IOException("not answering") }
                return emptyList()
            }
        }
        setup = Setup(listOf(owned(recipe)), retryEvery = kotlin.time.Duration.ZERO, attempts = 5)
        setup.run()
        // Not waited for on its first try, waited for on the next ones, and not once it answered.
        assertEquals(listOf(false, true, true), seen)
        assertFalse(setup.waitingFor("Radarr"))
        answering = false
        seen.clear()
        val giving = Setup(listOf(owned(recipe)), retryEvery = kotlin.time.Duration.ZERO, attempts = 1)
        setup = giving
        giving.run()
        assertFalse(giving.waitingFor("Radarr"), "its tries spent: a failure, for the page to show")
        assertTrue(giving.detailsOf("Radarr") != null)
    }

    @Test
    fun `what an app refuses outright is said in health and not asked again, whatever its other steps do`() = runTest {
        val prowlarr = prowlarr(refuses = setOf("/indexer"))
        prowlarr.failing += "/applications"
        val recipe = ProwlarrRecipe(prowlarr.client, "http://prowlarr:9696", pushedTo.take(1), listOf(Indexer("NZBgeek", "wrong")), owns = true)
        val setup = Setup(listOf(owned(recipe)), retryEvery = kotlin.time.Duration.ZERO, attempts = 5)
        setup.run()
        // The application step failed for now and was tried 5 times; the refused indexer was asked once.
        assertEquals(1, prowlarr.refused)
        // Health says it plainly; the page and log have the rest.
        assertEquals(listOf("Relayarr couldn't finish setting up Prowlarr: it tries again by itself."), setup.problemsFor("shows"))
        assertTrue(setup.detailsOf("Prowlarr")!!.startsWith("Relayarr couldn't set Prowlarr up"), "${setup.detailsOf("Prowlarr")}")
        prowlarr.failing.clear()
        val second = Setup(listOf(owned(recipe)), retryEvery = kotlin.time.Duration.ZERO, attempts = 5)
        second.run()
        assertEquals(2, prowlarr.refused)
        assertEquals(listOf("Relayarr couldn't finish setting up Prowlarr. Relayarr's page has the details."), second.problemsFor("shows"))
        assertTrue("couldn't add the indexer NZBgeek (Prowlarr: Unable to connect to indexer)" in second.detailsOf("Prowlarr")!!, "${second.detailsOf("Prowlarr")}")
        assertEquals(1, prowlarr.lists.getValue("/applications").size)
    }

    @Test
    fun `settings that keep changing back are final for this start, never retried`() = runTest {
        var asked = 0
        val stubborn = object : Recipe, Owned {
            override val app = "Sonarr"
            override suspend fun steps() = listOf(Step("set something") { asked++ })
        }
        val setup = Setup(listOf(stubborn), retryEvery = kotlin.time.Duration.ZERO, attempts = 60)
        setup.run()
        assertEquals(4, asked)
        assertTrue(setup.detailsOf("Sonarr")!!.contains("keep changing back"), "${setup.detailsOf("Sonarr")}")
    }

    @Test
    fun `what's set is kept as a keyed hash, the same across starts and never the secret itself`() {
        val dir = Files.createTempDirectory("relayarr-secrets")
        Secrets(dir).set("Sonarr:sabnzbd:apiKey", "sabkey")
        assertTrue(Secrets(dir).isSet("Sonarr:sabnzbd:apiKey", "sabkey"))
        assertFalse(Secrets(dir).isSet("Sonarr:sabnzbd:apiKey", "other"))
        val kept = Files.readString(dir.resolve("secrets.json"))
        val plain = java.security.MessageDigest.getInstance("SHA-256").digest("sabkey".toByteArray()).joinToString("") { "%02x".format(it) }
        assertFalse("sabkey" in kept || plain in kept)
        // Another install's key makes another hash.
        assertFalse(Secrets(Files.createTempDirectory("relayarr-secrets")).isSet("Sonarr:sabnzbd:apiKey", "sabkey"))
    }

    @Test
    fun `the Relayarr webhook is added to the household's Sonarr by a repair, beside theirs, on the events it follows, and kept so`() = runTest {
        val app = freshSonarr()
        app.lists["/notification"] = mutableListOf(Json.parseToJsonElement("""{"id":1,"name":"Theirs","implementation":"Webhook","fields":[]}"""))
        app.objects["/notification/schema"] = (Json.parseToJsonElement(
            """[{"implementation":"Webhook","onGrab":false,"onDownload":false,"onImportComplete":false,"supportsOnGrab":true,"supportsOnDownload":true,
            |"supportsOnImportComplete":true,"fields":[{"name":"url"},{"name":"method","value":1},{"name":"username"},{"name":"password"}]}]""".trimMargin(),
        ))
        val secrets = Secrets()
        val hook = HookTarget("http://relayarr:8789/hooks", "hooksecret")
        val recipe = ArrRecipe(app.client, false, "/data/tv", "/data/recycle/tv", null, owns = false, secrets = secrets, hook = hook)
        val setup = household(recipe)
        setup.run()
        assertEquals(listOf("Theirs"), app.lists.getValue("/notification").map { it["name"].str() }, "never added by a run")
        assertTrue(setup.repair("Sonarr"), "${setup.detailsOf("Sonarr")}")
        val hooks = app.lists.getValue("/notification")
        assertEquals(listOf("Theirs", "Relayarr"), hooks.map { it["name"].str() })
        val ours = hooks.last()
        assertEquals("http://relayarr:8789/hooks/sonarr", ours.field("url").str())
        assertEquals("hooksecret", ours.field("password").str())
        assertEquals(true, ours["onGrab"].bool())
        assertEquals(true, ours["onDownload"].bool())
        assertEquals(false, ours["onImportComplete"].bool(), "not an event Relayarr follows: it would tell an import twice")
        app.lists.getValue("/notification").replaceAll { n ->
            JsonObject(n.jsonObject + ("fields" to JsonArray(n["fields"].arr().map { f ->
                if (f["name"].str() == "password") JsonObject(f.jsonObject + ("value" to JsonPrimitive("********"))) else f
            })))
        }
        assertFalse(recipe.steps().any { "webhook" in it.what })
    }

    /** Sonarr with its webhook schema too, as the household's would answer. */
    private fun householdSonarr() = freshSonarr().also { app ->
        app.lists["/notification"] = mutableListOf()
        app.objects["/notification/schema"] = Json.parseToJsonElement(
            """[{"implementation":"Webhook","supportsOnGrab":true,"supportsOnDownload":true,"supportsOnImportComplete":true,
            |"fields":[{"name":"url"},{"name":"method","value":1},{"name":"username"},{"name":"password"}]}]""".trimMargin(),
        )
    }

    /**
     * The recipes for [run] as Relayarr's and the household's Sonarr at http://sonarr:8989, as Relayarr builds them at
     * start, run against the household's Sonarr (then repaired, as only a repair changes it) and Relayarr's Prowlarr.
     */
    private suspend fun mixed(run: String, sonarr: FakeApp, prowlarr: FakeApp): relayarr.apps.OwnApps {
        val data = Files.createTempDirectory("relayarr-mixed")
        val env = mapOf("RELAYARR_RUN" to run, "RELAYARR_DATA" to data.toString(), "SONARR_URL" to "http://sonarr:8989", "SONARR_API_KEY" to "theirs")
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())
        val bare = Config(env)
        val household = relayarr.apps.OwnApp.entries.filter { it !in bare.run && !env["${it.name}_URL"].isNullOrBlank() }.toSet()
        val own = relayarr.apps.OwnApps(bare.run, data, HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) }), relayarr.apps.Supervisor(scope), "python3", household = household)
        own.chosen.forEach(own::started)
        val config = Config(env + ownSettings(env, own))
        // Its host settings, where its sign-in is set (ArrSignIn) before the rest.
        var host = """{"authenticationMethod":"forms","authenticationRequired":"enabled","username":""}"""
        val http = HttpClient(MockEngine { request ->
            when {
                request.url.port != relayarr.apps.OwnApp.PROWLARR.port -> respondError(HttpStatusCode.NotFound)
                request.url.encodedPath.endsWith("/config/host") -> {
                    if (request.method == HttpMethod.Put) host = (request.body as TextContent).text
                    respond(host, HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
                }
                else -> with(prowlarr) { answer(request) }
            }
        })
        val recipes = recipes(config, http, sonarr.client, null, Hooks(config, own, "hooksecret"), own).filter { it.app == "Sonarr" || it.app == "Prowlarr" }
        val setup = Setup(recipes, retryEvery = kotlin.time.Duration.ZERO, attempts = 1)
        setup.run()
        // Relayarr's Prowlarr waits for the household's Add before it pushes indexers to their Sonarr.
        assertEquals(listOf("its connection to Sonarr"), setup.asksOf("Prowlarr"))
        // The household's Sonarr, and Prowlarr's connection to it, are given what they need by their Add, as the page asks.
        assertTrue(setup.repair("Sonarr"), "${setup.detailsOf("Sonarr")}")
        assertTrue(setup.repair("Prowlarr"), "${setup.detailsOf("Prowlarr")}")
        scope.cancel()
        return own
    }

    @Test
    fun `the household's Sonarr with Relayarr's SABnzbd and Prowlarr is given them where its container reaches them`() = runTest {
        val sonarr = householdSonarr()
        val prowlarr = prowlarr()
        val own = mixed("sabnzbd,prowlarr", sonarr, prowlarr)
        assertEquals(setOf(relayarr.apps.OwnApp.SABNZBD, relayarr.apps.OwnApp.PROWLARR), own.outside, "both listen beyond Relayarr's container")
        val client = sonarr.lists.getValue("/downloadclient").single()
        assertEquals("relayarr", client.field("host").str(), "Relayarr's SABnzbd by Relayarr's name, never 127.0.0.1")
        assertEquals(8080, client.field("port").int())
        assertEquals("http://relayarr:8789/hooks/sonarr", sonarr.lists.getValue("/notification").single().field("url").str())
        val app = prowlarr.lists.getValue("/applications").single()
        assertEquals("http://sonarr:8989", app.field("baseUrl").str(), "Prowlarr reaches their Sonarr where it is")
        assertEquals("http://relayarr:9696", app.field("prowlarrUrl").str(), "their Sonarr reaches Relayarr's Prowlarr by Relayarr's name")
    }

    @Test
    fun `apps Relayarr runs reach each other in its container, and listen nowhere else`() = runTest {
        val own = relayarr.apps.OwnApps(relayarr.apps.OwnApp.entries.toSet(), Files.createTempDirectory("relayarr-all"),
            HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) }), relayarr.apps.Supervisor(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())), "python3")
        assertEquals(emptySet(), own.outside)
        assertEquals("http://127.0.0.1:8080", own.handedUrl(relayarr.apps.OwnApp.SABNZBD, relayarr.apps.OwnApp.SONARR))
        // Their Prowlarr with Relayarr's Sonarr: Sonarr listens beyond, and is handed out by name.
        val mixed = relayarr.apps.OwnApps(setOf(relayarr.apps.OwnApp.SONARR), Files.createTempDirectory("relayarr-one"),
            HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) }), relayarr.apps.Supervisor(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())), "python3",
            household = setOf(relayarr.apps.OwnApp.PROWLARR), address = "media-box")
        assertEquals(setOf(relayarr.apps.OwnApp.SONARR), mixed.outside)
        assertEquals("http://media-box:8989", mixed.handedUrl(relayarr.apps.OwnApp.SONARR, relayarr.apps.OwnApp.PROWLARR))
        // Unless it's said: by its compose service's name in a container, on the same machine run there itself.
        assertEquals("relayarr", relayarr.apps.OwnApps.defaultAddress(inContainer = true))
        assertEquals("127.0.0.1", relayarr.apps.OwnApps.defaultAddress(inContainer = false))
    }

    @Test
    fun `a key cut short is no key, and every secret is set again`() {
        val dir = Files.createTempDirectory("relayarr-secrets")
        Secrets(dir).set("Sonarr:sabnzbd:apiKey", "sabkey")
        Files.write(dir.resolve("secrets.key"), ByteArray(5))
        val again = Secrets(dir)
        assertFalse(again.isSet("Sonarr:sabnzbd:apiKey", "sabkey"))
        assertEquals(32, Files.readAllBytes(dir.resolve("secrets.key")).size)
        again.set("Sonarr:sabnzbd:apiKey", "sabkey")
        assertTrue(Secrets(dir).isSet("Sonarr:sabnzbd:apiKey", "sabkey"))
        Files.write(dir.resolve("secrets.key"), ByteArray(0))
        assertFalse(Secrets(dir).isSet("Sonarr:sabnzbd:apiKey", "sabkey"))
    }

    @Test
    fun `no address, and so no key, is ever said`() {
        val e = java.io.IOException("Request timeout has expired [url=http://sabnzbd:8080/api?apikey=secret&password=hunter2]")
        assertEquals("it didn't answer", said(e))
        assertEquals("failed at http://sabnzbd:8080/api", said(IllegalStateException("failed at http://sabnzbd:8080/api?password=hunter2")))
    }

    @Test
    fun `an app Relayarr runs requires signing in, with the password Relayarr made, set once and never said`() = runTest {
        var host = buildMap<String, JsonElement> {
            put("bindAddress", JsonPrimitive("*")); put("port", JsonPrimitive(8989))
            put("authenticationMethod", JsonPrimitive("external")); put("authenticationRequired", JsonPrimitive("disabledForLocalAddresses"))
            put("username", JsonPrimitive("")); put("password", JsonPrimitive(""))
        }
        val puts = mutableListOf<JsonObject>()
        val client = ApiClient(HttpClient(MockEngine { request ->
            if (request.method == HttpMethod.Put) {
                val sent = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
                puts += sent
                // It answers the password masked, as Servarr does.
                host = sent + mapOf("password" to JsonPrimitive("********"), "passwordConfirmation" to JsonPrimitive(""))
            }
            respond(JsonObject(host).toString(), HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }), "Sonarr", "http://app", "key")
        val secrets = Secrets(Files.createTempDirectory("relayarr-secrets"))
        val signIn = relayarr.setup.ArrSignIn(client, "v3", "relayarr", "s3cret-password", secrets)
        val steps = signIn.steps()
        assertEquals(1, steps.size)
        assertFalse("s3cret-password" in steps.single().what, "the password is never said")
        steps.single().run()
        val sent = puts.single()
        assertEquals("forms", sent["authenticationMethod"].str())
        assertEquals("enabled", sent["authenticationRequired"].str(), "never disabled for local addresses")
        assertEquals("relayarr", sent["username"].str())
        assertEquals("s3cret-password", sent["password"].str())
        assertEquals("s3cret-password", sent["passwordConfirmation"].str())
        assertEquals("*", sent["bindAddress"].str(), "everything else as it was")
        assertEquals(emptyList(), signIn.steps(), "set: nothing more, though it answers the password masked")
        // Another password (keys.json made anew): set again.
        assertEquals(1, relayarr.setup.ArrSignIn(client, "v3", "relayarr", "another", secrets).steps().size)
    }

    @Test
    fun `SABnzbd's file gets Relayarr's settings, keeps everything else, and is the same the second time`() {
        val file = SabnzbdFile("api1", "nzb1", listOf("sabnzbd", "relayarr-sabnzbd"), "/data/usenet/incomplete", "/data/usenet/complete", "relayarr", "pw1")
        val existing = """
            |__version__ = 19
            |[misc]
            |api_key = old
            |cache_limit = 1G
            |[servers]
            |[[news.example.com]]
            |name = news.example.com
            |host = news.example.com
            |[categories]
            |[[*]]
            |name = *
            |dir = ""
            |[[tv]]
            |name = tv
            |priority = 1
            """.trimMargin()
        val once = file.applyTo(SabnzbdIni(existing)).toString()
        val ini = SabnzbdIni(once)
        assertEquals("api1", ini.get("misc", "api_key"))
        assertEquals("1G", ini.get("misc", "cache_limit"))
        assertEquals("sabnzbd, relayarr-sabnzbd,", ini.get("misc", "host_whitelist"))
        assertEquals("0", ini.get("misc", "inet_exposure"))
        assertEquals("0", ini.get("misc", "check_new_rel"), "it never looks for new releases itself: Relayarr's pin moves it")
        assertEquals("relayarr", ini.get("misc", "username"), "its UI needs signing in")
        assertEquals("pw1", ini.get("misc", "password"))
        assertTrue("[[news.example.com]]\nname = news.example.com\nhost = news.example.com" in once)
        assertTrue("[[tv]]\nname = tv\npriority = 1" in once, once)
        assertTrue("[[movies]]\nname = movies" in once, once)
        assertEquals(once, file.applyTo(SabnzbdIni(once)).toString())
        // From nothing, before its first start.
        val fresh = file.applyTo(SabnzbdIni("")).toString()
        assertEquals("nzb1", SabnzbdIni(fresh).get("misc", "nzb_key"))
    }

    @Test
    fun `prepare makes the library's folders and SABnzbd's file`() {
        val media = Files.createTempDirectory("relayarr-media")
        val config = Files.createTempDirectory("relayarr-sab")
        val file = SabnzbdFile("api1", "nzb1", listOf("sabnzbd"), "/data/usenet/incomplete", "/data/usenet/complete", "relayarr", "pw1")
        val prepare = relayarr.setup.Prepare(media, "/data", listOf("/data/tv", "/data/usenet/complete"), config, file, 1000, 1000)
        prepare.run()
        assertTrue(Files.isDirectory(media.resolve("tv")) && Files.isDirectory(media.resolve("usenet/complete")))
        val written = Files.readString(config.resolve("sabnzbd.ini"))
        assertEquals("api1", SabnzbdIni(written).get("misc", "api_key"))
        prepare.run()
        assertEquals(written, Files.readString(config.resolve("sabnzbd.ini")))
    }

    @Test
    fun `Relayarr's own SABnzbd removes failed downloads and has no speed limit from its first setup, and keeps what's changed after`() = runTest {
        val sab = PopularSettingsTest.FakeSab(listOf("1 0 1 1234567 speedlimit 5M"))
        val recipe = SabnzbdRecipe(ApiClient(sab.client(), "SABnzbd", "http://sab:8080", ""), "sab-key", null)
        val record = SetUpRecord()
        own(record, recipe).run()
        assertEquals(listOf("1 0 4 1234567 remove_failed"), sab.lines)
        // The household's own: a limit, and failed downloads kept.
        sab.lines = listOf("1 0 0 1234567 speedlimit 2M")
        sab.calls.clear()
        val later = own(record, recipe)
        later.run()
        assertEquals(listOf("1 0 0 1234567 speedlimit 2M"), sab.lines)
        assertTrue("set_config" !in sab.calls)
        assertEquals(emptyList(), later.repairsOf("SABnzbd"))
    }

    @Test
    fun `SABnzbd's file is written in full once, then only what's new or Relayarr's own changed, and what it needs waits for a repair`() = runTest {
        val media = Files.createTempDirectory("relayarr-media")
        val folder = Files.createTempDirectory("relayarr-sab")
        val data = Files.createTempDirectory("relayarr-data")
        val record = SetUpRecord(data, Secrets(data))
        val file = SabnzbdFile("sab-key", "nzb1", listOf("127.0.0.1", "localhost"), "/data/usenet/incomplete", "/data/usenet/complete", "relayarr", "pw1")
        fun prepare(given: SabnzbdFile = file) = relayarr.setup.Prepare(media, "/data", emptyList(), folder, given, 1000, 1000, record).run()
        prepare()
        val ini = folder.resolve("sabnzbd.ini")
        assertEquals("sab-key", SabnzbdIni(Files.readString(ini)).get("misc", "api_key"))
        // The household gives it another key, and lets it look for new releases.
        val changed = Files.readString(ini).replace("api_key = sab-key", "api_key = theirs").replace("check_new_rel = 0", "check_new_rel = 1")
        Files.writeString(ini, changed)
        prepare()
        assertEquals(changed, Files.readString(ini), "as SABnzbd starts again: nothing written")

        val sab = PopularSettingsTest.FakeSab()
        var restarts = 0
        val recipe = SabnzbdRecipe(ApiClient(sab.client(), "SABnzbd", "http://sab:8080", ""), "sab-key", null, settingsFile = relayarr.setup.SabnzbdSettingsFile(ini, file) {
            record.askRepair(relayarr.setup.Prepare.APP)
            restarts++
            prepare()
        })
        val setup = own(record, recipe)
        setup.run()
        assertEquals(0, restarts)
        assertEquals(listOf("its API key"), setup.repairsOf("SABnzbd"))
        assertEquals(listOf("SABnzbd needs a repair on Relayarr's page."), setup.problemsFor("films"))
        assertTrue(setup.repair("SABnzbd"), "${setup.detailsOf("SABnzbd")}")
        assertEquals(1, restarts)
        val repaired = SabnzbdIni(Files.readString(ini))
        assertEquals("sab-key", repaired.get("misc", "api_key"))
        assertEquals("1", repaired.get("misc", "check_new_rel"), "a preference stays as the household set it")
        assertEquals(emptyList(), setup.repairsOf("SABnzbd"))
        // Relayarr's own value changed (the household's Sonarr now reaches it by name): written as it starts.
        prepare(file.copy(hosts = file.hosts + "relayarr"))
        assertEquals("127.0.0.1, localhost, relayarr,", SabnzbdIni(Files.readString(ini)).get("misc", "host_whitelist"))
        assertEquals("1", SabnzbdIni(Files.readString(ini)).get("misc", "check_new_rel"))
    }
}
