package relayarr.server

import io.ktor.client.HttpClient
import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.CookieEncoding
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.request.header
import io.ktor.server.request.host
import io.ktor.server.request.port
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import relayarr.Config
import relayarr.Core
import relayarr.apps.Manifest
import relayarr.apps.OwnApp
import relayarr.apps.OwnApps
import relayarr.arr.ApiClient
import relayarr.arr.arr
import relayarr.arr.bool
import relayarr.arr.get
import relayarr.arr.int
import relayarr.arr.str
import relayarr.protocol.ProtocolJson
import relayarr.server.Ui.esc
import relayarr.settings.Account
import relayarr.settings.AppChoice
import relayarr.settings.AppLogins
import relayarr.settings.IndexerSettings
import relayarr.settings.Passwords
import relayarr.settings.Settings
import relayarr.settings.SettingsStore
import relayarr.settings.UsenetSettings
import java.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Relayarr's own page, behind its sign-in: making the account (the first time), signing in, the household's apps
 * ("Your apps": use theirs or let Relayarr install its own, with the download's progress), what the apps Relayarr runs
 * need from the household (the Usenet provider and indexers, each with its own Test button), connecting Couchdog (the
 * pairing code), and its settings (its name, the password). Saving takes effect at once ([SettingsStore.onChange]).
 */
class Admin(
    private val settings: SettingsStore,
    private val connector: Connector,
    private val own: OwnApps,
    /** Relayarr's own environment: what the installer found ([OwnApp]`_URL`, `_API_KEY`, `_FOUND`). */
    private val env: Map<String, String>,
    http: HttpClient,
    private val runtime: () -> Core,
    /** Where it runs, which decides how a forgotten password is reset. */
    private val platform: Platform = Platform.CONTAINER,
    /** The one-time code making the first account needs. */
    private val setupCode: SetupCode,
    /** Sets the apps up again now, inside the current core's work (a rebuild ends it with the rest). */
    private val retry: () -> Unit = {},
    /** Why the last change on the page couldn't be applied, or null. */
    private val lastFailure: () -> String? = { null },
    /** Relayarr's own new release, while there's one ([relayarr.ReleaseCheck]); and whether it's looked for. */
    private val release: () -> relayarr.ReleaseCheck.Release? = { null },
    private val releaseCheckOn: () -> Boolean = { true },
    /** Whether it updates itself (it runs under the launcher, [relayarr.update.SelfUpdate]). */
    private val updatesItself: Boolean = false,
    /** What the apps' pages are reached with, opened through Relayarr: no redirects followed, no time limit, WebSockets. */
    upstream: HttpClient = AppProxy.client(),
) {
    enum class Platform { CONTAINER, WINDOWS }

    private val checks = Checks(http)
    private val httpClient = http

    /** The apps' own pages, opened through Relayarr behind its sign-in. */
    private val proxy = AppProxy(upstream, own, runtime, AppLogins(runtime().config.data), settings)

    /** The apps' popular settings on the Settings tab, each applied only by its own Apply. */
    private val appSettings = AppSettings(http, own, runtime, saveProfile = { app, profile ->
        settings.update { s -> s.copy(apps = s.apps + (app.key to (s.apps[app.key] ?: preset(app)).copy(profile = profile))) }
    }, chosenNow = { app ->
        // As the core will have it once rebuilt: the page's choice ("" for Automatic) winning over the environment's.
        (settings.get().apps[app.key]?.profile ?: Config.PROFILE_SETTING[app.name]?.let { env[it] })?.trim()?.ifEmpty { null }
    })

    /** Sign-in tries that failed lately, by client and username: past [TRIES] a minute, that one waits. */
    private val signIns = TryLimit(TRIES, java.time.Duration.ofMinutes(1))

    /** Wrong setup codes, by client: past [CODE_TRIES] an hour, that one waits. */
    private val codes = TryLimit(CODE_TRIES, java.time.Duration.ofHours(1))

    fun Route.routes() {
        get("/web/mark.png") { resource("web/mark.png") }
        get("/web/favicon.png") { resource("web/favicon.png") }
        get("/favicon.ico") { resource("web/favicon.png") }

        get("/") {
            val s = settings.get()
            when {
                s.account == null -> call.respondRedirect("/welcome")
                !signedIn() -> call.respondRedirect("/sign-in")
                s.apps.isEmpty() -> call.respondRedirect("/apps")
                else -> call.respondRedirect("/connect")
            }
        }
        get("/welcome") {
            if (settings.get().account != null) return@get call.respondRedirect("/")
            // Opened from the installer's link (or the log's), the code is in it: the page as it always was. Without
            // it, or with a wrong one, it asks for the code first.
            val code = call.request.queryParameters["code"]
            val client = client()
            when {
                code == null -> html(Ui.layout("Set up Relayarr", askCode()))
                codes.blocked(client) -> html(Ui.layout("Set up Relayarr", askCode("Too many wrong codes. Wait a while, then try again.")), HttpStatusCode.TooManyRequests)
                !setupCode.matches(code) -> {
                    codes.failed(client)
                    html(Ui.layout("Set up Relayarr", askCode("That isn't the setup code. Check it in the installer's last lines or Relayarr's log.")), HttpStatusCode.Unauthorized)
                }
                else -> html(Ui.layout("Create your account", welcome(code = code)))
            }
        }
        post("/welcome") {
            if (!sameOrigin()) return@post forbidden()
            if (settings.get().account != null) return@post call.respondRedirect("/")
            val form = call.receiveParameters()
            val client = client()
            if (codes.blocked(client)) return@post html(Ui.layout("Set up Relayarr", askCode("Too many wrong codes. Wait a while, then try again.")), HttpStatusCode.TooManyRequests)
            if (!setupCode.matches(form["code"])) {
                codes.failed(client)
                return@post html(Ui.layout("Set up Relayarr", askCode("That isn't the setup code. Check it in the installer's last lines or Relayarr's log.")), HttpStatusCode.Unauthorized)
            }
            val code = form["code"].orEmpty()
            val username = form["username"].orEmpty().trim()
            val password = form["password"].orEmpty()
            val problems = buildMap {
                if (username.isEmpty()) put("username", "Choose a username.")
                Passwords.problem(password, form["confirm"])?.let { put(if (it == Passwords.MISMATCH) "confirm" else "password", it) }
            }
            if (problems.isNotEmpty()) return@post html(Ui.layout("Create your account", welcome(username, problems, code)), HttpStatusCode.BadRequest)
            // The first to make it, only: if another got there in between, this one signs in like anyone else.
            var made = false
            settings.update { s -> if (s.account != null) s else s.copy(account = Account.of(username, password)).also { made = true } }
            if (!made) return@post call.respondRedirect("/sign-in")
            // Used once: gone with the account.
            setupCode.used()
            startSession()
            call.respondRedirect("/apps")
        }
        get("/sign-in") {
            if (settings.get().account == null) return@get call.respondRedirect("/welcome")
            if (signedIn()) return@get call.respondRedirect("/")
            html(Ui.layout("Sign in", signIn()))
        }
        post("/sign-in") {
            if (!sameOrigin()) return@post forbidden()
            val account = settings.get().account ?: return@post call.respondRedirect("/welcome")
            val form = call.receiveParameters()
            val username = form["username"].orEmpty().trim()
            // Counted for this client and this username alone: a device guessing slows only itself.
            val key = "${client()} ${username.lowercase()}"
            if (signIns.blocked(key)) {
                return@post html(Ui.layout("Sign in", signIn(username, "Too many tries just now. Wait a minute, then try again.")), HttpStatusCode.TooManyRequests)
            }
            if (!username.equals(account.username, ignoreCase = true) || !account.matches(form["password"].orEmpty())) {
                signIns.failed(key)
                return@post html(Ui.layout("Sign in", signIn(username, "That username and password don't match.")), HttpStatusCode.Unauthorized)
            }
            startSession()
            call.respondRedirect("/")
        }
        post("/sign-out") {
            if (!sameOrigin()) return@post forbidden()
            AppProxy.sessionOf(call.request.cookies[COOKIE])?.let(proxy::signedOut)
            settings.signOut(call.request.cookies[COOKIE])
            call.response.cookies.append(Cookie(COOKIE, "", maxAge = 0, path = "/", httpOnly = true))
            call.respondRedirect("/sign-in")
        }

        get("/apps") { signedInOr { html(Ui.layout("Your apps", apps(forgot = OwnApp.entries.firstOrNull { it.key == call.request.queryParameters["forgot"] }, https = call.request.local.scheme == "https"), Ui.Tab.APPS, signedIn = true, script = APPS_SCRIPT)) } }
        post("/apps") {
            signedInOr {
                val form = call.receiveParameters()
                val before = settings.get()
                val chosen = OwnApp.entries.associate { app -> app.key to choiceFrom(form, app, before.apps[app.key] ?: preset(app)) }
                // A choice of one's own that doesn't answer is saved anyway (it may be starting), and said on the card.
                settings.update { it.copy(apps = chosen) }
                call.respondRedirect("/apps?saved=1")
            }
        }
        post("/apps/test") {
            signedInOr {
                val form = call.receiveParameters()
                val app = OwnApp.entries.firstOrNull { it.key == form["app"] } ?: return@signedInOr json(Checked(false, "Which app?"))
                val saved = settings.get().apps[app.key] ?: preset(app)
                val url = form["url"].orEmpty()
                // A saved key goes only to the address it was saved with: never to one the form names instead.
                val key = form["apiKey"].orEmpty().ifBlank { saved.apiKey.orEmpty().takeIf { sameAddress(url, saved.url) } }
                    ?: return@signedInOr json(Checked(false, "Give ${app.title}'s API key for this address: ${Checks.keyWhere(app)}"))
                json(checks.app(app, url, key))
            }
        }
        post("/apps/retry") {
            signedInOr {
                // Setup again now, as on a start, in the current core's work: a settings change ends it with the rest.
                retry()
                call.respondRedirect("/apps?retried=1")
            }
        }
        // "Open Sonarr": a one-time handover to the app's own port, where it opens signed in ([AppProxy]).
        get("/open/{app}") {
            signedInOr {
                val app = OwnApp.entries.firstOrNull { it.key == call.parameters["app"] } ?: return@signedInOr call.respondRedirect("/apps")
                // Opened as a page: from Relayarr's (or an app's port sending the browser back here, after a restart), never
                // fetched from another port's, which goes to Your apps instead.
                val mode = call.request.header("Sec-Fetch-Mode")
                if (mode != null && mode != "navigate") return@signedInOr call.respondRedirect("/apps")
                val to = proxy.openAddress(call, app, AppProxy.sessionOf(call.request.cookies[COOKIE])!!) ?: return@signedInOr call.respondRedirect("/apps")
                call.respondRedirect(to)
            }
        }
        get("/app-sign-in/{app}") {
            signedInOr {
                val app = OwnApp.entries.firstOrNull { it.key == call.parameters["app"] } ?: return@signedInOr call.respondRedirect("/apps")
                html(Ui.layout("Sign in to ${app.title}", appSignIn(app, refused = call.request.queryParameters["refused"] != null), Ui.Tab.APPS, signedIn = true))
            }
        }
        post("/app-sign-in/{app}") {
            signedInOr {
                val app = OwnApp.entries.firstOrNull { it.key == call.parameters["app"] } ?: return@signedInOr call.respondRedirect("/apps")
                val form = call.receiveParameters()
                val username = form["username"].orEmpty().trim()
                val password = form["password"].orEmpty()
                val session = AppProxy.sessionOf(call.request.cookies[COOKIE])!!
                when (val signedIn = proxy.signInGiven(app, session, username, password, save = form["save"] != null)) {
                    AppProxy.SignIn.Took -> Unit
                    AppProxy.SignIn.Refused, AppProxy.SignIn.NoCredentials ->
                        return@signedInOr html(Ui.layout("Sign in to ${app.title}", appSignIn(app, problem = "${app.title} turned down that username and password.", username = username), Ui.Tab.APPS, signedIn = true), HttpStatusCode.Unauthorized)
                    is AppProxy.SignIn.Unavailable ->
                        return@signedInOr html(Ui.layout("Sign in to ${app.title}", appSignIn(app, problem = "${app.title} didn't answer as it should (${signedIn.why}): it may be starting or updating. Try again in a moment.", username = username), Ui.Tab.APPS, signedIn = true), HttpStatusCode.BadGateway)
                }
                // Opened on its own port now, signed in.
                call.respondRedirect("/open/${app.key}")
            }
        }
        post("/apps/forget-password") {
            signedInOr {
                val app = OwnApp.entries.firstOrNull { it.key == call.receiveParameters()["app"] } ?: return@signedInOr call.respondRedirect("/apps")
                proxy.forget(app)
                call.respondRedirect("/apps?forgot=${app.key}")
            }
        }
        get("/apps/status") { signedInOr { call.respondText(appsStatus().toString(), ContentType.Application.Json) } }

        get("/setup") { signedInOr { html(Ui.layout("Setup", setup(), Ui.Tab.SETUP, signedIn = true, script = SETUP_SCRIPT)) } }
        post("/setup") {
            signedInOr {
                val form = call.receiveParameters()
                val before = settings.get()
                val usenet = form["usenet.host"]?.trim()?.takeIf { it.isNotEmpty() }?.let { host ->
                    UsenetSettings(
                        host = host,
                        port = form["usenet.port"]?.toIntOrNull() ?: relayarr.setup.Usenet.DEFAULT_PORT,
                        ssl = form["usenet.ssl"] != null,
                        username = form["usenet.username"]?.trim()?.ifEmpty { null },
                        // Left blank, the one saved stays (it's never shown again), but only for the server and
                        // username it was saved with: never sent to another.
                        password = form["usenet.password"]?.ifEmpty { null }
                            ?: before.usenet?.takeIf { it.host == host && it.username == form["usenet.username"]?.trim()?.ifEmpty { null } }?.password,
                        connections = form["usenet.connections"]?.toIntOrNull()?.coerceIn(1, MAX_CONNECTIONS) ?: relayarr.setup.Usenet.DEFAULT_CONNECTIONS,
                    )
                } ?: before.usenet.takeIf { form["usenet.host"] == null }
                val indexers = indexersFrom(form, before.indexers.orEmpty())
                settings.update { it.copy(usenet = usenet, indexers = indexers.takeIf { form["indexers"] != null } ?: it.indexers) }
                call.respondRedirect("/setup?saved=1")
            }
        }
        post("/setup/test-usenet") {
            signedInOr {
                val form = call.receiveParameters()
                val saved = settings.get().usenet
                val host = form["host"].orEmpty().trim()
                if (host.isEmpty()) return@signedInOr json(Checked(false, "Give the server's address first."))
                json(
                    checks.usenet(
                        UsenetSettings(
                            host = host,
                            port = form["port"]?.toIntOrNull() ?: relayarr.setup.Usenet.DEFAULT_PORT,
                            ssl = form["ssl"] == "true",
                            username = form["username"]?.trim()?.ifEmpty { null },
                            password = form["password"]?.ifEmpty { null } ?: saved?.password?.takeIf { saved.host == host },
                        ),
                    ),
                )
            }
        }
        post("/setup/test-indexer") {
            signedInOr {
                val form = call.receiveParameters()
                val name = form["name"].orEmpty().trim()
                if (name.isEmpty()) return@signedInOr json(Checked(false, "Choose the indexer first."))
                val url = form["url"]?.trim()?.ifEmpty { null }
                // A saved key goes only where it was saved for: that indexer, at that address.
                val saved = settings.get().indexers.orEmpty().firstOrNull { it.name.equals(name, ignoreCase = true) && sameAddress(url, it.url) }
                val key = form["apiKey"].orEmpty().ifBlank { saved?.apiKey.orEmpty() }
                json(checks.indexer(IndexerSettings(name, key, url), ownProwlarr()))
            }
        }
        get("/setup/copy/sabnzbd") { signedInOr { call.respondText(copySabnzbd().toString(), ContentType.Application.Json) } }
        get("/setup/copy/prowlarr") { signedInOr { call.respondText(copyProwlarr().toString(), ContentType.Application.Json) } }

        get("/connect") { signedInOr { html(Ui.layout("Connect to Couchdog", connect(), Ui.Tab.CONNECT, signedIn = true, script = CONNECT_SCRIPT)) } }
        get("/connect/code") {
            signedInOr {
                val (code, until) = connector.pairings.currentCode()
                call.respondText(buildJsonObject { put("code", "${code.take(HALF)} ${code.drop(HALF)}"); put("minutes", minutesLeft(until)) }.toString(), ContentType.Application.Json)
            }
        }

        get("/settings") { signedInOr { html(Ui.layout("Settings", settingsPage(), Ui.Tab.SETTINGS, signedIn = true)) } }
        post("/settings/name") {
            signedInOr {
                val name = call.receiveParameters()["name"].orEmpty().trim()
                if (name.length > Settings.NAME_MAX) {
                    return@signedInOr html(Ui.layout("Settings", settingsPage(nameProblem = "At most ${Settings.NAME_MAX} characters.", name = name), Ui.Tab.SETTINGS, signedIn = true), HttpStatusCode.BadRequest)
                }
                settings.update { it.copy(name = name.ifEmpty { null }) }
                call.respondRedirect("/settings?saved=name")
            }
        }
        post("/settings/app/{app}/{setting}") {
            signedInOr {
                val app = OwnApp.entries.firstOrNull { it.key == call.parameters["app"] } ?: return@signedInOr call.respondRedirect("/settings")
                val applied = appSettings.apply(app, call.parameters["setting"].orEmpty(), call.receiveParameters())
                // The page as the app is now: every value read again, how it went beside the setting.
                html(Ui.layout("Settings", settingsPage(applied = applied), Ui.Tab.SETTINGS, signedIn = true), if (applied.refused != null) HttpStatusCode.UnprocessableEntity else HttpStatusCode.OK)
            }
        }
        post("/settings/releases") {
            signedInOr {
                val on = call.receiveParameters()["releaseCheck"] != null
                settings.update { it.copy(releaseCheck = on) }
                call.respondRedirect("/settings?saved=releases")
            }
        }
        post("/settings/password") {
            signedInOr {
                val form = call.receiveParameters()
                val account = settings.get().account!!
                val problems = buildMap {
                    if (!account.matches(form["current"].orEmpty())) put("current", "Your current password isn't right.")
                    Passwords.problem(form["password"].orEmpty(), form["confirm"])?.let { put(if (it == Passwords.MISMATCH) "confirm" else "password", it) }
                }
                if (problems.isNotEmpty()) return@signedInOr html(Ui.layout("Settings", settingsPage(passwordProblems = problems), Ui.Tab.SETTINGS, signedIn = true), HttpStatusCode.BadRequest)
                // A new password signs everyone out, then this browser back in.
                settings.update { it.copy(account = Account.of(account.username, form["password"].orEmpty())) }
                startSession()
                call.respondRedirect("/settings?saved=password")
            }
        }
    }

    /**
     * The apps' own ports: every request there is the app's ([AppProxy.handle]), answered before any of Relayarr's own
     * routes, which never answer there.
     */
    fun io.ktor.server.application.Application.appPorts() {
        intercept(io.ktor.server.application.ApplicationCallPipeline.Plugins) {
            val call = context
            val app = proxy.appOf(call) ?: return@intercept
            proxy.handle(call, app)
            finish()
        }
    }

    // -- Signing in --------------------------------------------------------------------------------------------------

    private fun RoutingContext.signedIn(): Boolean = settings.signedIn(call.request.cookies[COOKIE])

    private suspend fun RoutingContext.signedInOr(block: suspend RoutingContext.() -> Unit) {
        when {
            settings.get().account == null -> call.respondRedirect("/welcome")
            !signedIn() -> if (call.request.local.method.value == "GET" && call.request.header("Accept")?.contains("json") != true) call.respondRedirect("/sign-in") else call.respond401()
            call.request.local.method.value == "POST" && !sameOrigin() -> forbidden()
            else -> block()
        }
    }

    private suspend fun io.ktor.server.application.ApplicationCall.respond401() = respondText("Sign in first.", status = HttpStatusCode.Unauthorized)

    /** A form sent from anywhere but this page is refused (the cookie is SameSite=Strict too). */
    private fun RoutingContext.sameOrigin(): Boolean {
        val origin = call.request.header("Origin") ?: return true
        val host = runCatching { java.net.URI(origin).authority }.getOrNull() ?: return false
        return host.equals(call.request.header("Host"), ignoreCase = true)
    }

    private suspend fun RoutingContext.forbidden() = call.respondText("That form didn't come from Relayarr's page.", status = HttpStatusCode.Forbidden)

    private fun RoutingContext.startSession() {
        val token = settings.newSession()
        call.response.cookies.append(
            Cookie(
                COOKIE, token, encoding = CookieEncoding.RAW, maxAge = SettingsStore.SESSION_LASTS.seconds.toInt(), path = "/", httpOnly = true,
                secure = call.request.local.scheme == "https", extensions = mapOf("SameSite" to "Strict"),
            ),
        )
    }

    /** Two addresses the same, however written (a trailing slash, case), both none included. */
    private fun sameAddress(a: String?, b: String?): Boolean =
        a?.trim()?.trimEnd('/')?.lowercase().orEmpty() == b?.trim()?.trimEnd('/')?.lowercase().orEmpty()

    /** The last change on the page that couldn't be applied, said at the top of each page until one is. */
    /** A newer Relayarr, with its release's link, while there's one. */
    private fun releaseNotice(): String = release()?.let {
        """<p class="notice quiet">Relayarr ${esc(it.version)} is out (this is ${esc(relayarr.ReleaseCheck.thisVersion)}). <a href="${esc(it.url)}">What's new, and how to update</a></p>"""
    } ?: ""

    private fun failureNotice(): String = lastFailure()?.let { Ui.notice("error", "Relayarr couldn't apply your last change, so it carries on as before: $it") } ?: ""

    /** Who's asking: the address the connection came from (never a header it could set itself). */
    private fun RoutingContext.client(): String = call.request.local.remoteAddress

    // -- Screens -----------------------------------------------------------------------------------------------------

    /** " autofocus" for the first field with a problem (in the form's order), else the first field. */
    private fun focus(problems: Map<String, String>, field: String): String {
        val first = listOf("username", "current", "password", "confirm").firstOrNull { it in problems }
        return if (field == first || (first == null && field == "username")) " autofocus" else ""
    }

    /** The account's form; [problems] by field (username, password, confirm), each said under its field. */
    private fun welcome(username: String = "", problems: Map<String, String> = emptyMap(), code: String) = """
<div class="narrow">
<h1>Create your account</h1>
<p class="lead">Relayarr's page has no sign-in until you make one. Choose a username and password: you'll sign in with them from now on.</p>
<form method="post" class="card" novalidate>
<input type="hidden" name="code" value="${esc(code)}">
${Ui.field("Username", "username", username, attrs = "autocomplete=\"username\" required${focus(problems, "username")}", error = problems["username"])}
${Ui.field("Password", "password", type = "password", attrs = "autocomplete=\"new-password\" required${focus(problems, "password")}", error = problems["password"])}
${Ui.field("Confirm password", "confirm", type = "password", attrs = "autocomplete=\"new-password\" required${focus(problems, "confirm")}", error = problems["confirm"])}
<div class="actions"><button class="primary">Create account</button></div>
</form>
</div>"""

    /** Before the account: the setup code, asked for when the page wasn't opened from the link with it. */
    private fun askCode(problem: String? = null) = """
<div class="narrow">
<h1>Set up Relayarr</h1>
<p class="lead">To make Relayarr's account, enter the setup code from the installer's last lines or Relayarr's log. It shows only on the computer Relayarr runs on, so no one else on your network can take the account first.</p>
${problem?.let { Ui.notice("error", it) } ?: ""}
<form method="get" class="card" novalidate>
${Ui.field("Setup code", "code", attrs = "autocomplete=\"off\" autocapitalize=\"characters\" spellcheck=\"false\" required autofocus placeholder=\"ABCD-EFGH-JKLM\"")}
<div class="actions"><button class="primary">Continue</button></div>
</form>
${when (platform) {
            Platform.CONTAINER -> """<p class="quiet">To see Relayarr's log, run this where it runs: <code>docker compose logs relayarr</code></p>"""
            Platform.WINDOWS -> """<p class="quiet">To see Relayarr's log, open the Start menu and choose Relayarr › Show log.</p>"""
        }}
