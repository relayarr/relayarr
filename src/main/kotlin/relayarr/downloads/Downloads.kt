package relayarr.downloads

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonElement
import relayarr.arr.ApiClient
import relayarr.arr.ApiException
import relayarr.arr.arr
import relayarr.arr.bool
import relayarr.arr.catalogueIds
import relayarr.arr.double
import relayarr.arr.get
import relayarr.arr.image
import relayarr.arr.int
import relayarr.arr.downloadOf
import relayarr.arr.itemIdOf
import relayarr.arr.queueRecords
import relayarr.arr.str
import relayarr.protocol.Card
import relayarr.protocol.DownloadRef
import relayarr.protocol.DownloadStatus
import relayarr.protocol.EpisodeNumber
import relayarr.protocol.QueueItem
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/*
 * Where a source's downloads stand (the `downloads` piece, spec §6.3), from Sonarr's or Radarr's queue and history and
 * SABnzbd's own queue. Moved from Couchdog's ArrDownloads, where it was tried; told up to on disk, never ready, which is
 * Couchdog's to say.
 *
 * Progress comes from SABnzbd itself: Sonarr and Radarr ask it only once a minute, so their queue lags a fast download.
 * Which SABnzbd jobs belong to a card comes from their history (a grab is recorded the moment it happens; their job
 * id is SABnzbd's); a job they've imported or failed is over. Their queue still says when it's being imported and
 * what's wrong when it's stuck.
 */

/** SABnzbd, the download client Sonarr and Radarr hand their downloads to, as the cards read it. */
class Sabnzbd(private val client: ApiClient, private val apiKey: String) {
    /**
     * Its jobs: downloading or waiting, and finished ones (being unpacked, or done). [paused] is whether all of SABnzbd
     * is paused; null when it didn't answer.
     */
    class Jobs(
        val queued: Map<String, JsonElement> = emptyMap(),
        val finished: Map<String, JsonElement> = emptyMap(),
        val paused: Boolean? = null,
    ) {
        /** Whether it's in the middle of something: what's paused can wait for as long as it likes. */
        val busy get() = paused != true && queued.values.any { it["status"].str() != "Paused" } || finished.values.any { it["status"].str() !in setOf("Completed", "Failed") }
    }

    /** Its queue alone, by job id, with nothing [finished][Jobs.finished]; null when it doesn't answer. */
    suspend fun queue(): Jobs? = try {
        val queue = client.form("/api", "mode" to "queue", "limit" to LIMIT, "output" to "json", "apikey" to apiKey)["queue"]
        Jobs(queued = queue["slots"].arr().associateBy { it["nzo_id"].str().orEmpty() }, paused = queue["paused"].bool() == true)
    } catch (e: ApiException) {
        null
    } catch (e: java.io.IOException) {
        null
    }

    /** Its queue and history; without SABnzbd (down, or slow), none, and the cards go by Sonarr's or Radarr's queue. */
    suspend fun jobs(): Jobs = try {
        coroutineScope {
            // Its key in a form, never in an address an error could show.
            val queue = async { client.form("/api", "mode" to "queue", "limit" to LIMIT, "output" to "json", "apikey" to apiKey) }
            val history = async { client.form("/api", "mode" to "history", "limit" to LIMIT, "output" to "json", "apikey" to apiKey) }
            val queued = queue.await()["queue"]
            Jobs(
                queued = queued["slots"].arr().associateBy { it["nzo_id"].str().orEmpty() },
                finished = history.await()["history"]["slots"].arr().associateBy { it["nzo_id"].str().orEmpty() },
                paused = queued["paused"].bool() == true,
            )
        }
    } catch (e: ApiException) {
        Jobs()
    } catch (e: java.io.IOException) {
        Jobs()
    }

    private companion object {
        const val LIMIT = 100
    }
}

/** Where a source's downloads stand, as the `downloads` piece's calls ask it. */
interface Downloads {
    suspend fun status(refs: List<DownloadRef>): List<DownloadStatus>

    /** [statuses] with their progress brought up to date, cheaply; anything that can't be is as it was. */
    suspend fun progress(statuses: List<DownloadStatus>): List<DownloadStatus>

    /** [ref] with its title's name and poster as they are now. */
    suspend fun describe(ref: DownloadRef): DownloadRef

    /** What a card shows of a title; null when there's no such title. */
    suspend fun card(title: Int): Card?
}

