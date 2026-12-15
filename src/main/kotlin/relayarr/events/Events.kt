package relayarr.events

import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import relayarr.pairing.Pairing
import relayarr.protocol.ProtocolJson
import relayarr.source.PathMap
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Clock
import java.time.Instant

/** An episode an event is about: its season and number, and the source's id for it. */
data class EventEpisode(val season: Int, val number: Int, val id: Int? = null)

/**
 * What happens in the apps, as events (spec §7) in every stream a source has: one for each Couchdog paired with it.
 * Paths are mapped into Couchdog's space ([paths]). An import is told once, whether the webhook or the history's
 * catch-up saw it first ([seen], by its download and episode).
 */
class Events(
    private val log: EventLog,
    private val delivery: Delivery,
    private val pairings: () -> List<Pairing>,
    private val paths: PathMap,
    private val seen: Seen,
) {
    /**
     * The first copy of [episodes] of [title] (a film: none; a show's always names them, the webhook and the history's
     * catch-up telling a change instead where they can't say which) arrived, from [download]; told once for each. [at] is the
     * import's own time, its history record's date as `GET imports` gives it ([relayarr.arr.time]): the event and that
     * entry carry the same `at`, which never changes.
     */
    fun imported(source: String, title: Int, episodes: List<EventEpisode>, download: String?, at: String) {
        val keys = keys(source, title, episodes, download)
        val new = if (episodes.isEmpty()) emptyList() else episodes.filterIndexed { i, _ -> !seen.has(keys[i]) }
        if (episodes.isEmpty() && seen.has(keys.single())) return
        if (episodes.isNotEmpty() && new.isEmpty()) return
        emit(source, buildJsonObject {
            put("at", at)
            put("type", "imported")
            put("title", title)
            if (new.isNotEmpty()) put("episodes", episodesJson(new))
        })
        // Seen only once its event is written: a crash between the two tells it again, never not at all.
        seen.note(keys)
    }

    /** An upgrade's import, never told as a first copy: noted, so the history's catch-up doesn't tell it either. */
    fun upgraded(source: String, title: Int, episodes: List<EventEpisode>, download: String?) = seen.note(keys(source, title, episodes, download))

    private fun keys(source: String, title: Int, episodes: List<EventEpisode>, download: String?): List<String> =
        if (episodes.isEmpty()) listOf("$source:$title:-:${download.orEmpty()}")
        else episodes.map { "$source:$title:${it.id ?: "${it.season}x${it.number}"}:${download.orEmpty()}" }

    fun stuck(source: String, title: Int, episodes: List<EventEpisode>, item: Int?, problem: String?, name: String?) = emit(source, buildJsonObject {
        put("type", "stuck")
        put("title", title)
        if (episodes.isNotEmpty()) put("episodes", episodesJson(episodes))
        item?.let { put("item", it) }
        problem?.takeIf { it.isNotBlank() }?.let { put("problem", it) }
        name?.takeIf { it.isNotBlank() }?.let { put("name", it) }
    })

    fun changed(source: String, title: Int?) = emit(source, buildJsonObject {
        put("type", "changed")
        title?.let { put("title", it) }
    })

    fun filesGone(source: String, gone: List<String>) {
        if (gone.isEmpty()) return
        emit(source, buildJsonObject {
            put("type", "files_gone")
            put("paths", JsonArray(gone.map { JsonPrimitive(paths.toSpace(it)) }))
        })
    }

    fun filesRenamed(source: String, renames: List<Pair<String, String>>) = moved(source, "files_renamed", "renames", renames)

    fun filesReplaced(source: String, replacements: List<Pair<String, String>>) = moved(source, "files_replaced", "replacements", replacements)

    /** A `test` event in [stream] alone (`POST events/test`); its number, or null when the stream isn't kept. */
    fun test(stream: String): Long? = log.append(stream, buildJsonObject { put("type", "test") })?.also { delivery.nudge(stream) }

    private fun moved(source: String, type: String, field: String, moves: List<Pair<String, String>>) {
        if (moves.isEmpty()) return
        emit(source, buildJsonObject {
            put("type", type)
            put(field, buildJsonArray {
                moves.forEach { (from, to) ->
                    add(buildJsonObject {
                        put("from", paths.toSpace(from))
                        put("to", paths.toSpace(to))
                    })
                }
            })
        })
    }

    private fun emit(source: String, event: JsonObject) {
        for (pairing in pairings()) {
            for (paired in pairing.sources.filter { it.key == source }) {
                if (log.append(paired.stream, event) != null) delivery.nudge(paired.stream)
            }
        }
    }

    private fun episodesJson(episodes: List<EventEpisode>): JsonElement = buildJsonArray {
        episodes.forEach { e ->
            add(buildJsonObject {
                put("season", e.season)
                put("number", e.number)
                e.id?.let { put("id", it) }
            })
        }
    }
}

/** What's been told once already (an import, by its download and episode), kept 7 days in `seen.json`. */
class Seen(private val folder: Path, private val clock: Clock = Clock.systemUTC()) {
    private val file = folder.resolve("seen.json")
    private val serializer = MapSerializer(String.serializer(), String.serializer())
    private val told: MutableMap<String, String> = if (Files.exists(file)) {
        ProtocolJson.decodeFromString(serializer, Files.readString(file)).toMutableMap()
    } else {
        mutableMapOf()
    }

    @Synchronized
    fun has(key: String): Boolean = key in told

    /** Notes [keys] as told. */
    @Synchronized
    fun note(keys: List<String>) {
        if (keys.all { it in told }) return
        val now = clock.instant()
        keys.forEach { told.putIfAbsent(it, now.toString()) }
        told.entries.removeAll { runCatching { Instant.parse(it.value) }.getOrNull()?.isBefore(now.minus(EventLog.KEPT_FOR)) != false }
        Files.createDirectories(folder)
        val temp = folder.resolve("seen.json.new")
        Files.writeString(temp, ProtocolJson.encodeToString(serializer, told))
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
    }
}