</div>"""

    private fun signIn(username: String = "", problem: String? = null) = """
<div class="narrow">
<h1>Sign in</h1>
${problem?.let { Ui.notice("error", it) } ?: ""}
<form method="post" class="card" novalidate>
${Ui.field("Username", "username", username, attrs = "autocomplete=\"username\" required autofocus")}
${Ui.field("Password", "password", type = "password", attrs = "autocomplete=\"current-password\" required")}
<div class="actions"><button class="primary">Sign in</button></div>
</form>
<details><summary>Forgot password?</summary>${resetHelp()}</details>
</div>
<script>$COPY_SCRIPT</script>"""

    /** How to reset the password where Relayarr runs: only this platform's way. */
    private fun resetHelp(): String = when (platform) {
        Platform.WINDOWS -> """<p>Open the Start menu and choose Relayarr › Reset password. Allow it to make changes, then type a new password. Come back here and sign in with it.</p>"""
        Platform.CONTAINER -> """<p>For security, a password can only be reset from the computer Relayarr runs on. Run this there, then sign in with the new password:</p>
<div class="copy"><code id="reset">docker compose exec relayarr relayarr reset-password</code><button type="button" data-copy="reset">Copy</button></div>"""
    }

    /**
     * Relayarr asking for one of the household's apps' sign-in, the first time it's opened through Relayarr (or when a
     * saved one was turned down): kept for this session, or saved with the box ticked.
     */
    private fun appSignIn(app: OwnApp, refused: Boolean = false, problem: String? = null, username: String = "") = """
