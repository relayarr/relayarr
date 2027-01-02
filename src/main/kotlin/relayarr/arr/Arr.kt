package relayarr.arr

import org.slf4j.LoggerFactory

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import relayarr.protocol.Disk
import relayarr.protocol.Quality
import relayarr.source.PathMap
import java.net.URI
import java.time.Duration
import java.time.Instant
import kotlin.time.Duration as KDuration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** What Sonarr and Radarr have alike, through [client]: their disk, health, root folders and quality profiles. */
open class Arr(
    protected val client: ApiClient,
    protected val paths: PathMap,
    /** Where its new titles go, shared with its actions. */
    val newTitles: NewTitles = NewTitles(client, paths),
) {
    private val profiles = Kept(SETTINGS_FOR) {
        client.get("/api/v3/qualityprofile").arr().mapNotNull { p -> p["id"].int()?.let { id -> p["name"].str()?.let { Quality(id, it) } } }
    }

    /** Its quality profiles, read at most every few minutes. */
    suspend fun qualities(): List<Quality> = profiles.get()

    /** The quality profile with [id], by its name. */
    protected suspend fun quality(id: Int?): Quality? = id?.let { wanted -> runCatching { qualities() }.getOrNull()?.firstOrNull { it.id == wanted } }

    /** The disk new titles go on; null when the app reports none that is. */
    suspend fun disk(): Disk? = newTitles.drive()?.disk

    /** The app's name ("Sonarr"). */
    val appName: String get() = client.name

    /** Where the app answers, which says which app it is: a source pointed at another has other ids. */
    val appAddress: String get() = client.baseUrl.trimEnd('/')

    /** Its own health lines, in its own words, as last read: for Relayarr's log and page, never Couchdog. */
    @Volatile
    var ownLines: List<String> = emptyList()
        private set

    /**
     * What's wrong, in the household's words ([HealthWords]): the checks that matter, and its disk nearly full; it not
     * answering, or refusing the key, said so. Its own lines are kept ([ownLines]) and logged as they change.
     */
    suspend fun problems(): List<String> = try {
        // One deadline for the whole answer (health has 5 s in all, spec §6.5): what follows the app's health gets what's left.
        val started = TimeSource.Monotonic.markNow()
        val left = { (HEALTH_WITHIN - started.elapsedNow()).coerceAtLeast(KDuration.ZERO) }
        val checks = client.getWithin(HEALTH_WITHIN, "/api/v3/health").arr().filter { it["type"].str() in TROUBLE }
            .map { HealthWords.Check(it["source"].str(), it["type"].str(), it["message"].str()) }
        val lines = checks.mapNotNull { it.message }
        if (lines != ownLines) {
            ownLines = lines
            lines.forEach { log.info("{} says: {}", client.name, it) }
        }
        // The disk before the names: its being nearly full matters more than which titles a line names.
        val full = withinOrNull(left()) { newTitles.drive() }?.let(HealthWords::driveNearlyFull)
        val gone = checks.mapNotNull { it.source }.distinct().mapNotNull { source ->
            HealthWords.removedChecks[source]?.let { path -> source to goneTitles(path, left()) }
        }.toMap()
        HealthWords.of(client.name, checks, gone) + listOfNotNull(full)
    } catch (e: NotItsApi) {
        listOf("Something other than ${client.name} answered at its address.")
    } catch (e: ApiException) {
        // It answered, but refused: the key is wrong (or something in front of it asks for a sign-in).
        listOf(if (e.status in REFUSED) "${client.name} turned down Relayarr's key: check it on Relayarr's page." else "${client.name} isn't working as it should.")
    } catch (e: java.io.IOException) {
        listOf("${client.name} isn't answering.")
    }

    // The whole library, so kept a while (a removed title stays flagged until it's deleted), and a read that failed or ran
    // out of time isn't tried again for a while either, so a library too big to read in time costs one slow poll per wait.
    private val gone = java.util.concurrent.ConcurrentHashMap<String, Kept<List<String>>>()
    private val goneFailed = java.util.concurrent.ConcurrentHashMap<String, TimeSource.Monotonic.ValueTimeMark>()

    /**
     * The titles a removed check is about, from the app's list at [path] (its message is in its UI language, so the
     * names come from here), read [within] what's left of health's time: none when it can't be, which the sentence then
     * says without names.
     */
    private suspend fun goneTitles(path: String, within: KDuration): List<String> {
        if (goneFailed[path]?.let { it.elapsedNow() < GONE_RETRY } == true) return emptyList()
        val kept = gone.computeIfAbsent(path) {
            Kept(SETTINGS_FOR) { client.get(path).arr().filter { it["status"].str() == "deleted" }.mapNotNull { it["title"].str() } }
        }
        return withinOrNull(within) { kept.get() }?.also { goneFailed.remove(path) }
            ?: emptyList<String>().also { goneFailed[path] = TimeSource.Monotonic.markNow() }
    }

    /** [read] within [within], or null when it fails or runs out of time; a cancellation is passed on. */
    private suspend fun <T> withinOrNull(within: KDuration, read: suspend () -> T): T? = try {
        if (within <= KDuration.ZERO) null else kotlinx.coroutines.withTimeoutOrNull(within) { read() }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        null
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** Its root folders, in Couchdog's space. */
    suspend fun roots(): List<String> = client.get("/api/v3/rootfolder").arr().mapNotNull { it["path"].str()?.trimEnd('/')?.let(paths::toSpace) }

    /** The folders it uses, as last known: what Couchdog is told while the app isn't answering. */
    @Volatile
    private var lastFolders: List<String>? = null

    /** [roots], and the folder chosen for new titles where it isn't one yet. */
    suspend fun folders(): List<String>? {
        withinOrNull(HEALTH_WITHIN) { roots() }?.let { roots ->
            lastFolders = roots + listOfNotNull(newTitles.chosenInSpace).filter { chosen -> roots.none { PathMap.same(it, chosen) } }
        }
        return lastFolders
    }

    protected fun path(appPath: String?): String? = appPath?.takeIf { it.isNotBlank() }?.let(paths::toSpace)

    /**
     * Imports of the first copy since [since], from the apps' import history: an import that replaced a copy (its
     * file deleted for an upgrade, of the same [itemOf] within a few minutes) isn't one.
     */
    protected suspend fun firstImports(since: Instant, deleted: String, vararg include: Pair<String, Any?>, itemOf: (JsonElement) -> Int?): List<JsonElement> {
        val imports = client.get("/api/v3/history/since", "date" to since.toString(), "eventType" to IMPORTED, *include).arr()
        if (imports.isEmpty()) return imports
        // An upgrade's old file is deleted moments before the new one is imported: from a little before [since].
        val upgrades = client.get("/api/v3/history/since", "date" to since.minus(UPGRADE_WINDOW).toString(), "eventType" to deleted).arr()
            .filter { it["data"]["reason"].str() == UPGRADE }
            .mapNotNull { d -> itemOf(d)?.let { item -> instant(d["date"].str())?.let { item to it } } }
        return imports.filter { import ->
            val item = itemOf(import)
            val at = instant(import["date"].str())
            item == null || at == null || upgrades.none { (i, when_) -> i == item && Duration.between(when_, at).abs() <= UPGRADE_WINDOW }
        }
    }

    /** A 404 is "it hasn't got it". */
    protected suspend fun <T> orNull(read: suspend () -> T?): T? = try {
        read()
    } catch (e: ApiException) {
        if (e.status == NOT_FOUND) null else throw e
    }

    companion object {
        private val SETTINGS_FOR = 10.minutes

        /** How long a library list that couldn't be read in time isn't tried again. */
        private val GONE_RETRY = 2.minutes

        /** Inside Couchdog's 5 s for health (spec §6.5), so a slow app is said in the connector's own words. */
        private val log = LoggerFactory.getLogger(Arr::class.java)
        val HEALTH_WITHIN = 4.seconds
        private val REFUSED = setOf(401, 403)
        private const val NOT_FOUND = 404

        /** Their health check levels worth a look (the others: `ok`, `notice`). */
        private val TROUBLE = setOf("warning", "error")

        /** Their history event for a finished download moved into the library. */
        const val IMPORTED = "downloadFolderImported"

        /** Why a file deleted for a better copy was deleted, in their history. */
        private const val UPGRADE = "Upgrade"
        private val UPGRADE_WINDOW: Duration = Duration.ofMinutes(5)
    }
}

/** A value read at most every [every], shared by whoever asks meanwhile. */
class Kept<T>(private val every: KDuration, private val read: suspend () -> T) {
    private val lock = Mutex()
    private var value: T? = null
    private var at: TimeSource.Monotonic.ValueTimeMark? = null

    suspend fun get(): T = lock.withLock {
        val last = at
        @Suppress("UNCHECKED_CAST")
        if (last != null && last.elapsedNow() < every) return value as T
        read().also {
            value = it
            at = TimeSource.Monotonic.markNow()
        }
    }
}

/** The catalogues' ids the apps know, as the protocol names them (spec §4): only real ones, at least one or null. */
fun catalogueIds(tmdb: Int?, tvdb: Int?, imdb: String?): Map<String, String>? = buildMap {
    tmdb?.takeIf { it > 0 }?.let { put("tmdb", it.toString()) }
    tvdb?.takeIf { it > 0 }?.let { put("tvdb", it.toString()) }
    imdb?.takeIf { IMDB.matches(it) }?.let { put("imdb", it) }
}.takeIf { it.isNotEmpty() }

private val IMDB = Regex("^tt[0-9]+$")

/** Whether [ids] (asked for) and [has] (a title's) name the same title in any catalogue. */
fun sameTitle(ids: Map<String, String>, has: Map<String, String>): Boolean = ids.any { (k, v) -> has[k] == v }

private fun instant(text: String?): Instant? = text?.let { runCatching { Instant.parse(it) }.getOrNull() }

/**
 * An app's time as the protocol writes it (UTC, `Z`, to the millisecond: the apps write ten-millionths, Couchdog keys
 * an import's `at` by the millisecond); null when unset (they write year 1 for none). Every time Relayarr gives
 * (an `imported` event's, `GET imports`') goes through this, so the same record always reads the same.
 */
fun time(text: String?): String? = text?.let { runCatching { Instant.parse(it) }.getOrNull() }?.takeIf { it.isAfter(EARLIEST) }
    ?.truncatedTo(java.time.temporal.ChronoUnit.MILLIS)?.toString()

/** An app's date or time as a date (`YYYY-MM-DD`). */
fun date(text: String?): String? = text?.takeIf { it.length >= DATE_LENGTH }?.take(DATE_LENGTH)?.takeIf { DATE.matches(it) && !it.startsWith("0001") }

/** An address the protocol takes for a picture: http or https, and a real URI. */
fun url(text: String?): String? = text?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
    ?.takeIf { runCatching { URI(it) }.isSuccess }

/** An item's picture of [type] (`poster`, `fanart`, `screenshot`): its address where it's kept (TheTVDB, TMDB). */
fun image(item: JsonElement?, type: String): String? =
    url(item["images"].arr().firstOrNull { it["coverType"].str() == type }?.get("remoteUrl").str())

private const val DATE_LENGTH = 10
private val DATE = Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}$")
private val EARLIEST = Instant.parse("1900-01-01T00:00:00Z")