/** What Sonarr's and Radarr's cards share: following SABnzbd's jobs, and the state. */
abstract class ArrDownloads(
    protected val arr: ApiClient,
    private val sab: Sabnzbd?,
    protected val clock: Clock,
) : Downloads {
    /** A card, whatever name and poster it was sent with. */
    protected data class Card(val title: Int, val seasons: List<Int>, val episodes: List<Int>)

    protected val DownloadRef.card get() = Card(title, seasons, episodes)

    /** Each card's SABnzbd jobs as of its last [status], so [progress] can follow them with one request. */
    private val jobsOf = ConcurrentHashMap<Card, Set<String>>()

    /** Each show card's episodes as shares of its progress, as of its last [status]. */
    private val sharesOf = ConcurrentHashMap<Card, Shares>()

    /** Sonarr's or Radarr's address of [id]'s series or movie. */
    protected abstract fun itemPath(id: Int): String

    /** The episodes a queue record is for; none for a film. */
    protected open fun episodesOf(record: JsonElement): List<EpisodeNumber> = emptyList()

    /** Whether a queue record is of [ref]'s series or movie. */
    protected abstract fun ofTitle(ref: DownloadRef, record: JsonElement): Boolean

    /** One card's status, given its app's [queue] and SABnzbd's [sab] jobs. */
    protected abstract suspend fun one(ref: DownloadRef, queue: List<JsonElement>, sab: Sabnzbd.Jobs): DownloadStatus

    /** Sonarr's or Radarr's queue, for this check's cards. */
    protected abstract suspend fun queue(): List<JsonElement>

    override suspend fun status(refs: List<DownloadRef>): List<DownloadStatus> = coroutineScope {
        if (refs.isEmpty()) return@coroutineScope emptyList()
        val queue = async { queue() }
        val jobs = async { sab?.jobs() ?: Sabnzbd.Jobs() }
        refs.map { ref -> async { one(ref, queue.await(), jobs.await()) } }.awaitAll()
    }

    /**
     * A show card's progress counted by episode, so it never jumps about: of [total] aired episodes, [done] are on disk
     * or downloaded (each a whole share), and the rest of what's under way is [jobs]: SABnzbd's jobs still in its queue,
     * each with how many of the card's episodes it carries and how far along it was then.
     */
    protected data class Shares(val total: Int, val done: Int, val jobs: Map<String, Job>) {
        data class Job(val episodes: Int, val fraction: Double)

        fun progress(now: (String) -> Double?): Double =
            ((done + jobs.entries.sumOf { (id, job) -> (now(id) ?: job.fraction) * job.episodes }) / total).coerceIn(0.0, 1.0)
    }

    /**
     * One request to SABnzbd, as often as Couchdog asks: no queue items, which it may leave out (spec §6.3) and Couchdog
     * reads from [status] alone, so no request to the app's queue either.
     */
    override suspend fun progress(statuses: List<DownloadStatus>): List<DownloadStatus> {
        val sent = statuses.map { it.copy(items = null) }
        if (sab == null || sent.all { jobsOf[it.ref.card].isNullOrEmpty() }) return sent
        val queue = sab.queue() ?: return sent
        return sent.map { status ->
            val queued = jobsOf[status.ref.card].orEmpty().mapNotNull { queue.queued[it] }
            if (queued.isEmpty()) return@map status
            status.withSabnzbd(queued, queue.paused == true).copy(progress = sharesOf[status.ref.card]?.progress { job -> queue.queued[job]?.let(::fraction) })
        }
    }

    /** Every record in [queue] of the downloads of [active]: all of each download's records, whichever episodes [ref] is about. */
    private fun behind(ref: DownloadRef, active: List<JsonElement>, queue: List<JsonElement>): List<JsonElement> {
        val downloads = active.map(::downloadOf).toSet()
        return queue.filter { ofTitle(ref, it) && downloadOf(it) in downloads }
    }

    /**
     * The queue items behind a status (spec §6.3), from every queue record of its downloads ([records]): each download
     * is one item, however many records the app keeps for it, named by [itemIdOf] as a `stuck` event names it.
     */
    private fun items(records: List<JsonElement>, sab: Sabnzbd.Jobs): List<QueueItem>? {
        val items = records.filter { it["id"].int() != null }.groupBy(::downloadOf).values.map { download ->
            val first = download.minBy { it["id"].int()!! }
            QueueItem(
                id = itemIdOf(download)!!,
                name = first["title"].str()?.takeIf { it.isNotBlank() },
                episodes = download.flatMap(::episodesOf).distinct().sortedWith(compareBy({ it.season }, { it.number })).takeIf { it.isNotEmpty() },
                paused = paused(first, sab),
                problem = problemOf(download),
            )
        }
        return items.sortedBy { it.id }.takeIf { it.isNotEmpty() }
    }

    /**
     * Whether a download is paused, by anyone: its SABnzbd job, or all of SABnzbd. Without SABnzbd's answer, the app's
     * own word for it, which it reads from SABnzbd about once a minute; null when neither says.
     */
    private fun paused(record: JsonElement, sab: Sabnzbd.Jobs): Boolean? {
        val job = record["downloadId"].str()?.let { sab.queued[it] }
        return when {
            sab.paused == true -> true
            job != null -> job["status"].str() == SAB_PAUSED
            sab.paused == false -> false
            else -> record["status"].str()?.let { it == "paused" }
        }
    }

    /** What the app says is wrong with these queue records, when it says they're in trouble. */
    private fun problemOf(records: List<JsonElement>): String? = records
        .filter { it["trackedDownloadStatus"].str() in TROUBLE }
        .flatMap { r -> r["statusMessages"].arr().flatMap { it["messages"].arr().mapNotNull { m -> m.str() } } }
        .firstOrNull { it.isNotBlank() }

    protected suspend fun readQueue(vararg extra: Pair<String, Any?>): List<JsonElement> =
        queueRecords { page, size -> arr.get("/api/v3/queue", "page" to page, "pageSize" to size, *extra) }

    /** When the latest of these history records says a download failed: the app then tries another copy at once. */
    protected fun lastFailure(history: List<JsonElement>): Instant? = history
        .filter { it["eventType"].str() == "downloadFailed" }
        .mapNotNull { r -> r["date"].str()?.let { runCatching { Instant.parse(it) }.getOrNull() } }
        .maxOrNull()

    protected fun shares(ref: DownloadRef, shares: Shares?) {
        if (shares == null) sharesOf.remove(ref.card) else sharesOf[ref.card] = shares
    }

    /** Still looking: when it last searched for what's missing ([searchTimes]), for the card to say. */
    protected fun DownloadStatus.searched(searchTimes: List<String>): DownloadStatus {
        if (state != SEARCHING) return this
        return copy(lastSearchedAt = searchTimes.mapNotNull { runCatching { Instant.parse(it) }.getOrNull() }.maxOrNull()?.toString())
    }

    /**
     * Its state and progress, from its SABnzbd [jobs] and the app's queue ([active]). Being imported beats downloading
     * beats waiting. With nothing under way: on disk, still looked for ([wanted]), or stopped.
     */
    protected fun DownloadStatus.following(
        active: List<JsonElement>,
        queue: List<JsonElement>,
        sab: Sabnzbd.Jobs,
        jobs: Set<String>,
        done: Boolean,
        wanted: Boolean,
        failedAt: Instant?,
    ): DownloadStatus {
        jobsOf[ref.card] = jobs
        val queued = jobs.mapNotNull { sab.queued[it] }
        val downloading = queued.filter(::downloading)
        // Finished in SABnzbd but not imported yet: being unpacked, or waiting for the app to pick it up.
        val unpacking = jobs.mapNotNull { sab.finished[it] }.filter { it["status"].str() != SAB_FAILED }
        val problem = problemOf(active)
        // A copy failed moments ago and nothing else is under way: the app is already grabbing another.
        val retrying = queued.isEmpty() && unpacking.isEmpty() && active.isEmpty() && !done && wanted &&
            failedAt != null && Duration.between(failedAt, clock.instant()) < RETRYING_FOR
        val state = when {
            active.any { it["trackedDownloadState"].str() in IMPORTING_STATES } -> IMPORTING
            downloading.isNotEmpty() -> DOWNLOADING
            queued.isNotEmpty() -> QUEUED
            unpacking.isNotEmpty() && !done -> IMPORTING
            active.any(::begun) -> DOWNLOADING
            active.isNotEmpty() -> QUEUED
            done -> ON_DISK
            retrying -> QUEUED
            wanted -> SEARCHING
            else -> STOPPED
        }
        val withState = copy(state = state, problem = problem, retrying = retrying, items = items(behind(ref, active, queue), sab))
        return when {
            queued.isNotEmpty() -> withState.withSabnzbd(queued, sab.paused == true, keepState = true)
            // Each download once: Sonarr gives each of a pack's records the whole pack's size.
            active.isNotEmpty() -> withState.copy(
                sizeBytes = active.distinctBy(::downloadOf).sumOf { it["size"].double() ?: 0.0 }.toLong().takeIf { it > 0 },
                leftBytes = active.distinctBy(::downloadOf).sumOf { it["sizeleft"].double() ?: 0.0 }.toLong(),
                secondsLeft = active.takeIf { records -> records.none { it["status"].str() == "paused" } }
                    ?.mapNotNull { seconds(it["timeleft"].str()) }?.maxOrNull()?.takeIf { it <= BELIEVABLE_WAIT },
            )
            else -> withState
        }
    }

    /**
     * Its progress from SABnzbd's own figures (in MB) for its [queued] jobs ([allPaused]: all of SABnzbd is paused); and
     * whether it's downloading or waiting, unless [keepState]. With a job paused, its time left is left out: it won't
     * finish while paused (SABnzbd says 0 for it).
     */
    private fun DownloadStatus.withSabnzbd(queued: List<JsonElement>, allPaused: Boolean, keepState: Boolean = false): DownloadStatus = copy(
        state = when {
            keepState -> state
            queued.any(::downloading) -> DOWNLOADING
            else -> QUEUED
        },
        sizeBytes = queued.sumOf { it["mb"].double() ?: 0.0 }.times(BYTES_PER_MB).toLong().takeIf { it > 0 },
        leftBytes = queued.sumOf { it["mbleft"].double() ?: 0.0 }.times(BYTES_PER_MB).toLong(),
        secondsLeft = queued.takeUnless { allPaused || it.any { job -> job["status"].str() == SAB_PAUSED } }
            ?.mapNotNull { seconds(it["timeleft"].str()) }?.maxOrNull()?.takeIf { it <= BELIEVABLE_WAIT },
    )

    /**
     * Whether a SABnzbd job is downloading: once part of it is, paused or not, as a download's state stays what it was
     * while it's paused (spec §6.3). Not by its status: SABnzbd calls every job it isn't holding "Downloading", those
     * waiting their turn too, and "Queued" while all of it is paused.
     */
    private fun downloading(job: JsonElement): Boolean = fraction(job) > 0

    /**
     * Whether an app's queue record is downloading (SABnzbd unread): once part of it is, paused or not, as [downloading]
     * has it for a SABnzbd job; by the app's word only while it doesn't say the size. Never one that failed or that it
     * ignores, which it may keep in its queue with nothing left.
     */
    private fun begun(record: JsonElement): Boolean {
        if (record["status"].str() == "failed" || record["trackedDownloadState"].str().let { it != null && it != "downloading" }) return false
        val size = record["size"].double()?.takeIf { it > 0 } ?: return record["status"].str() == "downloading"
        return (record["sizeleft"].double() ?: size) < size
    }

    /** How much of a SABnzbd job is downloaded, 0–1 (0 when it doesn't say its size). */
    protected fun fraction(job: JsonElement): Double {
        val mb = job["mb"].double()?.takeIf { it > 0 } ?: return 0.0
        return ((mb - (job["mbleft"].double() ?: mb)) / mb).coerceIn(0.0, 1.0)
    }

    /** What a deleted title's card is called when it was sent with no name (an older Couchdog): words, never its number. */
    protected abstract val deletedName: String

    /** Deleted: the card keeps the name and poster it was sent with. */
    protected fun gone(ref: DownloadRef) = DownloadStatus(ref = ref, name = ref.name?.takeIf { it.isNotBlank() } ?: deletedName, state = GONE, poster = ref.poster)

    /** [id]'s series or movie as it is now; null when it's gone. */
    protected suspend fun item(id: Int): JsonElement? = found { arr.get(itemPath(id)) }

    override suspend fun describe(ref: DownloadRef): DownloadRef =
        item(ref.title)?.let { ref.copy(name = it["title"].str() ?: ref.name, poster = image(it, "poster") ?: ref.poster) } ?: ref

    override suspend fun card(title: Int): relayarr.protocol.Card? = item(title)?.let {
        relayarr.protocol.Card(name = it["title"].str()?.takeIf { n -> n.isNotBlank() } ?: "Title $title", poster = image(it, "poster"))
    }

    /** The answer, or null when the app no longer has it (404). */
    protected suspend fun found(fetch: suspend () -> JsonElement): JsonElement? = try {
        fetch()
    } catch (e: ApiException) {
        if (e.status == NOT_FOUND) null else throw e
    }

    protected fun ids(item: JsonElement): Map<String, String>? = catalogueIds(item["tmdbId"].int(), item["tvdbId"].int(), item["imdbId"].str())

    companion object {
        const val SEARCHING = "searching"
        const val QUEUED = "queued"
        const val DOWNLOADING = "downloading"
        const val IMPORTING = "importing"
        const val ON_DISK = "on_disk"
        const val GONE = "gone"
        const val STOPPED = "stopped"

        private val RETRYING_FOR: Duration = Duration.ofMinutes(2)

        /** The longest time left worth saying, in seconds: past a day, SABnzbd's estimate says nothing anyone can use. */
        private val BELIEVABLE_WAIT = Duration.ofDays(1).seconds
        private const val BYTES_PER_MB = 1024.0 * 1024.0
        const val SAB_FAILED = "Failed"
        private const val SAB_PAUSED = "Paused"
        private const val NOT_FOUND = 404
        private val IMPORTING_STATES = setOf("importPending", "importBlocked", "importing")
        private val TROUBLE = setOf("warning", "error")

        /** `HH:MM:SS` or `D:HH:MM:SS` (or `D.HH:MM:SS`) in seconds. */
        fun seconds(timeLeft: String?): Long? {
            val text = timeLeft ?: return null
            val parts = text.replace('.', ':').split(':').map { it.toLongOrNull() ?: return null }
            val (d, h, m, s) = when (parts.size) {
                3 -> listOf(0L) + parts
                4 -> parts
                else -> return null
            }
            return ((d * 24 + h) * 60 + m) * 60 + s
        }
    }
}

