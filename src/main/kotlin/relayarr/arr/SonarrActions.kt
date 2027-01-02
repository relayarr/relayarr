package relayarr.arr

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import relayarr.protocol.AskedSeasons
import relayarr.protocol.ChooseEpisodes
import relayarr.protocol.ChooseSeason
import relayarr.protocol.Claim
import relayarr.protocol.Control
import relayarr.protocol.DeleteFiles
import relayarr.protocol.EpisodeDescription
import relayarr.protocol.Fix
import relayarr.protocol.Follow
import relayarr.protocol.Found
import relayarr.protocol.FoundList
import relayarr.protocol.GetAnswer
import relayarr.protocol.GetRequest
import relayarr.protocol.Qualities
import relayarr.protocol.RecycleBin
import relayarr.protocol.Refusal
import relayarr.protocol.Rename
import relayarr.protocol.Replace
import relayarr.protocol.Said
import relayarr.protocol.Search
import relayarr.protocol.SetQuality
import relayarr.protocol.StopRequest
import relayarr.source.PathMap
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs

/**
 * Sonarr's actions: getting the seasons asked for (Couchdog has already decided how many), an episode alone, stopping,
 * following a show by TheTVDB's numbering, and the pieces (moved from Couchdog's `SonarrManager` and `MediaService`).
 * A show is found by TheTVDB's id, else TMDB's, else IMDb's. New ones are added with the profile [AddProfile] picks
 * (Relayarr's own in its own Sonarr, the household's in theirs), in the folder [NewTitles] says, wanting only what was asked; seasons that come out later aren't got by themselves
 * (`monitorNewItems = none`), and nothing is ever added with Sonarr's `monitor = none`, which would unmonitor it all.
 */
