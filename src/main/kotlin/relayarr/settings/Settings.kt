package relayarr.settings

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import relayarr.apps.OwnApp
import relayarr.protocol.ProtocolJson
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * What's set on Relayarr's own page, kept in `settings.json` in its data folder (owner-only: it holds keys and
 * passwords): its [name], the [account] that signs in, each app's [apps] choice, the household's Usenet [usenet]
 * provider and [indexers]. Each setting given here wins over the same one in Relayarr's environment, which is only
 * where things start (the installer's findings, an older `.env`).
 */
@Serializable
data class Settings(
    val name: String? = null,
    val account: Account? = null,
    val apps: Map<String, AppChoice> = emptyMap(),
    val usenet: UsenetSettings? = null,
    val indexers: List<IndexerSettings>? = null,
    /** Whether Relayarr looks for its own new releases once a day ([relayarr.ReleaseCheck]); null as its environment says. */
    val releaseCheck: Boolean? = null,
    /**
     * Whether the first run's steps are finished: false from making the account until Done on its last step. Null
     * for a Relayarr set up before there were steps, which counts as finished.
     */
    val firstRunDone: Boolean? = null,
    /** The household's own apps (by key) whose settings Relayarr may change from its page: each allowed once, there. */
    val allowed: Set<String> = emptySet(),
    /** How `POST /setup.json` set Relayarr up, when it did. */
    val unattended: Unattended? = null,
) {
    /** Whether the page still walks through the first run's steps. */
    val inFirstRun: Boolean get() = firstRunDone == false

    /** The environment these settings stand for, laid over Relayarr's own ([env]): what [relayarr.Config] reads. */
    fun asEnv(env: Map<String, String>): Map<String, String> = buildMap {
        putAll(env)
        name?.let { put("RELAYARR_NAME", it) }
        if (apps.isNotEmpty()) {
            val run = OwnApp.parse(env["RELAYARR_RUN"]).toMutableSet()
            for (app in OwnApp.entries) {
                val choice = apps[app.key] ?: continue
                when (choice.mode) {
                    AppChoice.OWN -> {
                        run += app
                        put("${app.name}_URL", "")
                        put("${app.name}_API_KEY", "")
                        relayarr.Config.PROFILE_SETTING[app.name]?.let { setting -> choice.profile?.let { put(setting, it) } }
                    }
                    AppChoice.MINE -> {
                        run -= app
                        put("${app.name}_URL", choice.url.orEmpty())
                        put("${app.name}_API_KEY", choice.apiKey.orEmpty())
                        // "" is the page's Automatic, winning over the environment's name too.
                        relayarr.Config.PROFILE_SETTING[app.name]?.let { setting -> choice.profile?.let { put(setting, it) } }
                        relayarr.Config.FOLDER_SETTING[app.name]?.let { setting -> choice.folder?.let { put(setting, it) } }
                    }
                    else -> {
                        run -= app
                        put("${app.name}_URL", "")
                        put("${app.name}_API_KEY", "")
                    }
                }
            }
            put("RELAYARR_RUN", run.joinToString(",") { it.key })
        }
        usenet?.let { u ->
            put("USENET_HOST", u.host)
            put("USENET_PORT", u.port.toString())
            put("USENET_SSL", u.ssl.toString())
            put("USENET_USERNAME", u.username.orEmpty())
            put("USENET_PASSWORD", u.password.orEmpty())
            put("USENET_CONNECTIONS", u.connections.toString())
        }
        indexers?.let { list ->
            // One still waiting for its key isn't given to Prowlarr.
            put("RELAYARR_INDEXERS", ProtocolJson.encodeToString(ListSerializer(IndexerSettings.serializer()), list.filter { it.apiKey.isNotBlank() }))
            put("INDEXER", "")
        }
    }

    companion object {
        /** At most this long, as Couchdog shows it. */
        const val NAME_MAX = 40
    }
}

/**
 * The one account that signs in to Relayarr's page: its [username], and its password as PBKDF2 ([salt], [hash]);
 * [sessions] are those signed in now, each kept as its token's SHA-256 with when it ends. Setting a new password (on
 * the page, or with `relayarr reset-password`) signs everyone out.
 */
@Serializable
data class Account(val username: String, val salt: String, val hash: String, val sessions: List<Session> = emptyList()) {
    fun matches(password: String): Boolean = MessageDigest.isEqual(Passwords.hash(password, salt).toByteArray(), hash.toByteArray())

    companion object {
        fun of(username: String, password: String): Account {
            val salt = Passwords.salt()
            return Account(username.trim(), salt, Passwords.hash(password, salt))
        }
    }
}

@Serializable
data class Session(val tokenHash: String, val until: String)

/**
 * What `POST /setup.json` made the account with: its body's [hash] (as a password's, with its own [salt], as the body
 * holds passwords) and the [answer] it gave, so the same body sent again is answered the same.
 */
@Serializable
data class Unattended(val salt: String, val hash: String, val answer: JsonObject) {
    fun matches(body: String): Boolean = MessageDigest.isEqual(Passwords.hash(body, salt).toByteArray(), hash.toByteArray())

    companion object {
        fun of(body: String, answer: JsonObject): Unattended {
            val salt = Passwords.salt()
            return Unattended(salt, Passwords.hash(body, salt), answer)
        }
    }
}

/**
 * How Relayarr gets one app: [OWN] (it runs it), [MINE] (the household's, at [url] with [apiKey]) or [NONE]. Sonarr's
 * and Radarr's [profile] is the quality profile, by name, for what Relayarr adds: in theirs, "" for Automatic (the one
 * most of their titles use); in Relayarr's own, one of Relayarr's two or one the household made there, "" for
 * Relayarr's 1080p one; null when never chosen on the page (as the environment says). [folder] is which of theirs new
 * titles go in, as the app writes it; null for its first.
 */
@Serializable
data class AppChoice(val mode: String, val url: String? = null, val apiKey: String? = null, val profile: String? = null, val folder: String? = null) {
    companion object {
        const val OWN = "own"
        const val MINE = "mine"
        const val NONE = "none"
    }
}

@Serializable
data class UsenetSettings(
    val host: String,
    val port: Int = relayarr.setup.Usenet.DEFAULT_PORT,
    val ssl: Boolean = true,
    val username: String? = null,
    val password: String? = null,
    val connections: Int = relayarr.setup.Usenet.DEFAULT_CONNECTIONS,
)

/** One indexer: [name] as Prowlarr's own list has it ("NZBgeek", or "Generic Newznab" with its [url]), and its key. */
@Serializable
data class IndexerSettings(val name: String, val apiKey: String, val url: String? = null)

/**
 * Passwords as PBKDF2 (HMAC-SHA256), with a salt of their own. Any password that isn't empty (Relayarr is
 * on the household's own network, and the length is the household's to choose).
 */
object Passwords {
    private const val ITERATIONS = 210_000
    private const val BITS = 256
    private const val SALT_BYTES = 16
    private val random = SecureRandom()

    fun salt(): String = ByteArray(SALT_BYTES).also(random::nextBytes).let { Base64.getEncoder().encodeToString(it) }

    fun hash(password: String, salt: String): String {
        val spec = PBEKeySpec(password.toCharArray(), Base64.getDecoder().decode(salt), ITERATIONS, BITS)
        return Base64.getEncoder().encodeToString(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded)
    }

    const val EMPTY = "Enter a password."
    const val MISMATCH = "The two passwords aren't the same."

    /** Why [password] won't do ([EMPTY] or [MISMATCH]), or null. */
    fun problem(password: String, confirmation: String? = password): String? = when {
        password.isEmpty() -> EMPTY
        confirmation != null && password != confirmation -> MISMATCH
        else -> null
    }

    fun token(): String = ByteArray(32).also(random::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

    fun sha256(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
}

/**
 * [Settings] in `settings.json` in [folder]: written whole beside the old one and moved into place, readable by its
 * owner alone. Read again when the file changes (`relayarr reset-password`, run beside the running Relayarr, writes it);
 * [onChange] is told each time they do.
 */
class SettingsStore(private val folder: Path, private val clock: Clock = Clock.systemUTC()) {
    private val file = folder.resolve("settings.json")
    @Volatile private var loaded: Pair<Long, Settings>? = null

    @Volatile
    var onChange: (Settings) -> Unit = {}

    /** The settings now, read again if the file changed since. */
    @Synchronized
    fun get(): Settings {
        val stamp = if (Files.exists(file)) Files.getLastModifiedTime(file).toMillis() else 0L
        loaded?.let { (at, settings) -> if (at == stamp) return settings }
        val settings = if (stamp == 0L) Settings() else try {
            ProtocolJson.decodeFromString(Settings.serializer(), Files.readString(file))
        } catch (e: Exception) {
            throw IllegalStateException("$file can't be read (${e.message}): fix or remove it", e)
        }
        val changed = loaded != null && loaded?.second?.withoutSessions() != settings.withoutSessions()
        loaded = stamp to settings
        if (changed) onChange(settings)
        return settings
    }

    private fun Settings.withoutSessions() = copy(account = account?.copy(sessions = emptyList()))

    /** Changes the settings with [change], keeps them, and tells [onChange] when they changed (sessions aside). */
    fun update(change: (Settings) -> Settings): Settings {
        val (before, after) = synchronized(this) {
            val before = get()
            val after = change(before)
            if (after != before) {
                save(after)
                loaded = Files.getLastModifiedTime(file).toMillis() to after
            }
            before to after
        }
        // Signing in or out changes only the sessions: nothing Relayarr runs on.
        if (after.withoutSessions() != before.withoutSessions()) onChange(after)
        return after
    }

    /** Signs in: a new session's token (kept as its hash, for [SESSION_LASTS]). */
    fun newSession(): String {
        val token = Passwords.token()
        val until = clock.instant().plus(SESSION_LASTS).toString()
        update { s -> s.copy(account = s.account?.let { a -> a.copy(sessions = a.sessions.filter(::live) + Session(Passwords.sha256(token), until)) }) }
        return token
    }

    fun signedIn(token: String?): Boolean = live(Passwords.sha256(token ?: return false))

    /** Whether the session whose token's hash is [hash] is signed in still. */
    fun live(hash: String): Boolean {
        val account = get().account ?: return false
        return account.sessions.any { MessageDigest.isEqual(it.tokenHash.toByteArray(), hash.toByteArray()) && live(it) }
    }

    fun signOut(token: String?) {
        val hash = token?.let(Passwords::sha256) ?: return
        update { s -> s.copy(account = s.account?.let { a -> a.copy(sessions = a.sessions.filter { it.tokenHash != hash }) }) }
    }

    private fun live(session: Session) = runCatching { Instant.parse(session.until) }.getOrNull()?.isAfter(clock.instant()) == true

    private fun save(settings: Settings) {
        Files.createDirectories(folder)
        val temp = folder.resolve("settings.json.new")
        Files.deleteIfExists(temp)
        val ownerOnly = runCatching { PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")) }.getOrNull()
        if (ownerOnly == null || runCatching { Files.createFile(temp, ownerOnly) }.isFailure) Files.createFile(temp)
        val written = keepUnknown(runCatching { ProtocolJson.parseToJsonElement(Files.readString(file)) }.getOrNull(),
            ProtocolJson.encodeToJsonElement(Settings.serializer(), settings), Settings.serializer().descriptor)
        Files.writeString(temp, written.toString())
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
    }

    companion object {
        val SESSION_LASTS: Duration = Duration.ofDays(30)

        /**
         * [new] as written, with what [old] holds that this version doesn't know (a newer Relayarr's settings) kept, in
         * each object this version knows too: so an older Relayarr writing the file (Windows' Start menu Reset password
         * runs the one Setup installed, which the service may have updated itself past) never drops a newer one's.
         */
        @OptIn(ExperimentalSerializationApi::class)
        internal fun keepUnknown(old: JsonElement?, new: JsonElement, descriptor: SerialDescriptor): JsonElement {
            if (old !is JsonObject || new !is JsonObject || descriptor.kind != StructureKind.CLASS) return new
            val known = (0 until descriptor.elementsCount).associate { descriptor.getElementName(it) to descriptor.getElementDescriptor(it) }
            return JsonObject(buildMap {
                for ((key, value) in old) if (key !in known) put(key, value)
                for ((key, value) in new) put(key, known[key]?.let { keepUnknown(old[key], value, it) } ?: value)
            })
        }
    }
}