/** Sonarr's cards: a show's episodes, by season or one by one, counted episode by episode. */
class SonarrDownloads(sonarr: ApiClient, sab: Sabnzbd?, clock: Clock = Clock.systemUTC()) : ArrDownloads(sonarr, sab, clock) {
    override fun itemPath(id: Int) = "/api/v3/series/$id"
    override val deletedName = "A deleted show"
    override fun ofTitle(ref: DownloadRef, record: JsonElement) = record["seriesId"].int() == ref.title

    override suspend fun queue() = readQueue("includeEpisode" to true)

    override fun episodesOf(record: JsonElement): List<EpisodeNumber> {
        val episode = record["episode"]
        val season = episode["seasonNumber"].int() ?: return emptyList()
        val number = episode["episodeNumber"].int() ?: return emptyList()
        return listOf(EpisodeNumber(season, number, (episode["id"].int() ?: record["episodeId"].int())?.takeIf { it > 0 }))
    }

    /** The episode a queue or history record is about (Sonarr 4's history leaves the episode itself out). */
    private fun episodeOf(record: JsonElement): Int? = record["episodeId"].int() ?: record["episode"]["id"].int()

    override suspend fun one(ref: DownloadRef, queue: List<JsonElement>, sab: Sabnzbd.Jobs): DownloadStatus = coroutineScope {
        val series = async { item(ref.title) }
        val episodes = async { found { arr.get("/api/v3/episode", "seriesId" to ref.title) }.arr() }
        val history = async { found { arr.get("/api/v3/history/series", "seriesId" to ref.title, "includeEpisode" to true) }.arr() }
        val show = series.await() ?: return@coroutineScope gone(ref)
        val all = episodes.await()
        val scope = all.filter { inScope(ref, it) }.mapNotNull { it["id"].int() }.toSet()
        fun scoped(entry: JsonElement) = episodeOf(entry) in scope
        val now = clock.instant()
        val aired = all.filter { e -> e["id"].int() in scope && e["airDateUtc"].str()?.let { runCatching { Instant.parse(it) <= now }.getOrDefault(false) } == true }
        val ready = aired.count { it["hasFile"].bool() == true }
        val missing = aired.filter { it["hasFile"].bool() != true }
        val wanted = missing.filter { it["monitored"].bool() == true }
        // Only what the card follows: an episode grabbed by hand, which the show doesn't follow, isn't the card's. A
        // download Sonarr can't match to an episode (stuck, often) is the whole show's: its episodes aren't known.
        val whole = ref.seasons.isEmpty() && ref.episodes.isEmpty()
        val active = queue.filter { ofTitle(ref, it) && (scoped(it) || whole && episodeOf(it) == null) }
        val records = history.await().filter(::scoped)
        val jobs = pendingJobs(records)
        DownloadStatus(
            ref = ref,
            name = show["title"].str()?.takeIf { it.isNotBlank() } ?: ref.name ?: "Title ${ref.title}",
            state = SEARCHING,
            poster = image(show, "poster"),
            ids = ids(show),
            episodesOnDisk = ready,
            episodesTotal = aired.size,
        ).following(
            active,
            queue,
            sab,
            jobs + active.mapNotNull { it["downloadId"].str() },
            done = aired.isNotEmpty() && ready == aired.size,
            wanted = wanted.isNotEmpty(),
            failedAt = lastFailure(records),
        ).searched(wanted.mapNotNull { it["lastSearchTime"].str() }).byEpisode(missing, records, jobs, sab, aired.size, ready)
    }

