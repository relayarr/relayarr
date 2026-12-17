package relayarr.events

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.jsonPrimitive
import relayarr.protocol.ProtocolJson
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Each stream's events (spec §7), kept 7 days in [folder]: `<stream>.jsonl`, one event a line, written as each
 * happens, and `streams.json` with each stream's last number written and taken, so numbers are never reused across
 * restarts and nothing taken is sent again.
 */
class EventLog(private val folder: Path, private val clock: Clock = Clock.systemUTC()) {
    /** A stream's numbers: the last written ([last]), the last Couchdog took ([taken]), and whether it [ended]. */
    @Serializable
    data class Stream(val last: Long = 0, val taken: Long = 0, val ended: Boolean = false)

    @Serializable
    private data class Streams(val streams: Map<String, Stream> = emptyMap())

    private val streamsFile = folder.resolve("streams.json")
    private val streams: MutableMap<String, Stream>
    private val events = mutableMapOf<String, MutableList<JsonObject>>()

    init {
        Files.createDirectories(folder)
        streams = if (Files.exists(streamsFile)) {
            ProtocolJson.decodeFromString(Streams.serializer(), Files.readString(streamsFile)).streams.toMutableMap()
        } else {
            mutableMapOf()
        }
        for (stream in streams.keys.toList()) {
            val kept = readKept(stream)
            events[stream] = kept
            // The log is what's durable: each line carries its number, written and synced before anything else knows
            // of it. A last number taken from it, never from streams.json alone, is never handed out twice.
            val logged = kept.lastOrNull()?.get("seq")?.jsonPrimitive?.long ?: 0
            val state = streams.getValue(stream)
            if (logged > state.last) streams[stream] = state.copy(last = logged)
        }
        prune()
    }

    /** Starts [stream] (at 1) if it isn't kept yet. */
    @Synchronized
    fun open(stream: String) {
        if (stream in streams) return
        streams[stream] = Stream()
        events[stream] = mutableListOf()
        saveStreams()
    }

    /** Forgets [stream] and its events (unpaired, or answered `unknown_stream`). */
    @Synchronized
    fun close(stream: String) {
        if (streams.remove(stream) == null) return
        events.remove(stream)
        Files.deleteIfExists(file(stream))
        saveStreams()
    }

    /** Ends [stream]: Couchdog no longer knows it. Its number stays kept, so it's never started again. */
    @Synchronized
    fun end(stream: String) {
        val state = streams[stream] ?: return
        streams[stream] = state.copy(ended = true)
        events[stream]?.clear()
        Files.deleteIfExists(file(stream))
        saveStreams()
    }

    @Synchronized
    fun streams(): Set<String> = streams.keys.toSet()

    /**
     * [stream]'s events as its file keeps them, each a complete line: one cut off by a write that didn't finish (the
     * machine stopped) is cut from the file too, so it's never taken for an event or written after.
     */
    private fun readKept(stream: String): MutableList<JsonObject> {
        val file = file(stream)
        if (!Files.exists(file)) return mutableListOf()
        val bytes = Files.readAllBytes(file)
        val complete = bytes.lastIndexOf('\n'.code.toByte()) + 1
        if (complete < bytes.size) java.nio.channels.FileChannel.open(file, StandardOpenOption.WRITE).use { it.truncate(complete.toLong()) }
        return String(bytes, 0, complete, Charsets.UTF_8).lines().filter { it.isNotBlank() }
            .mapNotNull { runCatching { ProtocolJson.parseToJsonElement(it) as JsonObject }.getOrNull() }.toMutableList()
    }

    /**
     * Writes [event] (its fields, with `type`) as the next in [stream], numbered and timed (now, unless it carries its
     * own `at`); its number, or null when the stream isn't kept.
     */
    @Synchronized
    fun append(stream: String, event: JsonObject): Long? {
        val state = streams[stream]?.takeIf { !it.ended } ?: return null
        val seq = state.last + 1
        val written = JsonObject(mapOf("seq" to JsonPrimitive(seq), "at" to JsonPrimitive(clock.instant().toString())) + event)
        // Appended and synced: once this returns, the event and its number outlive a crash together.
        java.nio.channels.FileChannel.open(file(stream), StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE).use { channel ->
            channel.write(java.nio.ByteBuffer.wrap((written.toString() + "\n").toByteArray()))
            channel.force(true)
        }
        events.getValue(stream) += written
        streams[stream] = state.copy(last = seq)
        saveStreams()
        return seq
    }

    @Synchronized
    fun stream(stream: String): Stream? = streams[stream]

    /**
     * Couchdog took up to [taken] in [stream], as it said: lower than before too (a Couchdog restored from a backup),
     * so what it lacks is sent again.
     */
    @Synchronized
    fun taken(stream: String, taken: Long) {
        val state = streams[stream] ?: return
        val now = taken.coerceIn(0, state.last)
        if (now == state.taken) return
        streams[stream] = state.copy(taken = now)
        saveStreams()
    }

    /** The first event [stream] still keeps after [after]: from max([after] + 1, the earliest kept), never a number it no longer has. */
    @Synchronized
    fun sendable(stream: String, after: Long, limit: Int = PAGE): List<JsonObject> =
        events[stream].orEmpty().filter { it.seq() > after }.take(limit)

    /** The first event [stream] still keeps; keeping none, the number its next event will have. */
    @Synchronized
    fun first(stream: String): Long = events[stream]?.firstOrNull()?.seq() ?: ((streams[stream]?.last ?: 0L) + 1)

    /** [stream]'s events after [after], at most [limit]; null when some of them are older than it keeps (`gone`). */
    @Synchronized
    fun after(stream: String, after: Long, limit: Int = PAGE): List<JsonObject>? {
        val kept = events[stream] ?: return emptyList()
        val first = kept.firstOrNull()?.seq() ?: (streams.getValue(stream).last + 1)
        if (after < first - 1) return null
        return kept.filter { it.seq() > after }.take(limit)
    }

    /** Drops what's older than 7 days, keeping the numbers where they were. */
    @Synchronized
    fun prune() {
        val oldest = clock.instant().minus(KEPT_FOR)
        for ((stream, kept) in events) {
            val young = kept.filter { e -> runCatching { Instant.parse(e["at"]!!.jsonPrimitive.content) }.getOrNull()?.isAfter(oldest) != false }
            if (young.size == kept.size) continue
            kept.clear()
            kept += young
            val temp = folder.resolve("$stream.jsonl.new")
            Files.writeString(temp, young.joinToString("") { it.toString() + "\n" })
            Files.move(temp, file(stream), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun file(stream: String): Path {
        require(SAFE.matches(stream)) { "Not a stream id of this connector's: $stream" }
        return folder.resolve("$stream.jsonl")
    }

    private fun saveStreams() {
        val temp = folder.resolve("streams.json.new")
        Files.writeString(temp, ProtocolJson.encodeToString(Streams.serializer(), Streams(streams.toMap())))
        Files.move(temp, streamsFile, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun JsonObject.seq(): Long = this["seq"]!!.jsonPrimitive.long

    companion object {
        val KEPT_FOR: Duration = Duration.ofDays(7)
        const val PAGE = 100
        private val SAFE = Regex("^[a-z0-9-]+$")
    }
}
