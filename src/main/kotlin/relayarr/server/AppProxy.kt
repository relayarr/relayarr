package relayarr.server

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.encodedPath
import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.CookieEncoding
import io.ktor.http.Headers
import io.ktor.http.HeadersBuilder
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentLength
import io.ktor.http.contentType
import io.ktor.http.parameters
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentLength
import io.ktor.server.request.contentType
import io.ktor.server.request.host
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.uri
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.websocket.WebSocketUpgrade
import io.ktor.utils.io.ByteReadChannel
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.close
import io.ktor.websocket.readReason
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import relayarr.Config
import relayarr.Core
import relayarr.apps.OwnApp
import relayarr.apps.OwnApps
import relayarr.settings.AppLogin
import relayarr.settings.AppLogins
import relayarr.settings.Passwords
import relayarr.settings.SettingsStore
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * The apps' own pages, opened through Relayarr, each on a port of its own ([Config.appPorts], and over HTTPS
 * [Config.appHttpsPorts]), so each is its own origin: an app's scripts can't act on Relayarr's page, and no app's URL
 * base has to change. Everything an app answers passes through as it is, WebSockets too (Sonarr's and Radarr's
 * SignalR); only a redirect to the app's own address is made one through Relayarr.
 *
 * Who may: a browser signed in to Relayarr's page. Cookies ignore ports, so Relayarr's own cookie reaches the apps'
 * ports too, and is never taken there as a sign-in, nor sent on to the app: "Open Sonarr" on Relayarr's page hands
 * over a one-time token ([openToken], `/relayarr-open` on the app's port), which sets a cookie of that app's port
 * alone ([cookieOf]), good while the Relayarr session it came from is. Without it, a page is sent back to Relayarr's
 * page to open the app from there.
 *
 * The app's login is Relayarr's to do, never the browser's: what the app sets as cookies is kept here, for that one
 * Relayarr session and that app, and never handed to the browser. The apps Relayarr runs are signed in to with the
 * credentials Relayarr made, so their login is never seen. For the household's, Relayarr asks for the app's username
 * and password on its own page the first time (`/app-sign-in/<app>`), and keeps them for that session, or with "Save
 * password" in [logins] for that address, signing in by itself after. A saved password the app turns down is
 * forgotten, and asked for again.
 */
internal class AppProxy(
    private val upstream: HttpClient,
    private val own: OwnApps,
    private val runtime: () -> Core,
    private val logins: AppLogins,
    private val settings: SettingsStore,
    private val clock: Clock = Clock.systemUTC(),
) {
    /** Where an app is reached ([origin], at its URL [base], as the household has it) and whose it is. */
    data class Target(val app: OwnApp, val origin: String, val base: String, val own: Boolean) {
        val url: String get() = origin + base
    }

    /**
     * One Relayarr session's sign-in to one app at one address ([url]): the cookies the app set, Basic auth, and a
     * password given for the session alone. Signing in is done once at a time, under [lock]; [generation] counts the
     * sign-ins, so a request that met the app's login can tell whether another has signed in since.
     */
    private class Signed(val url: String) {
        val cookies = ConcurrentHashMap<String, String>()
        @Volatile var basic: String? = null
        @Volatile var given: Pair<String, String>? = null
        val lock = Mutex()
        @Volatile var generation = 0
        /** The sign-in [generation] whose password the app turned down, and when: requests that waited share that answer. */
        @Volatile var refusedAt: Int? = null
        @Volatile var refusedWhen: Instant = Instant.EPOCH
        @Volatile var used: Instant = Instant.EPOCH
    }

    /** How signing in to an app went. */
    sealed interface SignIn {
        data object Took : SignIn
        /** The app said the username or password is wrong. */
        data object Refused : SignIn
        /** The app didn't answer as a login does (not answering, starting, an error): nothing said about the password. */
        data class Unavailable(val why: String) : SignIn
        data object NoCredentials : SignIn
    }

    /** A handover from Relayarr's page to an app's port: one Relayarr session, one app, used once, soon. */
    private data class Handover(val session: String, val app: OwnApp, val until: Instant)

    /** An app port's own session: the Relayarr session it stands for, the app, and when it was last used. */
    private class AppSession(val session: String, val app: OwnApp, @Volatile var used: Instant)

    private val signed = ConcurrentHashMap<String, Signed>()
    private val handovers = ConcurrentHashMap<String, Handover>()
    private val appSessions = ConcurrentHashMap<String, AppSession>()
    @Volatile private var swept: Instant = Instant.EPOCH

    /** [session]'s sign-in to [target]: a new one when the app's address changed, so nothing goes to another address. */
    private fun signedFor(session: String, target: Target): Signed =
        signed.compute("$session ${target.app.key}") { _, old -> if (old == null || old.url != target.url) Signed(target.url) else old }!!.also { it.used = clock.instant() }

    /**
     * Drops what belongs to Relayarr sessions that have ended (signed out, expired, a reset password) or that haven't
     * been used for [IDLE], and keeps at most [MOST] app port sessions: at most once a minute.
     */
    private fun sweep() {
        val now = clock.instant()
        if (now.isBefore(swept.plusSeconds(SWEEP_EVERY))) return
        swept = now
        val idle = now.minus(IDLE)
        handovers.values.removeIf { it.until.isBefore(now) }
        appSessions.values.removeIf { it.used.isBefore(idle) || !settings.live(it.session) }
        signed.entries.removeIf { (key, s) -> s.used.isBefore(idle) || !settings.live(key.substringBefore(' ')) }
        if (appSessions.size > MOST) appSessions.entries.sortedBy { it.value.used }.take(appSessions.size - MOST).forEach { appSessions.remove(it.key) }
    }

    private fun config(): Config = runtime().config

    /** Where [app] is now, or null where Relayarr doesn't use one. */
    fun target(app: OwnApp): Target? {
        if (own.runs(app)) return Target(app, "http://127.0.0.1:${app.port}", "", own = true)
        val config = config()
        val url = when (app) {
            OwnApp.SONARR -> config.sonarr?.url
            OwnApp.RADARR -> config.radarr?.url
            OwnApp.PROWLARR -> config.prowlarr?.url
            OwnApp.SABNZBD -> config.sabnzbd?.url
        } ?: return null
        val uri = runCatching { URI(url.trimEnd('/')) }.getOrNull() ?: return null
        return Target(app, "${uri.scheme}://${uri.rawAuthority}", uri.rawPath.orEmpty().trimEnd('/'), own = false)
    }

    /**
     * Where [app] opens from a page reached over HTTPS ([https]) or not: its scheme and port as published. From an
     * HTTPS page only over HTTPS, never a downgrade; from a plain page its plain port, else its HTTPS one.
     */
    private fun openPort(app: OwnApp, https: Boolean): Pair<String, Int>? {
        val config = config()
        val secure = config.appHttpsPortsPublished[app]?.let { "https" to it }
        return if (https) secure else config.appPortsPublished[app]?.let { "http" to it } ?: secure
    }

    /** Whether [app] opens through Relayarr from a page reached over HTTPS ([https]) or not. */
    fun opens(app: OwnApp, https: Boolean): Boolean = target(app) != null && openPort(app, https) != null

    /** Why [app] doesn't open from an HTTPS page though it would from a plain one, or null. */
    fun noOpenOverHttps(app: OwnApp, https: Boolean): String? =
        if (https && target(app) != null && openPort(app, true) == null && openPort(app, false) != null) {
            "Over HTTPS, Relayarr opens ${app.title} only over HTTPS, and the apps' HTTPS ports are off (RELAYARR_APPS_HTTPS_PORT). Open Relayarr's page over plain HTTP to open it, or turn them on."
        } else {
            null
        }

    /** Whether [app] (one of the household's) has a saved sign-in for its address. */
    fun saved(app: OwnApp): Boolean = target(app)?.let { !it.own && logins.get(app.key, it.url) != null } == true

    /** Forgets [app]'s saved sign-in, and every session's sign-in to it. */
    fun forget(app: OwnApp) {
        logins.forget(app.key)
        signed.keys.removeIf { it.endsWith(" ${app.key}") }
    }

    /** How many app port sessions and sign-ins it keeps now (for tests). */
    internal val kept: Pair<Int, Int> get() = appSessions.size to signed.size

    /** Signing out of Relayarr ends its sessions' sign-ins to the apps, and the apps' ports' sessions, too. */
    fun signedOut(session: String) {
        signed.keys.removeIf { it.startsWith("$session ") }
        appSessions.values.removeIf { it.session == session }
        handovers.values.removeIf { it.session == session }
    }

    /**
     * Where "Open [app]" sends a browser signed in to Relayarr as [session], from Relayarr's page as [call] reached it:
     * the app's port (HTTPS's when the page was reached over HTTPS and there is one), with a one-time token.
     */
    fun openAddress(call: ApplicationCall, app: OwnApp, session: String): String? {
        val (scheme, port) = openPort(app, call.request.local.scheme == "https") ?: return null
        sweep()
        val now = clock.instant()
        val token = Passwords.token()
        handovers[token] = Handover(session, app, now.plus(HANDOVER_LASTS))
        return "$scheme://${hostOf(call)}:$port$ENTER?token=$token"
    }

    /** The host [call] reached Relayarr by, without its port (an IPv6 address in brackets). */
    private fun hostOf(call: ApplicationCall): String = call.request.host().let { if (':' in it && !it.startsWith("[")) "[$it]" else it }

    /** Relayarr's own page at [path], as a browser on an app's port reaches it: the same host and scheme, the page's port. */
    private fun pageAddress(call: ApplicationCall, path: String): String {
        val https = call.request.local.scheme == "https"
        val config = config()
        val port = if (https) config.httpsPublishedPort ?: config.port else Config.hostPortOf(config.publish) ?: config.port
        return "${if (https && config.httpsPublishedPort != null) "https" else "http"}://${hostOf(call)}:$port$path"
    }

    /** The app whose port [call] reached, or null for Relayarr's own ports. */
    fun appOf(call: ApplicationCall): OwnApp? {
        val port = call.request.local.localPort
        val config = config()
        return config.appPorts.entries.firstOrNull { it.value == port }?.key ?: config.appHttpsPorts.entries.firstOrNull { it.value == port }?.key
    }

    /**
     * A request that reached an app's port: answered here, every one (Relayarr's own routes never answer there). The
     * handover sets the app port's cookie; anything else needs it, and is then the app's.
     */
    suspend fun handle(call: ApplicationCall, app: OwnApp) {
        call.response.headers.append("Referrer-Policy", "same-origin")
        // Only a path of this host's (origin-form): never an address of another, which would take the app's sign-in there.
        val uri = call.request.uri
        if (!uri.startsWith("/") || uri.startsWith("//")) return call.here().respondText("That isn't a page of ${app.title}'s.", status = HttpStatusCode.BadRequest)
        // Another port of this same host (another app's pages, or Relayarr's) may link here, but not fetch from here.
        // Nor frame it: from there only a page opened as a page (a frame's load is a navigation too).
        val site = call.request.headers["Sec-Fetch-Site"]
        val dest = call.request.headers["Sec-Fetch-Dest"]
        if ((site == "same-site" || site == "cross-site") && (call.request.headers["Sec-Fetch-Mode"] != "navigate" || (dest != null && dest != "document"))) {
            return call.here().respondText("That didn't come from ${app.title}'s own page.", status = HttpStatusCode.Forbidden)
        }
        sweep()
        if (call.request.path() == ENTER) return enter(call, app)
        val appSession = appSessions[call.request.cookies[cookieOf(app)].orEmpty()]?.takeIf { it.app == app && settings.live(it.session) }
        appSession?.used = clock.instant()
        val session = appSession?.session
        val navigation = call.request.httpMethod == HttpMethod.Get && call.request.headers[HttpHeaders.Accept]?.contains("text/html") == true
        if (session == null) {
            // Opened from Relayarr's page, where its sign-in is: never from a cookie Relayarr's page set for itself.
            return if (navigation) call.here().respondRedirect(pageAddress(call, "/open/${app.key}")) else call.here().respondText("Open ${app.title} from Relayarr's page first.", status = HttpStatusCode.Unauthorized)
        }
        val upgrade = call.request.headers[HttpHeaders.Upgrade]?.equals("websocket", ignoreCase = true) == true
        // What changes something, and every WebSocket, only from the app's own pages: never another origin's.
        if ((upgrade || call.request.httpMethod !in setOf(HttpMethod.Get, HttpMethod.Head)) && !sameOrigin(call)) {
            return call.here().respondText("That didn't come from ${app.title}'s own page.", status = HttpStatusCode.Forbidden)
        }
        val target = target(app) ?: return call.here().respondText("Relayarr doesn't use a ${app.title} now. Choose one on Your apps.", status = HttpStatusCode.NotFound)
        val state = signedFor(session, target)
        if (upgrade) return call.respond(WebSocketUpgrade(call) { webSocket(this, call, target, state) })
        proxy(call, target, state, navigation)
    }

    /** [call], its answer from Relayarr itself on an app's port marked as never to be framed by another origin. */
    private fun ApplicationCall.here(): ApplicationCall = apply {
        response.headers.append(X_FRAME_OPTIONS, "SAMEORIGIN")
        response.headers.append("Content-Security-Policy", FRAME_ANCESTORS)
    }

    /** Whether [call] came from this same origin: its `Origin` (scheme, host and port) is the address it reached; none, as browsers do for a plain page. */
    private fun sameOrigin(call: ApplicationCall): Boolean {
        val origin = call.request.headers[HttpHeaders.Origin] ?: return true
        val uri = runCatching { URI(origin) }.getOrNull() ?: return false
        return uri.rawAuthority.equals(call.request.headers[HttpHeaders.Host], ignoreCase = true) && uri.scheme == call.request.local.scheme
    }

    /** The handover from Relayarr's page: its token, used once, sets this port's own cookie, and opens the app. */
    private suspend fun enter(call: ApplicationCall, app: OwnApp) {
        val handover = call.request.queryParameters["token"]?.let { handovers.remove(it) }
            ?.takeIf { it.app == app && !it.until.isBefore(clock.instant()) && settings.live(it.session) }
            ?: return call.here().respondRedirect(pageAddress(call, "/open/${app.key}"))
        val id = Passwords.token()
        appSessions[id] = AppSession(handover.session, app, clock.instant())
        call.response.cookies.append(
            Cookie(
                cookieOf(app), id, encoding = CookieEncoding.RAW, path = "/", httpOnly = true, secure = call.request.local.scheme == "https",
                extensions = mapOf("SameSite" to "Strict"),
            ),
        )
        call.here().respondRedirect((target(app)?.base ?: "") + "/")
    }

    /** The username and password Relayarr signs in to [target] with by itself, if it has them. */
    private fun credentials(target: Target, session: Signed): Pair<String, String>? = when {
        target.own -> OwnApps.USERNAME to own.password(target.app)
        else -> logins.get(target.app.key, target.url)?.let { it.username to it.password } ?: session.given
    }

    /**
     * Signs in to [target] as [username], keeping what it sets in [into]: its forms login (Sonarr's, Radarr's and
     * Prowlarr's `/login`, SABnzbd's `/login/`), or Basic auth where that's what it asks for. Turned down only when
     * the app says so (Sonarr's kind sending back to its login with `loginFailed`, SABnzbd showing its login page
     * again with its error, Basic auth answered 401); anything else (no answer, an error, a page that isn't its login)
     * is the app being unavailable, which says nothing of the password.
     */
    private suspend fun signIn(target: Target, username: String, password: String, into: Signed): SignIn {
        val sab = target.app == OwnApp.SABNZBD
        return try {
            val response = upstream.submitForm(
                target.url + if (sab) "/login/" else "/login",
                parameters {
                    append("username", username)
                    append("password", password)
                    if (sab) append("remember_me", "1") else append("rememberMe", "true") // a boolean in Radarr 7, which turns down "on"
                },
            )
            val status = response.status.value
            if (status == HttpStatusCode.Unauthorized.value && response.headers[HttpHeaders.WWWAuthenticate]?.startsWith("Basic", ignoreCase = true) == true) {
                val basic = "Basic " + java.util.Base64.getEncoder().encodeToString("$username:$password".toByteArray())
                val tried = upstream.prepareRequest(target.url + "/") { header(HttpHeaders.Authorization, basic) }.execute { it.status.value }
                return when {
                    tried == HttpStatusCode.Unauthorized.value -> SignIn.Refused
                    tried in OK || tried in REDIRECTS -> SignIn.Took.also { into.basic = basic }
                    else -> SignIn.Unavailable("it answered HTTP $tried")
                }
            }
            val location = response.headers[HttpHeaders.Location].orEmpty()
            val backToLogin = location.substringBefore('?').trimEnd('/').endsWith("/login")
            when {
                status in REDIRECTS && ("loginFailed" in location || backToLogin) -> SignIn.Refused
                status in REDIRECTS -> SignIn.Took.also { keep(response.headers, into) }
                sab && status in OK && SAB_REFUSED in response.bodyAsText() -> SignIn.Refused
                else -> SignIn.Unavailable("it answered HTTP $status")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            SignIn.Unavailable(relayarr.popular.reason(e))
        }
    }

    /**
     * Signs [state] in to [target], once at a time: a request that waited finds it done by another ([seen] is the
     * sign-in it met the app's login under; null, before the first request, for "unless signed in already").
     */
    private suspend fun ensureSignedIn(target: Target, state: Signed, seen: Int?): SignIn = state.lock.withLock {
        if (seen == null && (state.cookies.isNotEmpty() || state.basic != null)) return@withLock SignIn.Took
        if (seen != null && state.generation != seen) return@withLock SignIn.Took
        // Turned down just now, for the same sign-in: the same answer, never another try with the same password.
        if (state.refusedAt == state.generation && clock.instant().isBefore(state.refusedWhen.plus(REFUSAL_HOLDS))) return@withLock SignIn.Refused
        val (username, password) = credentials(target, state) ?: return@withLock SignIn.NoCredentials
        state.cookies.clear()
        state.basic = null
        signIn(target, username, password, state).also {
            if (it == SignIn.Took) {
                state.generation++
            } else if (it == SignIn.Refused) {
                state.refusedAt = state.generation
                state.refusedWhen = clock.instant()
                refused(target, state)
            }
        }
    }

    /** [target] didn't answer as it should: its state said, the password kept. */
    private suspend fun unavailable(call: ApplicationCall, target: Target, why: String) {
        log.info("{} didn't answer its login through Relayarr: {}", target.app.title, why)
        call.here().respondText("${target.app.title} didn't answer as it should ($why): it may be starting or updating. Try again in a moment.", status = HttpStatusCode.BadGateway)
    }

    /** The cookies an app set (or took away), kept for its session. */
    private fun keep(headers: Headers, into: Signed) {
        for (cookie in headers.getAll(HttpHeaders.SetCookie).orEmpty()) {
            val pair = cookie.substringBefore(';')
            val name = pair.substringBefore('=').trim()
            val value = pair.substringAfter('=', "").trim()
            val gone = value.isEmpty() || Regex("(?i);\\s*max-age=0\\b").containsMatchIn(cookie)
            if (gone) into.cookies.remove(name) else into.cookies[name] = value
        }
    }

    /** Whether [response] is the app asking for its login: unauthorized, or sent to its login page. */
    private fun asksLogin(target: Target, response: HttpResponse): Boolean {
        if (response.status == HttpStatusCode.Unauthorized) return true
        if (response.status.value !in REDIRECTS) return false
        val path = runCatching { URI(response.headers[HttpHeaders.Location].orEmpty()).rawPath }.getOrNull().orEmpty().trimEnd('/')
        return path == target.base + "/login"
    }

    /** One request to the app, sent on as it is with the app's own sign-in in place of the browser's cookies, its answer streamed back. */
    private suspend fun proxy(call: ApplicationCall, target: Target, state: Signed, navigation: Boolean) {
        // Signed in before the first request where Relayarr has the sign-in (once, however many requests come at once),
        // so a request with a body (which can't be sent twice) rarely meets the app's login.
        if (state.cookies.isEmpty() && state.basic == null) {
            when (val first = ensureSignedIn(target, state, seen = null)) {
                SignIn.Refused -> return ask(call, target, navigation, refused = true).let { }
                is SignIn.Unavailable -> return unavailable(call, target, first.why)
                SignIn.Took, SignIn.NoCredentials -> Unit
            }
        }
        val again = call.request.httpMethod in setOf(HttpMethod.Get, HttpMethod.Head)
        var tried = false
        while (true) {
            val seen = state.generation
            val retry = forward(call, target, state) { response ->
                if (!asksLogin(target, response)) return@forward false
                // The app wants its login (its session ended, or it was never given one): Relayarr signs in where it
                // can (or finds another request just did), else asks.
                if (tried) return@forward ask(call, target, navigation, refused = false)
                tried = true
                when (val signedIn = ensureSignedIn(target, state, seen)) {
                    SignIn.Took -> if (again) return@forward true
                    SignIn.Refused -> return@forward ask(call, target, navigation, refused = true)
                    SignIn.NoCredentials -> return@forward ask(call, target, navigation, refused = false)
                    is SignIn.Unavailable -> { unavailable(call, target, signedIn.why); return@forward false }
                }
                call.here().respondText("Relayarr signed in to ${target.app.title} again: try that once more.", status = HttpStatusCode.Conflict)
                false
            }
            if (!retry) return
        }
    }

    /** A saved or given password [target] turned down: forgotten, so it's asked for again. */
    private fun refused(target: Target, state: Signed) {
        state.given = null
        if (!target.own && logins.forget(target.app.key)) log.info("{} turned down its saved password: Relayarr forgot it, and asks for it again", target.app.title)
        if (target.own) log.warn("Relayarr's own {} turned down the sign-in Relayarr made for it", target.app.title)
    }

    /** Asks for [target]'s sign-in, on Relayarr's page: a page sent there, a script told plainly. Answers the call; returns false. */
    private suspend fun ask(call: ApplicationCall, target: Target, navigation: Boolean, refused: Boolean): Boolean {
        if (navigation && !target.own) {
            call.here().respondRedirect(pageAddress(call, "/app-sign-in/${target.app.key}${if (refused) "?refused=1" else ""}"))
        } else {
            call.here().respondText("Sign in to ${target.app.title} on Relayarr's page first.", status = HttpStatusCode.Unauthorized)
        }
        return false
    }

    /**
     * Sends [call] on to [target], and its answer back, unless [intercept] (told the app's answer first) answers it
     * itself; true when the request is to be tried again.
     */
    private suspend fun forward(call: ApplicationCall, target: Target, state: Signed, intercept: suspend (HttpResponse) -> Boolean): Boolean {
        val method = call.request.httpMethod
        return upstream.prepareRequest(upstreamUrl(target, call.request.uri)) {
            this.method = method
            copyRequestHeaders(call.request.headers, headers)
            signIn(state, headers)
            if (method !in setOf(HttpMethod.Get, HttpMethod.Head)) {
                val type = call.request.contentType()
                val length = call.request.contentLength()
                val body = call.receiveChannel()
                setBody(object : OutgoingContent.ReadChannelContent() {
                    override val contentType: ContentType = type
                    override val contentLength: Long? = length
                    override fun readFrom(): ByteReadChannel = body
                })
            }
        }.execute { response ->
            if (intercept(response)) return@execute true
            if (call.response.isCommitted) return@execute false
            keep(response.headers, state)
            val headers = Headers.build {
                response.headers.forEach { name, values ->
                    if (name.lowercase() in RESPONSE_DROPPED) return@forEach
                    values.forEach { value -> append(name, if (name.equals(HttpHeaders.Location, ignoreCase = true)) local(target, value) else value) }
                }
                // Never framed by another origin (another app's port, or Relayarr's), where the app doesn't say so itself.
                if (response.headers[X_FRAME_OPTIONS] == null) append(X_FRAME_OPTIONS, "SAMEORIGIN")
                if (response.headers.getAll("Content-Security-Policy").orEmpty().none { "frame-ancestors" in it }) append("Content-Security-Policy", FRAME_ANCESTORS)
            }
            val channel = response.bodyAsChannel()
            call.respond(object : OutgoingContent.ReadChannelContent() {
                override val status: HttpStatusCode = response.status
                override val contentType: ContentType? = response.contentType()
                override val contentLength: Long? = response.contentLength()
                override val headers: Headers = headers
                override fun readFrom(): ByteReadChannel = channel
            })
            false
        }
    }

    /** A redirect to the app's own address, as the browser reaches it: through Relayarr, on the app's port. */
    private fun local(target: Target, location: String): String =
        if (location.startsWith(target.origin + "/", ignoreCase = true) || location.equals(target.origin, ignoreCase = true)) location.substring(target.origin.length).ifEmpty { "/" } else location

    /** The app's sign-in for [state], in place of the browser's. */
    private fun signIn(state: Signed, headers: HeadersBuilder) {
        if (state.cookies.isNotEmpty()) headers[HttpHeaders.Cookie] = state.cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        state.basic?.let { headers[HttpHeaders.Authorization] = it }
    }

    private fun copyRequestHeaders(from: Headers, to: HeadersBuilder) {
        from.forEach { name, values -> if (name.lowercase() !in REQUEST_DROPPED) values.forEach { to.append(name, it) } }
    }

    /**
     * A WebSocket to the app's port (Sonarr's and Radarr's SignalR): one to the app at the same path, with its sign-in,
     * and every message passed both ways until either closes.
     */
    private suspend fun webSocket(socket: WebSocketSession, call: ApplicationCall, target: Target, state: Signed) {
        val url = upstreamUrl(target, call.request.uri, websocket = true)
        var reason = CloseReason(CloseReason.Codes.NORMAL, "")
        try {
            upstream.webSocket(url, request = {
                copyRequestHeaders(call.request.headers, headers)
                WEBSOCKET_DROPPED.forEach { headers.remove(it) }
                signIn(state, headers)
            }) {
                val toApp = this
                coroutineScope {
                    val up = launch {
                        for (frame in socket.incoming) when (frame) {
                            is Frame.Text, is Frame.Binary -> toApp.outgoing.send(frame.copyOf())
                            is Frame.Ping -> socket.outgoing.send(Frame.Pong(frame.data.copyOf()))
                            is Frame.Close -> { toApp.close(frame.readReason() ?: CloseReason(CloseReason.Codes.NORMAL, "")); break }
                            else -> Unit
                        }
                    }
                    for (frame in toApp.incoming) socket.outgoing.send(frame.copyOf())
                    toApp.closeReason.await()?.let { reason = it }
                    up.cancel()
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            log.info("{}'s WebSocket through Relayarr ended: {}", target.app.title, e.toString())
            reason = CloseReason(CloseReason.Codes.INTERNAL_ERROR, "${target.app.title} didn't answer")
        }
        runCatching { socket.close(reason) }
    }

    private fun Frame.copyOf(): Frame = Frame.byType(fin, frameType, data.copyOf(), rsv1, rsv2, rsv3)

    /** Signs in to the household's [app] with what was typed on Relayarr's form, keeping it for [session] (and saved, with [save]). */
    suspend fun signInGiven(app: OwnApp, session: String, username: String, password: String, save: Boolean): SignIn {
        val target = target(app)?.takeIf { !it.own } ?: return SignIn.Unavailable("Relayarr doesn't use a ${app.title} of yours now")
        val state = signedFor(session, target)
        return state.lock.withLock {
            state.cookies.clear()
            state.basic = null
            signIn(target, username, password, state).also {
                if (it != SignIn.Took) return@also
                state.generation++
                state.given = username to password
                if (save) logins.save(app.key, AppLogin(target.url, username, password)) else logins.forget(app.key)
            }
        }
    }

    /**
     * The app's address for the request target [uri] (a path, and its query, of this host's alone), built from its
     * parts: [websocket] for its WebSocket's.
     */
    private fun upstreamUrl(target: Target, uri: String, websocket: Boolean = false): String {
        val path = uri.substringBefore('?')
        val url = io.ktor.http.URLBuilder(target.origin).apply {
            encodedPath = path
            if ('?' in uri) encodedParameters.appendAll(io.ktor.http.parseQueryString(uri.substringAfter('?'), decode = false))
            if (websocket) protocol = if (protocol == io.ktor.http.URLProtocol.HTTPS) io.ktor.http.URLProtocol.WSS else io.ktor.http.URLProtocol.WS
        }.build()
        require(url.host == io.ktor.http.Url(target.origin).host && url.port == io.ktor.http.Url(target.origin).port) { "not ${target.app.title}'s address" }
        return url.toString()
    }

    companion object {
        private val log = LoggerFactory.getLogger(AppProxy::class.java)
        private val REDIRECTS = 300..399
        private val OK = 200..299

        /** What SABnzbd's login page says when it turns a password down. */
        private const val SAB_REFUSED = "Authentication failed"
        private const val FRAME_ANCESTORS = "frame-ancestors 'self'"
        private const val X_FRAME_OPTIONS = "X-Frame-Options"

        /** How long a refused sign-in is the answer for every request that met the app's login meanwhile. */
        private val REFUSAL_HOLDS: Duration = Duration.ofSeconds(30)
        private val IDLE: Duration = Duration.ofHours(12)
        private const val SWEEP_EVERY = 60L
        private const val MOST = 1000

        /** Where a handover from Relayarr's page lands on an app's port. */
        const val ENTER = "/relayarr-open"
        private val HANDOVER_LASTS: Duration = Duration.ofMinutes(2)

        /** The cookie of [app]'s port alone: a name of its own, as cookies ignore ports. */
        fun cookieOf(app: OwnApp) = "relayarr_${app.key}"

        /**
         * The client the apps' pages are reached with: redirects handed back to the browser (rewritten), no time limit
         * on an answer (SignalR's long polling, a log download), WebSockets, and no cookies of its own.
         */
        fun client(): HttpClient = HttpClient(io.ktor.client.engine.okhttp.OkHttp) {
            followRedirects = false
            expectSuccess = false
            install(io.ktor.client.plugins.websocket.WebSockets)
            engine {
                config {
                    followRedirects(false)
                    followSslRedirects(false)
                    readTimeout(Duration.ZERO)
                }
            }
        }

        /** Relayarr's session key for a signed-in browser's cookie: never the token itself. */
        fun sessionOf(token: String?): String? = token?.let(Passwords::sha256)

        /** Not sent on: the browser's cookies and sign-in (the app's own go instead), and what's the connection's own. */
        private val REQUEST_DROPPED = setOf(
            "cookie", "authorization", "host", "connection", "keep-alive", "upgrade", "content-length", "transfer-encoding", "te",
            "proxy-authorization", "proxy-connection", "x-forwarded-for", "x-forwarded-host", "x-forwarded-proto", "forwarded", "x-real-ip",
        )
        private val WEBSOCKET_DROPPED = listOf("Sec-WebSocket-Key", "Sec-WebSocket-Version", "Sec-WebSocket-Extensions", "Sec-WebSocket-Accept", "Origin")

        /** Not handed back: the app's cookies (kept here), and what's the connection's own. */
        private val RESPONSE_DROPPED = setOf("set-cookie", "content-length", "content-type", "transfer-encoding", "connection", "keep-alive")
    }
}