<div class="narrow">
<h1>Sign in to ${app.title}</h1>
<p class="lead">Relayarr opens your ${app.title} for you, signed in. Enter the username and password you sign in to ${app.title} with.</p>
${if (refused) Ui.notice("error", "${app.title} turned down the password Relayarr had for it (has it changed?), so Relayarr forgot it. Enter the one ${app.title} has now.") else ""}
${problem?.let { Ui.notice("error", it) } ?: ""}
<form method="post" class="card" novalidate>
${Ui.field("Username", "username", username, attrs = "autocomplete=\"off\" required${if (username.isEmpty()) " autofocus" else ""}")}
${Ui.field("Password", "password", type = "password", attrs = "autocomplete=\"off\" required${if (username.isNotEmpty()) " autofocus" else ""}")}
<label class="field"><span><input type="checkbox" name="save"> Save password</span><small>Saved, Relayarr signs in to ${app.title} by itself from now on, and keeps the password like its other secrets: never shown again, and only for this address. Not saved, it's for this session only. If you change ${app.title}'s password, the saved one stops working: Relayarr asks again here, and you enter the new one. You can forget a saved password on Your apps.</small></label>
<div class="actions"><button class="primary">Sign in and open ${app.title}</button><a href="/apps">Cancel</a></div>
</form>
</div>"""

    /** Each app's choice: saved, else what the installer found ("Use mine", with its address and key), else "Install for me". */
    private fun preset(app: OwnApp): AppChoice {
        val url = env["${app.name}_URL"]?.takeIf { it.isNotBlank() }
        return if (url != null) AppChoice(AppChoice.MINE, url, env["${app.name}_API_KEY"]) else AppChoice(AppChoice.OWN)
    }

    private fun choiceFrom(form: Parameters, app: OwnApp, before: AppChoice): AppChoice {
        val mode = form["${app.key}.mode"] ?: before.mode
        // The household's address and key stay known after switching to Relayarr's own, to copy its setup from.
        val url = form["${app.key}.url"]?.trim()?.trimEnd('/')?.ifEmpty { null } ?: before.url
        // A key left blank keeps the one saved only for the address it was saved with: never sent to a new one.
        val key = form["${app.key}.apiKey"]?.trim()?.ifEmpty { null } ?: before.apiKey?.takeIf { url == before.url }
        // The profile as the dropdown has it ("" for Automatic), kept only when it was changed from what it showed: a
        // save that didn't touch it leaves it as before, so the environment's setting keeps applying. With no dropdown
        // (its profiles couldn't be read), as before too.
        val picked = form["${app.key}.profile"]?.trim()
        val profile = if (picked == null || picked == form["${app.key}.profileShown"]?.trim()) before.profile else picked
        return AppChoice(if (mode == AppChoice.MINE) AppChoice.MINE else AppChoice.OWN, url, key, profile)
    }

    /** The household's [app]'s quality profiles, by name, for its card's dropdown: null where it has none or can't be read. */
    private suspend fun profilesOf(app: OwnApp, choice: AppChoice?): List<String>? {
        if (app !in PROFILED || choice?.mode != AppChoice.MINE || choice.url.isNullOrBlank() || choice.apiKey.isNullOrBlank()) return null
        return withTimeoutOrNull(CARD_CHECK) {
            // Relayarr's own, left by an older Relayarr, is never one of theirs to choose.
            runCatching { ApiClient(httpClient, app.title, choice.url, choice.apiKey).get("/api/v3/qualityprofile").arr().mapNotNull { it["name"].str() }.filter { it != relayarr.setup.ArrRecipe.PROFILE } }.getOrNull()
        }
    }

    /**
     * [app]'s profile dropdown: Automatic (the profile most of its titles use), then each of its [profiles]. Chosen:
     * what was saved, else its setting in the environment; a name it no longer has stays listed, said so.
     */
    private fun profileField(app: OwnApp, choice: AppChoice, profiles: List<String>?): String {
        if (profiles == null) return ""
        val chosen = (choice.profile ?: Config.PROFILE_SETTING[app.name]?.let { env[it] }?.trim().orEmpty())
            .takeUnless { it.equals(relayarr.setup.ArrRecipe.PROFILE, ignoreCase = true) }.orEmpty()
        val titles = if (app == OwnApp.RADARR) "films" else "shows"
        val options = listOf("" to "Automatic: the one most of your $titles use") + profiles.map { it to it } +
            listOfNotNull(chosen.takeIf { it.isNotEmpty() && profiles.none { p -> p.equals(it, ignoreCase = true) } }?.let { it to "$it (not in ${app.title})" })
        val selected = profiles.firstOrNull { it.equals(chosen, ignoreCase = true) } ?: chosen
        return Ui.select("Quality profile", "${app.key}.profile", options, selected, hint = "The $titles Relayarr adds to your ${app.title} get this profile.") +
            """<input type="hidden" name="${app.key}.profileShown" value="${esc(selected)}">"""
    }

    private suspend fun apps(forgot: OwnApp? = null, https: Boolean = false): String = coroutineScope {
        val saved = settings.get().apps
        val first = saved.isEmpty()
        val checked = OwnApp.entries.associateWith { app ->
            val choice = saved[app.key]
            async { if (choice?.mode == AppChoice.MINE && !choice.url.isNullOrBlank()) withTimeoutOrNull(CARD_CHECK) { checks.app(app, choice.url, choice.apiKey.orEmpty()) } else null }
        }
        val reading = OwnApp.entries.associateWith { app -> async { profilesOf(app, saved[app.key]) } }
        val results = OwnApp.entries.associateWith { checked.getValue(it).await() }
        val profiles = OwnApp.entries.associateWith { reading.getValue(it).await() }
        val cards = OwnApp.entries.joinToString("") { app -> appCard(app, saved[app.key], preset(app), results.getValue(app), first, profiles.getValue(app), https) }
        """
