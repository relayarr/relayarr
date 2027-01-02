package relayarr

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.request.bearerAuth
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
import io.ktor.http.headersOf
import io.ktor.http.parameters
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import relayarr.apps.OwnApps
import relayarr.apps.Supervisor
import relayarr.events.Delivery
import relayarr.events.EventLog
import relayarr.pairing.Pairings
import relayarr.pairing.StateStore
import relayarr.server.Admin
import relayarr.server.Connector
import relayarr.server.SetupCode
import relayarr.server.connector
import relayarr.settings.SettingsStore
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What Relayarr's page says to do after its folder changed, done: its settings, its page and its pairing together. */
class ConnectAgainTest {
    private val dir: Path = Files.createTempDirectory("relayarr-again")
    private val old = folder("old-movies")
    private val new = folder("new-movies")

    /** The folders Radarr has now. */
    private var roots = listOf(old)

    private fun folder(name: String): String = Files.createDirectories(dir.resolve("media").resolve(name)).toString()

    private fun quoted(text: String) = JsonPrimitive(text).toString()

    private val radarr = HttpClient(MockEngine { request ->
        val answer = when (request.url.encodedPath) {
            "/api/v3/rootfolder" -> roots.joinToString(",", "[", "]") { """{"path":${quoted(it)},"freeSpace":1000000000}""" }
            "/api/v3/movie" -> """[{"id":7,"title":"A Movie","tmdbId":1234,"monitored":true,"hasFile":false,"path":${quoted(old)}}]"""
            "/api/v3/qualityprofile", "/api/v3/diskspace", "/api/v3/health" -> "[]"
            else -> return@MockEngine respondError(HttpStatusCode.NotFound)
        }
        respond(answer, HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
    })

    @Test
    fun `with only a new folder left, Disconnect and connecting again keeps every title's id`() = testApplication {
        val scope = CoroutineScope(SupervisorJob())
        val env = mapOf(
            "RELAYARR_DATA" to dir.toString(), "RELAYARR_RUN" to "radarr", "RELAYARR_MEDIA" to dir.resolve("media").toString(),
            "RELAYARR_APP_MEDIA" to dir.resolve("media").toString(), "RELAYARR_MOVIES_FOLDER" to new,
        )
        val own = OwnApps(Config(env).run, dir, radarr, Supervisor(scope), "python3", scope = scope)
        lateinit var runtime: Runtime
        val pairings = Pairings(StateStore(dir), { runtime.core.sources }, addresses = TestAddresses)
        val log = EventLog(dir.resolve("events"))
        runtime = Runtime(radarr, own, { pairings }, log, Delivery(log, scope), dir.resolve("events"), scope, inContainer = false)
        runtime.build(env)
        val connector = Connector(pairings, emptyList(), liveSources = { runtime.core.sources }, pairingPage = Admin.PAIRING_PAGE)
        val settings = SettingsStore(dir)
        val admin = Admin(settings, connector, own, env, radarr, runtime = { runtime.core }, setupCode = SetupCode(dir, "TEST-CODE-2345"))
        application { connector(connector, page = false) { with(admin) { routes() } } }
        val browser = createClient { followRedirects = false }

        suspend fun pair(adopt: Boolean, folder: String): HttpResponse = browser.post("/couchdog/pair") {
            contentType(ContentType.Application.Json)
            setBody(
                """{"code":"${pairings.currentCode().first}","couchdog":{"instance":"c0ffee00-1234-4abc-9def-001122334455","address":"http://couchdog:8787"},
                "eventsToken":"q8T1mZ0rWkX4bY7cN2vH5sJ9dL3fG6pA","sources":[{"key":"films","sourceId":"films-2","adopt":$adopt}],
                "space":{"kind":"library","roots":[${quoted(folder)}]}}""",
            )
        }
        suspend fun HttpResponse.token(): String {
            val text = bodyAsText()
            assertEquals(HttpStatusCode.OK, status, text)
            return Json.parseToJsonElement(text).jsonObject.getValue("token").jsonPrimitive.content
        }
        suspend fun titles(token: String) = Json.parseToJsonElement(browser.get("/couchdog/v1/sources/films-2/titles") { bearerAuth(token) }.bodyAsText())
            .jsonObject.getValue("titles").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content }

        val first = pair(adopt = false, folder = old).token()
        val before = titles(first)
        assertEquals(listOf("7"), before)

        // The folder changes, and nobody keeps the old one: the page says what to do.
        roots = listOf(new)
        val welcome = browser.submitForm("/welcome", parameters {
            append("username", "me"); append("password", "a long password"); append("confirm", "a long password"); append("code", "TEST-CODE-2345")
        })
        val cookie = welcome.headers.getAll("Set-Cookie").orEmpty().first { it.startsWith(Admin.COOKIE) }.substringBefore(';')
        settings.update { it.copy(firstRunDone = true) }
        val home = browser.get("/") { header("Cookie", cookie) }.bodyAsText()
        assertTrue("won&#39;t show new movies" in home || "won't show new movies" in home, home)
        assertTrue("choose Disconnect on this page, and connect Couchdog again" in home, home)
        assertEquals(emptyList(), pairings.lost("films", listOf(new)), "known to be Relayarr's own")
        // Connected before that was kept: the folder it had is all that shows it's the same app.
        val store = StateStore(Files.createTempDirectory("relayarr-older"))
        store.save(StateStore(dir).load().let { s -> s.copy(pairings = s.pairings.map { p -> p.copy(sources = p.sources.map { it.copy(own = null) }) }) })
        val older = Pairings(store, { runtime.core.sources }, addresses = TestAddresses)
        assertEquals(listOf(old), older.lost("films", listOf(new)))
        assertEquals(emptyList(), older.lost("films", listOf(old, new)))

        // What a Couchdog that reads it is told, for the same folder: to add it, and what to skip.
        val folders = Json.parseToJsonElement(browser.get("/couchdog/v1/sources/films-2/health") { bearerAuth(first) }.bodyAsText()).jsonObject.getValue("folders")
        Schemas.check("types.json#/\$defs/Folders", folders.toString())
        assertEquals("""[{"kind":"movie","path":${quoted(new)}}]""", folders.jsonObject.getValue("titles").toString())
        assertEquals(listOf(Config(env).join(runtime.core.config.recycleFolder, "movies")), folders.jsonObject.getValue("skip").jsonArray.map { it.jsonPrimitive.content })

        // It's done as said, and everything is as it was.
        browser.submitForm("/couchdog/disconnect", parameters { }) { header("Cookie", cookie) }
        assertEquals(HttpStatusCode.Unauthorized, browser.get("/couchdog/v1/sources/films-2/titles") { bearerAuth(first) }.status)
        assertEquals(before, titles(pair(adopt = true, folder = new).token()))
        scope.cancel()
    }
}
