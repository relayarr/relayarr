package relayarr.popular

import relayarr.arr.ApiClient
import relayarr.arr.ApiException
import relayarr.arr.arr
import relayarr.arr.bool
import relayarr.arr.get
import relayarr.arr.str
import java.time.LocalTime

/**
 * SABnzbd's popular settings, through its API ([client] at its address, its key [apiKey], always in a form):
 * - a download speed limit, with an optional window at full speed (at night, say): kept as SABnzbd's own schedule's
 *   speed lines (`speedlimit`), so it holds across a restart, and set at once for now too;
 * - removing failed downloads automatically: a `remove_failed` line in its schedule, every night at [CLEAN_AT], which
 *   removes failed jobs and their files once Sonarr and Radarr have long seen them fail.
 *
 * The household's other schedule lines stay as they are; the speed setting is all of its speed lines.
 */
class SabSettings(private val client: ApiClient, private val apiKey: String, private val now: () -> LocalTime = LocalTime::now) {
    /**
     * The speed setting as it stands: the [limit] in MB/s (null: none), the hours at full speed ([fullFrom] until
     * [fullUntil]), [custom] when its speed lines are of another shape than this setting's, and the limit in force now.
     */
    data class Speed(val limit: Double?, val fullFrom: Int?, val fullUntil: Int?, val custom: List<String>, val nowBytes: Long)

    data class State(val speed: Speed, val removeFailed: Boolean)

    suspend fun read(): State {
        val lines = schedule()
        val nowBytes = call("queue", "limit" to 0)["queue"]["speedlimit_abs"].str()?.toDoubleOrNull()?.toLong() ?: 0
        return State(speedOf(lines, nowBytes), lines.any { line -> line.split(" ").let { it.getOrNull(0) == "1" && it.getOrNull(4) == REMOVE_FAILED } })
    }

    /** The changes setting the limit to [limit] MB/s (null for none), at full speed from [fullFrom] until [fullUntil] when given. */
    suspend fun speedChanges(limit: Double?, fullFrom: Int?, fullUntil: Int?): List<Change> {
        val lines = schedule()
        val want = speedLines(limit, fullFrom, fullUntil)
        val theirs = lines.filter { isSpeed(it) }
        if (theirs.toSet() == want.toSet()) return emptyList()
        val words = when {
            limit == null -> "take off the download speed limit"
            fullFrom != null && fullUntil != null -> "limit downloads to ${mb(limit)} MB/s, at full speed from ${hour(fullFrom)} until ${hour(fullUntil)}"
            else -> "limit downloads to ${mb(limit)} MB/s at all hours"
        } + if (theirs.isNotEmpty()) " (in place of the ${theirs.size} speed line${if (theirs.size == 1) "" else "s"} in its schedule)" else ""
        return listOf(Change(words) { setSchedule(lines.filterNot(::isSpeed) + want, inForce(limit, fullFrom, fullUntil)) })
    }

    /** The changes turning removing failed downloads [on] (or off). */
    suspend fun removeFailedChanges(on: Boolean): List<Change> {
        val lines = schedule()
        val ours = lines.filter { it.split(" ").getOrNull(4) == REMOVE_FAILED }
        val enabled = ours.any { it.startsWith("1 ") }
        return when {
            on && !enabled -> listOf(Change("remove failed downloads, and their files, every night at ${hour(CLEAN_AT)}") {
                setSchedule(lines.filterNot { it in ours } + "1 0 $CLEAN_AT $EVERY_DAY $REMOVE_FAILED", null)
            })
            !on && ours.isNotEmpty() -> listOf(Change("stop removing failed downloads by itself") { setSchedule(lines.filterNot { it in ours }, null) })
            else -> emptyList()
        }
    }

    private suspend fun schedule(): List<String> = call("get_config", "section" to "misc")["config"]["misc"]["schedlines"].let { lines ->
        lines.arr().mapNotNull { it.str() }.ifEmpty { lines.str()?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty() }
    }.map { it.trim().replace(Regex("\\s+"), " ") }

    /**
     * Its schedule as [lines], then the scheduler started again so they take effect (SABnzbd's own scheduling page does
     * the same: its API keeps a new schedule but doesn't load it), and the speed [inForce] now set at once.
     */
    private suspend fun setSchedule(lines: List<String>, inForce: String?) {
        call("set_config", "section" to "misc", "keyword" to "schedlines", "value" to scheduleValue(lines))
        val notLoaded = try {
            restartScheduler()
            null
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            e
        }
        if (inForce != null) call("config", "name" to "speedlimit", "value" to inForce)
        notLoaded?.let { e ->
            throw ApiException("SABnzbd", (e as? ApiException)?.status ?: OK,
                "it saved the new schedule but didn't load it (${(e as? ApiException)?.said ?: e.message}), so it takes effect once SABnzbd restarts")
        }
    }

    /**
     * SABnzbd loads its schedule again when its scheduling page saves; asked with nothing to add (and its arguments
     * empty, which it reads whatever else is asked), that page only saves and loads it again. It answers by sending the
     * browser back to its page, which is how it says it's done.
     */
    private suspend fun restartScheduler() {
        try {
            client.form("/config/scheduling/addSchedule", "apikey" to apiKey, "arguments" to "")
        } catch (e: relayarr.arr.NotItsApi) {
            // Its page, not JSON: it took it.
        } catch (e: ApiException) {
            if (e.status !in REDIRECTS) throw e
        }
    }