    /** Whether [episode] is what [ref] is about: one of its episodes; else of its seasons; else what's wanted of the show. */
    private fun inScope(ref: DownloadRef, episode: JsonElement): Boolean {
        val season = episode["seasonNumber"].int() ?: return false
        return when {
            ref.episodes.isNotEmpty() -> episode["id"].int() in ref.episodes
            ref.seasons.isNotEmpty() -> season in ref.seasons
            else -> episode["monitored"].bool() == true || (season > 0 && episode["hasFile"].bool() == true)
        }
    }

    /** Its progress by episode ([Shares]), while one of its episodes' jobs is in SABnzbd's queue. */
    private fun DownloadStatus.byEpisode(
        missing: List<JsonElement>,
        records: List<JsonElement>,
        jobs: Set<String>,
        sab: Sabnzbd.Jobs,
        total: Int,
        ready: Int,
    ): DownloadStatus {
        val grabs = records.filter { it["eventType"].str() == "grabbed" && it["downloadId"].str() in jobs }
        val jobOf = grabs.sortedBy { it["date"].str() }.mapNotNull { r -> episodeOf(r)?.let { it to r["downloadId"].str()!! } }.toMap()
        val episodeJobs = missing.mapNotNull { e -> e["id"].int()?.let(jobOf::get) }
        val unpacked = episodeJobs.count { job -> sab.finished[job]?.get("status").str().let { it != null && it != SAB_FAILED } }
        val downloading = episodeJobs.filter { it in sab.queued }.groupingBy { it }.eachCount()
        // One download carrying everything still to come (a season pack), nothing on disk yet: its bytes say it all.
        val oneForAll = ready + unpacked == 0 && downloading.size == 1 && downloading.values.single() == missing.size
        if (total == 0 || downloading.isEmpty() || oneForAll) {
            shares(ref, null)
            return this
        }
        val shares = Shares(total, ready + unpacked, downloading.mapValues { (job, episodes) -> Shares.Job(episodes, sab.queued[job]?.let(::fraction) ?: 0.0) })
        shares(ref, shares)
        return copy(progress = shares.progress { null })
    }
}

