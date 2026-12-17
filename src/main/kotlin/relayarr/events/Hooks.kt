package relayarr.events

import relayarr.protocol.EpisodeNumber
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import relayarr.arr.ApiClient
import relayarr.arr.itemIdOf
import relayarr.arr.queueRecords
import relayarr.arr.arr
import relayarr.arr.bool
import relayarr.arr.get
import relayarr.arr.int
import relayarr.arr.str
import java.security.MessageDigest
import java.util.Base64
import kotlin.time.Duration.Companion.seconds

/**
 * Sonarr's and Radarr's webhooks (the "Relayarr" connection setup adds to each), over the apps' own network, signed in
 * with HTTP Basic, the password being [secret]. As events (spec §7), for the source each app is ([sources]: `sonarr`
 * → `shows`): an import of a first copy is `imported`; a download they can't finish on their own ("Manual Interaction
 * Required") is `stuck`; an upgrade's replaced files, a deleted file or a deleted title's folder are `files_gone`; a
 * rename `files_renamed`; an upgrade's files `files_replaced`, after their `files_gone`; anything else (a grab, a
 * failure, a deletion) `changed`. "Test", from the app's own settings page, is only answered.
 */
fun Route.hookRoutes(secret: String, events: Events, sources: Map<String, String>, queues: Map<String, ApiClient>) =
    hookRoutes(secret, { events }, sources) { queues }

/** As above, with the [events] and the apps' [queues] as they are now (they change as the household changes its apps). */
fun Route.hookRoutes(secret: String, events: () -> Events, sources: Map<String, String>, queues: () -> Map<String, ApiClient>) {
    fun ApplicationCall.authorized(): Boolean {
        val header = request.headers[HttpHeaders.Authorization]?.takeIf { it.startsWith("Basic ") } ?: return false
        val password = runCatching { Base64.getDecoder().decode(header.removePrefix("Basic ").trim()).decodeToString() }
            .getOrNull()?.substringAfter(':', missingDelimiterValue = "") ?: return false
        return MessageDigest.isEqual(password.toByteArray(), secret.toByteArray())
    }

    post("/hooks/{app}") {
        val app = call.parameters["app"]
        val source = sources[app] ?: return@post call.respond(HttpStatusCode.NotFound)
        if (!call.authorized()) return@post call.respond(HttpStatusCode.Unauthorized)
        val body = runCatching { Json.parseToJsonElement(call.receiveText()) }.getOrNull() ?: return@post call.respond(HttpStatusCode.BadRequest)
        val events = events()
        val queues = queues()
        val films = app == "radarr"
        val item = if (films) "movie" else "series"
        val id = body[item]["id"].int()
        events.filesGone(source, body.goneFiles())
        events.filesRenamed(source, body.renamedFiles())
        events.filesReplaced(source, body.replacedFiles())
        when (body["eventType"].str()) {
            "Test", null -> Unit
            "Download" -> when {
                id == null -> events.changed(source, null)
                body["isUpgrade"].bool() == true -> {
                    // Never told as a first copy, by the history's catch-up either.
                    events.upgraded(source, id, body.episodes(), body["downloadId"].str())
                    events.changed(source, id)
                }
                // A show's import naming no episode says nothing of what arrived (as Couchdog had it).
                !films && body.episodes().isEmpty() -> events.changed(source, id)
                // Timed by its history record, as `GET imports` has it; not found there yet, history's catch-up tells it.
                else -> importTimes(queues[app], films, body["downloadId"].str(), id, body.episodes())?.forEach { (at, episodes) ->
                    events.imported(source, id, episodes, body["downloadId"].str(), at)
                }
            }
            "ManualInteractionRequired" -> if (id != null) {
                val item = body["downloadId"].str()?.let { queueItem(queues[app], it) }
                events.stuck(source, id, body.episodes(), item, body.problem(), body[if (films) "movie" else "series"]["title"].str())
            }
            else -> events.changed(source, id)
        }
        call.respond(HttpStatusCode.NoContent)
    }
}

/**
 * The import's time from its history records (by its download, or for a manual import, which has none, its latest
 * record without one; and the film or each episode), as `GET imports` gives
 * it ([relayarr.arr.time]): the episodes grouped by their record's time, or null when the history doesn't have them all
 * yet (looked for a few times, a moment apart, as the app may write it just after its webhook).
 */