class SonarrActions(
    sonarr: ApiClient,
    sab: SabnzbdControl?,
    /** Whether the apps are Relayarr's own (`own`): only then is a show it didn't add set to take no later seasons by itself, and new ones get Relayarr's profile. */
    private val owns: Boolean = false,
    /** The household's profile for new shows, by name, as chosen (`RELAYARR_SONARR_PROFILE`); null for [AddProfile]'s own pick. */
    profile: String? = null,
    /** Which profile new shows get: shared with setup, which works it out first. */
    private val addProfile: AddProfile = AddProfile(sonarr, "/api/v3/series", owns, profile),
    /** Where new shows go, shared with the source. */
    private val newTitles: NewTitles = NewTitles(sonarr, PathMap()),
) : ArrActions(sonarr, sab), Actions {

    override val pieces: List<String> = listOf(
        "replaces_copies", "searches_again", "deletes", "changes_quality", "chooses_episodes", "finds_titles",
        "fixes_stuck", "renames", "follows_tvdb", "follows_future",
    ) + listOfNotNull("controls_downloads".takeIf { sab != null })

    override suspend fun get(request: GetRequest): GetAnswer =
        if (request.episode != null) getEpisode(request) else getSeasons(request.ids, request.seasons, request.future, byTvdbOnly = false)

    /** A show by TheTVDB's numbering, specials included: found by TheTVDB's id, or by another catalogue's through Sonarr's. */
    override suspend fun follow(request: Follow): GetAnswer {
        val tvdb = request.ids["tvdb"] ?: lookupOne(request.ids, byTvdbOnly = false)?.get("tvdbId").int()?.toString()
            ?: throw Refusal.notFound("No catalogue Sonarr looks in knows that show.")
        return getSeasons(request.ids + ("tvdb" to tvdb), request.seasons, request.future, byTvdbOnly = true)
    }

    /**
     * The [asked] seasons of the show [ids] name (a list, or every regular season aired now), wanted and looked for, and
     * with [future] the seasons to come (Sonarr's `monitorNewItems = all`): added if Sonarr hasn't got it. What it claims
     * is what this added: the seasons newly wanted, or none, with whether all of it was already here or already being got.
     */
    private suspend fun getSeasons(ids: Map<String, String>, asked: AskedSeasons, future: Boolean, byTvdbOnly: Boolean): GetAnswer {
        val numbers = asked.numbers
        val kept = keptSeries(ids, byTvdbOnly)
        if (kept == null) {
            val found = lookupOne(ids, byTvdbOnly) ?: throw Refusal.notFound("No catalogue Sonarr looks in knows that show.")
            val listed = found["seasons"].arr().mapNotNull { it["seasonNumber"].int() }
            // "all" is known once Sonarr has the show's episodes: added wanting nothing, then wanted as a kept show.
            val wanted = if (asked.all) emptyList() else numbers.filter { it in listed }
            if (numbers.isNotEmpty() && wanted.isEmpty()) throw Refusal.cannot("Sonarr lists no season ${numbers.joinToString()} of ${found["title"].str()}.")
            val added = client.post("/api/v3/series", JsonObject(found + mapOf(
                "qualityProfileId" to JsonPrimitive(profileId()),
                "rootFolderPath" to JsonPrimitive(newTitles.folderOrRefuse()),
                "monitored" to JsonPrimitive(true),
                // Later seasons only when asked for them (future): otherwise a season at a time.
                "monitorNewItems" to JsonPrimitive(if (future) ALL else NONE),
                "seasonFolder" to JsonPrimitive(true),
                "seasons" to JsonArray(found["seasons"].arr().map { s -> JsonObject(s.jsonObject + ("monitored" to JsonPrimitive(s["seasonNumber"].int() in wanted))) }),
                // Never "none", which unmonitors the whole series: "skip" leaves the seasons' own flags.
                "addOptions" to buildJsonObject {
                    put("monitor", "skip")
                    put("searchForMissingEpisodes", wanted.isNotEmpty())
                },
            )))
            val id = added["id"].int()!!
            if (asked.all) {
                val aired = airedSeasons(id, wait = true)
                val tvdb = added["tvdbId"].int()?.toString() ?: return GetAnswer(id, emptyList(), Claim(emptyList(), false, false), null)
                return getSeasons(ids + ("tvdb" to tvdb), AskedSeasons(numbers = aired), future = false, byTvdbOnly = true)
            }
            return GetAnswer(id, wantedIn(id, wanted, waitForEpisodes = wanted.isNotEmpty()), Claim(wanted, alreadyHere = false, alreadyWanted = false), gettingSaid(added, wanted))
        }
        val id = kept["id"].int()!!
        val listed = kept["seasons"].arr().associateBy { it["seasonNumber"].int() }
        val wanted = if (asked.all) airedSeasons(id, wait = false) else numbers.filter { it in listed }
        if (numbers.isNotEmpty() && wanted.isEmpty()) throw Refusal.cannot("Sonarr lists no season ${numbers.joinToString()} of ${kept["title"].str()}.")
        fun here(n: Int) = listed[n]?.get("statistics").let { st -> (st["episodeCount"].int() ?: 0) > 0 && (st["episodeFileCount"].int() ?: 0) >= (st["episodeCount"].int() ?: 0) }
        val showWanted = kept["monitored"].bool() == true
        fun wantedBefore(n: Int) = showWanted && listed[n]?.get("monitored").bool() == true
        val new = wanted.filter { !here(it) && !wantedBefore(it) }
        val followsFuture = kept["monitorNewItems"].str() == ALL
        val newFuture = future && !followsFuture
        if (new.isNotEmpty() || newFuture) {
            if (new.isNotEmpty() && !showWanted) {
                // A show paused as a whole keeps its seasons' flags: switched on for what was asked, the others would
                // all be wanted again. So only what was asked is: the rest unflagged, episodes and all.
                for (n in listed.keys.filterNotNull().filter { it !in wanted && listed[it]?.get("monitored").bool() == true }) {
                    client.monitorSeason(id, n, monitored = false)
                }
                unflagEpisodesOutside(id, wanted)
            }
            val switched = mustHave("/api/v3/series/$id") + ("monitored" to JsonPrimitive(true))
            // The seasons to come when asked for (even on a household's show: it's the change the person asked for).
            // Otherwise the season-at-a-time rule is for Relayarr's own apps, and never ends a future asked for before;
            // a household's show keeps how it takes new seasons.
            val newItems = when {
                future -> ALL
                owns && !followsFuture -> NONE
                else -> null
            }
            client.put("/api/v3/series/$id", JsonObject(if (newItems != null) switched + ("monitorNewItems" to JsonPrimitive(newItems)) else switched))
            for (season in new) {
                client.monitorSeason(id, season, monitored = true)
                client.post("/api/v3/command", buildJsonObject {
                    put("name", "SeasonSearch")
                    put("seriesId", id)
                    put("seasonNumber", season)
                })
            }
        }
        val allHere = wanted.isNotEmpty() && wanted.all(::here)
        val title = kept["title"].str()
        val said = when {
            new.isNotEmpty() -> gettingSaid(kept, new) + if (newFuture) " Later seasons will be got as they come out." else ""
            newFuture -> "$title's later seasons will be got as they come out."
            allHere -> "$title is already here."
            else -> "$title is already being got."
        }
        return GetAnswer(id, wantedIn(id, wanted, waitForEpisodes = false), Claim(new, alreadyHere = allHere, alreadyWanted = new.isEmpty() && !allHere && !newFuture), said)
    }

    /**
     * The regular seasons of show [id] with at least one episode aired now (or with a file): `"all"` (spec §6.1). Never
     * season 0, and never a season announced but not yet aired. [wait]: for a show just added, until Sonarr lists them.
     */
    private suspend fun airedSeasons(id: Int, wait: Boolean): List<Int> {
        val now = java.time.Instant.now()
        return episodesOf(id, wait).filter { e ->
            val aired = e["airDateUtc"].str()?.let { runCatching { java.time.Instant.parse(it) }.getOrNull() }?.let { !it.isAfter(now) } == true
            (e["seasonNumber"].int() ?: 0) > 0 && (aired || e["hasFile"].bool() == true)
        }.mapNotNull { it["seasonNumber"].int() }.distinct().sorted()
    }

    /**
     * One episode: [GetRequest.episode] of its one season, as Couchdog showed it ([GetRequest.shown]: when its numbers
     * may not be Sonarr's, the one that aired then, by name when two did, and none rather than another). A show Sonarr
     * hasn't got is added wanting nothing else.
     */
    private suspend fun getEpisode(request: GetRequest): GetAnswer {
        val season = request.seasons.numbers.singleOrNull()?.takeIf { !request.seasons.all } ?: throw Refusal.badRequest("An episode is asked for with its one season.")
        val number = request.episode!!
        var kept = keptSeries(request.ids, byTvdbOnly = false)
        val id = kept?.get("id").int() ?: run {
            val found = lookupOne(request.ids, byTvdbOnly = false) ?: throw Refusal.notFound("No catalogue Sonarr looks in knows that show.")
            client.post("/api/v3/series", JsonObject(found + mapOf(
                "qualityProfileId" to JsonPrimitive(profileId()),
                "rootFolderPath" to JsonPrimitive(newTitles.folderOrRefuse()),
                "monitored" to JsonPrimitive(true),
                "monitorNewItems" to JsonPrimitive(if (request.future) ALL else NONE),
                "seasonFolder" to JsonPrimitive(true),
                "seasons" to JsonArray(found["seasons"].arr().map { s -> JsonObject(s.jsonObject + ("monitored" to JsonPrimitive(false))) }),
                "addOptions" to buildJsonObject {
                    put("monitor", "skip")
                    put("searchForMissingEpisodes", false)
                },
            ))).also { kept = it.jsonObject }["id"].int()!!
        }
        // The seasons to come, when asked for with it, on a show Sonarr had.
        if (request.future && kept?.get("monitorNewItems").str() != ALL) {
            client.put("/api/v3/series/$id", JsonObject(mustHave("/api/v3/series/$id") + ("monitorNewItems" to JsonPrimitive(ALL))))
        }
        val listed = episodesOf(id, wait = true)
        val episode = episodeShown(listed, season, number, request.shown)
            ?: throw Refusal.notFound("Sonarr has no episode $number of season $season of ${kept?.get("title").str()}.")
        val episodeId = episode["id"].int()!!
        val here = episode["hasFile"].bool() == true
        val seasonWanted = kept?.get("monitored").bool() == true &&
            kept?.get("seasons").arr().any { it["seasonNumber"].int() == season && it["monitored"].bool() == true }
        val wantedBefore = (episode["monitored"].bool() == true && kept?.get("monitored").bool() == true) || seasonWanted
        if (!here && !wantedBefore) {
            // The show as a whole switched off wouldn't look for the episode; switched on, only the episode is wanted,
            // never the seasons a paused show still has flagged.
            if (kept?.get("monitored").bool() != true) {
                for (n in kept?.get("seasons").arr().filter { it["monitored"].bool() == true }.mapNotNull { it["seasonNumber"].int() }) {
                    client.monitorSeason(id, n, monitored = false)
                }
                unflagEpisodesOutside(id, emptyList())
                client.put("/api/v3/series/$id", JsonObject(mustHave("/api/v3/series/$id") + ("monitored" to JsonPrimitive(true))))
            }
            client.put("/api/v3/episode/monitor", buildJsonObject {
                putJsonArray("episodeIds") { add(JsonPrimitive(episodeId)) }
                put("monitored", true)
            })
            client.post("/api/v3/command", buildJsonObject {
                put("name", "EpisodeSearch")
                putJsonArray("episodeIds") { add(JsonPrimitive(episodeId)) }
            })
        }
        val name = kept?.get("title").str()
        val said = when {
            here -> "That episode of $name is already here."
            wantedBefore -> "That episode of $name is already being got."
            else -> "Getting episode $number of season $season of $name."
        }
        return GetAnswer(id, listOf(episodeId), Claim(emptyList(), alreadyHere = here, alreadyWanted = wantedBefore && !here), said)
    }

    override suspend fun stop(request: StopRequest): Said {
        val series = keptSeries(request.ids, byTvdbOnly = false) ?: throw Refusal.notFound("Sonarr doesn't keep that show.")
        val id = series["id"].int()!!
        val season = request.season
        if (season != null) {
            if (series["seasons"].arr().none { it["seasonNumber"].int() == season }) throw Refusal.notFound("Sonarr has no season $season of ${series["title"].str()}.")
            client.monitorSeason(id, season, monitored = false)
            val dropped = dropQueued(scopeOf(id, season), "includeEpisode" to true)
            return Said(downloadsSaid("Season $season of ${series["title"].str()} isn't being got any more; what's on disk stays.", dropped))
        }
        // The whole show: every season it wanted, the episodes wanted alone, and the show itself no longer wanted.
        for (s in series["seasons"].arr().filter { it["monitored"].bool() == true }.mapNotNull { it["seasonNumber"].int() }) {
            client.monitorSeason(id, s, monitored = false)
        }
        val alone = client.get("/api/v3/episode", "seriesId" to id).arr().filter { it["monitored"].bool() == true }.mapNotNull { it["id"].int() }
        if (alone.isNotEmpty()) client.put("/api/v3/episode/monitor", buildJsonObject {
            putJsonArray("episodeIds") { alone.forEach { add(JsonPrimitive(it)) } }
            put("monitored", false)
        })
        // And the seasons to come no longer followed (spec §6.1: a stop without a season ends future).
        client.put("/api/v3/series/$id", JsonObject(mustHave("/api/v3/series/$id") + ("monitored" to JsonPrimitive(false)) + ("monitorNewItems" to JsonPrimitive(NONE))))
        val dropped = dropQueued(scopeOf(id))
        return Said(downloadsSaid("${series["title"].str()} isn't being got any more; what's on disk stays.", dropped))
    }

    override suspend fun replace(title: Int, request: Replace): Said {
        mustHave("/api/v3/series/$title")
        if (request.episodeFiles.isEmpty()) throw Refusal.badRequest("Name the episode files to replace.")
        val history = client.get("/api/v3/history/series", "seriesId" to title).arr()
        val replaced = request.episodeFiles.distinct().map { fileId ->
            val file = mustHave("/api/v3/episodefile/$fileId")
            if (file["seriesId"].int() != title) throw Refusal.notFound("Episode file $fileId isn't of that show.")
            file to client.get("/api/v3/episode", "episodeFileId" to fileId).arr()
        }
        val copies = turnDown(replaced.map { (file, _) -> file to "/api/v3/episodefile/${file["id"].int()}" }, history)
        client.post("/api/v3/command", buildJsonObject {
            put("name", "EpisodeSearch")
            putJsonArray("episodeIds") { replaced.flatMap { it.second }.mapNotNull { it["id"].int() }.forEach { add(JsonPrimitive(it)) } }
        })
        return replacedSaid(copies)
    }

    override suspend fun search(title: Int, request: Search): Said {
        val series = mustHave("/api/v3/series/$title")
        val command = when {
            request.episodes.isNotEmpty() -> buildJsonObject {
                put("name", "EpisodeSearch")
                putJsonArray("episodeIds") { request.episodes.forEach { add(JsonPrimitive(it)) } }
            }
            request.season != null -> buildJsonObject {
                put("name", "SeasonSearch")
                put("seriesId", title)
                put("seasonNumber", request.season)
            }
            else -> buildJsonObject {
                put("name", "SeriesSearch")
                put("seriesId", title)
            }
        }
        client.post("/api/v3/command", command)
        return Said("Looking for ${series["title"].str()} now.")
    }

    override suspend fun recycleBin(): RecycleBin = recycleBinOf()

    /** The show [id], or only its [season]. */
    private fun scopeOf(id: Int, season: Int? = null): Scope {
        var episodes: Set<Int>? = null
        suspend fun itsEpisodes() = episodes ?: client.get("/api/v3/episode", "seriesId" to id).arr()
            .filter { season == null || it["seasonNumber"].int() == season }.mapNotNull { it["id"].int() }.toSet().also { episodes = it }
        return Scope(
            downloads = { it["seriesId"].int() == id && (season == null || (it["seasonNumber"].int() ?: it["episode"]["seasonNumber"].int()) == season) },
            searched = { command ->
                val body = command["body"]
                val shows = listOfNotNull(body["seriesId"].int()) + body["seriesIds"].arr().mapNotNull { it.int() }
                val searchedSeason = body["seasonNumber"].int()
                when (command["name"].str()) {
                    "EpisodeSearch" -> {
                        val searched = body["episodeIds"].arr().mapNotNull { it.int() }
                        when {
                            searched.none { it in itsEpisodes() } -> null
                            searched.all { it in itsEpisodes() } -> Searched.ALONE
                            else -> Searched.AMONG
                        }
                    }
                    "SeasonSearch" -> Searched.ALONE.takeIf { id in shows && (season == null || searchedSeason == season) }
                    "RefreshSeries" -> Searched.AMONG.takeIf { id in shows }
                    else -> when { // The whole show's, or every show's.
                        id in shows -> if (season == null && shows.distinct().size == 1) Searched.ALONE else Searched.AMONG
                        shows.isEmpty() -> Searched.EVERYTHING
                        else -> null
                    }
                }
            },
            history = { client.get("/api/v3/history/series", "seriesId" to id, "seasonNumber" to season).arr() },
        )
    }

    override suspend fun deleteTitle(title: Int): Said {
        val series = mustHave("/api/v3/series/$title")
        // Sonarr leaves a deleted show's downloads running in the downloader: no longer wanted first (so nothing grabs
        // it again meanwhile), then its downloads stopped, then deleted, whatever became of the downloads.
        if (series["monitored"].bool() == true || series["monitorNewItems"].str() != NONE) {
            client.put("/api/v3/series/$title", JsonObject(series.jsonObject + ("monitored" to JsonPrimitive(false)) + ("monitorNewItems" to JsonPrimitive(NONE))))
        }
        val dropped = dropQueued(scopeOf(title))
        val imported = importsOver(dropped)
        client.delete("/api/v3/series/$title", null, "deleteFiles" to true, "addImportListExclusion" to true)
        return Said(downloadsSaid("${series["title"].str()} is deleted.", dropped, imported, gone = true), buildJsonObject { series["statistics"]["sizeOnDisk"].long()?.let { put("freedBytes", it) } })
    }

    /** One season: unmonitored first (a missing episode still wanted is what searches look for), then its files deleted. */
    override suspend fun deleteSeason(title: Int, season: Int): Said {
        val series = mustHave("/api/v3/series/$title")
        if (series["seasons"].arr().none { it["seasonNumber"].int() == season }) throw Refusal.notFound("Sonarr has no season $season of ${series["title"].str()}.")
        client.monitorSeason(title, season, monitored = false)
        // A pack spanning several seasons is one download: deleting one season stops all of it, and the others can be got again.
        val dropped = dropQueued(scopeOf(title, season), "includeEpisode" to true)
        val imported = importsOver(dropped)
        val files = client.get("/api/v3/episodefile", "seriesId" to title).arr().filter { it["seasonNumber"].int() == season }
        if (files.isNotEmpty()) client.delete("/api/v3/episodefile/bulk", buildJsonObject {
            putJsonArray("episodeFileIds") { files.forEach { add(JsonPrimitive(it["id"].int())) } }
        })
        return Said(downloadsSaid("Season $season of ${series["title"].str()} is deleted.", dropped, imported), buildJsonObject {
            put("filesDeleted", files.size)
            put("freedBytes", files.sumOf { it["size"].long() ?: 0 })
        })
    }

    override suspend fun deleteFiles(title: Int, request: DeleteFiles): Said {
        val series = mustHave("/api/v3/series/$title")
        val files = client.get("/api/v3/episodefile", "seriesId" to title).arr().filter { it["id"].int() in request.episodeFiles }
        if (files.size != request.episodeFiles.distinct().size) throw Refusal.notFound("Not every one of those files is of ${series["title"].str()}.")
        client.delete("/api/v3/episodefile/bulk", buildJsonObject {
            putJsonArray("episodeFileIds") { files.forEach { add(JsonPrimitive(it["id"].int())) } }
        })
        if (request.searchForReplacements) {
            val seasons = files.mapNotNull { it["seasonNumber"].int() }.distinct()
            val missing = client.get("/api/v3/episode", "seriesId" to title).arr()
                .filter { it["seasonNumber"].int() in seasons && it["hasFile"].bool() != true && it["monitored"].bool() == true }
                .mapNotNull { it["id"].int() }
            if (missing.isNotEmpty()) client.post("/api/v3/command", buildJsonObject {
                put("name", "EpisodeSearch")
                putJsonArray("episodeIds") { missing.forEach { add(JsonPrimitive(it)) } }
            })
        }
        return Said("${files.size} file${if (files.size == 1) "" else "s"} of ${series["title"].str()} deleted${if (request.searchForReplacements) ", and others being looked for" else ""}.")
    }

    override suspend fun qualities(): Qualities = qualitiesOf()

    override suspend fun setQuality(title: Int, request: SetQuality): Said =
        setQualityOf("/api/v3/series/$title", request.quality, if (!request.search) null else buildJsonObject {
            put("name", "SeriesSearch")
            put("seriesId", title)
        })

    override suspend fun chooseEpisodes(request: ChooseEpisodes): Said {
        // Each one asked for by itself: Sonarr answers a list naming one it hasn't with an error, not without it.
        request.episodes.distinct().forEach { mustHave("/api/v3/episode/$it") }
        val ids = JsonArray(request.episodes.map { JsonPrimitive(it) })
        client.put("/api/v3/episode/monitor", buildJsonObject {
            put("episodeIds", ids)
            put("monitored", request.wanted)
        })
        if (request.wanted && request.search) client.post("/api/v3/command", buildJsonObject {
            put("name", "EpisodeSearch")
            put("episodeIds", ids)
        })
        val count = request.episodes.size
        return Said("$count episode${if (count == 1) " is" else "s are"} ${if (request.wanted) "wanted" else "no longer wanted"}${if (request.wanted && request.search) ", and being looked for" else ""}.")
    }

    override suspend fun chooseSeason(title: Int, season: Int, request: ChooseSeason): Said {
        val series = mustHave("/api/v3/series/$title")
        if (series["seasons"].arr().none { it["seasonNumber"].int() == season }) throw Refusal.notFound("Sonarr has no season $season of ${series["title"].str()}.")
        client.monitorSeason(title, season, request.wanted)
        if (request.wanted && request.search) client.post("/api/v3/command", buildJsonObject {
            put("name", "SeasonSearch")
            put("seriesId", title)
            put("seasonNumber", season)
        })
        return Said("Season $season of ${series["title"].str()} is ${if (request.wanted) "wanted" else "no longer wanted"}${if (request.wanted && request.search) ", and being looked for" else ""}.")
    }

    override suspend fun lookup(query: String, kind: String?): FoundList {
        if (kind != null && kind != "show") return FoundList(emptyList())
        return FoundList(client.getWithin(LOOKUP_WITHIN, "/api/v3/series/lookup", "term" to query).arr().take(LOOKED_UP).mapNotNull(::found))
    }

    override suspend fun lookupTvdb(tvdb: Int): FoundList =
        FoundList(lookedUp("tvdb", tvdb.toString())?.let(::found)?.let(::listOf).orEmpty())

    override suspend fun fix(item: Int, request: Fix): Said = fixQueued(item, request.action) { queued, candidates ->
        val seriesId = queued["seriesId"].int()
        val episodes = client.get("/api/v3/episode", "seriesId" to seriesId).arr()
            .associateBy { (it["seasonNumber"].int() ?: -1) to (it["episodeNumber"].int() ?: -1) }
        candidates.mapNotNull { c ->
            val name = c["path"].str()?.substringAfterLast('/') ?: return@mapNotNull null
            val match = EPISODE_NUMBER.find(name) ?: return@mapNotNull null
            val episode = episodes[match.groupValues[1].toInt() to match.groupValues[2].toInt()] ?: return@mapNotNull null
            buildJsonObject {
                put("path", c["path"].str())
                put("seriesId", seriesId)
                putJsonArray("episodeIds") { add(JsonPrimitive(episode["id"].int())) }
                put("quality", c["quality"] ?: JsonObject(emptyMap()))
                put("languages", c["languages"] ?: JsonArray(emptyList()))
                put("releaseGroup", c["releaseGroup"] ?: JsonPrimitive(""))
                put("downloadId", queued["downloadId"].str())
            }
        }
    }

    override suspend fun rename(title: Int, request: Rename): Said {
        mustHave("/api/v3/series/$title")
        return renameOf("seriesId", title, "episodeFileId", request.apply)
    }

    override suspend fun control(request: Control): Said = controlOf(request)

    /** Episodes wanted on their own outside [seasons] of [id], unflagged: a paused show switched on wants only what was asked. */
    private suspend fun unflagEpisodesOutside(id: Int, seasons: List<Int>) {
        val alone = client.get("/api/v3/episode", "seriesId" to id).arr()
            .filter { it["monitored"].bool() == true && it["seasonNumber"].int() !in seasons }.mapNotNull { it["id"].int() }
        if (alone.isNotEmpty()) client.put("/api/v3/episode/monitor", buildJsonObject {
            putJsonArray("episodeIds") { alone.forEach { add(JsonPrimitive(it)) } }
            put("monitored", false)
        })
    }

    /** The episodes of [seasons] of [id] it now wants; for a show just added, once Sonarr has read them (a moment later). */
    private suspend fun wantedIn(id: Int, seasons: List<Int>, waitForEpisodes: Boolean): List<Int> =
        episodesOf(id, wait = waitForEpisodes).filter { it["seasonNumber"].int() in seasons && it["monitored"].bool() == true }.mapNotNull { it["id"].int() }

    private suspend fun episodesOf(id: Int, wait: Boolean): List<JsonElement> {
        var listed = client.get("/api/v3/episode", "seriesId" to id).arr()
        var attempt = 0
        while (wait && listed.isEmpty() && attempt < HAND_OFFS) {
            handOff(attempt++)
            listed = client.get("/api/v3/episode", "seriesId" to id).arr()
        }
        return listed
    }

    /** Sonarr's show by any of [ids] it knows: TheTVDB's, TMDB's or IMDb's ([byTvdbOnly]: TheTVDB's alone). */
    private suspend fun keptSeries(ids: Map<String, String>, byTvdbOnly: Boolean): JsonObject? {
        // The filter's answer checked, never trusted: an app that ignores it answers its whole library.
        ids["tvdb"]?.toIntOrNull()?.let { tvdb -> client.get("/api/v3/series", "tvdbId" to tvdb).arr().firstOrNull { it["tvdbId"].int() == tvdb }?.let { return it.jsonObject } }
        if (byTvdbOnly) return null
        val tmdb = ids["tmdb"]?.toIntOrNull()
        val imdb = ids["imdb"]
        if (tmdb == null && imdb == null) return null
        return client.get("/api/v3/series").arr().firstOrNull { s ->
            (tmdb != null && s["tmdbId"].int() == tmdb) || (imdb != null && s["imdbId"].str() == imdb)
        }?.jsonObject
    }

    /** The show [ids] name, as Sonarr's catalogue has it; null when it knows none of them. */
    private suspend fun lookupOne(ids: Map<String, String>, byTvdbOnly: Boolean): JsonObject? {
        ids["tvdb"]?.let { lookedUp("tvdb", it)?.let { found -> return found } }
        if (byTvdbOnly) return null
        ids["tmdb"]?.let { lookedUp("tmdb", it)?.let { found -> return found } }
        ids["imdb"]?.let { lookedUp("imdb", it)?.let { found -> return found } }
        return null
    }

    /**
     * The show Sonarr's catalogue has for [catalogue]'s [id], only when it carries that id: a term it read as plain text
     * would otherwise add whatever matched first.
     */
    private suspend fun lookedUp(catalogue: String, id: String): JsonObject? {
        val field = "${catalogue}Id"
        return client.get("/api/v3/series/lookup", "term" to "$catalogue:$id").arr()
            .firstOrNull { (it[field].str() ?: it[field].int()?.toString()) == id }?.jsonObject?.takeIf { (it["tvdbId"].int() ?: 0) > 0 }
    }

    private fun found(s: JsonElement): Found? = Found(
        ids = catalogueIds(s["tmdbId"].int(), s["tvdbId"].int(), s["imdbId"].str()) ?: return null,
        kind = "show",
        name = s["title"].str()?.takeIf { it.isNotBlank() } ?: return null,
        year = s["year"].int()?.takeIf { it > 0 },
        firstAired = date(s["firstAired"].str()),
        overview = s["overview"].str()?.takeIf { it.isNotBlank() }?.take(OVERVIEW),
        poster = image(s, "poster"),
        title = s["id"].int()?.takeIf { it > 0 },
    )

    private fun gettingSaid(series: JsonElement, seasons: List<Int>): String = when {
        seasons.isEmpty() -> "${series["title"].str()} is followed, with nothing wanted yet."
        seasons.size == 1 -> "Getting season ${seasons.single()} of ${series["title"].str()}."
        else -> "Getting seasons ${seasons.joinToString()} of ${series["title"].str()}."
    }

    private suspend fun profileId(): Int = addProfile.id()

    private companion object {
        const val LOOKED_UP = 10
        const val OVERVIEW = 300
        const val HAND_OFFS = 8
        const val ALL = "all"
        const val NONE = "none"
    }
}

