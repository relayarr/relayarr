package relayarr.arr

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import relayarr.protocol.Claim
import relayarr.protocol.Control
import relayarr.protocol.Fix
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

/**
 * Radarr's actions: getting and stopping a film, and the pieces a film has (moved from Couchdog's `RadarrManager` and
 * `MediaService`). A film is found by TMDB's id, else IMDb's; new ones are added with the profile [AddProfile] picks
 * (Relayarr's own in its own Radarr, the household's in theirs: [owns], [profile] as `RELAYARR_RADARR_PROFILE` chose),
 * in its first root folder, looked for at once.
 */
class RadarrActions(
    radarr: ApiClient,
    sab: SabnzbdControl?,
    owns: Boolean = false,
    profile: String? = null,
    /** Which profile new films get: shared with setup, which works it out first. */
    private val addProfile: AddProfile = AddProfile(radarr, "/api/v3/movie", owns, profile),
) : ArrActions(radarr, sab), Actions {

    override val pieces: List<String> = listOf(
        "replaces_copies", "searches_again", "deletes", "changes_quality", "finds_titles", "fixes_stuck", "renames",
    ) + listOfNotNull("controls_downloads".takeIf { sab != null })

    override suspend fun get(request: GetRequest): GetAnswer {
        val kept = keptMovie(request.ids)
        if (kept != null) {
            val id = kept["id"].int()!!
            val here = kept["hasFile"].bool() == true
            val wanted = kept["monitored"].bool() == true
            // Stopped before: wanted again (looked for, unless it's here).
            if (!wanted) {
                client.put("/api/v3/movie/$id", JsonObject(kept + ("monitored" to JsonPrimitive(true))))
                if (!here) client.post("/api/v3/command", moviesSearch(id))
            }
            val said = when {
                here -> "${kept["title"].str()} is already here."
                wanted -> "${kept["title"].str()} is already being got."
                else -> "${kept["title"].str()} is wanted again, and being looked for."
            }
            return GetAnswer(id, emptyList(), Claim(emptyList(), alreadyHere = here, alreadyWanted = wanted && !here), said)
        }
        val found = lookupOne(request.ids) ?: throw Refusal.notFound("No catalogue Radarr looks in knows that movie.")
        val added = client.post("/api/v3/movie", JsonObject(found + mapOf(
            "qualityProfileId" to JsonPrimitive(profileId()),
            "rootFolderPath" to JsonPrimitive(rootFolder()),
            "monitored" to JsonPrimitive(true),
            "minimumAvailability" to JsonPrimitive("released"),
            "addOptions" to buildJsonObject { put("searchForMovie", true) },
        )))
        return GetAnswer(added["id"].int()!!, emptyList(), Claim(emptyList(), alreadyHere = false, alreadyWanted = false), "Getting ${added["title"].str()}.")
    }

    override suspend fun stop(request: StopRequest): Said {
        val movie = keptMovie(request.ids) ?: throw Refusal.notFound("Radarr doesn't keep that movie.")
        val id = movie["id"].int()!!
        if (movie["monitored"].bool() == true) client.put("/api/v3/movie/$id", JsonObject(movie + ("monitored" to JsonPrimitive(false))))
        val dropped = dropQueued(scopeOf(id))
        return Said(downloadsSaid("${movie["title"].str()} isn't being got any more; what's on disk stays.", dropped))
    }

    override suspend fun replace(title: Int, request: Replace): Said {
        val movie = mustHave("/api/v3/movie/$title")
        val file = movie["movieFile"] as? JsonObject ?: throw Refusal.notFound("${movie["title"].str()} has no file to replace.")
        val history = client.get("/api/v3/history/movie", "movieId" to title).arr()
        val copies = turnDown(listOf(file to "/api/v3/moviefile/${file["id"].int()}"), history)
        client.post("/api/v3/command", moviesSearch(title))
        return replacedSaid(copies)
    }

    override suspend fun search(title: Int, request: Search): Said {
        val movie = mustHave("/api/v3/movie/$title")
        client.post("/api/v3/command", moviesSearch(title))
        return Said("Looking for ${movie["title"].str()} now.")
    }

    override suspend fun recycleBin(): RecycleBin = recycleBinOf()

    private fun scopeOf(id: Int) = Scope(
        downloads = { it["movieId"].int() == id },
        searched = { command ->
            val movies = command["body"]["movieIds"].arr().mapNotNull { it.int() }
            when {
                movies == listOf(id) -> Searched.ALONE
                id in movies -> Searched.AMONG
                movies.isEmpty() && command["name"].str() != "RefreshMovie" -> Searched.EVERYTHING
                else -> null
            }
        },
        history = { client.get("/api/v3/history/movie", "movieId" to id).arr() },
    )

    override suspend fun deleteTitle(title: Int): Said {
        val movie = mustHave("/api/v3/movie/$title")
        // Radarr leaves a deleted film's download running in the downloader: no longer wanted first (so nothing grabs
        // it again meanwhile), then its downloads stopped, then deleted, whatever became of the downloads.
        if (movie["monitored"].bool() == true) client.put("/api/v3/movie/$title", JsonObject(movie + ("monitored" to JsonPrimitive(false))))
        val dropped = dropQueued(scopeOf(title))
        val imported = importsOver(dropped)
        client.delete("/api/v3/movie/$title", null, "deleteFiles" to true, "addImportExclusion" to true)
        return Said(downloadsSaid("${movie["title"].str()} is deleted.", dropped, imported, gone = true), buildJsonObject { movie["sizeOnDisk"].long()?.let { put("freedBytes", it) } })
    }

    /** A film has no seasons. */
    override suspend fun deleteSeason(title: Int, season: Int): Said {
        mustHave("/api/v3/movie/$title")
        throw Refusal.notFound("A movie has no seasons.")
    }

    /** A film has no episode files. */
    override suspend fun deleteFiles(title: Int, request: relayarr.protocol.DeleteFiles): Said {
        mustHave("/api/v3/movie/$title")
        throw Refusal.notFound("A movie has no episode files.")
    }

    override suspend fun qualities(): Qualities = qualitiesOf()

    override suspend fun setQuality(title: Int, request: SetQuality): Said =
        setQualityOf("/api/v3/movie/$title", request.quality, if (request.search) moviesSearch(title) else null)

    override suspend fun lookup(query: String, kind: String?): FoundList {
        if (kind != null && kind != "movie") return FoundList(emptyList())
        return FoundList(client.getWithin(LOOKUP_WITHIN, "/api/v3/movie/lookup", "term" to query).arr().take(LOOKED_UP).mapNotNull(::found))
    }

    override suspend fun fix(item: Int, request: Fix): Said = fixQueued(item, request.action) { queued, candidates ->
        candidates.map { c ->
            buildJsonObject {
                put("path", c["path"].str())
                put("movieId", queued["movieId"].int())
                put("quality", c["quality"] ?: JsonObject(emptyMap()))
                put("languages", c["languages"] ?: kotlinx.serialization.json.JsonArray(emptyList()))
                put("downloadId", queued["downloadId"].str())
            }
        }
    }

    override suspend fun rename(title: Int, request: Rename): Said {
        mustHave("/api/v3/movie/$title")
        return renameOf("movieId", title, "movieFileId", request.apply)
    }

    override suspend fun control(request: Control): Said = controlOf(request)

    /** Radarr's film by any of [ids] it knows: TMDB's, else IMDb's. */
    private suspend fun keptMovie(ids: Map<String, String>): JsonObject? {
        // The filter's answer checked, never trusted: an app that ignores it answers its whole library.
        ids["tmdb"]?.toIntOrNull()?.let { tmdb -> client.get("/api/v3/movie", "tmdbId" to tmdb).arr().firstOrNull { it["tmdbId"].int() == tmdb }?.let { return it.jsonObject } }
        val imdb = ids["imdb"] ?: return null
        return client.get("/api/v3/movie").arr().firstOrNull { it["imdbId"].str() == imdb }?.jsonObject
    }

    /** The film [ids] name, as Radarr's catalogue has it; null when it knows none of them. */
    private suspend fun lookupOne(ids: Map<String, String>): JsonObject? {
        // Each answer only when it carries the id asked for.
        ids["tmdb"]?.toIntOrNull()?.let { tmdb ->
            lookedUp { client.get("/api/v3/movie/lookup/tmdb", "tmdbId" to tmdb) }?.takeIf { it["tmdbId"].int() == tmdb }?.let { return it }
        }
        ids["imdb"]?.let { imdb -> lookedUp { client.get("/api/v3/movie/lookup/imdb", "imdbId" to imdb) }?.takeIf { it["imdbId"].str() == imdb }?.let { return it } }
        return null
    }

    /** An answer that's a film (with a TMDB id), else null: a catalogue's 404, or an empty answer, is "it doesn't know it". */
    private suspend fun lookedUp(read: suspend () -> kotlinx.serialization.json.JsonElement): JsonObject? = try {
        (read() as? JsonObject)?.takeIf { (it["tmdbId"].int() ?: 0) > 0 }
    } catch (e: ApiException) {
        if (e.status == NOT_FOUND || e.status == BAD_REQUEST) null else throw e
    }

    private fun found(m: kotlinx.serialization.json.JsonElement): Found? = Found(
        ids = catalogueIds(m["tmdbId"].int(), null, m["imdbId"].str()) ?: return null,
        kind = "movie",
        name = m["title"].str()?.takeIf { it.isNotBlank() } ?: return null,
        year = m["year"].int()?.takeIf { it > 0 },
        // The first day it could be seen anywhere (spec §6.2), where a kept film's date is when it can be had at home.
        released = listOf("inCinemas", "digitalRelease", "physicalRelease").mapNotNull { date(m[it].str()) }.minOrNull(),
        overview = m["overview"].str()?.takeIf { it.isNotBlank() }?.take(OVERVIEW),
        poster = image(m, "poster"),
        title = m["id"].int()?.takeIf { it > 0 },
    )

    private suspend fun profileId(): Int = addProfile.id()

    private suspend fun rootFolder(): String = client.get("/api/v3/rootfolder").arr().firstOrNull()?.get("path").str()
        ?: throw Refusal.notReady("Radarr has no root folder yet.")

    private fun moviesSearch(id: Int) = buildJsonObject {
        put("name", "MoviesSearch")
        putJsonArray("movieIds") { add(JsonPrimitive(id)) }
    }

    private companion object {
        const val NOT_FOUND = 404
        const val BAD_REQUEST = 400
        const val LOOKED_UP = 10
        const val OVERVIEW = 300
    }
}
