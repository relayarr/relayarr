package relayarr.downloads

import kotlinx.serialization.Serializable
import relayarr.protocol.ProtocolJson
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Clock
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toJavaDuration

/**
 * Who's told that a drive is missing: whoever waits for a title that needs it, once for each, after [after]: a drive that's
 * soon back is nobody's news. Kept in [folder], as Relayarr's container may be started again meanwhile.
 */
class WaitingForDrive(folder: Path, private val clock: Clock = Clock.systemUTC(), private val after: Duration = 15.minutes) {
    private val file = folder.resolve("waiting-for-drive.json")

    /** A source's drive, away [since] then: the titles [asked] for meanwhile, and those [told] of. */
    @Serializable
    private data class Away(val since: String, val asked: Set<Int> = emptySet(), val told: Set<Int> = emptySet())

    private var away: Map<String, Away> = runCatching { ProtocolJson.decodeFromString<Map<String, Away>>(Files.readString(file)) }.getOrDefault(emptyMap())

    /** Someone asked for [title] of [source] while its drive is away. */
    @Synchronized
    fun asked(source: String, title: Int) = update(source) { it.copy(asked = it.asked + title) }

    /** The titles of [source] to tell of now, each only once: those [queued] in its app, and those asked for. */
    @Synchronized
    fun due(source: String, queued: Set<Int>): Set<Int> {
        update(source) { it }
        val now = away.getValue(source)
        if (clock.instant().isBefore(Instant.parse(now.since).plus(after.toJavaDuration()))) return emptySet()
        val due = now.asked + queued - now.told
        if (due.isNotEmpty()) update(source) { it.copy(told = it.told + due) }
        return due
    }

    /** [source]'s drives are all there. */
    @Synchronized
    fun back(source: String) {
        if (source in away) save(away - source)
    }

    private fun update(source: String, change: (Away) -> Away) {
        val changed = change(away[source] ?: Away(clock.instant().toString()))
        if (changed != away[source]) save(away + (source to changed))
    }

    private fun save(now: Map<String, Away>) {
        away = now
        Files.createDirectories(file.parent)
        val temp = file.resolveSibling("${file.fileName}.new")
        Files.writeString(temp, ProtocolJson.encodeToString(now))
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
    }
}