private suspend fun importTimes(client: ApiClient?, films: Boolean, download: String?, title: Int, episodes: List<EpisodeNumber>): List<Pair<String, List<EpisodeNumber>>>? {
    if (client == null) return null
    // A manual import has no download: its records are the ones without one, from the last few minutes.
    val since = java.time.Instant.now().minus(if (download == null) MANUAL_WITHIN else java.time.Duration.ofDays(1))
    repeat(IMPORT_LOOKS) { look ->
        if (look > 0) kotlinx.coroutines.delay(IMPORT_LOOK_EVERY)
        val records = runCatching {
            client.get("/api/v3/history/since", "date" to since.toString(), "eventType" to "downloadFolderImported").arr()
        }.getOrNull().orEmpty().filter { it["downloadId"].str() == download }
        // The latest for each, should a manual import have come in before for the same.
        fun latest(match: (kotlinx.serialization.json.JsonElement) -> Boolean) = records.filter(match).maxByOrNull { it["date"].str().orEmpty() }
        if (films) {
            latest { it["movieId"].int() == title }?.let { r -> relayarr.arr.time(r["date"].str())?.let { return listOf(it to emptyList()) } }
        } else {
            val times = episodes.map { e -> latest { it["episodeId"].int() == e.id }?.let { relayarr.arr.time(it["date"].str()) } }
            if (times.all { it != null }) return episodes.zip(times).groupBy({ it.second!! }, { it.first }).toList()
        }
    }
    return null
}

private const val IMPORT_LOOKS = 3
private val MANUAL_WITHIN = java.time.Duration.ofMinutes(10)
private val IMPORT_LOOK_EVERY = 1.seconds

/** The episodes an event names. */
private fun JsonElement.episodes(): List<EpisodeNumber> = this["episodes"].arr().mapNotNull { e ->
    EpisodeNumber(e["seasonNumber"].int() ?: return@mapNotNull null, e["episodeNumber"].int() ?: return@mapNotNull null, e["id"].int()?.takeIf { it > 0 })
}

/** What the app says is wrong with a download: the first of its status messages. */
private fun JsonElement.problem() = this["downloadStatusMessages"].arr()
    .flatMap { it["messages"].arr().mapNotNull { m -> m.str() } }
    .firstOrNull { it.isNotBlank() }

/** What an event says left the library: an upgrade's replaced files, a deleted file, a deleted title's folder. */
private fun JsonElement.goneFiles(): List<String> = buildList {
    this@goneFiles["deletedFiles"].arr().mapNotNullTo(this) { it["path"].str() }
    when (this@goneFiles["eventType"].str()) {
        "EpisodeFileDelete" -> this@goneFiles["episodeFile"]["path"].str()?.let(::add)
        "MovieFileDelete" -> this@goneFiles["movieFile"]["path"].str()?.let(::add)
        "SeriesDelete" -> this@goneFiles["series"]["path"].str()?.let(::add)
        "MovieDelete" -> (this@goneFiles["movie"]["folderPath"].str() ?: this@goneFiles["movie"]["path"].str())?.let(::add)
    }
}

/** A rename's files, from and to. */
private fun JsonElement.renamedFiles(): List<Pair<String, String>> =
    (this["renamedEpisodeFiles"].arr() + this["renamedMovieFiles"].arr()).mapNotNull { f ->
        val from = f["previousPath"].str() ?: return@mapNotNull null
        val to = f["path"].str() ?: return@mapNotNull null
        from to to
    }

/** An upgrade's replaced files, each to the file that replaced it. */
private fun JsonElement.replacedFiles(): List<Pair<String, String>> {
    if (this["eventType"].str() != "Download" || this["isUpgrade"].bool() != true) return emptyList()
    val to = (this["movieFile"]["path"].str() ?: this["episodeFile"]["path"].str()) ?: return emptyList()
    return this["deletedFiles"].arr().mapNotNull { it["path"].str()?.let { from -> from to to } }
}

/** The queue item a download is, by its download client's id ([itemIdOf]): what `fixes_stuck` takes. Null when it can't be told. */
private suspend fun queueItem(app: ApiClient?, downloadId: String): Int? = runCatching {
    val queue = app ?: return@runCatching null
    itemIdOf(queueRecords { page, size -> queue.getWithin(5.seconds, "/api/v3/queue", "page" to page, "pageSize" to size) }.filter { it["downloadId"].str() == downloadId })
}.getOrNull()
