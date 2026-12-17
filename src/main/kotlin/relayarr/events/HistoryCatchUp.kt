package relayarr.events

import relayarr.protocol.EpisodeNumber
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement
import org.slf4j.LoggerFactory
import relayarr.arr.ApiClient
import relayarr.arr.arr
import relayarr.arr.get
import relayarr.arr.int
import relayarr.arr.str
import relayarr.protocol.ProtocolJson
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.time.Instant
import kotlin.time.Duration.Companion.minutes

/**
 * What a webhook may have missed (Relayarr stopped, restarting, or the apps' connection off): the apps' import
 * history, read where it was left off ([marks], kept in `marks.json` across restarts) at start and every [every], each
 * first copy imported since told as `imported`, once whichever saw it first ([Events.imported]). Upgrades aren't first
 * copies: an import beside an upgrade's deletion of the same item is left out. Its first look only notes where the
 * history is: nothing from before Relayarr is told.
 */
class HistoryCatchUp(
    private val apps: List<Watched>,
    private val events: Events,
    private val folder: Path,
    private val every: kotlin.time.Duration = 1.minutes,
) {
    /** An app's history, told as [source]'s; [films] for Radarr's. */
    class Watched(val client: ApiClient, val source: String, val films: Boolean)

    @Serializable
    data class Mark(val id: Int, val date: String)

    private val file = folder.resolve("marks.json")
    private val serializer = MapSerializer(String.serializer(), Mark.serializer())
    private val marks: MutableMap<String, Mark> =
        if (Files.exists(file)) ProtocolJson.decodeFromString(serializer, Files.readString(file)).toMutableMap() else mutableMapOf()
    /** Each source whose app's history can't be read now, and why, for its health. */
    private val failing = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** What's wrong with following [source]'s app's history, in words for its health; none when it's read. */
    fun problemsFor(source: String): List<String> = listOfNotNull(failing[source])

    suspend fun run() {
        while (true) {
            apps.forEach { look(it) }
            delay(every)
        }
    }

    /** One look at [app]'s history since its mark. */
    suspend fun look(app: Watched) {
        try {
            val mark = marks[app.source]
            if (mark == null) {
                val newest = app.client.get("/api/v3/history", "page" to 1, "pageSize" to 1, "sortKey" to "date", "sortDirection" to "descending")["records"]
                    .arr().firstOrNull()
                save(app.source, newest?.let(::markOf) ?: Mark(0, Instant.EPOCH.toString()))
                if (failing.remove(app.source) != null) log.info("{}'s history can be read again", app.client.name)
                return
            }
            val include = if (app.films) arrayOf<Pair<String, Any?>>("includeMovie" to true) else arrayOf("includeEpisode" to true)
            val since = app.client.get("/api/v3/history/since", "date" to mark.date, *include).arr()
            val newer = since.filter { (it["id"].int() ?: 0) > mark.id }.sortedBy { it["id"].int() }
            val imports = newer.filter { it["eventType"].str() == IMPORTED }
            // An upgrade's deletion can come a moment before its import, behind the mark: read from a little before it.
            val upgrades = if (imports.isEmpty()) emptyList() else {
                val from = instant(mark.date)?.minus(UPGRADE_WINDOW)?.toString() ?: mark.date
                app.client.get("/api/v3/history/since", "date" to from, "eventType" to if (app.films) "movieFileDeleted" else "episodeFileDeleted").arr()
                    .filter { it["data"]["reason"].str() == UPGRADE }
            }
            val titleHistory = mutableMapOf<Int, List<JsonElement>>()
            for (record in imports) {
                val item = itemOf(record, app.films) ?: continue
                val at = instant(record["date"].str()) ?: continue
                if (upgrades.any { u -> itemOf(u, app.films) == item && instant(u["date"].str())?.let { Duration.between(it, at).abs() <= UPGRADE_WINDOW } == true }) continue
                val title = record[if (app.films) "movieId" else "seriesId"].int() ?: continue
                // An item that already had a copy (imported before, and not deleted since but for an upgrade) is upgraded.
                val history = titleHistory.getOrPut(title) { titleHistory(app, title) }
                if (hadCopy(history, item, record["id"].int() ?: 0, app.films)) continue
                val episodes = if (app.films) {
                    emptyList()
                } else {
                    val e = record["episode"]
                    listOfNotNull(e["seasonNumber"].int()?.let { s -> e["episodeNumber"].int()?.let { n -> EpisodeNumber(s, n, record["episodeId"].int()) } })
                }
                // A show's import names its episodes; one whose record doesn't say which is a change, as with the webhook.
                if (!app.films && episodes.isEmpty()) {
                    events.changed(app.source, title)
                    continue
                }
                events.imported(app.source, title, episodes, record["downloadId"].str(), relayarr.arr.time(record["date"].str()) ?: continue)
            }
            newer.lastOrNull()?.let(::markOf)?.let { save(app.source, it) }
            if (failing.remove(app.source) != null) log.info("{}'s history can be read again", app.client.name)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val said = relayarr.setup.said(e)
            if (failing.put(app.source, "Relayarr can't read ${app.client.name}'s history, so some news may be missed.") == null) {
                log.warn("{}'s history can't be read ({}): trying again every {}", app.client.name, said, every)
            }
        }
    }

    private suspend fun titleHistory(app: Watched, title: Int): List<JsonElement> =
        if (app.films) app.client.get("/api/v3/history/movie", "movieId" to title).arr()
        else app.client.get("/api/v3/history/series", "seriesId" to title).arr()

    /** Whether [item] had a copy before the import [importId]: an earlier import of it, with no deletion since but an upgrade's. */
    private fun hadCopy(history: List<JsonElement>, item: Int, importId: Int, films: Boolean): Boolean {
        val before = history.filter { itemOf(it, films) == item && (it["id"].int() ?: 0) < importId }.sortedBy { it["id"].int() }
        val lastImport = before.lastOrNull { it["eventType"].str() == IMPORTED } ?: return false
        return before.none { (it["id"].int() ?: 0) > (lastImport["id"].int() ?: 0) && it["eventType"].str() in DELETED && it["data"]["reason"].str() != UPGRADE }
    }

    private fun itemOf(record: JsonElement, films: Boolean): Int? = record[if (films) "movieId" else "episodeId"].int()

    private fun markOf(record: JsonElement): Mark? {
        val id = record["id"].int() ?: return null
        return Mark(id, record["date"].str() ?: return null)
    }

    @Synchronized
    private fun save(source: String, mark: Mark) {
        marks[source] = mark
        Files.createDirectories(folder)
        val temp = folder.resolve("marks.json.new")
        Files.writeString(temp, ProtocolJson.encodeToString(serializer, marks))
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
    }

    private companion object {
        val log = LoggerFactory.getLogger(HistoryCatchUp::class.java)
        const val IMPORTED = "downloadFolderImported"
        val DELETED = setOf("episodeFileDeleted", "movieFileDeleted")
        const val UPGRADE = "Upgrade"
        val UPGRADE_WINDOW: Duration = Duration.ofMinutes(5)

        fun instant(text: String?): Instant? = text?.let { runCatching { Instant.parse(it) }.getOrNull() }
    }
}