<h1>Your apps</h1>
${failureNotice()}
${releaseNotice()}
<p class="lead">Relayarr gets your shows and films with Sonarr, Radarr, Prowlarr and SABnzbd. Use the ones you already run, or let Relayarr install its own. You can switch any time.</p>
${if (first) Ui.notice("quiet", "Nothing is installed until you save. Relayarr preset each app from what its installer found.") else ""}
${forgot?.let { Ui.notice("ok", "Relayarr forgot ${it.title}'s saved password. It asks for it the next time you open ${it.title}.") } ?: ""}
<form method="post" novalidate>
$cards
<div class="actions"><button class="primary">Save</button><span class="quiet" id="saved"></span></div>
</form>"""
    }

    private fun appCard(app: OwnApp, saved: AppChoice?, preset: AppChoice, check: Checked?, first: Boolean, profiles: List<String>? = null, https: Boolean = false): String {
        val choice = saved ?: preset
        val mine = choice.mode == AppChoice.MINE
        val found = env["${app.name}_FOUND"]?.takeIf { it.isNotBlank() }
        val build = Manifest.apps[app.key]
        val size = build?.forPlatform(relayarr.apps.Manifest.platformOf())?.wholeSize?.let { (it + MB / 2) / MB }
        // The status, on its own line; a problem as a pill, one sentence and one thing to do.
        val (basePill, status, baseProblem) = when {
            saved == null && preset.mode == AppChoice.MINE -> Triple(Ui.pill("quiet", "Found"), "Found at ${preset.url}${if (found != null) " ($found)" else ""}${if (!preset.apiKey.isNullOrBlank()) " · Key read from your config" else " · Key needed"}", null)
            saved == null -> Triple(Ui.pill("quiet", "Not found"), "Not found on this machine. Relayarr can install its own.", null)
            mine -> when {
                choice.url.isNullOrBlank() -> Triple(Ui.pill("quiet", "Not set"), "Give your own ${app.title}'s address and key.", null)
                choice.apiKey.isNullOrBlank() ->
                    Triple(Ui.pill("error", "Key needed"), "Yours, at ${choice.url}", problem("Relayarr needs ${app.title}'s API key for this address.", "Enter the key", "key"))
                check == null -> Triple(Ui.pill("quiet", "Yours"), "Yours, at ${choice.url}", null)
                check.ok -> Triple(Ui.pill("ok", "Connected"), "Yours, at ${choice.url} · ${check.said.removePrefix("Connected to ").removeSuffix(".")}", null)
                // It answered but turned the key down: the key's the trouble, and the thing to do. No answer at all:
                // the address.
                "turned down the key" in check.said -> Triple(Ui.pill("error", "Key refused"), "Yours, at ${choice.url}", problem(check.said, "Enter the key", "key"))
                else -> Triple(Ui.pill("error", "Can't connect"), "Yours, at ${choice.url}", if ("key" in check.said) problem(check.said, "Enter the key", "key") else problem(check.said, "Check the address", "url"))
            }
            else -> when (val st = own.status(app)) {
                OwnApps.Status.Running -> Triple(Ui.pill("ok", "Running"), "Relayarr's own · ${app.title} ${build?.version.orEmpty()}", null)
                OwnApps.Status.Starting -> Triple(Ui.pill("busy", "Starting"), "Relayarr's own · starting ${app.title} ${build?.version.orEmpty()}", null)
                is OwnApps.Status.Downloading -> Triple(Ui.pill("busy", "Downloading"), "Downloading ${st.what}${st.percent?.let { " · $it%" } ?: ""}", null)
                is OwnApps.Status.Unpacking -> Triple(Ui.pill("busy", "Installing"), "Installing ${st.what}", null)
                is OwnApps.Status.Restarting -> Triple(Ui.pill("busy", "Restarting"), "${app.title} stopped (${st.exitCode}): Relayarr starts it again by itself.", null)
                is OwnApps.Status.Failed -> Triple(Ui.pill("error", "Download failed"), "Relayarr's own", problem("Relayarr couldn't download ${app.title}: ${st.why}. It tries again by itself.", "Use mine instead", "mine"))
                is OwnApps.Status.Refused -> Triple(Ui.pill("error", "Not started"), "Relayarr's own", problem("${app.title} isn't started: ${st.why}.", "Use mine instead", "mine"))
            }
        }
        // An app that works but refused what Relayarr set it up with: that's its state, said plainly, with the fix.
        val trouble = if (baseProblem == null && saved != null && basePill.contains("pill ok")) setupTrouble(app) else null
        val pill = trouble?.first ?: basePill
        val problem = trouble?.second ?: baseProblem
        val downloading = saved?.mode == AppChoice.OWN && own.status(app).let { it is OwnApps.Status.Downloading || it is OwnApps.Status.Unpacking }
        return """