/** Radarr's cards: one film each. */
class RadarrDownloads(radarr: ApiClient, sab: Sabnzbd?, clock: Clock = Clock.systemUTC()) : ArrDownloads(radarr, sab, clock) {
    override fun itemPath(id: Int) = "/api/v3/movie/$id"
    override val deletedName = "A deleted movie"
    override fun ofTitle(ref: DownloadRef, record: JsonElement) = record["movieId"].int() == ref.title
    override suspend fun queue() = readQueue()

    override suspend fun one(ref: DownloadRef, queue: List<JsonElement>, sab: Sabnzbd.Jobs): DownloadStatus = coroutineScope {
        val found = async { item(ref.title) }
        val history = async { found { arr.get("/api/v3/history/movie", "movieId" to ref.title) }.arr() }
        val movie = found.await() ?: return@coroutineScope gone(ref)
        val records = history.await()
        val active = queue.filter { ofTitle(ref, it) }
        DownloadStatus(
            ref = ref,
            name = movie["title"].str()?.takeIf { it.isNotBlank() } ?: ref.name ?: "Title ${ref.title}",
            state = SEARCHING,
            poster = image(movie, "poster"),
            ids = ids(movie),
        ).following(
            active,
            queue,
            sab,
            pendingJobs(records) + active.mapNotNull { it["downloadId"].str() },
            done = movie["hasFile"].bool() == true,
            wanted = movie["monitored"].bool() == true,
            failedAt = lastFailure(records),
        ).searched(listOfNotNull(movie["lastSearchTime"].str()))
    }
}

/** Job ids of a title's grabs that haven't been imported or failed yet, from its [history] in the app. */
internal fun pendingJobs(history: List<JsonElement>): Set<String> {
    fun ids(vararg events: String) = history.filter { it["eventType"].str() in events }.mapNotNull { it["downloadId"].str() }.toSet()
    return ids("grabbed") - ids("downloadFolderImported", "downloadFailed", "downloadIgnored")
}
