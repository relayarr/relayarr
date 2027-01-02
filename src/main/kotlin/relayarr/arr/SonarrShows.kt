package relayarr.arr

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonElement
import relayarr.protocol.Description
import relayarr.protocol.Episode
import relayarr.protocol.EpisodeDescription
import relayarr.protocol.FileOf
import relayarr.protocol.Import
import relayarr.protocol.Season
import relayarr.protocol.Title
import relayarr.protocol.Upcoming
import relayarr.source.PathMap
import relayarr.source.Source
import java.time.Instant

/** Sonarr, as the connector's show source. */
class SonarrShows(
    sonarr: ApiClient,
    paths: PathMap,
    override val key: String = "shows",
    override val setup: List<relayarr.protocol.SetupField> = emptyList(),
    override val downloads: relayarr.downloads.Downloads? = null,
    override val actions: relayarr.arr.Actions? = null,
    newTitles: NewTitles = NewTitles(sonarr, paths),
    override val own: Boolean = false,
    override val folderNotes: relayarr.source.FolderNotes = relayarr.source.FolderNotes(),
) : Arr(sonarr, paths, newTitles), Source {
    override val kind = "show"
    override val name = "Shows"
    override val app: String get() = appAddress
    override val pieces: List<String> = listOfNotNull("downloads".takeIf { downloads != null }) + actions?.pieces.orEmpty()

    override suspend fun titles(): List<Title> = coroutineScope {
        val qualities = runCatching { qualities() }.getOrDefault(emptyList()).associateBy { it.id }
        val all = client.get("/api/v3/series").arr()
        val running = all.filter(::airingUnknown).map { s -> async { s["id"].int() to airedInLast(s) } }
        val aired = running.associate { it.await() }
        all.mapNotNull { title(it, qualities[it["qualityProfileId"].int()], aired[it["id"].int()]) }.sortedBy { it.id }
    }

    override suspend fun title(id: Int): Title? = orNull { client.get("/api/v3/series/$id") }?.let { titleOf(it) }

    /** One show as a title, its last season counted as [titles] counts it. */
    private suspend fun titleOf(series: JsonElement): Title? =
        title(series, quality(series["qualityProfileId"].int()), if (airingUnknown(series)) airedInLast(series) else null)

    /**
     * A running show whose last season Sonarr gives no count for (nobody asked for it): how many of that season's
     * episodes have aired is read from its episodes, kept a few minutes, so `"all"` and a title's seasons agree.
     */
    private fun airingUnknown(series: JsonElement): Boolean {
        if (series["ended"].bool() == true || series["status"].str() == "ended" || series["lastAired"].str() == null) return false
        val last = series["seasons"].arr().filter { (it["statistics"]["totalEpisodeCount"].int() ?: 0) > 0 }.maxByOrNull { it["seasonNumber"].int() ?: 0 }
            ?: return false
        return (last["statistics"]["episodeCount"].int() ?: 0) == 0 && last["statistics"]["previousAiring"].str() == null
    }

    /** Each show's last-season count, with when it was read; null when the read failed (tried again a minute on). */
    private val lastSeasonAired = java.util.concurrent.ConcurrentHashMap<Int, Pair<Instant, Int?>>()

    /** A few at a time: a library of many running shows never asks Sonarr for all their seasons at once. */
    private val lastSeasonReads = kotlinx.coroutines.sync.Semaphore(LAST_SEASON_AT_ONCE)

    /**
     * The aired episodes of [series]' last season, from Sonarr's list of that season alone; null (so [airedIn]'s
     * estimate) when Sonarr couldn't say, remembered a minute so a Sonarr that's struggling isn't asked again at once.
     */
    private suspend fun airedInLast(series: JsonElement): Int? {
        val id = series["id"].int() ?: return null
        lastSeasonAired[id]?.let { (at, count) ->
            val kept = if (count == null) LAST_SEASON_FAILED_KEPT else LAST_SEASON_KEPT
            if (at.isAfter(Instant.now().minusSeconds(kept))) return count
        }
        val last = lastSeasonOf(series) ?: return null
        val now = Instant.now()
        val count = try {
            lastSeasonReads.withPermit {
                client.get("/api/v3/episode", "seriesId" to id, "seasonNumber" to last).arr().count { e ->
                    e["seasonNumber"].int() == last && e["airDateUtc"].str()?.let { runCatching { Instant.parse(it) }.getOrNull() }?.let { !it.isAfter(now) } == true
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        lastSeasonAired[id] = now to count
        return count
    }

    /** By TheTVDB's id where it's given (Sonarr asks for one show by it), else from the list. */
    override suspend fun titlesByIds(ids: Map<String, String>): List<Title> {
        val tvdb = ids["tvdb"]?.toIntOrNull()
        val found = if (tvdb != null) {
            client.get("/api/v3/series", "tvdbId" to tvdb).arr().mapNotNull { titleOf(it) }
        } else {
            emptyList()
        }
        if (found.isNotEmpty() || ids.keys == setOf("tvdb")) return found
        return titles().filter { sameTitle(ids, it.ids) }
    }

    override suspend fun episodes(titleId: Int, pictures: Boolean): List<Episode>? = coroutineScope {
        if (orNull { client.get("/api/v3/series/$titleId") } == null) return@coroutineScope null
        val episodes = async { client.get("/api/v3/episode", "seriesId" to titleId, "includeImages" to pictures).arr() }
        val files = async { client.get("/api/v3/episodefile", "seriesId" to titleId).arr().associateBy { it["id"].int() } }
        val byId = files.await()
        episodes.await().mapNotNull { e ->
            val fileId = e["episodeFileId"].int()?.takeIf { it > 0 && e["hasFile"].bool() == true }
            Episode(
                id = e["id"].int()?.takeIf { it > 0 } ?: return@mapNotNull null,
                title = titleId,
                season = e["seasonNumber"].int()?.takeIf { it >= 0 } ?: return@mapNotNull null,
                number = e["episodeNumber"].int()?.takeIf { it >= 0 } ?: 0,
                wanted = e["monitored"].bool() == true,
                file = fileId?.let { path(byId[it]?.get("path").str()) },
                fileId = fileId,
                fileAddedAt = fileId?.let { time(byId[it]?.get("dateAdded").str()) },
                ids = catalogueIds(null, e["tvdbId"].int(), null),
                description = EpisodeDescription(
                    name = e["title"].str(),
                    overview = e["overview"].str()?.takeIf { it.isNotBlank() },
                    still = image(e, "screenshot"),
                    airDate = date(e["airDate"].str()),
                    runtimeMinutes = e["runtime"].int()?.takeIf { it > 0 },
                ),
            )
        }.sortedWith(compareBy({ it.season }, { it.number }, { it.id }))
    }

    override suspend fun showOf(episodeId: Int): Int? = orNull { client.get("/api/v3/episode/$episodeId") }?.get("seriesId").int()

    override suspend fun importsSince(since: Instant): List<Import> = firstImports(
        since, "episodeFileDeleted", "includeSeries" to true, "includeEpisode" to true,
    ) { it["episodeId"].int() }.filter { it["episode"]["hasFile"].bool() == true }.mapNotNull { h ->
        val series = h["series"]
        val year = series["year"].int()?.takeIf { it > 0 }
        Import(
            title = h["seriesId"].int() ?: return@mapNotNull null,
            name = series["title"].str()?.let { showName(it, year) },
            year = year,
            ids = catalogueIds(series["tmdbId"].int(), series["tvdbId"].int(), series["imdbId"].str()),
            season = h["episode"]["seasonNumber"].int(),
            number = h["episode"]["episodeNumber"].int(),
            at = time(h["date"].str()) ?: return@mapNotNull null,
        )
    }

    override suspend fun upcoming(from: Instant, to: Instant): List<Upcoming> =
        client.get("/api/v3/calendar", "start" to from.toString(), "end" to to.toString()).arr().mapNotNull { e ->
            Upcoming(
                title = e["seriesId"].int() ?: return@mapNotNull null,
                season = e["seasonNumber"].int(),
                number = e["episodeNumber"].int(),
                name = e["title"].str(),
                at = time(e["airDateUtc"].str()) ?: return@mapNotNull null,
            )
        }

    override suspend fun files(titleId: Int): List<FileOf>? = coroutineScope {
        if (orNull { client.get("/api/v3/series/$titleId") } == null) return@coroutineScope null
        val episodes = async { client.get("/api/v3/episode", "seriesId" to titleId).arr() }
        val files = client.get("/api/v3/episodefile", "seriesId" to titleId).arr()
        val numbers = episodes.await().filter { (it["episodeFileId"].int() ?: 0) > 0 }
            .groupBy({ it["episodeFileId"].int() }, { it["episodeNumber"].int() })
        files.mapNotNull { f ->
            val id = f["id"].int()?.takeIf { it > 0 } ?: return@mapNotNull null
            FileOf(
                id = id,
                path = path(f["path"].str()) ?: return@mapNotNull null,
                sizeBytes = f["size"].long() ?: 0,
                season = f["seasonNumber"].int(),
                numbers = numbers[id].orEmpty().filterNotNull().sorted(),
            )
        }.sortedBy { it.id }
    }

    /** Sonarr's series in the protocol's terms; null without an id, or with no catalogue's id at all. */
    private fun title(series: JsonElement, quality: relayarr.protocol.Quality?, lastAired: Int? = null): Title? {
        val year = series["year"].int()?.takeIf { it > 0 }
        val stats = series["statistics"]
        val id = series["id"].int()?.takeIf { it > 0 } ?: return null
        return Title(
            id = id,
            kind = kind,
            ids = catalogueIds(series["tmdbId"].int(), series["tvdbId"].int(), series["imdbId"].str()) ?: return null,
            path = path(series["path"].str()),
            wanted = series["monitored"].bool() == true,
            hasFile = (stats["episodeFileCount"].int() ?: 0) > 0,
            files = stats["episodeFileCount"].int() ?: 0,
            aired = stats["episodeCount"].int() ?: 0,
            ended = series["status"].str() == "ended",
            // Said only where it can be asked for (follows_future, with the actions).
            future = (series["monitorNewItems"].str() == "all").takeIf { actions?.pieces?.contains("follows_future") == true },
            seasons = series["seasons"].arr().mapNotNull { s ->
                val st = s["statistics"]
                Season(
                    number = s["seasonNumber"].int()?.takeIf { it >= 0 } ?: return@mapNotNull null,
                    wanted = s["monitored"].bool() == true,
                    files = st["episodeFileCount"].int() ?: 0,
                    aired = lastAired?.takeIf { (s["seasonNumber"].int() ?: -1) == lastSeasonOf(series) } ?: airedIn(series, s),
                    total = st["totalEpisodeCount"].int() ?: 0,
                    airsNext = st["nextAiring"].str() != null,
                )
            },
            addedAt = time(series["added"].str()),
            description = Description(
                name = series["title"].str()?.takeIf { it.isNotBlank() }?.let { showName(it, year) } ?: "Show $id",
                year = year,
                overview = series["overview"].str()?.takeIf { it.isNotBlank() },
                rating = series["certification"].str()?.takeIf { it.isNotBlank() },
                network = series["network"].str()?.takeIf { it.isNotBlank() },
                runtimeMinutes = series["runtime"].int()?.takeIf { it > 0 },
                firstAired = date(series["firstAired"].str()),
                genres = series["genres"].arr().mapNotNull { g -> g.str()?.takeIf { it.isNotBlank() } },
                poster = image(series, "poster"),
                backdrop = image(series, "fanart"),
            ),
            quality = quality,
        )
    }
}

/**
 * A show's name as people say it: Sonarr tells same-named shows apart with the year ("Dalgliesh (2021)"), which
 * Couchdog's apps already show beside the name.
 */
internal fun showName(title: String, year: Int?): String = if (year == null) title else title.removeSuffix(" ($year)")

/**
 * How many of [season]'s episodes have aired, wanted or not: Sonarr's own `episodeCount` counts only the episodes it
 * wants (and those it has), and it gives a season's airing dates only for those, so a season nobody asked for would
 * read as never aired. Of an ended show, every season has aired whole; of one still running, every season before its
 * last; its last, what Sonarr counts.
 */
internal fun airedIn(series: kotlinx.serialization.json.JsonElement?, season: kotlinx.serialization.json.JsonElement?): Int {
    val statistics = season["statistics"]
    val counted = maxOf(statistics["episodeCount"].int() ?: 0, statistics["episodeFileCount"].int() ?: 0)
    val total = statistics["totalEpisodeCount"].int() ?: 0
    val number = season["seasonNumber"].int() ?: return counted
    val last = series["seasons"].arr().filter { (it["statistics"]["totalEpisodeCount"].int() ?: 0) > 0 }.mapNotNull { it["seasonNumber"].int() }.maxOrNull()
    val ended = series["ended"].bool() == true || series["status"].str() == "ended"
    return when {
        // A season's own dates, where Sonarr gives them.
        statistics["previousAiring"].str() != null && statistics["nextAiring"].str() == null -> maxOf(total, counted)
        statistics["nextAiring"].str() != null -> maxOf(counted, if (statistics["previousAiring"].str() != null) 1 else 0)
        series["previousAiring"].str() == null && series["lastAired"].str() == null -> counted
        ended || (last != null && number < last) -> maxOf(total, counted)
        else -> counted
    }
}

private fun lastSeasonOf(series: JsonElement?): Int? =
    series["seasons"].arr().filter { (it["statistics"]["totalEpisodeCount"].int() ?: 0) > 0 }.maxOfOrNull { it["seasonNumber"].int() ?: 0 }

private const val LAST_SEASON_KEPT = 300L
private const val LAST_SEASON_FAILED_KEPT = 60L
private const val LAST_SEASON_AT_ONCE = 4