<section class="card app" data-app="${app.key}">
<h2>${app.title}</h2>
<p class="status" data-status>${esc(status)}</p>
<p class="state" data-state>$pill</p>
${if (downloading) """<progress max="100" data-progress${(own.status(app) as? OwnApps.Status.Downloading)?.percent?.let { " value=\"$it\"" } ?: ""}></progress>""" else ""}
${problem ?: ""}
${if (saved != null) openApp(app, https) else ""}
${appDetails(app)}
<div class="choice" role="radiogroup" aria-label="${app.title}">
<label><input type="radio" name="${app.key}.mode" value="${AppChoice.MINE}"${if (mine) " checked" else ""}> Use mine</label>
<label><input type="radio" name="${app.key}.mode" value="${AppChoice.OWN}"${if (!mine) " checked" else ""}> Install for me</label>
</div>
<div data-when="${AppChoice.MINE}"${if (!mine) " hidden" else ""}>
<div class="row">
${Ui.field("Address", "${app.key}.url", choice.url ?: "http://${app.key}:${app.port}", type = "url", attrs = "inputmode=\"url\"")}
${Ui.field("API key", "${app.key}.apiKey", null, type = "password", hint = Checks.keyWhere(app), attrs = if (!choice.apiKey.isNullOrBlank()) "placeholder=\"Saved · leave blank to keep\" autocomplete=\"off\"" else "autocomplete=\"off\"")}
</div>
${profileField(app, choice, profiles)}
<button type="button" data-test="app">Test connection</button>
<p class="tested" data-result hidden></p>
</div>
<p class="quiet" data-when="${AppChoice.OWN}"${if (mine) " hidden" else ""}>Relayarr downloads ${app.title} ${build?.version.orEmpty()} from its makers${size?.let { " (about $it MB)" } ?: ""}, checks it, and runs it for you.${if (first) " Nothing downloads until you save." else ""}</p>
</section>"""
    }

    /**
     * "Open Sonarr": its own page, through Relayarr. One of the household's needs its URL base set first (an Apply of its
     * own in Settings), and says whether Relayarr signs in to it with a saved password, which can be forgotten here.
     */
    private fun openApp(app: OwnApp, https: Boolean): String {
        val target = proxy.target(app) ?: return ""
        // Relayarr's own opens once it's running.
        if (target.own && own.status(app) != OwnApps.Status.Running) return ""
        proxy.noOpenOverHttps(app, https)?.let { return """<p class="quiet">${esc(it)}</p>""" }
        if (!proxy.opens(app, https)) return ""
        val link = """<a class="button" href="/open/${app.key}" target="_blank" rel="noopener">Open ${app.title}</a>"""
        val login = when {
            target.own -> ""
            proxy.saved(app) -> """ <span class="quiet">Relayarr signs in with your saved password.</span> <button type="submit" class="link" formaction="/apps/forget-password" formnovalidate name="app" value="${app.key}">Forget saved password</button>"""
            else -> """ <span class="quiet">Relayarr asks for ${app.title}'s username and password the first time.</span>"""
        }
        return """<p class="open">$link$login</p>"""
    }

    /** What the app says itself, and what went wrong setting it up, in full: kept here and in the log, never sent to Couchdog. */
    private fun appDetails(app: OwnApp): String {
        val core = runtime()
        val own = core.sources.filterIsInstance<relayarr.arr.Arr>().firstOrNull { it.appName == app.title }?.ownLines.orEmpty()
        val lines = own + listOfNotNull(core.setup.detailsOf(app.title))
        if (lines.isEmpty()) return ""
        return """<details><summary>What ${app.title} says</summary><ul>${lines.joinToString("") { "<li>${esc(it)}</li>" }}</ul></details>"""
    }

    private fun problem(sentence: String, action: String, does: String) = """
<div class="problem"><p>${esc(sentence)}</p><button type="button" data-action="$does">${esc(action)}</button></div>"""

    private fun problemForm(sentence: String, action: String, post: String) = """
<div class="problem"><p>${esc(sentence)}</p><form method="post" action="${esc(post)}"><button>${esc(action)}</button></form></div>"""

    private fun problemLink(sentence: String, action: String, href: String) = """
<div class="problem"><p>${esc(sentence)}</p><a class="button" href="${esc(href)}">${esc(action)}</a></div>"""

    /**
     * What [app] refused of its setup, as its state on its card: a pill, one plain sentence, and the one thing to do
     * (a key turned down: fix it in Setup's box). The app's own words stay under "What … says".
     */
    private fun setupTrouble(app: OwnApp): Pair<String, String>? {
        val setup = runtime().setup
        val refusals = setup.refusalsOf(app.title)
        for ((what, said) in refusals) {
            val indexer = Regex("the indexer (.+)$").find(what)?.groupValues?.get(1)
            if (indexer != null) {
                return if (KEY_REFUSED.containsMatchIn(said)) {
                    Ui.pill("error", "Indexer key refused") to problemLink("$indexer turned down the API key. Check it on your $indexer account page.", "Fix indexer key", "/setup?fix=indexer:${java.net.URLEncoder.encode(indexer, Charsets.UTF_8)}#indexers")
                } else {
                    Ui.pill("error", "Indexer refused") to problemLink("Prowlarr couldn't add $indexer: it didn't answer as an indexer does.", "Fix indexer", "/setup?fix=indexer:${java.net.URLEncoder.encode(indexer, Charsets.UTF_8)}#indexers")
                }
            }
            if ("Usenet provider" in what) {
                return Ui.pill("error", "Provider refused") to problemLink("SABnzbd couldn't use the Usenet provider as given.", "Fix provider", "/setup?fix=usenet#usenet")
            }
        }
        if (refusals.isNotEmpty() || setup.detailsOf(app.title) != null) {
            // Its own words are in the disclosure below: the one thing to do here is to try again, now.
            return Ui.pill("warn", "Setup incomplete") to problemForm("Relayarr couldn't finish setting up ${app.title}.", "Try again", "/apps/retry")
        }
        return null
    }

    /** Each app's status, for the page to follow a download as it goes. */
    private fun appsStatus(): JsonObject = buildJsonObject {
        val saved = settings.get().apps
        for (app in OwnApp.entries) {
            if (saved[app.key]?.mode != AppChoice.OWN) continue
            put(app.key, buildJsonObject {
                when (val st = own.status(app)) {
                    is OwnApps.Status.Downloading -> { put("state", "downloading"); st.percent?.let { put("percent", it) }; put("said", "Downloading ${st.what}${st.percent?.let { " · $it%" } ?: ""}") }
                    is OwnApps.Status.Unpacking -> { put("state", "installing"); put("said", "Installing ${st.what}") }
                    OwnApps.Status.Running -> { put("state", "running"); put("said", "Relayarr's own · ${app.title} ${Manifest.apps[app.key]?.version.orEmpty()}") }
                    OwnApps.Status.Starting -> { put("state", "starting"); put("said", "Relayarr's own · starting ${app.title}") }
                    is OwnApps.Status.Restarting -> { put("state", "restarting"); put("said", "${app.title} stopped (${st.exitCode}): Relayarr starts it again by itself.") }
                    is OwnApps.Status.Failed -> { put("state", "failed"); put("said", "Relayarr couldn't download ${app.title}: ${st.why}. It tries again by itself.") }
                    is OwnApps.Status.Refused -> { put("state", "refused"); put("said", "${app.title} isn't started: ${st.why}.") }
                }
            })
        }
    }

    private suspend fun setup(): String {
        val s = settings.get()
        val runsSab = own.runs(OwnApp.SABNZBD)
        val runsProwlarr = own.runs(OwnApp.PROWLARR)
        val usenet = s.usenet ?: runtime().config.usenet?.let { UsenetSettings(it.host, it.port, it.ssl, it.username, it.password, it.connections) }
        val indexers = s.indexers ?: runtime().config.indexers.map { IndexerSettings(it.name, it.apiKey, it.url) }
        // When the household's own SABnzbd or Prowlarr was used before Relayarr's: its setup to copy.
        val copySab = s.apps[OwnApp.SABNZBD.key]?.takeIf { runsSab && !it.url.isNullOrBlank() && !it.apiKey.isNullOrBlank() }
        val copyProwlarr = s.apps[OwnApp.PROWLARR.key]?.takeIf { runsProwlarr && !it.url.isNullOrBlank() && !it.apiKey.isNullOrBlank() }
        val names = indexerNames()
        val usenetBox = if (!runsSab) """
<section class="card"><h2>Usenet provider</h2><p class="quiet">Your own SABnzbd downloads for Relayarr, so its provider is set there. Nothing to give here.</p></section>""" else """
<section class="card" id="usenet">
<h2>Usenet provider</h2>
<p class="quiet">A Usenet provider is the paid service your downloads come from. Sign up with one, then give the server details from its welcome email or account page. <a href="$PROVIDERS" target="_blank" rel="noopener">Compare providers ↗</a></p>
${copySab?.let { """<p><button type="button" data-copy-from="sabnzbd">Copy from your SABnzbd</button> <span class="quiet">at ${esc(it.url)}</span></p>""" } ?: ""}
<div class="row">${Ui.field("Server address", "usenet.host", usenet?.host, attrs = "placeholder=\"news.example.com\" autocomplete=\"off\"")}
${Ui.field("Port", "usenet.port", (usenet?.port ?: relayarr.setup.Usenet.DEFAULT_PORT).toString(), type = "number", attrs = "min=\"1\" max=\"65535\"")}</div>
<label class="field"><span><input type="checkbox" name="usenet.ssl"${if (usenet?.ssl != false) " checked" else ""}> Use SSL</span><small>Almost every provider supports it: keep it on.</small></label>
<div class="row">${Ui.field("Username", "usenet.username", usenet?.username, attrs = "autocomplete=\"off\"")}
${Ui.field("Password", "usenet.password", null, type = "password", attrs = if (usenet?.password != null) "placeholder=\"Saved · leave blank to keep\" autocomplete=\"off\"" else "autocomplete=\"off\"")}</div>
${Ui.field("Connections", "usenet.connections", (usenet?.connections ?: relayarr.setup.Usenet.DEFAULT_CONNECTIONS).toString(), type = "number", hint = "Your plan's limit, or fewer.", attrs = "min=\"1\" max=\"$MAX_CONNECTIONS\"")}
<button type="button" data-test="usenet">Test connection</button>
<p class="tested" data-result hidden></p>
</section>"""
        // An indexer Prowlarr turned down shows it in its own box, where it's fixed.
        val refused = runtime().setup.refusalsOf("Prowlarr").mapNotNull { (what, said) ->
            Regex("the indexer (.+)$").find(what)?.groupValues?.get(1)?.let { name ->
                name.lowercase() to if (KEY_REFUSED.containsMatchIn(said)) "$name turned down the API key. Check it on your $name account page." else "Prowlarr couldn't add $name: it didn't answer as an indexer does."
            }
        }.toMap()
        val indexerRows = (indexers.ifEmpty { listOf(IndexerSettings("", "")) }).joinToString("") { indexerRow(it, names, refused[it.name.lowercase()]) }
        val indexersBox = if (!runsProwlarr) """
<section class="card"><h2>Indexers</h2><p class="quiet">Your own Prowlarr finds downloads for Relayarr, so its indexers are set there. Nothing to give here.</p></section>""" else """
<section class="card" id="indexers">
<h2>Indexers</h2>
<p class="quiet">An indexer is the search site that finds what to download on Usenet. Sign up with at least one, then give its API key from your account page there. <a href="$INDEXERS" target="_blank" rel="noopener">Compare indexers ↗</a></p>
${copyProwlarr?.let { """<p><button type="button" data-copy-from="prowlarr">Copy from your Prowlarr</button> <span class="quiet">at ${esc(it.url)}</span></p>""" } ?: ""}
<input type="hidden" name="indexers" value="1">
<datalist id="indexer-names">${names.joinToString("") { """<option value="${esc(it)}">""" }}</datalist>
<div data-indexers>$indexerRows</div>
<button type="button" data-add-indexer>Add another indexer</button>
</section>"""
        return """
<h1>Setup</h1>
${failureNotice()}
<p class="lead">Relayarr needs one Usenet provider and at least one indexer. You sign up for these yourself; Relayarr doesn't sell or recommend any.</p>
<form method="post" novalidate>
$usenetBox
$indexersBox
${if (runsSab || runsProwlarr) """<div class="actions"><button class="primary">Save</button></div>""" else ""}
</form>
<template id="indexer-row">${indexerRow(IndexerSettings("", ""), names)}</template>"""
    }

    private fun indexerRow(indexer: IndexerSettings, names: List<String>, refused: String? = null) = """
<fieldset class="card indexer" data-indexer data-name="${esc(indexer.name.lowercase())}">
<div class="row">${Ui.field("Indexer", "indexer.name", indexer.name, attrs = "list=\"indexer-names\" placeholder=\"NZBgeek, or Generic Newznab\" autocomplete=\"off\"")}
${Ui.field("API key", "indexer.apiKey", null, type = "password", attrs = if (indexer.apiKey.isNotBlank()) "placeholder=\"Saved · leave blank to keep\" autocomplete=\"off\"" else "autocomplete=\"off\"",
    error = if (indexer.apiKey.isBlank() && indexer.name.isNotBlank()) "Enter its API key: Relayarr doesn't use this indexer without one." else null)}</div>
${Ui.field("Address", "indexer.url", indexer.url, type = "url", hint = "Only for an indexer not in the list (Generic Newznab).", attrs = "placeholder=\"https://indexer.example/\"")}
<div class="actions"><button type="button" data-test="indexer">Test indexer</button><button type="button" class="link" data-remove>Remove</button></div>
${if (refused != null) """<p class="tested error" data-result>${esc(refused)}</p>""" else """<p class="tested" data-result hidden></p>"""}
</fieldset>"""

    /**
     * The indexers each row named, in the order shown, with a blank key keeping the one saved under that name and
     * address only (never sent to another address); a row with no key at all is kept, and asks for one.
     */
    private fun indexersFrom(form: Parameters, before: List<IndexerSettings>): List<IndexerSettings> {
        val names = form.getAll("indexer.name").orEmpty()
        val keys = form.getAll("indexer.apiKey").orEmpty()
        val urls = form.getAll("indexer.url").orEmpty()
        return names.indices.mapNotNull { i ->
            val name = names[i].trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val url = urls.getOrNull(i)?.trim()?.ifEmpty { null }
            val key = keys.getOrNull(i)?.trim()?.ifEmpty { null }
                ?: before.firstOrNull { it.name.equals(name, ignoreCase = true) && it.url == url }?.apiKey.orEmpty()
            IndexerSettings(name, key, url)
        }.distinctBy { it.name.lowercase() to it.url }
    }

    /** The indexers Relayarr's Prowlarr knows (Usenet's, by name), or a few common ones before it runs. */
    private suspend fun indexerNames(): List<String> {
        val prowlarr = ownProwlarr() ?: return COMMON_INDEXERS
        return try {
            withTimeoutOrNull(CARD_CHECK) {
                prowlarr.get("/api/v1/indexer/schema").arr().filter { it["protocol"].str() == "usenet" }.mapNotNull { it["name"].str() }.sorted()
            } ?: COMMON_INDEXERS
        } catch (e: Exception) {
            COMMON_INDEXERS
        }
    }

    private fun ownProwlarr(): ApiClient? =
        if (own.runs(OwnApp.PROWLARR) && own.status(OwnApp.PROWLARR) == OwnApps.Status.Running) ApiClient(httpClient, "Prowlarr", OwnApp.PROWLARR.url, own.key(OwnApp.PROWLARR)) else null

    /** The household's SABnzbd's first server, to fill the provider's box: it never hands out the password. */
    private suspend fun copySabnzbd(): JsonObject {
        val from = settings.get().apps[OwnApp.SABNZBD.key] ?: return buildJsonObject { put("said", "Relayarr doesn't know your SABnzbd.") }
        return try {
            val client = ApiClient(httpClient, "SABnzbd", from.url.orEmpty(), "")
            val servers = client.get("/api", "mode" to "get_config", "section" to "servers", "output" to "json", "apikey" to from.apiKey)["config"]["servers"].arr()
            val server = servers.firstOrNull { it["enable"].int() != 0 } ?: servers.firstOrNull()
                ?: return buildJsonObject { put("said", "Your SABnzbd has no server to copy.") }
            buildJsonObject {
                put("host", server["host"].str())
                put("port", server["port"].int())
                put("ssl", server["ssl"].int() == 1)
                put("username", server["username"].str())
                put("connections", server["connections"].int())
                put("said", "Copied from your SABnzbd. It doesn't hand out the password, so type it again.")
            }
        } catch (e: Exception) {
            buildJsonObject { put("said", "Your SABnzbd at ${from.url} didn't answer, so nothing was copied.") }
        }
    }

    /** The household's Prowlarr's Usenet indexers, by name and address: their keys it doesn't hand out. */
    private suspend fun copyProwlarr(): JsonObject {
        val from = settings.get().apps[OwnApp.PROWLARR.key] ?: return buildJsonObject { put("said", "Relayarr doesn't know your Prowlarr.") }
        return try {
            val client = ApiClient(httpClient, "Prowlarr", from.url.orEmpty(), from.apiKey.orEmpty())
            val list = client.get("/api/v1/indexer").arr().filter { it["protocol"].str() == "usenet" }
            buildJsonObject {
                put("indexers", buildJsonArray {
                    for (i in list) add(buildJsonObject {
                        put("name", i["definitionName"].str() ?: i["name"].str())
                        put("url", i["fields"].arr().firstOrNull { it["name"].str() == "baseUrl" }?.get("value").str())
                    })
                })
                put("said", if (list.isEmpty()) "Your Prowlarr has no Usenet indexer to copy." else "Copied ${list.size} from your Prowlarr. It doesn't hand out their API keys, so give each again.")
            }
        } catch (e: Exception) {
            buildJsonObject { put("said", "Your Prowlarr at ${from.url} didn't answer, so nothing was copied.") }
        }
    }

    private suspend fun RoutingContext.connect(): String {
        val (code, until) = connector.pairings.currentCode()
        // Couchdog on another machine pairs over HTTPS (the certificate's check guards it); on this machine, or its
        // containers' network, plain HTTP will do. The HTTPS port as published (RELAYARR_PUBLISH_HTTPS), else its own.
        val host = call.request.host()
        // Only while HTTPS is on: off, there's no HTTPS address, published or not.
        val publishedHttps = runtime().config.httpsPublishedPort
        val address = publishedHttps?.let { "https://$host:$it" } ?: "${call.request.local.scheme}://$host:${call.request.port()}"
        val plain = "http://$host:${call.request.port()}".takeIf { publishedHttps != null && call.request.local.scheme == "http" }
        val paired = when (val count = connector.pairings.pairings.size) {
            0 -> "Not connected to a Couchdog yet."
            1 -> "Connected to one Couchdog."
            else -> "Connected to $count Couchdogs."
        }
        val core = runtime()
        val sources = connector.sources.joinToString(", ") { it.name }.ifEmpty { "none yet: choose your apps first" }
        return """
<h1>Connect to Couchdog</h1>
<p class="lead">Couchdog asks Relayarr for shows and films once it's connected. $paired</p>
<section class="card">
<h2>Pairing code</h2>
<p class="code" data-code>${code.take(HALF)} ${code.drop(HALF)}</p>
<p class="quiet" data-minutes>${codeLasts(minutesLeft(until))}</p>
${connector.certificateCheck?.let { """<p>Certificate check <b class="mono">${esc(it)}</b><br><span class="quiet">Couchdog shows this too when it connects over HTTPS: they must match.</span></p>""" } ?: ""}
</section>
<section class="card">
<h2>In Couchdog</h2>
<ol class="steps">
<li>Open <b>Settings › Sources</b> and choose <b>Add a source</b>.</li>
<li>Choose <b>${esc(core.config.name)}</b> if it's listed, or give Relayarr's address: <span class="copy"><code id="address">${esc(address)}</code><button type="button" data-copy="address">Copy</button></span></li>
<li>Enter the pairing code above${if (connector.certificateCheck != null && address.startsWith("https")) ", and check Couchdog shows the same certificate check" else ""}.</li>
</ol>
${plain?.let { """<p class="quiet">Couchdog on this same machine can use <code>${esc(it)}</code> instead.</p>""" } ?: ""}
<p class="quiet">Relayarr brings: ${esc(sources)}.</p>
</section>"""
    }

    /** How long the code lasts, in the page's words; the page's script says the same as it updates ([CONNECT_SCRIPT]). */
    private fun codeLasts(minutes: Long) = "It changes every 10 minutes: this one's good for $minutes more."

    private fun minutesLeft(until: java.time.Instant) = Duration.between(connector.clock.instant(), until).toMinutes().coerceAtLeast(0) + 1

    private suspend fun RoutingContext.settingsPage(
        nameProblem: String? = null,
        name: String? = null,
        passwordProblems: Map<String, String> = emptyMap(),
        applied: relayarr.popular.Applied? = null,
    ): String {
        val s = settings.get()
        val saved = call.request.queryParameters["saved"]
        return """
<h1>Settings</h1>
${failureNotice()}
${when (saved) { "name" -> Ui.notice("ok", "Saved. Couchdog shows the new name next time it looks."); "password" -> Ui.notice("ok", "Password changed. Everyone else signed in was signed out."); "releases" -> Ui.notice("ok", "Saved."); else -> "" }}
${releaseNotice()}
<form method="post" action="/settings/name" class="card" novalidate>
<h2>Instance name</h2>
<p class="quiet">Couchdog shows this name, so a household with two Relayarrs can tell them apart.</p>
${nameProblem?.let { Ui.notice("error", it) } ?: ""}
${Ui.field("Name", "name", name ?: s.name ?: runtime().config.name, hint = "At most ${Settings.NAME_MAX} characters.", attrs = "maxlength=\"${Settings.NAME_MAX}\"")}
<div class="actions"><button class="primary">Save</button></div>
</form>
<form method="post" action="/settings/releases" class="card" novalidate>
<h2>New releases</h2>
<p class="quiet">Once a day, Relayarr asks GitHub whether there's a newer Relayarr than this one (${esc(relayarr.ReleaseCheck.thisVersion)}). It sends nothing about you or your household${if (updatesItself) "." else ", and never installs anything itself."}</p>
${if (updatesItself) """<p class="quiet">Relayarr updates itself. Once Couchdog is paired, Couchdog chooses when (at night, one program at a time, or when you tap Update now there); until then, Relayarr updates at night by itself while this is on. A new version that doesn't start well is undone.</p>""" else ""}
<label class="check"><input type="checkbox" name="releaseCheck"${if (releaseCheckOn()) " checked" else ""}> Look for new releases</label>
<div class="actions"><button class="primary">Save</button></div>
</form>
<form method="post" action="/settings/password" class="card" novalidate>
<h2>Password</h2>
<p class="quiet">Signed in as <b>${esc(s.account?.username)}</b>. A new password signs out everyone else.</p>
${Ui.field("Current password", "current", type = "password", attrs = "autocomplete=\"current-password\" required", error = passwordProblems["current"])}
${Ui.field("New password", "password", type = "password", attrs = "autocomplete=\"new-password\" required", error = passwordProblems["password"])}
${Ui.field("Confirm new password", "confirm", type = "password", attrs = "autocomplete=\"new-password\" required", error = passwordProblems["confirm"])}
<div class="actions"><button class="primary">Change password</button></div>
</form>
${appSettings.section(applied)}"""
    }

    // -- Answers -----------------------------------------------------------------------------------------------------

    private suspend fun RoutingContext.html(page: String, status: HttpStatusCode = HttpStatusCode.OK) {
        call.response.headers.append("Cache-Control", "no-store")
        call.response.headers.append("X-Frame-Options", "DENY")
        call.respondText(page, ContentType.Text.Html, status)
    }

    private suspend fun RoutingContext.json(checked: Checked) =
        call.respondText(ProtocolJson.encodeToString(Checked.serializer(), checked), ContentType.Application.Json)

    private suspend fun RoutingContext.resource(path: String) {
        val bytes = Admin::class.java.getResourceAsStream("/$path")?.use { it.readBytes() } ?: return call.respondText("", status = HttpStatusCode.NotFound)
        call.response.headers.append("Cache-Control", "max-age=86400")
        call.respondBytes(bytes, ContentType.Image.PNG)
    }

    companion object {
        const val COOKIE = "relayarr_session"

        /**
         * Where the pairing code is (spec §5), as the handshake says: the Connect tab, behind the sign-in (signed out, a
         * browser is sent to it, a script gets a 401), on the same port and scheme as the protocol.
         */
        val PAIRING_PAGE = relayarr.protocol.PairingPage("/connect", "Sign in to Relayarr's page; the code is on its Connect tab, under Pairing code.")
        private const val TRIES = 5
        private const val CODE_TRIES = 10
        private const val HALF = 3
        private const val MB = 1024L * 1024
        private const val MAX_CONNECTIONS = 100

        /** The apps with quality profiles, whose cards choose one for what Relayarr adds. */
        private val PROFILED = setOf(OwnApp.SONARR, OwnApp.RADARR)
        private val CARD_CHECK = 3.seconds
        const val PROVIDERS = "https://www.reddit.com/r/usenet/wiki/providers"
        const val INDEXERS = "https://www.reddit.com/r/usenet/wiki/indexers"
        private val COMMON_INDEXERS = listOf("Generic Newznab")
        private val KEY_REFUSED = Regex("(?i)api ?key|credential|unauthori[sz]ed|forbidden")

        private const val COPY_SCRIPT = """
document.addEventListener('click', e => {
  const b = e.target.closest('[data-copy]'); if (!b) return;
  navigator.clipboard.writeText(document.getElementById(b.dataset.copy).textContent).then(() => { b.textContent = 'Copied'; setTimeout(() => b.textContent = 'Copy', 1500); });
});"""

        private const val TEST_SCRIPT = """
async function test(box, url, data) {
  const out = box.querySelector('[data-result]'); out.hidden = false; out.className = 'tested'; out.textContent = 'Testing…';
  try {
    const r = await fetch(url, { method: 'POST', headers: { 'Content-Type': 'application/x-www-form-urlencoded' }, body: new URLSearchParams(data) });
    const j = await r.json(); out.className = 'tested ' + (j.ok ? 'ok' : 'error'); out.textContent = j.said;
  } catch (_) { out.className = 'tested error'; out.textContent = 'Relayarr didn\'t answer. Try again.'; }
}
const v = (box, name) => (box.querySelector('[name="' + name + '"]') || {}).value || '';"""

        private const val APPS_SCRIPT = TEST_SCRIPT + """
if (location.search.includes('saved=1')) document.getElementById('saved').textContent = 'Saved.';
if (location.search.includes('retried=1')) document.getElementById('saved').textContent = 'Setting the apps up again: this page shows how it went in a moment.';
document.addEventListener('change', e => {
  if (!e.target.matches('input[type=radio]')) return;
  const card = e.target.closest('.app');
  card.querySelectorAll('[data-when]').forEach(el => el.hidden = el.dataset.when !== e.target.value);
});
document.addEventListener('click', e => {
  const t = e.target.closest('[data-test="app"]'), a = e.target.closest('[data-action]');
  if (t) { const card = t.closest('.app'), k = card.dataset.app; test(card, '/apps/test', { app: k, url: v(card, k + '.url'), apiKey: v(card, k + '.apiKey') }); }
  if (a) { const card = a.closest('.app');
    if (a.dataset.action === 'mine') { const r = card.querySelector('input[value=mine]'); r.checked = true; r.dispatchEvent(new Event('change', { bubbles: true })); }
    if (a.dataset.action === 'details') { const d = card.querySelector('details'); if (d) { d.open = true; d.scrollIntoView({ block: 'center' }); } }
    if (a.dataset.action === 'key' || a.dataset.action === 'url') { const f = card.querySelector('[name="' + card.dataset.app + '.' + (a.dataset.action === 'key' ? 'apiKey' : 'url') + '"]'); f.focus(); f.select(); } }
});
async function follow() {
  try {
    const all = await (await fetch('/apps/status', { headers: { Accept: 'application/json' } })).json();
    let busy = false;
    for (const [k, s] of Object.entries(all)) {
      const card = document.querySelector('.app[data-app="' + k + '"]'); if (!card) continue;
      card.querySelector('[data-status]').textContent = s.said;
      const bar = card.querySelector('[data-progress]'); if (bar && s.percent != null) bar.value = s.percent;
      if (bar && (s.state === 'running' || s.state === 'starting')) bar.remove();
      if (['downloading', 'installing', 'starting'].includes(s.state)) busy = true;
    }
    if (busy) setTimeout(follow, 2000);
  } catch (_) { setTimeout(follow, 5000); }
}
if (document.querySelector('[data-progress]')) follow();"""

        private const val SETUP_SCRIPT = TEST_SCRIPT + """
// Sent here to fix something ("?fix=indexer:NZBgeek", "?fix=usenet"): its field, focused.
(() => { const fix = new URLSearchParams(location.search).get('fix'); if (!fix) return;
  const field = fix === 'usenet' ? document.querySelector('[name="usenet.password"]')
    : (document.querySelector('[data-indexer][data-name="' + CSS.escape(fix.slice('indexer:'.length).toLowerCase()) + '"]') || document).querySelector('[name="indexer.apiKey"]');
  if (field) { field.scrollIntoView({ block: 'center' }); field.focus(); } })();
if (location.search.includes('saved=1')) { const m = document.createElement('p'); m.className = 'notice ok'; m.textContent = 'Saved. Relayarr sets its apps up with these now.'; document.querySelector('h1').after(m); }
document.addEventListener('click', async e => {
  const t = e.target.closest('[data-test]'), add = e.target.closest('[data-add-indexer]'), rm = e.target.closest('[data-remove]'), cp = e.target.closest('[data-copy-from]');
  if (t && t.dataset.test === 'usenet') { const b = t.closest('#usenet');
    test(b, '/setup/test-usenet', { host: v(b, 'usenet.host'), port: v(b, 'usenet.port'), ssl: b.querySelector('[name="usenet.ssl"]').checked, username: v(b, 'usenet.username'), password: v(b, 'usenet.password') }); }
  if (t && t.dataset.test === 'indexer') { const b = t.closest('[data-indexer]');
    test(b, '/setup/test-indexer', { name: v(b, 'indexer.name'), apiKey: v(b, 'indexer.apiKey'), url: v(b, 'indexer.url') }); }
  if (add) { document.querySelector('[data-indexers]').append(document.getElementById('indexer-row').content.cloneNode(true)); }
  if (rm) { const rows = document.querySelectorAll('[data-indexers] [data-indexer]'); if (rows.length > 1) rm.closest('[data-indexer]').remove(); else rm.closest('[data-indexer]').querySelectorAll('input').forEach(i => i.value = ''); }
  if (cp) {
    const j = await (await fetch('/setup/copy/' + cp.dataset.copyFrom, { headers: { Accept: 'application/json' } })).json();
    const note = document.createElement('p'); note.className = 'notice quiet'; note.textContent = j.said; cp.parentElement.after(note);
    if (cp.dataset.copyFrom === 'sabnzbd' && j.host) { const b = document.getElementById('usenet');
      b.querySelector('[name="usenet.host"]').value = j.host; b.querySelector('[name="usenet.port"]').value = j.port;
      b.querySelector('[name="usenet.ssl"]').checked = j.ssl; b.querySelector('[name="usenet.username"]').value = j.username || '';
      b.querySelector('[name="usenet.connections"]').value = j.connections || 8; b.querySelector('[name="usenet.password"]').focus(); }
    if (cp.dataset.copyFrom === 'prowlarr' && j.indexers && j.indexers.length) { const list = document.querySelector('[data-indexers]'); list.innerHTML = '';
      for (const i of j.indexers) { const row = document.getElementById('indexer-row').content.cloneNode(true);
        row.querySelector('[name="indexer.name"]').value = i.name; row.querySelector('[name="indexer.url"]').value = i.url || ''; list.append(row); } }
  }
});"""

        private const val CONNECT_SCRIPT = COPY_SCRIPT + """
setInterval(async () => { try { const j = await (await fetch('/connect/code', { headers: { Accept: 'application/json' } })).json();
  document.querySelector('[data-code]').textContent = j.code; document.querySelector('[data-minutes]').textContent = "It changes every 10 minutes: this one's good for " + j.minutes + " more."; } catch (_) {} }, 15000);"""
    }
}
