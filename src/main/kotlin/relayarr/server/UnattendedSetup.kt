package relayarr.server

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import relayarr.apps.OwnApp
import relayarr.popular.ArrSettings
import relayarr.protocol.ProtocolJson
import relayarr.settings.Account
import relayarr.settings.AppChoice
import relayarr.settings.IndexerSettings
import relayarr.settings.Passwords
import relayarr.settings.Settings
import relayarr.settings.SettingsStore
import relayarr.settings.Unattended
import relayarr.settings.UsenetSettings
import relayarr.setup.Usenet

/**
 * `POST /setup.json`: the first run's steps in one call, for an install with no one at a browser. Taken only before the
 * account exists and only with the setup code, as the page's first step, its wrong codes counted in the same [codes].
 * What it saves is what the page's steps save, in one change: the account, the name, each app's choice (`run`
 * installed, `apps` the household's, tested as Continue tests them, any app not named as the page presets it), the
 * provider and indexers (each tested, how it went said in the answer), and the first run done. Quick settings wait in
 * [waiting] until their app can take them. A field that can't be used is a 422 naming it, with nothing saved. The same
 * body sent again, once it has set Relayarr up, is answered the same and changes nothing ([Unattended]); any other
 * once the account exists is a 409. Passwords and keys are never in an answer or the log.
 */
