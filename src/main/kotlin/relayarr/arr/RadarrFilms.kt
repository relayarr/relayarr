package relayarr.arr

import kotlinx.serialization.json.JsonElement
import relayarr.protocol.Description
import relayarr.protocol.Episode
import relayarr.protocol.FileOf
import relayarr.protocol.Import
import relayarr.protocol.Quality
import relayarr.protocol.Title
import relayarr.protocol.Upcoming
import relayarr.source.PathMap
import relayarr.source.Source
import java.time.Instant

/** Radarr, as the connector's film source. */
class RadarrFilms(
    radarr: ApiClient,
    paths: PathMap,
    override val key: String = "films",
    override val setup: List<relayarr.protocol.SetupField> = emptyList(),
    override val downloads: relayarr.downloads.Downloads? = null,
    override val actions: relayarr.arr.Actions? = null,
    newTitles: NewTitles = NewTitles(radarr, paths),
    override val own: Boolean = false,
    override val folderNotes: relayarr.source.FolderNotes = relayarr.source.FolderNotes(),
) : Arr(radarr, paths, newTitles), Source {
    override val kind = "movie"
    override val name = "Movies"
    override val app: String get() = appAddress
    override val pieces: List<String> = listOfNotNull("downloads".takeIf { downloads != null }) + actions?.pieces.orEmpty()

    override suspend fun titles(): List<Title> {
        val qualities = runCatching { qualities() }.getOrDefault(emptyList()).associateBy { it.id }
        return client.get("/api/v3/movie").arr().mapNotNull { title(it, qualities[it["qualityProfileId"].int()]) }.sortedBy { it.id }
    }

    override suspend fun title(id: Int): Title? = orNull { client.get("/api/v3/movie/$id") }?.let { title(it, quality(it["qualityProfileId"].int())) }

    /** By TMDB's id where it's given (Radarr asks for one film by it), else from the list. */
    override suspend fun titlesByIds(ids: Map<String, String>): List<Title> {
        val tmdb = ids["tmdb"]?.toIntOrNull()
        val found = if (tmdb != null) {
            client.get("/api/v3/movie", "tmdbId" to tmdb).arr().mapNotNull { title(it, quality(it["qualityProfileId"].int())) }
                .filter { sameTitle(ids, it.ids) }
        } else {
            emptyList()
        }
        if (found.isNotEmpty() || ids.keys == setOf("tmdb")) return found
        return titles().filter { sameTitle(ids, it.ids) }
    }

    /** Films have none. */
    override suspend fun episodes(titleId: Int, pictures: Boolean): List<Episode>? = orNull { client.get("/api/v3/movie/$titleId") }?.let { emptyList() }

    override suspend fun showOf(episodeId: Int): Int? = null

    override suspend fun importsSince(since: Instant): List<Import> = firstImports(since, "movieFileDeleted", "includeMovie" to true) { it["movieId"].int() }
        // Radarr's history leaves out hasFile; movieFileId is 0 once the file is gone.
        .filter { (it["movie"]["movieFileId"].int() ?: 0) > 0 }
        .mapNotNull { h ->
            val movie = h["movie"]
            Import(
                title = h["movieId"].int() ?: return@mapNotNull null,
                name = movie["title"].str(),
                year = movie["year"].int()?.takeIf { it > 0 },
                ids = catalogueIds(movie["tmdbId"].int(), null, movie["imdbId"].str()),
                at = time(h["date"].str()) ?: return@mapNotNull null,
            )
        }

    /**
     * Films it's waiting for that can be had at home between [from] and [to]: their digital release, else their disc,
     * whichever falls in the range first. A film only in cinemas then isn't: nothing can be got of it yet.
     */
    override suspend fun upcoming(from: Instant, to: Instant): List<Upcoming> =
        client.get("/api/v3/calendar", "start" to from.toString(), "end" to to.toString()).arr()
            .filter { it["hasFile"].bool() != true }
            .mapNotNull { m ->
                val at = RELEASES.firstNotNullOfOrNull { key ->
                    m[key].str()?.let { runCatching { Instant.parse(it) }.getOrNull() }?.takeIf { !it.isBefore(from) && !it.isAfter(to) }
                } ?: return@mapNotNull null
                Upcoming(title = m["id"].int() ?: return@mapNotNull null, name = m["title"].str(), at = at.toString())
            }

    override suspend fun files(titleId: Int): List<FileOf>? {
        val movie = orNull { client.get("/api/v3/movie/$titleId") } ?: return null
        val file = movie["movieFile"]
        val id = file["id"].int()?.takeIf { it > 0 } ?: return emptyList()
        val path = path(file["path"].str()) ?: return emptyList()
        return listOf(FileOf(id = id, path = path, sizeBytes = file["size"].long() ?: 0))
    }

    /** Radarr's movie in the protocol's terms; null without an id, or with no catalogue's id at all. */
    private fun title(movie: JsonElement, quality: Quality?): Title? {
        val id = movie["id"].int()?.takeIf { it > 0 } ?: return null
        val file = movie["movieFile"]
        return Title(
            id = id,
            kind = kind,
            ids = catalogueIds(movie["tmdbId"].int(), null, movie["imdbId"].str()) ?: return null,
            path = path(movie["path"].str()),
            file = path(file["path"].str()),
            fileAddedAt = time(file["dateAdded"].str()),
            wanted = movie["monitored"].bool() == true,
            hasFile = movie["hasFile"].bool() == true,
            addedAt = time(movie["added"].str()),
            description = Description(
                name = movie["title"].str()?.takeIf { it.isNotBlank() } ?: "Movie $id",
                year = movie["year"].int()?.takeIf { it > 0 },
                overview = movie["overview"].str()?.takeIf { it.isNotBlank() },
                rating = movie["certification"].str()?.takeIf { it.isNotBlank() },
                runtimeMinutes = movie["runtime"].int()?.takeIf { it > 0 },
                // When it can be had at home: digital or disc, else cinemas.
                released = date(movie["digitalRelease"].str() ?: movie["physicalRelease"].str() ?: movie["inCinemas"].str()),
                genres = movie["genres"].arr().mapNotNull { g -> g.str()?.takeIf { it.isNotBlank() } },
                poster = image(movie, "poster"),
                backdrop = image(movie, "fanart"),
            ),
            quality = quality,
        )
    }

    private companion object {
        val RELEASES = listOf("digitalRelease", "physicalRelease")
    }
}
