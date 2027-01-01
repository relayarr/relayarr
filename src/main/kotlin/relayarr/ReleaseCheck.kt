package relayarr

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import relayarr.apps.OwnApps
import relayarr.protocol.ProtocolJson
import relayarr.update.UpdateList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/**
 * Relayarr's own releases: its update list (`relayarr.json` on the latest release of [repo] on GitHub, [UpdateList]),
 * looked at once a day with no account and nothing about the household sent: one anonymous request, saying only that
 * it's Relayarr and which version (`User-Agent: Relayarr/<version>`). What it last heard is [latest]; one newer than
 * this one ([code], else [version]) is [newer], said on Relayarr's page and in its sources' health with the release's
 * link. Looking fetches nothing else: updating is [relayarr.update.SelfUpdate]'s. Off while [enabled] says so (a
 * setting on its page, or `RELAYARR_RELEASE_CHECK=off`).
 */
class ReleaseCheck(
    private val http: HttpClient,
    val version: String,
    private val enabled: () -> Boolean,
    private val repo: String = REPO,
    private val every: Duration = 24.hours,
    /** This version's code, when its build says one: compared before [version]. */
    val code: Int? = null,
    /** The update list's address, when not [repo]'s latest release's (the launcher's `LAUNCHER_RELEASES`, a test's). */
    listUrl: String? = null,
) {
    private val listAt: String = listUrl?.takeIf { it.isNotBlank() }?.let { given ->
        given.takeIf { runCatching { java.net.URI(it).let { uri -> uri.scheme in setOf("http", "https") && uri.rawAuthority != null } }.getOrDefault(false) }
            ?: null.also { log.warn("LAUNCHER_RELEASES isn't an http or https address ({}): Relayarr reads its releases on GitHub", given) }
    } ?: "https://github.com/$repo/releases/latest/download/$LIST"
    data class Release(val version: String, val url: String)

    /** How many times the list has been read (or found not published): a later read than one that failed. */
    @Volatile
    var reads: Long = 0
        private set

    /** The update list as last heard, or null before it has (or while none is published). */
    @Volatile
    var latest: UpdateList? = null
        private set

    /** The latest release, while it's newer than this one and looking for releases is on. */
    val newer: Release?
        get() = latest?.takeIf { enabled() && isNewer(it) }?.let { Release(it.versionName, pageOf(it.versionName)) }

    /**
     * Whether [list]'s release is newer than this one: by code when this is a release's build (or one counted from
     * its commits), else by version.
     */
    fun isNewer(list: UpdateList): Boolean = when {
        code != null && code > 0 -> list.versionCode > code
        version == UNKNOWN -> false
        else -> OwnApps.compareVersions(list.versionName, version) > 0
    }

    /** Where the update list's paths are: its bundle's `path` is on the list's own host. */
    val base: String = java.net.URI(listAt).let { "${it.scheme}://${it.rawAuthority}" }

    /** Whether it was on when last asked, so only turning it on or off looks again at once ([settingsChanged]). */
    private val wasOn = java.util.concurrent.atomic.AtomicBoolean(enabled())

    /** Looks once, while it's on: [latest] is what the list says, or null when there's none. */
    suspend fun look() {
        if (!enabled()) {
            latest = null
            return
        }
        when (val heard = read()) {
            is Heard.List -> {
                latest = heard.list
                newer?.let { log.info("Relayarr {} is out (this is {}): {}", it.version, version, it.url) }
            }
            Heard.None -> latest = null
            is Heard.Failed -> log.info("Couldn't look for Relayarr's releases ({}): looking again in {}", heard.why, every)
        }
    }

    sealed interface Heard {
        data class List(val list: UpdateList) : Heard
        data object None : Heard
        data class Failed(val why: String) : Heard
    }

    /**
     * Reads the update list now, whether or not looking is on (an update asked for reads it afresh), keeping what it
     * heard in [latest].
     */
    suspend fun read(): Heard = try {
        val response = http.get(listAt) {
            header("User-Agent", "Relayarr/$version")
            header("Accept", "application/json")
        }
        when (response.status) {
            // None yet, or none to be seen: nothing to say.
            HttpStatusCode.NotFound -> Heard.None.also { reads++ }
            HttpStatusCode.OK -> Heard.List(ProtocolJson.decodeFromString(UpdateList.serializer(), response.bodyAsText())).also {
                latest = it.list
                reads++
            }
            else -> Heard.Failed("GitHub answered ${response.status.value}")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Heard.Failed(e.message ?: e::class.simpleName.orEmpty())
    }

    /** Relayarr's settings changed: turned on or off, it looks at once (not tomorrow); any other change asks nothing. */
    suspend fun settingsChanged() {
        val on = enabled()
        if (wasOn.getAndSet(on) != on) look()
    }

    /** Looks now, then once every [every], while [scope] lasts. */
    fun start(scope: CoroutineScope): Job = scope.launch {
        while (true) {
            look()
            delay(every)
        }
    }

    /** The line for its sources' health and its page, while there's a newer release. */
    fun said(): String? = newer?.let { "Relayarr ${it.version} is out (this is $version): ${it.url}" }

    private fun pageOf(version: String) = "https://github.com/$repo/releases/tag/v$version"

    companion object {
        private val log = LoggerFactory.getLogger(ReleaseCheck::class.java)
        const val REPO = "relayarr/relayarr"
        const val UNKNOWN = "dev"

        /** Where a person downloads the newest Windows Setup: an address that never changes (release.yml). */
        const val WINDOWS_SETUP = "https://github.com/$REPO/releases/latest/download/Relayarr-Setup.exe"

        /** The update list's name among each release's files. */
        const val LIST = "relayarr.json"

        private val properties: java.util.Properties by lazy {
            java.util.Properties().apply {
                ReleaseCheck::class.java.getResourceAsStream("/relayarr.properties")?.use { load(it) }
            }
        }

        /** This Relayarr's version, as its build put it in `relayarr.properties`, else [UNKNOWN] (never said to be old). */
        val thisVersion: String by lazy {
            properties.getProperty("version")?.takeIf { it.isNotBlank() && !it.contains("$") && it != "unspecified" } ?: UNKNOWN
        }

        /**
         * This Relayarr's version code, as its build put it there: a release's (`-Prelayarr.code`), or 0 for any other
         * build, which compares by version instead.
         */
        val thisCode: Int? by lazy { properties.getProperty("code")?.trim()?.toIntOrNull() }
    }
}