internal class UnattendedSetup(
    private val settings: SettingsStore,
    private val setupCode: SetupCode,
    private val codes: TryLimit,
    private val checks: Checks,
    /** An app's choice when the body names it in neither `run` nor `apps`: the page's preset. */
    private val preset: (OwnApp) -> AppChoice,
    /** The household's own apps among the choices, tested as Continue tests them (null for the ones Relayarr installs). */
    private val testMine: suspend (Map<String, AppChoice>) -> Map<OwnApp, Checked?>,
    private val waiting: QuickWaiting,
) {
    class Answer(val status: HttpStatusCode, val body: JsonObject)

    private class Unusable(val field: String, why: String) : Exception(why)

    private class Plan(
        val username: String,
        val password: String,
        val name: String?,
        val apps: Map<String, AppChoice>,
        val allowed: Set<String>,
        val usenet: UsenetSettings?,
        val indexers: List<IndexerSettings>?,
        val quick: Map<OwnApp, Map<String, Map<String, String>>>,
    )

    /** One request at a time: a retry sent while the first is still under way waits for it, then is answered as it was. */
    private val lock = Mutex()

    suspend fun handle(text: String, client: String): Answer = lock.withLock {
        val body = runCatching { ProtocolJson.parseToJsonElement(text) }.getOrNull() as? JsonObject
            ?: return problem(HttpStatusCode.BadRequest, "The body isn't a JSON object.")
        val canonical = body.toString()
        settings.get().let { if (it.account != null) return done(it, body, canonical, client) }
        if (codes.blocked(client)) return problem(HttpStatusCode.TooManyRequests, "Too many wrong codes. Wait a while, then try again.")
        val code = (body["code"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (!setupCode.matches(code)) {
            codes.failed(client)
            return problem(HttpStatusCode.Unauthorized, if (code == null) "Give the setup code, as code: it's in the installer's last lines and Relayarr's log." else "That isn't the setup code.")
        }
        val plan = try {
            plan(body)
        } catch (e: Unusable) {
            return problem(HttpStatusCode.UnprocessableEntity, e.message.orEmpty(), e.field)
        }
        testMine(plan.apps).entries.firstOrNull { it.value?.ok == false }?.let { (app, checked) ->
            return problem(HttpStatusCode.UnprocessableEntity, checked!!.said, "apps.${app.key}")
        }
        val answer = coroutineScope {
            val usenet = plan.usenet?.let { async { checks.usenet(it) } }
            val indexers = plan.indexers.orEmpty().map { indexer -> async { indexer to indexer.url?.let { checks.indexer(indexer, null) } } }
            buildJsonObject {
                put("account", "made")
                put("apps", buildJsonObject {
                    for (app in OwnApp.entries) put(app.key, if (plan.apps[app.key]?.mode == AppChoice.OWN) "fetching" else "connected")
                })
                usenet?.await()?.let { put("usenet", buildJsonObject { put("ok", it.ok); put("said", it.said) }) }
                if (plan.indexers != null) put("indexers", buildJsonArray {
                    for ((indexer, checked) in indexers.awaitAll()) add(buildJsonObject {
                        put("name", indexer.name)
                        if (checked == null) {
                            put("tested", false)
                            put("said", "Relayarr's Prowlarr tests it once it runs: Relayarr's page says if it turns it down.")
                        } else {
                            put("ok", checked.ok)
                            put("said", checked.said)
                        }
                    })
                })
                if (plan.quick.isNotEmpty()) put("quick", buildJsonObject {
                    for ((app, quick) in plan.quick) put(app.key, buildJsonObject { quick.keys.forEach { put(it, "waiting") } })
                })
            }
        }
        var made = false
        settings.update { s ->
            if (s.account != null) s else s.also {
                // Written before the settings are, as saving them starts applying what waits.
                plan.quick.forEach { (app, quick) -> waiting.add(app.key, quick) }
            }.copy(
                account = Account.of(plan.username, plan.password),
                name = plan.name ?: s.name,
                apps = plan.apps,
                allowed = plan.allowed,
                usenet = plan.usenet ?: s.usenet,
                indexers = plan.indexers ?: s.indexers,
                firstRunDone = true,
                unattended = Unattended.of(canonical, answer),
            ).also { made = true }
        }
        if (!made) return done(settings.get(), body, canonical, client)
        setupCode.used()
        val installs = OwnApp.entries.filter { plan.apps[it.key]?.mode == AppChoice.OWN }.map { it.title }
        val theirs = OwnApp.entries.filter { plan.apps[it.key]?.mode == AppChoice.MINE }.map { it.title }
        log.info(
            "Set up by POST /setup.json from {}: installing {}; using the household's {}; {} indexer(s); {} Quick setting(s) waiting for their apps",
            client, installs.ifEmpty { listOf("none") }.joinToString(), theirs.ifEmpty { listOf("none") }.joinToString(), plan.indexers?.size ?: 0, plan.quick.values.sumOf { it.size },
        )
        Answer(HttpStatusCode.OK, answer)
    }

    /**
     * Once the account exists: the same body that set Relayarr up is answered as it was; anything else is too late. A
     * body naming the account that isn't the one is counted in [codes], as each costs a password's hashing.
     */
    private fun done(s: Settings, body: JsonObject, canonical: String, client: String): Answer {
        val tooLate = problem(HttpStatusCode.Conflict, "Relayarr is set up already: change it on its page.")
        val record = s.unattended ?: return tooLate
        val username = ((body["account"] as? JsonObject)?.get("username") as? JsonPrimitive)?.content?.trim()
        if (username == null || username != s.account?.username) return tooLate
        if (codes.blocked(client)) return problem(HttpStatusCode.TooManyRequests, "Too many tries. Wait a while, then try again.")
        if (!record.matches(canonical)) {
            codes.failed(client)
            return tooLate
        }
        return Answer(HttpStatusCode.OK, record.answer)
    }

    private fun plan(body: JsonObject): Plan {
        body.only("", "code", "account", "name", "run", "apps", "usenet", "indexers", "quick")
        val account = body["account"]?.obj("account") ?: throw Unusable("account", "Give the account to make: its username and password.")
        account.only("account", "username", "password")
        val username = account.text("account.username")?.trim()?.ifEmpty { null } ?: throw Unusable("account.username", "Choose a username.")
        val password = account.text("account.password").orEmpty()
        Passwords.problem(password, null)?.let { throw Unusable("account.password", it) }
        val name = body.text("name")?.trim()?.ifEmpty { null }
        if (name != null && name.length > Settings.NAME_MAX) throw Unusable("name", "At most ${Settings.NAME_MAX} characters.")

        val run = body["run"]?.list("run")?.mapIndexed { i, it ->
            val key = (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.trim()?.lowercase()
            OwnApp.entries.firstOrNull { app -> app.key == key } ?: throw Unusable("run[$i]", "Name sonarr, radarr, prowlarr or sabnzbd.")
        }.orEmpty().toSet()
        val mine = body["apps"]?.obj("apps")?.mapValues { (key, value) ->
            val field = "apps.$key"
            val app = OwnApp.entries.firstOrNull { it.key == key } ?: throw Unusable(field, "Name sonarr, radarr, prowlarr or sabnzbd.")
            if (app in run) throw Unusable(field, "It's in run too: Relayarr installs ${app.title}, or uses yours, not both.")
            val given = value.obj(field)
            given.only(field, "url", "apiKey")
            val url = given.text("$field.url")?.trim()?.trimEnd('/').orEmpty()
            if (!url.startsWith("http://") && !url.startsWith("https://")) throw Unusable("$field.url", "Give the address with http:// or https://, like http://${app.key}:${app.port}.")
            val apiKey = given.text("$field.apiKey")?.trim()?.ifEmpty { null } ?: throw Unusable("$field.apiKey", "Give ${app.title}'s API key: ${Checks.keyWhere(app)}")
            AppChoice(AppChoice.MINE, url, apiKey)
        }.orEmpty()
        val apps = OwnApp.entries.associate { app ->
            app.key to when {
                // The installer's findings stay known, as on the page, to copy the provider and indexers from.
                app in run -> preset(app).let { AppChoice(AppChoice.OWN, it.url, it.apiKey) }
                else -> mine[app.key] ?: preset(app)
            }
        }
        fun installs(app: OwnApp) = apps[app.key]?.mode == AppChoice.OWN

        val usenet = body["usenet"]?.obj("usenet")?.let { given ->
            if (!installs(OwnApp.SABNZBD)) throw Unusable("usenet", "Only for the SABnzbd Relayarr installs: your own SABnzbd keeps its own provider.")
            given.only("usenet", "host", "port", "ssl", "username", "password", "connections")
            UsenetSettings(
                host = given.text("usenet.host")?.trim()?.ifEmpty { null } ?: throw Unusable("usenet.host", "Give the server's address."),
                port = given.number("usenet.port", 1..MAX_PORT) ?: Usenet.DEFAULT_PORT,
                ssl = given.flag("usenet.ssl") ?: true,
                username = given.text("usenet.username")?.trim()?.ifEmpty { null },
                password = given.text("usenet.password")?.ifEmpty { null },
                connections = given.number("usenet.connections", 1..MAX_CONNECTIONS) ?: Usenet.DEFAULT_CONNECTIONS,
            )
        }
        if (body["indexers"] != null && !installs(OwnApp.PROWLARR)) throw Unusable("indexers", "Only for the Prowlarr Relayarr installs: your own Prowlarr keeps its own indexers.")
        val indexers = body["indexers"]?.list("indexers")?.mapIndexed { i, element ->
            val field = "indexers[$i]"
            val given = element.obj(field)
            given.only(field, "name", "apiKey", "url")
            val url = given.text("$field.url")?.trim()?.ifEmpty { null }
            if (url != null && !url.startsWith("http://") && !url.startsWith("https://")) throw Unusable("$field.url", "Give the address with http:// or https://.")
            IndexerSettings(
                name = given.text("$field.name")?.trim()?.ifEmpty { null } ?: throw Unusable("$field.name", "Name the indexer, as Prowlarr's list has it, or Generic Newznab with its url."),
                apiKey = given.text("$field.apiKey")?.trim()?.ifEmpty { null } ?: throw Unusable("$field.apiKey", "Give the indexer's API key, from your account page on its site."),
                url = url,
            )
        }?.distinctBy { it.name.lowercase() to it.url }

        val quick = body["quick"]?.obj("quick")?.entries?.associate { (key, value) ->
            val app = OwnApp.entries.firstOrNull { it.key == key } ?: throw Unusable("quick.$key", "Name sonarr, radarr or sabnzbd.")
            app to value.obj("quick.$key").entries.associate { (setting, given) -> setting to fieldsOf(app, setting, given, "quick.$key.$setting") }
        }.orEmpty().filterValues { it.isNotEmpty() }
        // A Quick setting given for the household's own app is their asking Relayarr to change it, as Allow on the page.
        val allowed = quick.filter { (app, settings) -> apps[app.key]?.mode == AppChoice.MINE && settings.keys.any { it != AppSettings.PROFILE } }.keys.map { it.key }.toSet()
        return Plan(username, password, name, apps, allowed, usenet, indexers, quick)
    }

    /** One Quick setting as the fields its form takes (`POST /settings/app/{app}/{setting}`). */
    private fun fieldsOf(app: OwnApp, setting: String, given: JsonElement, field: String): Map<String, String> = when (app) {
        OwnApp.SONARR, OwnApp.RADARR -> when {
            setting == AppSettings.PROFILE -> {
                val profile = if (given is JsonObject) given.also { it.only(field, "profile") }.text("$field.profile") else (given as? JsonPrimitive)?.takeIf { it.isString }?.content
                mapOf("profile" to (profile?.trim() ?: throw Unusable(field, "Give the profile's name, or \"\" for Automatic.")))
            }
            ArrSettings.Format.entries.any { it.key == setting } -> {
                val on = when {
                    given is JsonObject -> given.also { it.only(field, "choice") }.text("$field.choice")
                    given is JsonPrimitive && given.booleanOrNull != null && !given.isString -> if (given.booleanOrNull == true) "on" else "off"
                    else -> (given as? JsonPrimitive)?.content
                }
                if (on != "on" && on != "off") throw Unusable(field, "Give true or false (or \"on\" or \"off\").")
                mapOf("choice" to on)
            }
            else -> throw Unusable(field, "${app.title} has no Quick setting called $setting: ${(listOf(AppSettings.PROFILE) + ArrSettings.Format.entries.map { it.key }).joinToString()}.")
        }
        OwnApp.SABNZBD -> when (setting) {
            AppSettings.REMOVE_FAILED -> {
                val on = if (given is JsonObject) given.also { it.only(field, "on") }.flag("$field.on") else (given as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
                when (on) {
                    null -> throw Unusable(field, "Give true or false.")
                    true -> mapOf("on" to "on")
                    false -> mapOf()
                }
            }
            AppSettings.SPEED -> {
                val speed = given.obj(field)
                speed.only(field, "limit", "scheduled", "fullFrom", "fullUntil", "replace")
                val limit = speed["limit"]?.let { (it as? JsonPrimitive)?.takeIf { p -> !p.isString }?.doubleOrNull?.takeIf { l -> l > 0 } ?: throw Unusable("$field.limit", "Give the limit in MB/s, above 0, or leave it out for none.") }
                val scheduled = speed.flag("$field.scheduled") == true
                val from = speed.number("$field.fullFrom", HOURS)
                val until = speed.number("$field.fullUntil", HOURS)
                if (scheduled && (from == null || until == null)) throw Unusable(field, "A schedule needs fullFrom and fullUntil, the hours (0 to 23) it downloads at full speed.")
                buildMap {
                    limit?.let { put("limit", it.toString()) }
                    if (scheduled) {
                        put("scheduled", "on")
                        put("fullFrom", from.toString())
                        put("fullUntil", until.toString())
                    }
                    if (speed.flag("$field.replace") == true) put("replace", "on")
                }
            }
            else -> throw Unusable(field, "SABnzbd has no Quick setting called $setting: ${AppSettings.SPEED}, ${AppSettings.REMOVE_FAILED}.")
        }
        OwnApp.PROWLARR -> throw Unusable(field, "Prowlarr has no Quick settings.")
    }

    private fun JsonObject.only(field: String, vararg keys: String) {
        this.keys.firstOrNull { it !in keys }?.let { throw Unusable(if (field.isEmpty()) it else "$field.$it", "Relayarr doesn't know this field.") }
    }

    private fun JsonElement.obj(field: String): JsonObject = this as? JsonObject ?: throw Unusable(field, "Give an object here.")

    private fun JsonElement.list(field: String): JsonArray = this as? JsonArray ?: throw Unusable(field, "Give a list here.")

    private fun JsonObject.text(field: String): String? {
        val value = this[field.substringAfterLast('.')] ?: return null
        return (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw Unusable(field, "Give text here.")
    }

    private fun JsonObject.number(field: String, range: IntRange): Int? {
        val value = this[field.substringAfterLast('.')] ?: return null
        return (value as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull?.takeIf { it in range }
            ?: throw Unusable(field, "Give a whole number from ${range.first} to ${range.last}.")
    }

    private fun JsonObject.flag(field: String): Boolean? {
        val value = this[field.substringAfterLast('.')] ?: return null
        return (value as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull ?: throw Unusable(field, "Give true or false.")
    }

    private fun problem(status: HttpStatusCode, said: String, field: String? = null) = Answer(status, buildJsonObject {
        field?.let { put("field", it) }
        put("said", said)
    })

    companion object {
        private val log = LoggerFactory.getLogger(UnattendedSetup::class.java)
        private const val MAX_PORT = 65535
        private const val MAX_CONNECTIONS = 100
        private val HOURS = 0..23
    }
}
