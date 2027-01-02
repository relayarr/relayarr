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
import io.ktor.server.request.receiveText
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
import kotlinx.coroutines.sync.withLock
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
import relayarr.pairing.PairingCode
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
    /** Reads the apps again now, as setup does, and waits for it ([relayarr.Runtime.recheck]). */
    private val recheck: suspend () -> Unit = {},
    /** Why the last change on the page couldn't be applied, or null. */
    private val lastFailure: () -> String? = { null },
    /** Why the library's folder can't be used now ([relayarr.Runtime.libraryProblems]). */
    private val libraryProblems: () -> List<String> = { emptyList() },
    /** The folders that are missing though their drives may not be, and making one of them again. */
    private val makeable: () -> List<relayarr.Config.Place.Of> = { emptyList() },
    private val makeAgain: suspend (relayarr.Config.Place.Of) -> Unit = {},
    /** Relayarr's own new release, while there's one ([relayarr.ReleaseCheck]); and whether it's looked for. */
    private val release: () -> relayarr.ReleaseCheck.Release? = { null },
    private val releaseCheckOn: () -> Boolean = { true },
    /** Whether it updates itself (it runs under the launcher, [relayarr.update.SelfUpdate]). */
    private val updatesItself: Boolean = false,
    /** Something to know of how it's installed here, as HTML, or null ([relayarr.WindowsInstall]). */
    private val aboutInstall: () -> String? = { null },
    /** A Couchdog on this same computer, to open from here ([relayarr.pairing.CouchdogHere]), or null. */
    /** A Couchdog on this computer, when the page was opened at this computer, by the host given. */
    private val couchdogHere: suspend (String) -> relayarr.pairing.CouchdogHere.Found? = { null },
    /** This computer's address on its home network, for a Couchdog elsewhere, or null where it can't be told (in a container). */
    private val homeAddress: () -> String? = { null },
    /** What the apps' pages are reached with, opened through Relayarr: no redirects followed, no time limit, WebSockets. */
    upstream: HttpClient = AppProxy.client(),
) {
    enum class Platform {
        /** From a copy of the repository, with its compose file. */
        CONTAINER,

        /** In a container too, installed by the Linux command ([relayarr.update.LINUX_INSTALL]). */
        LINUX_COMMAND,
        WINDOWS,
        MAC,
    }

    private val checks = Checks(http)
    private val httpClient = http

    /** The apps' own pages, opened through Relayarr behind its sign-in. */
    private val proxy = AppProxy(upstream, own, runtime, AppLogins(runtime().config.data), settings)

    /** Quick settings: the apps' popular settings, each applied as soon as it's changed. */
    private val appSettings = AppSettings(http, own, runtime, save = { app, change ->
        settings.update { s -> s.copy(apps = s.apps + (app.key to change(s.apps[app.key] ?: preset(app)))) }
    }, folderNow = { app ->
        settings.get().apps[app.key]?.folder ?: Config.FOLDER_SETTING[app.name]?.let { env[it] }
    }, chosenNow = { app ->
        // As the core will have it once rebuilt: the page's choice ("" for Automatic) winning over the environment's.
        (settings.get().apps[app.key]?.profile ?: Config.PROFILE_SETTING[app.name]?.let { env[it] })?.trim()?.ifEmpty { null }
    }, allowed = { app -> app.key in settings.get().allowed })

    /** When the home page last read the apps again ([recheck]): at most once every [RECHECK_GAP]. */
    private val rechecked = java.util.concurrent.atomic.AtomicReference(java.time.Instant.EPOCH)

    /** Sign-in tries that failed lately, by client and username: past [TRIES] a minute, that one waits. */
    private val signIns = TryLimit(TRIES, java.time.Duration.ofMinutes(1))

    /** Wrong setup codes, by client: past [CODE_TRIES] an hour, that one waits. */
    private val codes = TryLimit(CODE_TRIES, java.time.Duration.ofHours(1))

    /** Quick settings given to `POST /setup.json`, until their apps can take them ([applyWaiting]). */
    private val waitingQuick = QuickWaiting(runtime().config.data)
    private val waitingLock = kotlinx.coroutines.sync.Mutex()

    private val unattended = UnattendedSetup(settings, setupCode, codes, checks, ::preset, ::testMine, waitingQuick)

    /**
     * Applies the Quick settings waiting for their app ([QuickWaiting]): with [setUp], those of that app (by title),
     * when it's one Relayarr installed and it was just set up; without, those of the household's own apps, which take
     * them as soon as Relayarr uses them. Each is applied as on the page, the profile last (choosing it changes the
     * settings, which ends the setup this may run in), and said in the log. One the app didn't answer for waits for the
     * next time; the rest are done with, applied or refused.
     */
    suspend fun applyWaiting(setUp: String? = null) = waitingLock.withLock {
        for ((key, waiting) in waitingQuick.get()) {
            val app = OwnApp.entries.firstOrNull { it.key == key } ?: continue
            val mode = settings.get().apps[key]?.mode
            if (if (setUp != null) mode != AppChoice.OWN || app.title != setUp else mode != AppChoice.MINE) continue
            val left = waiting.toMutableMap()
            for ((setting, fields) in waiting.entries.sortedBy { it.key == AppSettings.PROFILE }) {
                val applied = appSettings.apply(app, setting, io.ktor.http.Parameters.build { fields.forEach { (k, v) -> append(k, v) } })
                if (applied.refused?.startsWith(relayarr.popular.NO_ANSWER) == true) {
                    log.info("{}: Quick setting {} from POST /setup.json waits: {}", app.title, setting, applied.said())
                    continue
                }
                if (applied.refused != null) log.warn("{}: Quick setting {} from POST /setup.json: {}", app.title, setting, applied.said())
                else log.info("{}: Quick setting {} from POST /setup.json: {}", app.title, setting, applied.said())
                left -= setting
                waitingQuick.set(key, left)
            }
        }
    }

    fun Route.routes() {
        get("/web/mark.png") { resource("web/mark.png") }
        get("/web/favicon.png") { resource("web/favicon.png") }
        get("/favicon.ico") { resource("web/favicon.png") }

        get("/") {
            val s = settings.get()
            when {
                s.account == null -> call.respondRedirect("/welcome")
                !signedIn() -> call.respondRedirect("/sign-in")
                s.inFirstRun && s.apps.isEmpty() -> call.respondRedirect("/apps")
                s.inFirstRun -> call.respondRedirect("/connect")
                else -> {
                    // What was removed in an app since shows now, waited for only so long (it goes on behind).
                    val now = connector.clock.instant()
                    val last = rechecked.get()
                    if (last.plus(RECHECK_GAP).isBefore(now) && rechecked.compareAndSet(last, now)) withTimeoutOrNull(RECHECK_WAIT) { recheck() }
                    html(page("Relayarr", home(), script = HOME_SCRIPT, wide = true))
                }
            }
        }
        get("/welcome") {
            if (settings.get().account != null) return@get call.respondRedirect("/")
            // Opened from the installer's link (or the log's), the code is in it. Without it, or with a wrong one, the
            // page asks for the code first.
            val code = call.request.queryParameters["code"]
            val client = client()
            when {
                code == null -> html(Ui.layout("Set up Relayarr", askCode()))
                codes.blocked(client) -> html(Ui.layout("Set up Relayarr", askCode(TOO_MANY_CODES)), HttpStatusCode.TooManyRequests)
                !setupCode.matches(code) -> {
                    codes.failed(client)
                    html(Ui.layout("Set up Relayarr", askCode(WRONG_CODE)), HttpStatusCode.Unauthorized)
                }
                else -> html(Ui.layout("Create your sign-in", welcome(code = code), step = Ui.Step.SIGN_IN))
            }
        }
        post("/welcome") {
            if (!sameOrigin()) return@post forbidden()
            if (settings.get().account != null) return@post call.respondRedirect("/")
            val form = call.receiveParameters()
            val client = client()
            if (codes.blocked(client)) return@post html(Ui.layout("Set up Relayarr", askCode(TOO_MANY_CODES)), HttpStatusCode.TooManyRequests)
            if (!setupCode.matches(form["code"])) {
                codes.failed(client)
                return@post html(Ui.layout("Set up Relayarr", askCode(WRONG_CODE)), HttpStatusCode.Unauthorized)
            }
            val code = form["code"].orEmpty()
            val username = form["username"].orEmpty().trim()
            val password = form["password"].orEmpty()
            val problems = buildMap {
                if (username.isEmpty()) put("username", "Choose a username.")
                Passwords.problem(password, form["confirm"])?.let { put(if (it == Passwords.MISMATCH) "confirm" else "password", it) }
            }
            if (problems.isNotEmpty()) return@post html(Ui.layout("Create your sign-in", welcome(username, problems, code), step = Ui.Step.SIGN_IN), HttpStatusCode.BadRequest)
            // The first to make it, only: if another got there in between, this one signs in like anyone else.
            var made = false
            settings.update { s -> if (s.account != null) s else s.copy(account = Account.of(username, password), firstRunDone = false).also { made = true } }
            if (!made) return@post call.respondRedirect("/sign-in")
            // Used once: gone with the account.
            setupCode.used()
            startSession()
            call.respondRedirect("/apps")
        }
        post("/setup.json") {
            if (!sameOrigin()) return@post forbidden()
            val answer = unattended.handle(call.receiveText(), client())
            call.respondText(answer.body.toString(), ContentType.Application.Json, answer.status)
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
                return@post html(Ui.layout("Sign in", signIn(username, "Too many tries. Try again in a minute.")), HttpStatusCode.TooManyRequests)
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

        get("/apps") {
            signedInOr { html(page(appsTitle(), apps(choose = call.request.queryParameters["choose"] != null), stepIf(Ui.Step.APPS), APPS_SCRIPT)) }
        }
        post("/apps") {
            signedInOr {
                val form = call.receiveParameters()
                val before = settings.get()
                val chosen = OwnApp.entries.associate { app -> app.key to choiceFrom(form, app, before.apps[app.key] ?: preset(app)) }
                // Each of the household's own is tested first: one that doesn't answer keeps the page here, said why.
                val results = testMine(chosen)
                val failed = OwnApp.entries.filter { results[it]?.ok == false }
                if (failed.isNotEmpty()) {
                    val names = listed(failed.map { it.title })
                    val said = "Can't use your $names yet. Check ${if (failed.size == 1) "its address and API key" else "their addresses and API keys"}, or choose Install it."
                    return@signedInOr html(page(appsTitle(), apps(chosen, results, said), stepIf(Ui.Step.APPS), APPS_SCRIPT), HttpStatusCode.BadRequest)
                }
                // Allowing changes is for the app they allowed: one at another address, or installed by Relayarr, asks again.
                settings.update { s ->
                    s.copy(apps = chosen, allowed = s.allowed.filter { key -> chosen[key]?.let { it.mode == AppChoice.MINE && it.url == s.apps[key]?.url } == true }.toSet())
                }
                val installs = listOf(OwnApp.SABNZBD, OwnApp.PROWLARR).any { chosen[it.key]?.mode == AppChoice.OWN }
                call.respondRedirect(
                    when {
                        !firstRun() -> "/?saved=apps"
                        installs -> "/setup"
                        else -> "/connect"
                    },
                )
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
                    ?: return@signedInOr json(Checked(false, "Enter ${app.title}'s API key for this address. ${Checks.keyWhere(app)}"))
                json(checks.app(app, url, key))
            }
        }
        // Puts in place what an app needs: put back in Relayarr's own, added to the household's (their Add), waiting a
        // while for it to start if it's stopped.
        post("/apps/{app}/repair") {
            signedInOr {
                val app = OwnApp.entries.firstOrNull { it.key == call.parameters["app"] } ?: return@signedInOr call.respondRedirect("/")
                val added = adds(app)
                val done = withTimeoutOrNull(REPAIR_WAIT) { runtime().setup.repair(app.title) }
                call.respondRedirect("/?saved=${if (done != true) "repairing" else if (added) "added" else "repaired"}&app=${app.key}")
            }
        }
        post("/folders/again") {
            signedInOr {
                val named = call.receiveParameters()["of"]
                relayarr.Config.Place.Of.entries.firstOrNull { it.name == named }?.let { makeAgain(it) }
                call.respondRedirect("/")
            }
        }
        post("/apps/retry") {
            signedInOr {
                // Setup again now, as on a start, in the current core's work: a settings change ends it with the rest.
                retry()
                call.respondRedirect("/?saved=retried")
            }
        }
        // "Open Sonarr": a one-time handover to the app's own port, where it opens signed in ([AppProxy]).
        get("/open/{app}") {
            signedInOr {
                val app = OwnApp.entries.firstOrNull { it.key == call.parameters["app"] } ?: return@signedInOr call.respondRedirect("/")
                // Opened as a page: from Relayarr's (or an app's port sending the browser back here, after a restart),
                // never fetched from another port's, which goes to the home page instead.
                val mode = call.request.header("Sec-Fetch-Mode")
                if (mode != null && mode != "navigate") return@signedInOr call.respondRedirect("/")
                val to = proxy.openAddress(call, app, AppProxy.sessionOf(call.request.cookies[COOKIE])!!) ?: return@signedInOr call.respondRedirect("/")
                call.respondRedirect(to)
            }
        }
        get("/app-sign-in/{app}") {
            signedInOr {
                val app = OwnApp.entries.firstOrNull { it.key == call.parameters["app"] } ?: return@signedInOr call.respondRedirect("/")
                html(page("Sign in to ${app.title}", appSignIn(app, refused = call.request.queryParameters["refused"] != null)))
            }
        }
        post("/app-sign-in/{app}") {
            signedInOr {
                val app = OwnApp.entries.firstOrNull { it.key == call.parameters["app"] } ?: return@signedInOr call.respondRedirect("/")
                val form = call.receiveParameters()
                val username = form["username"].orEmpty().trim()
                val password = form["password"].orEmpty()
                val session = AppProxy.sessionOf(call.request.cookies[COOKIE])!!
                when (val signedIn = proxy.signInGiven(app, session, username, password, save = form["save"] != null)) {
                    AppProxy.SignIn.Took -> Unit
                    AppProxy.SignIn.Refused, AppProxy.SignIn.NoCredentials ->
                        return@signedInOr html(page("Sign in to ${app.title}", appSignIn(app, problem = "${app.title} didn't accept that username and password.", username = username)), HttpStatusCode.Unauthorized)
                    is AppProxy.SignIn.Unavailable -> {
                        log.info("{} didn't answer its login through Relayarr: {}", app.title, signedIn.why)
                        return@signedInOr html(page("Sign in to ${app.title}", appSignIn(app, problem = AppProxy.cantOpen(app), username = username)), HttpStatusCode.BadGateway)
                    }
                }
                // Opened on its own port now, signed in.
                call.respondRedirect("/open/${app.key}")
            }
        }
        post("/apps/forget-password") {
            signedInOr {
                val app = OwnApp.entries.firstOrNull { it.key == call.receiveParameters()["app"] } ?: return@signedInOr call.respondRedirect("/")
                proxy.forget(app)
                call.respondRedirect("/?forgot=${app.key}")
            }
        }
        get("/apps/status") { signedInOr { call.respondText(appsStatus().toString(), ContentType.Application.Json) } }

        get("/setup") { signedInOr { html(page("Add your Usenet accounts", setup(), stepIf(Ui.Step.USENET), SETUP_SCRIPT)) } }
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
                // Going on without one of the two is as skipping the page: the next says what that leaves.
                call.respondRedirect(if (!firstRun()) "/?saved=setup" else if (stillNeeded() != null) "/connect?saved=later" else "/connect")
            }
        }
        // "Skip for now" on the first run's Usenet step: nothing typed there is kept.
        post("/setup/later") {
            signedInOr { call.respondRedirect(if (firstRun()) "/connect?saved=later" else "/") }
        }
        post("/setup/test-usenet") {
            signedInOr {
                val form = call.receiveParameters()
                val saved = settings.get().usenet
                val host = form["host"].orEmpty().trim()
                if (host.isEmpty()) return@signedInOr json(Checked(false, "Enter the server's address first."))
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

        // The first run's Couchdog step; afterwards the pairing code is on the home page.
        get("/connect") {
            signedInOr {
                if (!firstRun()) return@signedInOr call.respondRedirect("/#couchdog")
                html(page("Connect Couchdog", connect(), Ui.Step.COUCHDOG, CONNECT_STEP_SCRIPT))
            }
        }
        get("/connect/code") {
            signedInOr {
                val (code, until) = connector.pairings.currentCode()
                val here = isHere(couchdogHereFor())
                call.respondText(
                    buildJsonObject {
                        put("code", code)
                        put("minutes", minutesLeft(until))
                        put("paired", connector.pairings.pairings.isNotEmpty())
                        put("here", here)
                    }.toString(),
                    ContentType.Application.Json,
                )
            }
        }
        post("/couchdog/disconnect") {
            signedInOr {
                connector.pairings.disconnect()
                call.respondRedirect(if (firstRun()) "/connect" else "/?saved=disconnected#couchdog")
            }
        }

        get("/quick") { signedInOr { html(page("Quick settings", quick(), stepIf(Ui.Step.QUICK), QUICK_SCRIPT)) } }
        post("/quick/done") {
            signedInOr {
                settings.update { it.copy(firstRunDone = true) }
                call.respondRedirect("/")
            }
        }

        get("/settings") { signedInOr { call.respondRedirect("/#relayarr") } }
        post("/settings/name") {
            signedInOr {
                val name = call.receiveParameters()["name"].orEmpty().trim()
                if (name.length > Settings.NAME_MAX) {
                    return@signedInOr html(page("Relayarr", home(nameProblem = "Use at most ${Settings.NAME_MAX} characters.", name = name), script = HOME_SCRIPT, wide = true), HttpStatusCode.BadRequest)
                }
                settings.update { it.copy(name = name.ifEmpty { null }) }
                call.respondRedirect("/?saved=name#relayarr")
            }
        }
        post("/settings/app/{app}/{setting}") {
            signedInOr {
                val app = OwnApp.entries.firstOrNull { it.key == call.parameters["app"] } ?: return@signedInOr call.respondRedirect("/")
                val applied = appSettings.apply(app, call.parameters["setting"].orEmpty(), call.receiveParameters())
                // From the page's script: how it went, in a sentence. Without it, the page again, every value read anew.
                if (call.request.header("Accept")?.contains("json") == true) {
                    return@signedInOr call.respondText(
                        buildJsonObject { put("ok", applied.refused == null); put("said", applied.said()) }.toString(),
                        ContentType.Application.Json,
                    )
                }
                val status = if (applied.refused != null) HttpStatusCode.UnprocessableEntity else HttpStatusCode.OK
                if (firstRun()) {
                    html(page("Quick settings", quick(applied), Ui.Step.QUICK, QUICK_SCRIPT), status)
                } else {
                    html(page("Relayarr", home(applied = applied), script = HOME_SCRIPT, wide = true), status)
                }
            }
        }
        post("/settings/allow/{app}") {
            signedInOr {
                val app = OwnApp.entries.firstOrNull { it.key == call.parameters["app"] } ?: return@signedInOr call.respondRedirect("/")
                settings.update { it.copy(allowed = it.allowed + app.key) }
                call.respondRedirect(if (firstRun()) "/quick#${app.key}-settings" else "/#quick")
            }
        }
        post("/settings/releases") {
            signedInOr {
                val on = call.receiveParameters()["releaseCheck"] != null
                settings.update { it.copy(releaseCheck = on) }
                call.respondRedirect("/#relayarr")
            }
        }
        get("/settings/password") { signedInOr { html(page("Change password", passwordPage())) } }
        post("/settings/password") {
            signedInOr {
                val form = call.receiveParameters()
                val account = settings.get().account!!
                val problems = buildMap {
                    if (!account.matches(form["current"].orEmpty())) put("current", "Your current password isn't right.")
                    Passwords.problem(form["password"].orEmpty(), form["confirm"])?.let { put(if (it == Passwords.MISMATCH) "confirm" else "password", it) }
                }
                if (problems.isNotEmpty()) return@signedInOr html(page("Change password", passwordPage(problems)), HttpStatusCode.BadRequest)
                // A new password signs everyone out, then this browser back in.
                settings.update { it.copy(account = Account.of(account.username, form["password"].orEmpty())) }
                startSession()
                call.respondRedirect("/?saved=password#relayarr")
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
    private fun failureNotice(): String = lastFailure()?.let { Ui.notice("error", "Couldn't apply your last change. Relayarr is still using the settings from before.") }.orEmpty() +
        libraryProblems().joinToString("") { Ui.notice("error", it) } +
        // Never by itself: a folder made where a drive was would hide that it's away.
        makeable().joinToString("") { """<form method="post" action="/folders/again" class="notice quiet banner"><span>Did you delete or empty your ${folderName(it)} folder, or put in a new drive? Relayarr makes the folder again, and saves there from then on. If its drive is only disconnected, connect it instead.</span><button name="of" value="${it.name}">Make it again</button></form>""" }

    private fun folderName(of: relayarr.Config.Place.Of) = when (of) {
        relayarr.Config.Place.Of.MOVIES -> "movies"
        relayarr.Config.Place.Of.SHOWS -> "TV"
        relayarr.Config.Place.Of.DOWNLOADS -> "downloads"
    }

    /** Who's asking: the address the connection came from (never a header it could set itself). */
    private fun RoutingContext.client(): String = call.request.local.remoteAddress

    // -- Screens -----------------------------------------------------------------------------------------------------

    /** A signed-in page: Relayarr's name and version beside its own in the header. */
    private fun page(title: String, body: String, step: Ui.Step? = null, script: String = "", wide: Boolean = false) =
        Ui.layout(title, body, signedIn = true, script = script, step = step?.takeIf { it in steps() }, steps = steps(), header = "${settings.get().name ?: runtime().config.name} · ${relayarr.ReleaseCheck.thisVersion}", wide = wide)

    private fun firstRun(): Boolean = settings.get().inFirstRun

    /** The first run's steps there are to walk through: no Usenet where the household's own apps have it. */
    private fun steps(): List<Ui.Step> = settings.get().apps.let { apps ->
        val usenet = apps.isEmpty() || listOf(OwnApp.SABNZBD, OwnApp.PROWLARR).any { apps[it.key]?.mode == AppChoice.OWN }
        Ui.Step.entries.filter { usenet || it != Ui.Step.USENET }
    }

    /** "Sonarr", "Sonarr and Radarr", "Sonarr, Radarr and Prowlarr". */
    private fun listed(names: List<String>) = if (names.size < 2) names.joinToString() else names.dropLast(1).joinToString(", ") + " and " + names.last()

    /** [step], while the first run's steps are still being walked through; after it, the same page is a plain one. */
    private fun stepIf(step: Ui.Step): Ui.Step? = step.takeIf { firstRun() }

    private fun appsTitle() = if (firstRun()) "Choose your apps" else "Your apps"

    /** " autofocus" for the first field with a problem (in the form's order), else the first field. */
    private fun focus(problems: Map<String, String>, field: String): String {
        val first = listOf("username", "current", "password", "confirm").firstOrNull { it in problems }
        return if (field == first || (first == null && field == "username")) " autofocus" else ""
    }

    /** Where Relayarr's log is, on this platform. */
    private fun logHelp(): String = when (platform) {
        Platform.CONTAINER -> """Run <code>docker compose logs relayarr</code> on the computer Relayarr runs on. $IN_THE_LOG"""
        Platform.LINUX_COMMAND -> """On the computer Relayarr runs on, open a terminal and run this. It shows the address to open, with the code in it: <code>${relayarr.update.linuxCommand("link")}</code>"""
        Platform.WINDOWS -> """Open the Start menu and choose Relayarr › Show log. $IN_THE_LOG"""
        Platform.MAC -> """On the Mac Relayarr runs on, open Terminal, paste this and press Return: <code>open ~/Library/Application\ Support/Relayarr/logs/service.log</code>. $IN_THE_LOG"""
    }

    /** The first step: the setup code, which shows only where Relayarr runs, so no one else on the network makes the account first. */
    private fun askCode(problem: String? = null) = """
<section class="card">
<h1>Enter the setup code</h1>
<p class="lead">${if (platform == Platform.WINDOWS) "Setup showed it on its last page." else "The installer showed it in its last lines."} It's also in Relayarr's log.</p>
${problem?.let { Ui.notice("error", it) } ?: ""}
<form method="get" class="stack" novalidate>
${Ui.field("Setup code", "code", attrs = "class=\"mono\" autocomplete=\"off\" autocapitalize=\"characters\" spellcheck=\"false\" required autofocus placeholder=\"ABCD-EFGH-JKLM\"")}
<details class="quiet"><summary>Where's the log?</summary><p>${logHelp()}</p></details>
<div class="actions"><span></span><button class="primary">Continue</button></div>
</form>
</section>"""

    /** The account's form; [problems] by field (username, password, confirm), each said under its field. */
    private fun welcome(username: String = "", problems: Map<String, String> = emptyMap(), code: String) = """
<section class="card">
<h1>Create your sign-in</h1>
<p class="lead">You'll need it to open Relayarr.</p>
<form method="post" class="stack" novalidate>
<input type="hidden" name="code" value="${esc(code)}">
${Ui.field("Username", "username", username, attrs = "autocomplete=\"username\" required${focus(problems, "username")}", error = problems["username"])}
<div class="pair">
${Ui.field("Password", "password", type = "password", attrs = "autocomplete=\"new-password\" required${focus(problems, "password")}", error = problems["password"])}
${Ui.field("Confirm", "confirm", type = "password", attrs = "autocomplete=\"new-password\" required${focus(problems, "confirm")}", error = problems["confirm"])}
</div>
<div class="actions"><span></span><button class="primary">Create sign-in</button></div>
</form>
</section>"""

    private fun signIn(username: String = "", problem: String? = null) = """
<section class="card">
<h1>Sign in</h1>
${problem?.let { Ui.notice("error", it) } ?: ""}
<form method="post" class="stack" novalidate>
${Ui.field("Username", "username", username, attrs = "autocomplete=\"username\" required autofocus")}
${Ui.field("Password", "password", type = "password", attrs = "autocomplete=\"current-password\" required")}
<div class="actions"><details class="quiet"><summary>Forgot password?</summary>${resetHelp()}</details><button class="primary">Sign in</button></div>
</form>
</section>
<script>$COPY_SCRIPT</script>"""

    /** How to reset the password where Relayarr runs: only this platform's way. */
    private fun resetHelp(): String = when (platform) {
        Platform.WINDOWS -> """<p>Open the Start menu and choose Relayarr › Reset password. Then sign in here with the new one.</p>"""
        Platform.MAC -> """<p>A password can only be reset on the Mac Relayarr runs on. Open Terminal there, paste this and press Return, then sign in with the new password:</p>
<div class="copy"><code id="reset">${relayarr.update.macCommand("reset-password")}</code><button type="button" data-copy="reset">Copy</button></div>"""
        Platform.CONTAINER -> """<p>A password can only be reset on the computer Relayarr runs on. Run this there, then sign in with the new password:</p>
<div class="copy"><code id="reset">docker compose exec relayarr relayarr reset-password</code><button type="button" data-copy="reset">Copy</button></div>"""
        Platform.LINUX_COMMAND -> """<p>A password can only be reset on the computer Relayarr runs on. Open a terminal there, paste this and press Enter, then sign in with the new password:</p>
<div class="copy"><code id="reset">${relayarr.update.linuxCommand("reset-password")}</code><button type="button" data-copy="reset">Copy</button></div>"""
    }

    /** Changing Relayarr's password; [problems] by field (current, password, confirm). */
    private fun passwordPage(problems: Map<String, String> = emptyMap()) = """
<section class="card">
<h1>Change password</h1>
<p class="lead">Signed in as <b>${esc(settings.get().account?.username)}</b>. A new password signs out everyone else.</p>
<form method="post" class="stack" novalidate>
${Ui.field("Current password", "current", type = "password", attrs = "autocomplete=\"current-password\" required${if (problems.isEmpty() || "current" in problems) " autofocus" else ""}", error = problems["current"])}
<div class="pair">
${Ui.field("New password", "password", type = "password", attrs = "autocomplete=\"new-password\" required${focus(problems, "password").takeIf { "current" !in problems }.orEmpty()}", error = problems["password"])}
${Ui.field("Confirm", "confirm", type = "password", attrs = "autocomplete=\"new-password\" required", error = problems["confirm"])}
</div>
<div class="actions"><a href="/#relayarr">Cancel</a><button class="primary">Change password</button></div>
</form>
</section>"""

    /**
     * Relayarr asking for one of the household's apps' sign-in, the first time it's opened through Relayarr (or when a
     * saved one was turned down): kept for this session, or saved with the box ticked.
     */
    private fun appSignIn(app: OwnApp, refused: Boolean = false, problem: String? = null, username: String = "") = """
<section class="card">
<h1>Sign in to ${app.title}</h1>
<p class="lead">Enter your ${app.title} username and password.</p>
${if (refused) Ui.notice("error", "${app.title} didn't accept the saved password. Enter the current one.") else ""}
${problem?.let { Ui.notice("error", it) } ?: ""}
<form method="post" class="stack" novalidate>
${Ui.field("Username", "username", username, attrs = "autocomplete=\"off\" required${if (username.isEmpty()) " autofocus" else ""}")}
${Ui.field("Password", "password", type = "password", attrs = "autocomplete=\"off\" required${if (username.isNotEmpty()) " autofocus" else ""}")}
<label class="check"><input type="checkbox" name="save"> Save password</label>
<p class="quiet">If you save it, Relayarr signs you in automatically next time.</p>
<div class="actions"><a href="/">Cancel</a><button class="primary">Sign in and open ${app.title}</button></div>
</form>
</section>"""

    /** Each app's choice: saved, else what the installer found ("I have one", with its address and key), else "Install it". */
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
        return AppChoice(if (mode == AppChoice.MINE) AppChoice.MINE else AppChoice.OWN, url, key, before.profile, before.folder)
    }

    /** Each of the household's own apps among [chosen], tested as Continue does: null for the ones Relayarr installs. */
    private suspend fun testMine(chosen: Map<String, AppChoice>): Map<OwnApp, Checked?> = coroutineScope {
        OwnApp.entries.associateWith { app ->
            val choice = chosen[app.key]
            async {
                when {
                    choice?.mode != AppChoice.MINE -> null
                    choice.url.isNullOrBlank() -> Checked(false, "Enter your ${app.title}'s address.")
                    choice.apiKey.isNullOrBlank() -> Checked(false, "Enter ${app.title}'s API key. ${Checks.keyWhere(app)}")
                    else -> withTimeoutOrNull(CONTINUE_CHECK) { checks.app(app, choice.url, choice.apiKey) } ?: Checked(false, Checks.cantReach(app))
                }
            }
        }.mapValues { it.value.await() }
    }

    /** An address as the page shows it: without its scheme or a trailing slash. */
    private fun shown(url: String?) = url.orEmpty().substringAfter("://").trimEnd('/')

    /**
     * The apps step (and, after the first run, Change): for each app, "I have one" with its address, key and a Test
     * button, or "Install it". [chosen] and [results] when Continue found one that didn't answer, said in [blocked].
     */
    private fun apps(chosen: Map<String, AppChoice>? = null, results: Map<OwnApp, Checked?> = emptyMap(), blocked: String? = null, choose: Boolean = true): String {
        val s = settings.get()
        val first = s.inFirstRun
        // None on this computer: nothing to choose, so it only says what's installed, with a way in for theirs elsewhere.
        if (first && !choose && OwnApp.entries.all { (s.apps[it.key] ?: preset(it)).mode == AppChoice.OWN }) return installsAll()
        val items = OwnApp.entries.joinToString("") { app -> appItem(app, chosen?.get(app.key) ?: s.apps[app.key] ?: preset(app), s.apps[app.key] != null, results[app]) }
        return """
<section class="card">
<h1>${if (first) "Choose your apps" else "Your apps"}</h1>
<p class="lead">Four apps find and download your movies and shows. Relayarr can install them, or use ones you already have.</p>
${if (!first) failureNotice() else ""}
<form method="post" class="stack" novalidate>
<div class="list">$items</div>
${blocked?.let { Ui.notice("error", it) } ?: ""}
<div class="actions">${if (first) "<span></span>" else """<a href="/">Cancel</a>"""}<button class="primary">${if (first) "Continue" else "Save"}</button></div>
</form>
</section>"""
    }

    /** The apps step with none of the apps on this computer. */
    private fun installsAll(): String {
        val items = OwnApp.entries.joinToString("") { app ->
            """<div class="item"><div class="line"><div class="what name">${app.title} <span>· ${ROLE.getValue(app)}</span></div>${sizeOf(app)?.let { """<span class="quiet">$it MB</span>""" } ?: ""}</div><input type="hidden" name="${app.key}.mode" value="${AppChoice.OWN}"></div>"""
        }
        return """
<section class="card">
<h1>Install your apps</h1>
<p class="lead">Four free apps find and download your movies and shows. Relayarr will install them and run them for you.</p>
<form method="post" class="stack" novalidate>
<div class="list">$items</div>
<p class="quiet">Have some of these on another computer? <a href="/apps?choose=1">Use those</a></p>
<div class="actions"><span></span><button class="primary">Install and continue</button></div>
</form>
</section>"""
    }

    /** How much of [app] there is to download here, in MB. */
    private fun sizeOf(app: OwnApp): Long? = Manifest.apps[app.key]?.forPlatform(Manifest.platformOf())?.wholeSize?.let { (it + MB / 2) / MB }

    /** Where [app] usually is, to start from: by its container's name from Relayarr's container, else on this computer. */
    private fun usualAddress(app: OwnApp) = when (platform) {
        Platform.WINDOWS, Platform.MAC -> "http://localhost:${app.port}"
        Platform.CONTAINER, Platform.LINUX_COMMAND -> "http://${app.key}:${app.port}"
    }

    private fun appItem(app: OwnApp, choice: AppChoice, saved: Boolean, result: Checked?): String {
        val mine = choice.mode == AppChoice.MINE
        val build = Manifest.apps[app.key]
        val foundUrl = env["${app.name}_URL"]?.takeIf { it.isNotBlank() }
        val about = when {
            saved && mine -> "Yours · ${shown(choice.url)}"
            saved -> "Installed by Relayarr · ${build?.version.orEmpty()}"
            foundUrl != null -> "Found at ${shown(foundUrl)}${if (env["${app.name}_API_KEY"].isNullOrBlank()) " · API key needed" else ""}"
            else -> "Not found on this computer"
        }
        val keyAttrs = if (!choice.apiKey.isNullOrBlank()) "placeholder=\"Saved · leave blank to keep\" autocomplete=\"off\"" else "placeholder=\"${esc(Checks.keyWhere(app))}\" autocomplete=\"off\""
        val tested = result?.let { """<p class="tested ${if (it.ok) "ok" else "error"}" data-result>${esc(it.said)}</p>""" } ?: """<p class="tested" data-result hidden></p>"""
        return """
<div class="item" data-app="${app.key}" id="${app.key}">
<div class="line"><div class="what"><div class="name">${app.title} <span>· ${ROLE.getValue(app)}</span></div><div class="quiet">${esc(about)}</div></div>
<div class="seg" role="radiogroup" aria-label="${app.title}">
<label><input type="radio" name="${app.key}.mode" value="${AppChoice.MINE}"${if (mine) " checked" else ""}>I have one</label>
<label><input type="radio" name="${app.key}.mode" value="${AppChoice.OWN}"${if (!mine) " checked" else ""}>Install it</label>
</div></div>
<div class="stack" data-when="${AppChoice.MINE}"${if (!mine) " hidden" else ""}>
<div class="pair">
${Ui.field("Address", "${app.key}.url", choice.url ?: usualAddress(app), type = "url", attrs = "inputmode=\"url\"")}
${Ui.field("API key", "${app.key}.apiKey", null, type = "password", attrs = keyAttrs)}
</div>
<div class="line"><button type="button" data-test="app">Test connection</button>$tested</div>
</div>
<p class="quiet" data-when="${AppChoice.OWN}"${if (mine) " hidden" else ""}>Relayarr downloads ${app.title}${sizeOf(app)?.let { " ($it MB)" } ?: ""} and runs it for you.</p>
</div>"""
    }

    /** What's wrong with one app, for the banner at the top of the home page: a sentence, and the one thing to do (HTML). */
    private data class Problem(val said: String, val action: String)

    /** How an app is, as its row on the home page says it. */
    private data class AppState(val kind: String, val word: String, val where: String, val problem: Problem? = null)

    private fun change(app: OwnApp, words: String = "Change") = """<a class="button" href="/apps#${app.key}">${esc(words)}</a>"""

    private fun stateOf(app: OwnApp, choice: AppChoice?, check: Checked?): AppState {
        val build = Manifest.apps[app.key]
        val base = when {
            choice == null -> AppState("quiet", "Not chosen", "", Problem("Can't use ${app.title} yet. Choose your own, or have Relayarr install it.", change(app, "Choose")))
            choice.mode == AppChoice.MINE -> {
                val where = "Yours · ${shown(choice.url)}"
                when {
                    choice.url.isNullOrBlank() -> AppState("error", "No address", "Yours", Problem("Can't use your ${app.title} yet. Enter its address.", change(app, "Add address")))
                    choice.apiKey.isNullOrBlank() -> AppState("error", "API key needed", where, Problem("Can't use your ${app.title} yet. Enter its API key.", change(app, "Add API key")))
                    check == null -> AppState("quiet", "Not checked", where)
                    check.ok -> AppState("ok", "Working", "$where · ${check.said.removePrefix("Connected to ").removeSuffix(".")}")
                    Checks.KEY_REFUSED in check.said -> AppState("error", "Wrong API key", where, Problem(check.said, change(app, "Change API key")))
                    else -> AppState("error", "Can't connect", where, Problem(check.said, change(app, "Check address")))
                }
            }
            else -> {
                val where = "Installed by Relayarr · ${build?.version.orEmpty()}"
                when (val st = own.status(app)) {
                    OwnApps.Status.Running -> AppState("ok", "Working", where)
                    OwnApps.Status.Starting -> AppState("busy", "Starting", where)
                    // What that means, and what to do, is said at the top of the page.
                    OwnApps.Status.Waiting -> AppState("warn", "Waiting for its folder", where)
                    is OwnApps.Status.Downloading -> AppState("busy", "Downloading", "Downloading ${st.what}${st.percent?.let { " · $it%" } ?: ""}")
                    is OwnApps.Status.Unpacking -> AppState("busy", "Installing", "Installing ${st.what}")
                    is OwnApps.Status.Restarting -> AppState("warn", "Restarting", OwnApps.stopped(app))
                    is OwnApps.Status.Failed -> AppState("error", if (st.forGood) "Can't be installed" else "Download failed", where, Problem(st.said, change(app, "Use my own")))
                    is OwnApps.Status.Refused -> AppState("error", "Not started", where, Problem(st.said, change(app, "Use my own")))
                }
            }
        }
        // An app that works but refused what Relayarr set it up with, or lost something it needs: that's its state, with the fix.
        if (base.kind != "ok") return base
        // What an Add or Repair was told, first: why it didn't work, and what to do.
        if (runtime().setup.let { it.refusalsOf(app.title).isNotEmpty() || (!it.installed(app.title) && it.detailsOf(app.title) != null) }) setupTrouble(app)?.let { (word, problem) -> return base.copy(kind = "warn", word = word, problem = problem) }
        if (runtime().setup.repairsOf(app.title).isNotEmpty()) {
            // The one button that puts in place just what it lacks, which its row names ([appDetails]).
            val ours = !adds(app)
            return base.copy(kind = "warn", word = if (ours) "Needs repair" else "Needs setup",
                problem = Problem(if (ours) "Some of ${app.title}'s settings are missing." else "Your ${app.title} isn't set up for Relayarr yet.", repairButton(app)))
        }
        // Not answering yet, and tried again (just started, say): being set up, not trouble.
        if (runtime().setup.let { it.waitingFor(app.title) && it.refusalsOf(app.title).isEmpty() }) return base.copy(kind = "busy", word = "Setting up")
        return setupTrouble(app)?.let { (word, problem) -> base.copy(kind = "warn", word = word, problem = problem) } ?: base
    }

    /** Where "Open" goes for [app]: its own page through Relayarr, or null where it can't be opened from here now. */
    private fun openHref(app: OwnApp, https: Boolean): String? {
        val target = proxy.target(app) ?: return null
        if (target.own && own.status(app) != OwnApps.Status.Running) return null
        if (proxy.noOpenOverHttps(app, https) != null || !proxy.opens(app, https)) return null
        return "/open/${app.key}"
    }

    private fun appRow(app: OwnApp, choice: AppChoice?, check: Checked?, https: Boolean): String {
        val state = stateOf(app, choice, check)
        val downloading = choice?.mode == AppChoice.OWN && own.status(app).let { it is OwnApps.Status.Downloading || it is OwnApps.Status.Unpacking }
        val progress = if (downloading) """<progress max="100" data-progress${(own.status(app) as? OwnApps.Status.Downloading)?.percent?.let { " value=\"$it\"" } ?: ""}></progress>""" else ""
        val open = openHref(app, https)?.let { """<a class="button" href="$it" target="_blank" rel="noopener">Open</a>""" }
            ?: proxy.target(app)?.let { proxy.noOpenOverHttps(app, https) }?.let { """<span class="quiet full">${esc(it)}</span>""" } ?: ""
        return """
<div class="approw" data-app="${app.key}">
${Ui.dot(state.kind)}
<div class="what"><div class="name">${app.title} <span>· ${ROLE.getValue(app)}</span></div><div class="quiet" data-status>${esc(state.where)}</div>$progress</div>
<span class="pill ${state.kind}" data-state>${esc(state.word)}</span>
${if (state.problem?.action == repairButton(app)) repairButton(app) else ""}$open<a href="/apps#${app.key}">Change</a>
${appDetails(app)}
</div>"""
    }

    /** A folder chosen for new titles that they don't go to yet, or where Couchdog won't show them: why, and what to do. */
    private suspend fun foldersWaiting(): String = runtime().sources.filterIsInstance<relayarr.arr.Arr>().mapNotNull { arr ->
        val waiting = withTimeoutOrNull(CARD_CHECK) { runCatching { arr.newTitles.waiting() }.getOrNull() } ?: return@mapNotNull null
        Ui.notice("warn", waiting.said(if (arr.appName == OwnApp.RADARR.title) "movies" else "shows"))
    }.joinToString("")

    /** What the app says itself, and what went wrong setting it up, in full: kept here and in the log, never sent to Couchdog. */
    private fun appDetails(app: OwnApp): String {
        val core = runtime()
        val own = core.sources.filterIsInstance<relayarr.arr.Arr>().firstOrNull { it.appName == app.title }?.ownLines.orEmpty()
        val lines = own + listOfNotNull(core.setup.detailsOf(app.title))
        val missing = core.setup.repairsOf(app.title).takeIf { it.isNotEmpty() }?.let {
            """<details class="full"><summary>${if (adds(app)) "What Relayarr sets up" else "What's missing"}</summary><ul>${it.joinToString("") { what -> "<li>${esc(what.replaceFirstChar(Char::uppercase))}</li>" }}</ul></details>"""
        }.orEmpty()
        if (lines.isEmpty()) return missing
        return missing + """<details class="full"><summary>What ${app.title} says</summary><ul>${lines.joinToString("") { "<li>${esc(it)}</li>" }}</ul></details>"""
    }

    private fun repairButton(app: OwnApp) =
        """<form method="post" action="/apps/${app.key}/repair"><button class="primary">${if (adds(app)) "Set up" else "Repair"}</button></form>"""

    /**
     * Whether what [app] needs is added to the household's own (theirs, or Prowlarr's connection to theirs): Add, and
     * "needs"; else it's put back in one Relayarr installed: Repair, and "lost".
     */
    private fun adds(app: OwnApp): Boolean = runtime().setup.let { !it.installed(app.title) || it.asksOf(app.title).isNotEmpty() }

    /** Tries again what didn't work: the Add or Repair, where something's needed; else setup, in an app Relayarr installed. */
    private fun tryAgain(app: OwnApp) = if (runtime().setup.let { it.installed(app.title) && it.repairsOf(app.title).isEmpty() }) """<form method="post" action="/apps/retry"><button>Try again</button></form>"""
        else """<form method="post" action="/apps/${app.key}/repair"><button>Try again</button></form>"""

    private fun link(words: String, href: String) = """<a class="button" href="${esc(href)}">${esc(words)}</a>"""

    /**
     * What [app] refused of its setup: the word on its row, and the sentence and fix for the banner (an indexer's key
     * turned down: fix it on the downloads page). The app's own words stay under "What … says".
     */
    private fun setupTrouble(app: OwnApp): Pair<String, Problem>? {
        val setup = runtime().setup
        val refusals = setup.refusalsOf(app.title)
        for ((what, said) in refusals) {
            val indexer = Regex("the indexer (.+)$").find(what)?.groupValues?.get(1)
            if (indexer != null) {
                val fix = "/setup?fix=indexer:${java.net.URLEncoder.encode(indexer, Charsets.UTF_8)}#indexers"
                return if (KEY_REFUSED.containsMatchIn(said)) {
                    "Wrong indexer API key" to Problem("Can't search $indexer. It didn't accept the API key.", link("Change API key", fix))
                } else {
                    "Indexer not working" to Problem("Can't use $indexer. Check its name and address.", link("Check indexer", fix))
                }
            }
            // The household's own SABnzbd without the category Relayarr's Sonarr or Radarr downloads into: Relayarr
            // doesn't change it, so the household adds the category there.
            if ("download client" in what && CATEGORY_MISSING.containsMatchIn(said)) {
                val category = if (app == OwnApp.RADARR) "movies" else "tv"
                return "Setup incomplete" to Problem(
                    "${app.title} can't download yet. In your SABnzbd, open Config › Categories and add one named $category. Then try again.",
                    tryAgain(app),
                )
            }
            if ("Usenet provider" in what) {
                return "Provider not working" to Problem("Can't use your Usenet provider. Check its details.", link("Check provider", "/setup?fix=usenet#usenet"))
            }
        }
        if (refusals.isNotEmpty() || setup.detailsOf(app.title) != null) {
            return "Setup incomplete" to Problem(
                "Couldn't finish setting up ${app.title}.",
                tryAgain(app),
            )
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
                    OwnApps.Status.Running -> { put("state", "running"); put("said", "Installed by Relayarr · ${Manifest.apps[app.key]?.version.orEmpty()}") }
                    OwnApps.Status.Starting -> { put("state", "starting"); put("said", "Starting ${app.title}") }
                    OwnApps.Status.Waiting -> { put("state", "waiting"); put("said", "Waiting for its folder") }
                    is OwnApps.Status.Restarting -> { put("state", "restarting"); put("said", OwnApps.stopped(app)) }
                    is OwnApps.Status.Failed -> { put("state", "failed"); put("said", st.said) }
                    is OwnApps.Status.Refused -> { put("state", "refused"); put("said", st.said) }
                }
            })
        }
    }

    /** The downloads step (and its page afterwards): the Usenet provider and indexers, for the SABnzbd and Prowlarr Relayarr runs. */
    private suspend fun setup(): String {
        val s = settings.get()
        val first = s.inFirstRun
        val runsSab = own.runs(OwnApp.SABNZBD) || s.apps[OwnApp.SABNZBD.key]?.mode == AppChoice.OWN
        val runsProwlarr = own.runs(OwnApp.PROWLARR) || s.apps[OwnApp.PROWLARR.key]?.mode == AppChoice.OWN
        val usenet = s.usenet ?: runtime().config.usenet?.let { UsenetSettings(it.host, it.port, it.ssl, it.username, it.password, it.connections) }
        val indexers = s.indexers ?: runtime().config.indexers.map { IndexerSettings(it.name, it.apiKey, it.url) }
        // When the household's own SABnzbd or Prowlarr was used before Relayarr's: its setup to copy.
        val copySab = s.apps[OwnApp.SABNZBD.key]?.takeIf { runsSab && !it.url.isNullOrBlank() && !it.apiKey.isNullOrBlank() }
        val copyProwlarr = s.apps[OwnApp.PROWLARR.key]?.takeIf { runsProwlarr && !it.url.isNullOrBlank() && !it.apiKey.isNullOrBlank() }
        val names = indexerNames()
        val usenetPart = if (!runsSab) """
<h2>Usenet provider</h2><p class="quiet">Your own SABnzbd downloads for Relayarr. Add your provider there.</p>""" else """
<div class="stack" id="usenet">
<h2>Usenet provider</h2>
${copySab?.let { """<p class="line"><button type="button" data-copy-from="sabnzbd">Copy from your SABnzbd</button> <span class="quiet">at ${esc(shown(it.url))}</span></p>""" } ?: ""}
<div class="pair">${Ui.field("Server", "usenet.host", usenet?.host, attrs = "placeholder=\"news.example.com\" autocomplete=\"off\"")}
${Ui.field("Port", "usenet.port", (usenet?.port ?: relayarr.setup.Usenet.DEFAULT_PORT).toString(), type = "number", attrs = "min=\"1\" max=\"65535\"")}</div>
<div class="pair">${Ui.field("Username", "usenet.username", usenet?.username, attrs = "autocomplete=\"off\"")}
${Ui.field("Password", "usenet.password", null, type = "password", attrs = if (usenet?.password != null) "placeholder=\"Saved · leave blank to keep\" autocomplete=\"off\"" else "autocomplete=\"off\"")}</div>
<div class="pair">${Ui.field("Connections", "usenet.connections", (usenet?.connections ?: relayarr.setup.Usenet.DEFAULT_CONNECTIONS).toString(), type = "number", hint = "Your plan's limit, or fewer.", attrs = "min=\"1\" max=\"$MAX_CONNECTIONS\"")}
<label class="check"><input type="checkbox" name="usenet.ssl"${if (usenet?.ssl != false) " checked" else ""}> Secure connection (SSL)</label></div>
<div class="line"><button type="button" data-test="usenet">Test connection</button><p class="tested" data-result hidden></p></div>
</div>"""
        // An indexer Prowlarr turned down shows it in its own row, where it's fixed.
        val refused = runtime().setup.refusalsOf("Prowlarr").mapNotNull { (what, said) ->
            Regex("the indexer (.+)$").find(what)?.groupValues?.get(1)?.let { name ->
                name.lowercase() to if (KEY_REFUSED.containsMatchIn(said)) "$name didn't accept the API key. Check it on your $name account page." else "Can't use $name. Check its name and address."
            }
        }.toMap()
        val indexerRows = (indexers.ifEmpty { listOf(IndexerSettings("", "")) }).joinToString("") { indexerRow(it, refused[it.name.lowercase()]) }
        val indexersPart = if (!runsProwlarr) """
<h2>Indexers</h2><p class="quiet">Your own Prowlarr finds downloads for Relayarr. Add your indexers there.</p>""" else """
<div class="stack" id="indexers">
<h2>Indexers</h2>
${copyProwlarr?.let { """<p class="line"><button type="button" data-copy-from="prowlarr">Copy from your Prowlarr</button> <span class="quiet">at ${esc(shown(it.url))}</span></p>""" } ?: ""}
<input type="hidden" name="indexers" value="1">
<datalist id="indexer-names">${names.joinToString("") { """<option value="${esc(it)}">""" }}</datalist>
<div class="list" data-indexers>$indexerRows</div>
<p><button type="button" class="link" data-add-indexer>+ Add another indexer</button></p>
</div>"""
        val back = if (first) """<a class="button" href="/apps">Back</a>""" else """<a href="/">Cancel</a>"""
        return """
<section class="card">
<h1>Add your Usenet accounts</h1>
${usenetLead(runsSab, runsProwlarr)}
${if (!first) failureNotice() else ""}
<form method="post" class="stack" novalidate>
$usenetPart
$indexersPart
${if (first) needed(runsSab, runsProwlarr)?.let { """<p class="quiet">${withoutSaid(it)}</p>""" }.orEmpty() else ""}
<div class="actions">$back<span class="line">${if (first && (runsSab || runsProwlarr)) """<button type="submit" form="later" class="link">$SKIP</button>""" else ""}<button class="primary">${if (first) "Save and continue" else "Save"}</button></span></div>
</form>
</section>
${if (first && (runsSab || runsProwlarr)) """<form id="later" method="post" action="/setup/later"></form>""" else ""}
<template id="indexer-row">${indexerRow(IndexerSettings("", ""))}</template>"""
    }

    /** What the page is for, for someone who has never heard of either: the accounts [provider] and [indexer] ask for, and where to compare them. */
    private fun usenetLead(provider: Boolean, indexer: Boolean): String {
        if (!provider && !indexer) return ""
        val both = provider && indexer
        val accounts = if (both) "You need two accounts on other websites. They usually cost money." else "You need an account on another website. It usually costs money."
        val compare = listOfNotNull(
            """<a href="$PROVIDERS" target="_blank" rel="noopener">Compare providers</a>""".takeIf { provider },
            """<a href="$INDEXERS" target="_blank" rel="noopener">Compare indexers</a>""".takeIf { indexer },
        )
        return """<p class="lead">$accounts</p>
<ul class="plain">${if (provider) "<li>A <b>Usenet provider</b> is where movies and shows download from.</li>" else ""}${if (indexer) "<li>An <b>indexer</b> is how Relayarr finds them.</li>" else ""}</ul>
<p>Don't have ${if (both) "these" else "one"} yet? ${compare.joinToString(" · ")}</p>"""
    }

    /** Of the accounts Relayarr's own SABnzbd ([provider]) and Prowlarr ([indexer]) need, those asked for; null for none. */
    private fun needed(provider: Boolean, indexer: Boolean): String? =
        listOfNotNull("a Usenet provider".takeIf { provider }, "an indexer".takeIf { indexer }).joinToString(" and ").ifEmpty { null }

    /** The accounts still missing, in words, or null when Relayarr has what it needs to download. */
    private fun stillNeeded(): String? {
        val apps = settings.get().apps
        fun ours(app: OwnApp) = apps[app.key]?.let { it.mode == AppChoice.OWN } ?: own.runs(app)
        return needed(
            provider = ours(OwnApp.SABNZBD) && usenetNow() == null,
            indexer = ours(OwnApp.PROWLARR) && indexersNow().none { it.apiKey.isNotBlank() },
        )
    }

    private fun withoutSaid(needed: String) = "Relayarr can't download anything until you add $needed."

    private fun indexerRow(indexer: IndexerSettings, refused: String? = null) = """
<fieldset class="item" data-indexer data-name="${esc(indexer.name.lowercase())}">
<div class="pair">${Ui.field("Indexer", "indexer.name", indexer.name, attrs = "list=\"indexer-names\" placeholder=\"NZBgeek\" autocomplete=\"off\"")}
${Ui.field("API key", "indexer.apiKey", null, type = "password", attrs = if (indexer.apiKey.isNotBlank()) "placeholder=\"Saved · leave blank to keep\" autocomplete=\"off\"" else "autocomplete=\"off\"",
    error = if (indexer.apiKey.isBlank() && indexer.name.isNotBlank()) "Enter this indexer's API key." else null)}</div>
${Ui.field("Address", "indexer.url", indexer.url, type = "url", hint = "Indexer not in the list? Enter Generic Newznab as its name, and its address here.", attrs = "placeholder=\"https://indexer.example/\"")}
<div class="line"><button type="button" data-test="indexer">Test indexer</button><button type="button" class="link" data-remove>Remove</button>
${if (refused != null) """<p class="tested error" data-result>${esc(refused)}</p>""" else """<p class="tested" data-result hidden></p>"""}</div>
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
        val from = settings.get().apps[OwnApp.SABNZBD.key] ?: return buildJsonObject { put("said", "Couldn't copy from your SABnzbd. Enter its address under Apps.") }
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
                put("said", "Copied from your SABnzbd. Enter the password.")
            }
        } catch (e: Exception) {
            buildJsonObject { put("said", "Couldn't copy from your SABnzbd. Check that it's running.") }
        }
    }

    /** The household's Prowlarr's Usenet indexers, by name and address: their keys it doesn't hand out. */
    private suspend fun copyProwlarr(): JsonObject {
        val from = settings.get().apps[OwnApp.PROWLARR.key] ?: return buildJsonObject { put("said", "Couldn't copy from your Prowlarr. Enter its address under Apps.") }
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
                put("said", if (list.isEmpty()) "Your Prowlarr has no Usenet indexer to copy." else if (list.size == 1) "Copied 1 indexer from your Prowlarr. Enter its API key." else "Copied ${list.size} indexers from your Prowlarr. Enter each one's API key.")
            }
        } catch (e: Exception) {
            buildJsonObject { put("said", "Couldn't copy from your Prowlarr. Check that it's running.") }
        }
    }

    /** Where a Couchdog that doesn't list Relayarr adds it: the one right address for where this page is open; [hereOnly] where it works only for a Couchdog on this computer. */
    private class Address(val url: String, val secure: Boolean, val hereOnly: Boolean)

    private fun RoutingContext.address(): Address {
        val host = call.request.host()
        val here = host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]"
        val plain = "${call.request.local.scheme}://$host:${call.request.port()}"
        // The HTTPS port as published (RELAYARR_PUBLISH_HTTPS), else its own; only while HTTPS is on.
        val https = runtime().config.httpsPublishedPort ?: return Address(plain, call.request.local.scheme == "https", hereOnly = here)
        // `localhost` names this computer only from itself: its address at home is right for a Couchdog anywhere there.
        val reached = if (here) homeAddress() ?: return Address(plain, call.request.local.scheme == "https", hereOnly = true) else host
        return Address("https://$reached:$https", secure = true, hereOnly = false)
    }

    /** Couchdog's part: connected, with Disconnect; or the pairing code and where to enter it. [big] for the first run's step. */
    private suspend fun RoutingContext.couchdog(big: Boolean = false): String {
        if (connector.pairings.pairings.isNotEmpty()) {
            return """
<p class="line" data-paired>${Ui.dot("ok")}<span>Connected to Couchdog</span></p>
<p class="quiet">Couchdog gets shows and movies from here.</p>
<form method="post" action="/couchdog/disconnect"><button>Disconnect</button></form>"""
        }
        val (code, until) = connector.pairings.currentCode()
        val minutes = minutesLeft(until)
        val name = esc(settings.get().name ?: runtime().config.name)
        val here = couchdogHereFor()
        // By Couchdog's own names for its pages. While it's being set up it has no Sources yet, but a page that asks for the code.
        val sources = "In Couchdog, go to <b>You › This Couchdog › Sources</b>. Choose <b>Add a source</b>, then <b>$name</b>, and enter this code."
        val way = when {
            here == null -> "$sources Still setting Couchdog up? Enter it on the <b>Add content sources</b> page, under $name."
            here.settingUp -> "Couchdog isn't set up yet. As you set it up, enter this code on the <b>Add content sources</b> page, under <b>$name</b>."
            else -> sources
        }
        return """
${if (big) "" else """<p class="line">${Ui.dot("idle")}<span>Not connected</span></p>"""}
<p class="${if (big) "lead" else "quiet"}">$way</p>
<div class="pairing" data-here="${isHere(here)}"><span class="code" id="code" data-code>${PairingCode.markup(code)}</span>
<div class="line"><button type="button" data-copy="code">Copy</button>${here?.let { """<a class="button${if (big) "" else " primary"}" href="${esc(it.address(call.request.host()))}" target="_blank" rel="noopener">Open Couchdog</a>""" } ?: ""}</div>
<p class="quiet" data-minutes${if (minutes > SOON) " hidden" else ""}>${codeLasts(minutes)}</p></div>
${notListed(name)}"""
    }

    /** The Couchdog on this computer, for whoever asks: none through a proxy, whose host is its own, or whatever it says it is. */
    private suspend fun RoutingContext.couchdogHereFor(): relayarr.pairing.CouchdogHere.Found? =
        if (relayarr.pairing.CouchdogHere.FORWARDED.any { call.request.headers[it] != null }) null else couchdogHere(call.request.host())

    /** How that Couchdog is, for an open page to see that it's changed (CONNECT_SCRIPT). */
    private fun isHere(here: relayarr.pairing.CouchdogHere.Found?) = if (here == null) "" else if (here.settingUp) "setting-up" else "set-up"

    /** For a Couchdog that doesn't list Relayarr ([name]): its address, and the check Couchdog shows over HTTPS. */
    private fun RoutingContext.notListed(name: String): String {
        val address = address()
        val elsewhere = if (address.hereOnly) "<p class=\"quiet\">This address is for a Couchdog on this computer. If yours is on another one, open this page there to see the address to use.</p>" else ""
        val check = connector.certificateCheck?.takeIf { address.secure }?.let {
            """<p class="quiet">Couchdog will show a check. Make sure it's <b class="mono">${esc(it)}</b>. If it's different, don't connect.</p>"""
        } ?: ""
        return """<details class="quiet"><summary>$name isn't listed?</summary>
<p>In Couchdog, add it by this address:</p>
<p class="copy"><code id="address">${esc(address.url)}</code><button type="button" data-copy="address">Copy</button></p>
$elsewhere$check</details>"""
    }

    /** The apps Relayarr is still downloading or installing, each with its progress, for the steps after Apps. */
    private fun installing(): String {
        val busy = OwnApp.entries.filter { app ->
            settings.get().apps[app.key]?.mode == AppChoice.OWN && own.status(app).let { it is OwnApps.Status.Downloading || it is OwnApps.Status.Unpacking || it == OwnApps.Status.Starting }
        }
        if (busy.isEmpty()) return ""
        val rows = busy.joinToString("") { app ->
            val st = own.status(app)
            val percent = (st as? OwnApps.Status.Downloading)?.percent
            """<div class="line" data-app="${app.key}"><span class="what">${app.title}</span><progress max="100" data-progress${percent?.let { " value=\"$it\"" } ?: ""}></progress><span class="quiet" data-status>${percent?.let { "$it%" } ?: "Installing"}</span></div>"""
        }
        return """<div class="stack installing" data-follow><h2>Still installing</h2>$rows</div>"""
    }

    /** The first run's Couchdog step. */
    private suspend fun RoutingContext.connect(): String {
        val back = if (listOf(OwnApp.SABNZBD, OwnApp.PROWLARR).any { settings.get().apps[it.key]?.mode == AppChoice.OWN }) "/setup" else "/apps"
        return """
<section class="card">
<h1>Connect Couchdog</h1>
${savedNotice()}
${couchdog(big = true)}
${installing()}
<div class="actions"><a class="button" href="$back">Back</a><a class="button primary" href="/quick">Continue</a></div>
</section>"""
    }

    /** The first run's last step: Quick settings, once Relayarr has installed what it installs. */
    private suspend fun RoutingContext.quick(applied: relayarr.popular.Applied? = null): String {
        val https = call.request.local.scheme == "https"
        val waiting = installing()
        return """
<section class="card">
<h1>Quick settings</h1>
<p class="lead">You can change these later on Relayarr's home page.</p>
${if (waiting.isNotEmpty()) """$waiting<p class="quiet">More settings appear here once your apps are installed.</p>""" else ""}
${appSettings.section(applied) { openHref(it, https) }}
<form method="post" action="/quick/done" class="actions"><a class="button" href="/connect">Back</a><button class="primary">Done</button></form>
</section>"""
    }

    /** What a redirect back to the home page says happened (`?saved=…`, `?forgot=…`). */
    private fun RoutingContext.savedNotice(): String {
        val q = call.request.queryParameters
        OwnApp.entries.firstOrNull { it.key == q["forgot"] }?.let { return Ui.notice("ok", "${it.title}'s saved password is removed.") }
        return when (q["saved"]) {
            "apps" -> Ui.notice("ok", "Saved. Setting up your apps.")
            "setup" -> Ui.notice("ok", "Saved. Setting up your apps.")
            "retried" -> Ui.notice("ok", "Setting up your apps again. Reload this page to see how it went.")
            "repaired" -> Ui.notice("ok", "Repaired ${OwnApp.entries.firstOrNull { it.key == q["app"] }?.title ?: "the app"}.")
            "added" -> Ui.notice("ok", "${OwnApp.entries.firstOrNull { it.key == q["app"] }?.title ?: "The app"} is set up.")
            "repairing" -> Ui.notice("warn", "Couldn't finish setting up ${OwnApp.entries.firstOrNull { it.key == q["app"] }?.title ?: "the app"}. Try again.")
            "later" -> stillNeeded()?.let { Ui.notice("warn", withoutSaid(it)) }.orEmpty()
            "disconnected" -> Ui.notice("ok", "Disconnected. Couchdog no longer gets shows and movies from here. To connect it again, enter the code below in Couchdog.")
            "name" -> Ui.notice("ok", "Saved.")
            "password" -> Ui.notice("ok", "Password changed. Everyone else was signed out.")
            else -> ""
        }
    }

    /** The Usenet provider Relayarr's SABnzbd uses, as saved here or given at install; null for none. */
    private fun usenetNow(): UsenetSettings? =
        settings.get().usenet ?: runtime().config.usenet?.let { UsenetSettings(it.host, it.port, it.ssl, it.username, it.password, it.connections) }

    /** The indexers Relayarr's Prowlarr searches, as saved here or given at install. */
    private fun indexersNow(): List<IndexerSettings> =
        settings.get().indexers ?: runtime().config.indexers.map { IndexerSettings(it.name, it.apiKey, it.url) }

    /** What Relayarr's own SABnzbd or Prowlarr still needs from the household before anything downloads: a banner each. */
    private fun downloadsMissing(): List<Problem> = buildList {
        if (own.runs(OwnApp.SABNZBD) && usenetNow() == null) add(Problem("Can't download anything yet. Add a Usenet provider.", link("Add provider", "/setup")))
        // One saved without its API key isn't given to Prowlarr, so it finds nothing ([stillNeeded] has the same rule).
        val indexers = indexersNow()
        if (own.runs(OwnApp.PROWLARR) && indexers.none { it.apiKey.isNotBlank() }) {
            add(
                if (indexers.isEmpty()) Problem("Can't find anything to download yet. Add an indexer.", link("Add indexer", "/setup"))
                else Problem("Can't find anything to download yet. Enter the API key for ${listed(indexers.map { it.name })}.", link("Enter API key", "/setup")),
            )
        }
    }

    /** The Usenet accounts, under the apps: the provider and indexers of the SABnzbd and Prowlarr Relayarr runs. */
    private fun downloadsFrom(): String {
        val lines = buildList {
            if (own.runs(OwnApp.SABNZBD)) {
                add(usenetNow()?.let { "Provider: ${esc(it.host)} · ${it.connections} connections" } ?: "No provider yet")
            }
            if (own.runs(OwnApp.PROWLARR)) {
                val refused = runtime().setup.refusalsOf("Prowlarr").mapNotNull { (what, _) -> Regex("the indexer (.+)$").find(what)?.groupValues?.get(1)?.lowercase() }.toSet()
                val names = indexersNow().map { i -> esc(i.name) + if (i.apiKey.isBlank()) " (needs its API key)" else if (i.name.lowercase() in refused) " (not working)" else "" }
                add(if (names.isEmpty()) "No indexers yet" else "Indexers: ${names.joinToString(", ")}")
            }
        }
        if (lines.isEmpty()) return ""
        return """<div class="from"><span class="name">Usenet</span>${lines.joinToString("") { """<span class="quiet">$it · <a href="/setup">Edit</a></span>""" }}</div>"""
    }

    /** The apps Relayarr signs in to with a saved password, each with a way to forget it. */
    private fun savedPasswords(): String = OwnApp.entries.filter { proxy.target(it)?.own == false && proxy.saved(it) }.joinToString("") { app ->
        """<form method="post" action="/apps/forget-password" class="quiet line"><input type="hidden" name="app" value="${app.key}">Relayarr signs you in to ${app.title} automatically.<button class="link">Remove saved password</button></form>"""
    }

    /**
     * The home page, after the first run: what needs a look, the apps, Couchdog, Quick settings, and Relayarr's own
     * settings. [nameProblem] with the [name] given, or [applied] for a Quick setting sent without the page's script.
     */
    private suspend fun RoutingContext.home(nameProblem: String? = null, name: String? = null, applied: relayarr.popular.Applied? = null): String = coroutineScope {
        val s = settings.get()
        val https = call.request.local.scheme == "https"
        val checked = OwnApp.entries.associateWith { app ->
            val c = s.apps[app.key]
            async { if (c?.mode == AppChoice.MINE && !c.url.isNullOrBlank() && !c.apiKey.isNullOrBlank()) withTimeoutOrNull(CARD_CHECK) { checks.app(app, c.url, c.apiKey) } else null }
        }.mapValues { it.value.await() }
        val problems = (OwnApp.entries.mapNotNull { stateOf(it, s.apps[it.key], checked[it]).problem } + downloadsMissing() + listOfNotNull(runtime().config.pathsIgnored?.let { Problem(it, "") })).distinctBy { it.said }
        val banners = problems.joinToString("") { """<div class="notice warn banner"><span>${esc(it.said)}</span>${it.action}</div>""" }
        val rows = OwnApp.entries.joinToString("") { appRow(it, s.apps[it.key], checked[it], https) }
        val release = release()
        val version = relayarr.ReleaseCheck.thisVersion
        val updatesHint = buildString {
            append(release?.let { """Version ${esc(version)}. ${esc(it.version)} is available. <a href="${esc(it.url)}">What's new</a>.""" } ?: "Version ${esc(version)}.")
            append(if (updatesItself) " Updates install automatically." else " Checks once a day.")
        }
        """
${savedNotice()}
${failureNotice()}
$banners
${foldersWaiting()}
<div class="cols">
<section class="card main" id="apps"><h2>Apps</h2><div>$rows</div>${savedPasswords()}${downloadsFrom()}</section>
<section class="card side" id="couchdog"><h2>Couchdog</h2>${couchdog()}</section>
</div>
<section class="card" id="quick"><h2>Quick settings</h2>
${appSettings.section(applied) { openHref(it, https) }}</section>
<section class="card" id="relayarr"><h2>Relayarr</h2>${aboutInstall()?.let { """<p class="lead">$it</p>""" }.orEmpty()}
<div class="grid3">
<form method="post" action="/settings/name" novalidate>${Ui.row("Name", "What Couchdog calls it.", """<input type="text" name="name" value="${esc(name ?: s.name ?: runtime().config.name)}" maxlength="${Settings.NAME_MAX}" aria-label="Name"${if (nameProblem != null) " aria-invalid=\"true\"" else ""}><button>Save</button>""")}${nameProblem?.let { """<p class="tested error">${esc(it)}</p>""" } ?: ""}</form>
<form method="post" action="/settings/releases" novalidate>${Ui.row("Look for updates", updatesHint, Ui.switch("releaseCheck", releaseCheckOn(), "Look for updates", attrs = "data-autosubmit") + """<noscript><button>Save</button></noscript>""")}</form>
${Ui.row("Password", "Signed in as ${esc(s.account?.username)}.", """<a class="button" href="/settings/password">Change</a>""")}
</div>
</section>"""
    }

    /** How long the code lasts, in the page's words; the page's script says the same as it updates ([CONNECT_SCRIPT]). */
    private fun codeLasts(minutes: Long) = "New code in $minutes min"

    private fun minutesLeft(until: java.time.Instant) = Duration.between(connector.clock.instant(), until).toMinutes().coerceAtLeast(0) + 1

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
        private val log = org.slf4j.LoggerFactory.getLogger(Admin::class.java)
        const val COOKIE = "relayarr_session"

        /**
         * Where the pairing code is (spec §5), as the handshake says: the Couchdog step, or the home page after it, behind the sign-in (signed out, a
         * browser is sent to it, a script gets a 401), on the same port and scheme as the protocol.
         */
        val PAIRING_PAGE = relayarr.protocol.PairingPage("/connect", "Sign in to Relayarr's page. The pairing code is under Couchdog.")
        private const val TRIES = 5
        /** From how many minutes left the page says a new code is coming: before that, nobody needs it. */
        private const val SOON = 2
        /** What Sonarr and Radarr say adding a SABnzbd that has no such category. */
        private val CATEGORY_MISSING = Regex("category does not exist", RegexOption.IGNORE_CASE)
        private val RECHECK_GAP = java.time.Duration.ofSeconds(30)
        private val RECHECK_WAIT = 2.seconds
        private const val CODE_TRIES = 10
        private const val MB = 1024L * 1024
        private const val MAX_CONNECTIONS = 100

        private val CARD_CHECK = 3.seconds
        private val CONTINUE_CHECK = 10.seconds
        private val REPAIR_WAIT = 60.seconds
        private const val TOO_MANY_CODES = "Too many wrong codes. Try again in an hour."
        private const val WRONG_CODE = "That isn't the setup code. Check it and try again."

        /** What each app does for Relayarr, beside its name. */
        private val ROLE = mapOf(OwnApp.SONARR to "finds shows", OwnApp.RADARR to "finds movies", OwnApp.PROWLARR to "searches for downloads", OwnApp.SABNZBD to "downloads them")
        /** The first run's Usenet step, skipped. */
        const val SKIP = "Skip for now"
        /** What to look for in the log for the setup code. */
        private const val IN_THE_LOG = "Look for the line with <code>welcome?code=</code>. The code is after it."
        const val PROVIDERS = "https://www.reddit.com/r/usenet/wiki/providerdeals/"
        const val INDEXERS = "https://www.reddit.com/r/usenet/wiki/indexers/"
        private val COMMON_INDEXERS = listOf("Generic Newznab")
        private val KEY_REFUSED = Regex("(?i)api ?key|credential|unauthori[sz]ed|forbidden")

        /** Copies what a Copy button names; where the browser doesn't allow it (over plain HTTP), it's all chosen, ready to copy. */
        private const val COPY_SCRIPT = """
document.addEventListener('click', async e => {
  const b = e.target.closest('[data-copy]'); if (!b) return;
  const what = document.getElementById(b.dataset.copy);
  let copied = false;
  try { await navigator.clipboard.writeText(what.textContent); copied = true; } catch (_) {
    const all = document.createRange(); all.selectNodeContents(what);
    const now = getSelection(); now.removeAllRanges(); now.addRange(all);
    try { copied = document.execCommand('copy'); } catch (_) {}
  }
  if (copied) { b.textContent = 'Copied'; setTimeout(() => b.textContent = 'Copy', 1500); }
});"""

        private const val TEST_SCRIPT = """
async function test(box, url, data) {
  const out = box.querySelector('[data-result]'); out.hidden = false; out.className = 'tested'; out.textContent = 'Testing…';
  try {
    const r = await fetch(url, { method: 'POST', headers: { 'Content-Type': 'application/x-www-form-urlencoded' }, body: new URLSearchParams(data) });
    const j = await r.json(); out.className = 'tested ' + (j.ok ? 'ok' : 'error'); out.textContent = j.said;
  } catch (_) { out.className = 'tested error'; out.textContent = 'Can\'t reach Relayarr. Try again.'; }
}
const v = (box, name) => (box.querySelector('[name="' + name + '"]') || {}).value || '';"""

        private const val APPS_SCRIPT = TEST_SCRIPT + """
document.addEventListener('change', e => {
  if (!e.target.matches('input[type=radio]')) return;
  const item = e.target.closest('[data-app]');
  item.querySelectorAll('[data-when]').forEach(el => el.hidden = el.dataset.when !== e.target.value);
});
document.addEventListener('click', e => {
  const t = e.target.closest('[data-test="app"]'); if (!t) return;
  const item = t.closest('[data-app]'), k = item.dataset.app;
  test(item, '/apps/test', { app: k, url: v(item, k + '.url'), apiKey: v(item, k + '.apiKey') });
});"""

        /** Follows the downloads of the apps Relayarr installs; a page marked `data-follow` loads again once they're done. */
        private const val FOLLOW_SCRIPT = """
async function follow() {
  try {
    const all = await (await fetch('/apps/status', { headers: { Accept: 'application/json' } })).json();
    let busy = false;
    for (const [k, s] of Object.entries(all)) {
      const row = document.querySelector('[data-app="' + k + '"]'); if (!row) continue;
      const said = row.querySelector('[data-status]'); if (said) said.textContent = row.closest('.installing') ? (s.percent != null ? s.percent + '%' : s.state === 'running' ? 'Ready' : 'Installing') : s.said;
      const bar = row.querySelector('[data-progress]'); if (bar && s.percent != null) bar.value = s.percent;
      if (bar && s.state === 'running') bar.value = 100;
      if (['downloading', 'installing', 'starting'].includes(s.state)) busy = true;
    }
    if (busy) setTimeout(follow, 2000); else if (document.querySelector('[data-follow]')) location.reload();
  } catch (_) { setTimeout(follow, 5000); }
}
if (document.querySelector('[data-progress]')) follow();"""

        /** A Quick setting applies itself as soon as it's changed, and says how it went under its row. */
        private const val SETTING_SCRIPT = """
async function apply(f) {
  const out = f.querySelector('[data-said]'); out.className = 'said tested'; out.textContent = 'Saving…';
  try {
    const r = await fetch(f.action, { method: 'POST', headers: { Accept: 'application/json', 'Content-Type': 'application/x-www-form-urlencoded' }, body: new URLSearchParams(new FormData(f)) });
    const j = await r.json(); out.className = 'said tested ' + (j.ok ? 'ok' : 'error'); out.textContent = j.said;
  } catch (_) { out.className = 'said tested error'; out.textContent = 'Can\'t reach Relayarr. Try again.'; }
}
document.addEventListener('change', e => { const f = e.target.closest('form.setting'); if (f) apply(f); });
document.addEventListener('submit', e => { if (e.target.matches('form.setting')) { e.preventDefault(); apply(e.target); } });
document.addEventListener('change', e => { if (e.target.matches('[data-autosubmit]')) e.target.form.submit(); });"""

        /** Keeps the pairing code current, and loads the page again once Couchdog connects, disconnects, is found here or has been set up. */
        private const val CONNECT_SCRIPT = COPY_SCRIPT + """
setInterval(async () => { try {
  const j = await (await fetch('/connect/code', { headers: { Accept: 'application/json' } })).json();
  const code = document.querySelector('[data-code]');
  if (j.paired === !!code) return location.reload();
  const here = document.querySelector('[data-here]');
  if (here && j.here && j.here !== here.dataset.here) return location.reload();
  if (code && code.textContent !== j.code) code.replaceChildren(...[j.code.slice(0, 3), 'dash', j.code.slice(3)].map(p => { const s = document.createElement('span'); if (p === 'dash') { s.className = 'code-dash'; s.setAttribute('aria-hidden', 'true'); } else s.textContent = p; return s; }));
  if (code) { const soon = document.querySelector('[data-minutes]'); soon.hidden = j.minutes > $SOON; soon.textContent = 'New code in ' + j.minutes + ' min'; }
} catch (_) {} }, 5000);"""

        private const val CONNECT_STEP_SCRIPT = CONNECT_SCRIPT + FOLLOW_SCRIPT
        private const val QUICK_SCRIPT = SETTING_SCRIPT + FOLLOW_SCRIPT
        private const val HOME_SCRIPT = CONNECT_SCRIPT + SETTING_SCRIPT + FOLLOW_SCRIPT

        private const val SETUP_SCRIPT = TEST_SCRIPT + """
// Sent here to fix something ("?fix=indexer:NZBgeek", "?fix=usenet"): its field, focused.
(() => { const fix = new URLSearchParams(location.search).get('fix'); if (!fix) return;
  const field = fix === 'usenet' ? document.querySelector('[name="usenet.password"]')
    : (document.querySelector('[data-indexer][data-name="' + CSS.escape(fix.slice('indexer:'.length).toLowerCase()) + '"]') || document).querySelector('[name="indexer.apiKey"]');
  if (field) { field.scrollIntoView({ block: 'center' }); field.focus(); } })();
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
    }
}