/**
 * (Un)monitors [season] of this Sonarr's series [seriesId] and every episode of it. Sonarr carries a season's flag down
 * to its episodes only when the flag changes: an episode wanted on its own in a season that isn't would otherwise stay
 * wanted, and be looked for again after a delete or a stop.
 */
internal suspend fun ApiClient.monitorSeason(seriesId: Int, season: Int, monitored: Boolean): JsonObject {
    val series = get("/api/v3/series/$seriesId").jsonObject
    val seasons = JsonArray(series["seasons"].arr().map {
        if (it["seasonNumber"].int() == season) JsonObject(it.jsonObject + ("monitored" to JsonPrimitive(monitored))) else it
    })
    put("/api/v3/series/$seriesId", JsonObject(series + ("seasons" to seasons)))
    val left = get("/api/v3/episode", "seriesId" to seriesId, "seasonNumber" to season).arr()
        .filter { it["seasonNumber"].int() == season && it["monitored"].bool() != monitored }
        .mapNotNull { it["id"].int() }
    if (left.isNotEmpty()) {
        put("/api/v3/episode/monitor", buildJsonObject {
            putJsonArray("episodeIds") { left.forEach { add(JsonPrimitive(it)) } }
            put("monitored", monitored)
        })
    }
    return series
}

/**
 * Sonarr's episode of [listed] that Couchdog showed: [season], [number] as Sonarr numbers it when the numbers were
 * Sonarr's own ([shown] without an air date), else the one that aired then (a day either way, as TheTVDB and TMDB date
 * an episode by different time zones), by number when that's it, by name when two did; null when none is.
 */
internal fun episodeShown(listed: List<JsonElement>, season: Int, number: Int, shown: EpisodeDescription?): JsonElement? {
    val byNumber = listed.firstOrNull { it["seasonNumber"].int() == season && it["episodeNumber"].int() == number }
    val date = shown?.airDate?.let { runCatching { LocalDate.parse(it.take(DATE)) }.getOrNull() } ?: return byNumber
    fun daysOff(e: JsonElement): Long? = e["airDate"].str()?.let { runCatching { LocalDate.parse(it.take(DATE)) }.getOrNull() }
        ?.let { abs(ChronoUnit.DAYS.between(date, it)) }
    if (byNumber != null && (daysOff(byNumber) ?: Long.MAX_VALUE) <= 1) return byNumber
    for (within in 0L..1L) {
        val aired = listed.filter { (daysOff(it) ?: Long.MAX_VALUE) <= within }
        aired.singleOrNull()?.let { return it }
        shown.name?.let { n -> aired.firstOrNull { it["title"].str()?.lowercase() == n.lowercase() } }?.let { return it }
        if (aired.isNotEmpty()) return null
    }
    return null
}

private const val DATE = 10