    private suspend fun call(mode: String, vararg fields: Pair<String, Any?>) =
        client.form("/api", "mode" to mode, *fields, "output" to "json", "apikey" to apiKey).also { reply ->
            reply["error"].str()?.let { throw ApiException("SABnzbd", OK, it) }
            if (reply["status"].bool() == false) throw ApiException("SABnzbd", OK, "it refused $mode")
        }

    /** The limit in force now, by the lines [speedLines] makes: "0" (none) inside the full-speed hours. */
    private fun inForce(limit: Double?, fullFrom: Int?, fullUntil: Int?): String {
        if (limit == null) return "0"
        if (fullFrom == null || fullUntil == null) return "${mb(limit)}M"
        val h = now().hour
        val inside = if (fullFrom <= fullUntil) h in fullFrom until fullUntil else h >= fullFrom || h < fullUntil
        return if (inside) "0" else "${mb(limit)}M"
    }

    companion object {
        const val REMOVE_FAILED = "remove_failed"
        const val SPEEDLIMIT = "speedlimit"
        const val EVERY_DAY = "1234567"

        /** When failed downloads are removed: the small hours, long after Sonarr and Radarr have seen them fail. */
        const val CLEAN_AT = 4
        private const val OK = 200
        private val REDIRECTS = 300..399

        fun isSpeed(line: String) = line.split(" ").getOrNull(4) == SPEEDLIMIT

        /**
         * The schedule's [lines] as `set_config` keeps them: SABnzbd splits a value on commas, and one with no comma on
         * every space, so a single line gets a comma after it to stay one line.
         */
        fun scheduleValue(lines: List<String>): String = when (lines.size) {
            0 -> ""
            1 -> lines.single() + ","
            else -> lines.joinToString(", ")
        }

        /**
         * The schedule's speed lines for a [limit] in MB/s: none without one; one line at all hours (every day at
         * midnight, which SABnzbd also applies as it starts); or with [fullFrom] and [fullUntil], full speed from the one
         * and the limit from the other.
         */
        fun speedLines(limit: Double?, fullFrom: Int?, fullUntil: Int?): List<String> = when {
            limit == null -> emptyList()
            fullFrom != null && fullUntil != null && fullFrom != fullUntil ->
                listOf("1 0 $fullFrom $EVERY_DAY $SPEEDLIMIT 0", "1 0 $fullUntil $EVERY_DAY $SPEEDLIMIT ${mb(limit)}M")
            else -> listOf("1 0 0 $EVERY_DAY $SPEEDLIMIT ${mb(limit)}M")
        }

        /** The speed setting [lines] stand for: this setting's shape read back, else the lines as they are ([Speed.custom]). */
        fun speedOf(lines: List<String>, nowBytes: Long): Speed {
            val speed = lines.filter(::isSpeed)
            if (speed.isEmpty()) return Speed(null, null, null, emptyList(), nowBytes)
            val parts = speed.map { it.split(" ") }
            val mine = parts.all { it.size == 6 && it[0] == "1" && it[1] == "0" && it[3] == EVERY_DAY && it[2].toIntOrNull() != null }
            if (mine) {
                val full = parts.filter { it[5] == "0" }
                val limited = parts.filter { it[5] != "0" }
                val limit = limited.singleOrNull()?.get(5)?.let(::parseMb)
                if (limit != null && full.isEmpty() && speed.size == 1) return Speed(limit, null, null, emptyList(), nowBytes)
                if (limit != null && full.size == 1 && speed.size == 2) return Speed(limit, full.single()[2].toInt(), limited.single()[2].toInt(), emptyList(), nowBytes)
            }
            return Speed(null, null, null, speed, nowBytes)
        }

        /** "5M", "500K", "1.5M": in MB/s; a percentage (of its line speed) isn't this setting's. */
        fun parseMb(text: String): Double? {
            val t = text.trim().uppercase()
            val n = t.trimEnd('M', 'K', 'B').toDoubleOrNull() ?: return null
            return when {
                t.endsWith("M") || t.endsWith("MB") -> n
                t.endsWith("K") || t.endsWith("KB") -> n / 1000
                else -> null
            }
        }

        fun mb(value: Double): String = if (value == Math.floor(value)) value.toLong().toString() else value.toString()

        fun hour(h: Int) = "%02d:00".format(h)

        private val DAYS = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")

        /** One speed line of SABnzbd's schedule in words: "50% from 09:00, Mon–Fri". */
        fun describe(line: String): String {
            val p = line.split(" ")
            if (p.size < 6) return line
            val time = "%02d:%02d".format(p[2].toIntOrNull() ?: return line, p[1].toIntOrNull() ?: return line)
            val days = when (p[3]) {
                EVERY_DAY -> "every day"
                "12345" -> "Mon–Fri"
                "67" -> "Sat–Sun"
                else -> p[3].mapNotNull { c -> c.digitToIntOrNull()?.let { DAYS.getOrNull(it - 1) } }.joinToString(", ").ifEmpty { "every day" }
            }
            val speed = when (val v = p[5]) {
                "0" -> "full speed"
                else -> parseMb(v)?.let { "${mb(it)} MB/s" } ?: v
            }
            return "$speed from $time, $days${if (p[0] != "1") " (turned off)" else ""}"
        }
    }
}
