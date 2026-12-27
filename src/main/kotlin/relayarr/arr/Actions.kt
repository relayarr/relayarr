package relayarr.arr

import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import relayarr.downloads.pendingJobs
import relayarr.protocol.ChooseEpisodes
import relayarr.protocol.ChooseSeason
import relayarr.protocol.Control
import relayarr.protocol.DeleteFiles
import relayarr.protocol.Fix
import relayarr.protocol.Follow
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
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * What a source does when asked (spec §6.1's `get` and `stop`, and the pieces' actions, §6.2). Each throws
 * [Refusal.notFound], doing nothing, for something it must already have and hasn't; a call of a piece it hasn't got is
 * [Refusal.unsupported], which is what these default to.
 */
interface Actions {
    /** The pieces beyond the core whose actions it has (spec §6.2). */
    val pieces: List<String>

    suspend fun get(request: GetRequest): GetAnswer
    suspend fun stop(request: StopRequest): Said
    suspend fun replace(title: Int, request: Replace): Said = throw Refusal.unsupported()
    suspend fun search(title: Int, request: Search): Said = throw Refusal.unsupported()
    suspend fun recycleBin(): RecycleBin = throw Refusal.unsupported()
    suspend fun deleteTitle(title: Int): Said = throw Refusal.unsupported()
    suspend fun deleteSeason(title: Int, season: Int): Said = throw Refusal.unsupported()
    suspend fun deleteFiles(title: Int, request: DeleteFiles): Said = throw Refusal.unsupported()
    suspend fun qualities(): Qualities = throw Refusal.unsupported()
    suspend fun setQuality(title: Int, request: SetQuality): Said = throw Refusal.unsupported()
    suspend fun chooseEpisodes(request: ChooseEpisodes): Said = throw Refusal.unsupported()
    suspend fun chooseSeason(title: Int, season: Int, request: ChooseSeason): Said = throw Refusal.unsupported()
    suspend fun lookup(query: String, kind: String?): FoundList = throw Refusal.unsupported()
    suspend fun fix(item: Int, request: Fix): Said = throw Refusal.unsupported()
    suspend fun rename(title: Int, request: Rename): Said = throw Refusal.unsupported()
    suspend fun control(request: Control): Said = throw Refusal.unsupported()
    suspend fun lookupTvdb(tvdb: Int): FoundList = throw Refusal.unsupported()
    suspend fun follow(request: Follow): GetAnswer = throw Refusal.unsupported()
}

/** A copy turned down: what it was called ([removed]), and whether the release it came from is [blocklisted]. */
class TurnedDown(val removed: String?, val blocklisted: Boolean)

/** What Sonarr's and Radarr's actions share, through [client] (moved from Couchdog's `Arr` and `MediaService`). */
open class ArrActions(protected val client: ApiClient, private val sab: SabnzbdControl?) {
    /** The title [id], or [Refusal.notFound] when the app hasn't got it. */
    protected suspend fun mustHave(path: String): JsonObject = try {
        client.get(path).jsonObject
    } catch (e: ApiException) {
        if (e.status == NOT_FOUND) throw Refusal.notFound() else throw e
    }

    /**
     * Swaps copies that won't play (or are otherwise bad) for different releases: deletes each of [files] (with its
     * route in the app) and blocklists the releases they came from, found in [history]: each release once, however many
     * of the files it brought. The title stays in the app, because its blocklist belongs to it. The caller then searches.
     */
    protected suspend fun turnDown(files: List<Pair<JsonElement, String>>, history: List<JsonElement>): List<TurnedDown> {
        // Newest first, whatever order the app answers in: a path imported several times (standard names repeat) is
        // the copy that's there now, the latest.
        val newestFirst = history.sortedWith(compareByDescending<JsonElement> { it["date"].str().orEmpty() }.thenByDescending { it["id"].int() ?: 0 })
        val found = files.map { (file, route) -> Triple(file, route, grabOf(file, newestFirst)) }
        // Deleted first, so the search treats them as missing rather than looking for an upgrade.
        found.forEach { (_, route, _) -> client.delete(route) }
        found.mapNotNull { it.third?.get("id").int() }.distinct().forEach { client.post("/api/v3/history/failed/$it") }
        return found.map { (file, _, grab) -> TurnedDown(file["sceneName"].str() ?: file["path"].str()?.substringAfterLast('/'), grab != null) }
    }

    /** The grab [file] came from: its import event names it, and that event's downloadId leads to the grab. */
    private fun grabOf(file: JsonElement, history: List<JsonElement>): JsonElement? {
        val path = file["path"].str()
        val sceneName = file["sceneName"].str()
        val import = history.firstOrNull {
            it["eventType"].str() == Arr.IMPORTED &&
                (it["data"]["importedPath"].str() == path || (sceneName != null && it["sourceTitle"].str() == sceneName))
        }
        return import?.get("downloadId").str()?.let { downloadId ->
            history.firstOrNull { it["eventType"].str() == "grabbed" && it["downloadId"].str() == downloadId }
        }
    }

    protected fun replacedSaid(copies: List<TurnedDown>): Said {
        val unknown = copies.count { !it.blocklisted }
        val said = when {
            copies.size == 1 && unknown == 0 -> "Replacing ${copies.single().removed ?: "that copy"}: it's turned down, and another is being looked for."
            unknown == 0 -> "Replacing ${copies.size} copies: they're turned down, and others are being looked for."
            else -> "Looking for other copies. Which download ${if (copies.size == 1) "it" else "some"} came from couldn't be told, so the same one may come again."
        }
        return Said(said, buildJsonObject {
            putJsonArray("replaced") {
                copies.forEach { c ->
                    addJsonObject {
                        c.removed?.let { put("removed", it) }
                        put("blocklisted", c.blocklisted)
                    }
                }
            }
        })
    }

    suspend fun recycleBinOf(): RecycleBin {
        val settings = client.get("/api/v3/config/mediamanagement")
        return RecycleBin(keeps = !settings["recycleBin"].str().isNullOrBlank(), days = settings["recycleBinCleanupDays"].int()?.takeIf { it > 0 })
    }

    suspend fun qualitiesOf(): Qualities = Qualities(
        client.get("/api/v3/qualityprofile").arr().mapNotNull { p -> p["id"].int()?.let { id -> p["name"].str()?.let { relayarr.protocol.Quality(id, it) } } },
    )

    /** Switches [path]'s title to the quality profile [name], and with [search] (a command) looks for it now. */
    protected suspend fun setQualityOf(path: String, name: String, search: JsonObject?): Said {
        val profiles = client.get("/api/v3/qualityprofile").arr()
        val profile = profiles.firstOrNull { it["name"].str().equals(name, ignoreCase = true) }
            ?: throw Refusal.notFound("There's no quality called \"$name\": ${profiles.mapNotNull { it["name"].str() }.joinToString()}.")
        val item = mustHave(path)
        if (item["qualityProfileId"].int() != profile["id"].int()) client.put(path, JsonObject(item + ("qualityProfileId" to profile["id"]!!)))
        search?.let { client.post("/api/v3/command", it) }
        return Said("${item["title"].str() ?: "It"} is set to ${profile["name"].str()}${if (search != null) ", and it's being looked for" else ""}.")
    }

    /** A queue item by its id: the apps can't fetch one alone, so it's found in their queue; [Refusal.notFound] when it isn't there. */
    protected suspend fun queueItem(id: Int): JsonElement {
        var page = 1
        while (true) {
            val reply = client.get("/api/v3/queue", "page" to page, "pageSize" to QUEUE_PAGE)
            val records = reply["records"].arr()
            records.firstOrNull { it["id"].int() == id }?.let { return it }
            if (records.isEmpty() || page * QUEUE_PAGE >= (reply["totalRecords"].int() ?: 0)) throw Refusal.notFound("That download isn't in the queue any more.")
            page++
        }
    }

    /** What a stop or a delete is of, a title or one of its seasons, as the app's queue, commands and history name it. */
    protected class Scope(
        /** Whether a queue record is its download. */
        val downloads: (JsonElement) -> Boolean,
        /** Whether a command is about it: it alone, others it names too, or everything there is; null when it's not. */
        val searched: suspend (JsonElement) -> Searched?,
        /** Its history in the app. */
        val history: suspend () -> List<JsonElement>,
    )

    protected enum class Searched { ALONE, AMONG, EVERYTHING }

    /** How a title's searches stand: over, one of it still running, or only one for everything missing. */
    protected enum class Searches { OVER, RUNNING, EVERYTHING }

    /**
     * Removes [scope]'s queue items, and their downloads, without turning the releases down. A season pack is
     * one download with a record per episode, so each download is removed once; an app that no longer knows a record
     * (404) has already dropped it. Its searches end first ([searchesOver]), as one still running grabs what it finds
     * whatever becomes of the title; then the app looks at its downloader ([refreshed]), as its queue leaves out what it
     * grabbed moments ago. A queue that can't be read (it answers an error, times out or can't be reached) or a removal
     * that fails leaves the rest to the caller, which still goes on ([Dropped.all]).
     *
     * The app leaves a downloader it can't reach, or has given up on for a while, out of its queue without saying. So
     * when the history has a download that wasn't there, its downloader is tried ([answers]) and the queue read once
     * more: still not there, it's gone (one removed from the queue before stays grabbed in the history).
     */
    protected suspend fun dropQueued(scope: Scope, vararg params: Pair<String, Any?>): Dropped {
        val searches = searchesOver(scope)
        val first = dropListed(scope, params)
        if (!first.all) return Dropped(all = false, first.importing, searches)
        var second: Listed? = null
        val all = asked {
            val history = scope.history()
            val unseen = pendingJobs(history) - first.jobs
            if (unseen.isEmpty()) return@asked true
            if (!answers(history.filter { it["downloadId"].str() in unseen })) return@asked false
            dropListed(scope, params).also { second = it }.all
        }
        return Dropped(all, first.importing || second?.importing == true, searches)
    }

    /** One look at the queue ([dropQueued]): whether all of the title's in it is gone, whether one was being imported, and its [jobs] there. */
    private class Listed(val all: Boolean, val importing: Boolean, val jobs: Set<String> = emptySet())

    private suspend fun dropListed(scope: Scope, params: Array<out Pair<String, Any?>>): Listed {
        val fresh = refreshed()
        val picked = mutableListOf<JsonElement>()
        try {
            var page = 1
            while (true) {
                val reply = client.get("/api/v3/queue", "page" to page, "pageSize" to QUEUE_PAGE, *params)
                val records = reply["records"].arr()
                picked += records.filter(scope.downloads)
                if (records.isEmpty() || page * QUEUE_PAGE >= (reply["totalRecords"].int() ?: 0)) break
                page++
            }
        } catch (e: ApiException) {
            return Listed(all = false, importing = false)
        } catch (e: java.io.IOException) {
            return Listed(all = false, importing = false) // a timeout or a refused connection: the client's own are IOExceptions; cancellation is not
        }
        var all = fresh
        for (record in picked.filter { it["id"].int() != null }.distinctBy { it["downloadId"].str() ?: "record ${it["id"].int()}" }) {
            try {
                client.delete("/api/v3/queue/${record["id"].int()}", null, "removeFromClient" to true, "blocklist" to false)
            } catch (e: ApiException) {
                if (e.status != NOT_FOUND) all = false
            } catch (e: java.io.IOException) {
                all = false
            }
        }
        return Listed(all, picked.any { it["trackedDownloadState"].str() in IMPORTING }, picked.mapNotNull { it["downloadId"].str() }.toSet())
    }

    /**
     * Whether the downloaders these [grabs] went to answer, so the app's next look at them is whole: each tried by the
     * app's own test, which also ends its giving up on one that passes. One that isn't in the app any more, or is turned
     * off there, can't be looked at. A grab that doesn't say where it went could be with any that's on.
     */
    private suspend fun answers(grabs: List<JsonElement>): Boolean {
        val named = grabs.map { it["data"]["downloadClientName"].str() }.toSet()
        val all = client.get("/api/v3/downloadclient").arr()
        val used = if (null in named) all.filter { it["enable"].bool() != false } else named.map { name -> all.firstOrNull { it["name"].str() == name } ?: return false }
        return used.all { it["enable"].bool() != false && answers(it) }
    }

    /**
     * Whether [downloader] answers. A test that fails only for how it's set up (a category missing, say) did reach it,
     * but doesn't end the app's giving up on it, which the app's health says.
     */
    private suspend fun answers(downloader: JsonElement): Boolean = try {
        client.post("/api/v3/downloadclient/test", downloader)
        true
    } catch (e: ApiException) {
        val failures = runCatching { Json.parseToJsonElement(e.answer) }.getOrNull().arr()
        failures.isNotEmpty() && failures.all { it["isWarning"].bool() == true || SET_UP.containsMatchIn(it["propertyName"].str().orEmpty()) } &&
            client.get("/api/v3/health").arr().none { it["source"].str() == "DownloadClientStatusCheck" }
    }

    /** What [dropQueued] did: whether [all] its downloads are gone, whether one was already being imported, and how its [searches] stood. */
    protected class Dropped(val all: Boolean, val importing: Boolean, val searches: Searches)

    /**
     * Ends [scope]'s searches: one not begun and for nothing else is taken back, the others that name it are waited for,
     * 25 seconds at most. One for everything missing can go on for hours, so it's only said; one yet to begin will find
     * this no longer wanted. An app that can't say is taken as still searching.
     */
    private suspend fun searchesOver(scope: Scope): Searches {
        var everything = false
        val over = asked {
            waited(SEARCH_LOOKS) {
                val under = client.get("/api/v3/command").arr().filter { it["status"].str() in RUNNING && it["name"].str() in SEARCHES + ADDS }
                    .mapNotNull { command -> scope.searched(command)?.let { command to it } }
                everything = under.any { (command, whose) -> whose == Searched.EVERYTHING && command["status"].str() == "started" }
                under.filter { it.second != Searched.EVERYTHING }.map { (command, whose) ->
                    whose == Searched.ALONE && command["status"].str() == "queued" && command["name"].str() !in ADDS && asked {
                        client.delete("/api/v3/command/${command["id"].int()}") // Begun meanwhile, it can't be: it's waited for.
                        true
                    }
                }.all { it }
            }
        }
        return if (!over) Searches.RUNNING else if (everything) Searches.EVERYTHING else Searches.OVER
    }

    /** Has the app read its downloader's queue now, as its own page's refresh does; whether it has. */
    private suspend fun refreshed(): Boolean = asked {
        // An answer without an id has nothing to wait for.
        val id = client.post("/api/v3/command", buildJsonObject { put("name", "RefreshMonitoredDownloads") })["id"].int() ?: return@asked true
        var status: String? = null
        waited(REFRESH_LOOKS) {
            status = client.get("/api/v3/command/$id")["status"].str()
            status !in RUNNING
        } && status == "completed"
    }

    /**
     * Waits for the app to finish what it's importing, once [dropped] had something being imported, so the delete that
     * follows takes what the import brought in with the rest (spec §6.2, revision 9): the app finishes an import
     * whatever becomes of its queue item. False when it's still at it after 35 seconds, or can't say.
     */
    protected suspend fun importsOver(dropped: Dropped): Boolean = !dropped.importing || asked {
        waited(IMPORT_LOOKS) { client.get("/api/v3/command").arr().none { it["name"].str() in IMPORTS && it["status"].str() in RUNNING } }
    }

    /** Whether [done] came true within [looks] looks, [LOOK_AGAIN] ms apart, or the time they'd take when the app answers slowly. */
    private suspend fun waited(looks: Int, done: suspend () -> Boolean): Boolean {
        val until = TimeSource.Monotonic.markNow() + (LOOK_AGAIN * looks).milliseconds
        repeat(looks) {
            if (done()) return true
            if (until.hasPassedNow()) return false
            delay(LOOK_AGAIN.milliseconds)
        }
        return false
    }

    /** What [ask] answers, or false when the app fails or doesn't answer. */
    private suspend fun asked(ask: suspend () -> Boolean): Boolean = try {
        ask()
    } catch (e: ApiException) {
        false
    } catch (e: java.io.IOException) {
        false
    }

    /**
     * What a delete or a stop says, with what couldn't be stopped, or was still [imported] when it was deleted, in plain
     * words. A title that's [gone] from the app is out of its queue too, so its downloads are in the downloader only.
     */
    protected fun downloadsSaid(said: String, dropped: Dropped, imported: Boolean = true, gone: Boolean = false): String {
        val where = if (gone) "your downloader" else "${client.name}'s queue"
        return listOfNotNull(
            said,
            "Some of its downloads couldn't be stopped, so they may still be running: stop them in $where.".takeIf { !dropped.all },
            when (dropped.searches) {
                Searches.OVER -> null
                Searches.RUNNING -> "It was still being searched for, so a download of it may start: stop it in $where."
                Searches.EVERYTHING -> "${client.name} is searching for everything that's missing, so a download of it may start: stop it in $where."
            },
            "A download of it was still being added to the library, so a file of it may be left there.".takeIf { !imported },
        ).joinToString(" ")
    }

    /**
     * `import`: a stuck download imported by hand, its files matched to episodes by their SxxEyy numbers (the app's own
     * matching fails for foreign titles); `remove`: removed and turned down, which makes the app look again.
     */
    protected suspend fun fixQueued(item: Int, action: String, files: suspend (JsonElement, List<JsonElement>) -> List<JsonObject>): Said {
        if (action != "import" && action != "remove") throw Refusal.badRequest("A fix is import or remove.")
        val queued = queueItem(item)
        if (action == "remove") {
            client.delete("/api/v3/queue/$item", null, "removeFromClient" to true, "blocklist" to true)
            return Said("${queued["title"].str() ?: "That download"} is removed and turned down; another copy is being looked for.")
        }
        val folder = queued["outputPath"].str() ?: throw Refusal.cannot("That download has no folder yet.")
        val candidates = client.get("/api/v3/manualimport", "folder" to folder, "filterExistingFiles" to false).arr()
            .filter { it["path"].str()?.substringAfterLast('.')?.lowercase() in VIDEO_EXTENSIONS }
        val matched = files(queued, candidates)
        if (matched.isEmpty()) throw Refusal.cannot("No video in that download could be matched.")
        client.post("/api/v3/command", buildJsonObject {
            put("name", "ManualImport")
            put("importMode", "move")
            put("files", JsonArray(matched))
        })
        return Said("Importing ${matched.size} file${if (matched.size == 1) "" else "s"} of ${queued["title"].str() ?: "that download"}.")
    }

    /** Previews, or applies, the app's standard names for the title's files ([idParam]: `seriesId` or `movieId`). */
    protected suspend fun renameOf(idParam: String, id: Int, fileId: String, apply: Boolean): Said {
        val pending = client.get("/api/v3/rename", idParam to id).arr()
        val ids = pending.mapNotNull { it[fileId].int() }
        if (apply && ids.isNotEmpty()) {
            client.post("/api/v3/command", buildJsonObject {
                put("name", "RenameFiles")
                put(idParam, id)
                putJsonArray("files") { ids.forEach { add(JsonPrimitive(it)) } }
            })
        }
        val said = when {
            pending.isEmpty() -> "Every file already has the standard name."
            apply -> "Renaming ${pending.size} file${if (pending.size == 1) "" else "s"}."
            else -> "${pending.size} file${if (pending.size == 1) "" else "s"} would be renamed."
        }
        return Said(said, buildJsonObject {
            putJsonArray("files") {
                pending.take(RENAMES_SHOWN).forEach { f ->
                    addJsonObject {
                        put("from", f["existingPath"].str()?.substringAfterLast('/'))
                        put("to", f["newPath"].str()?.substringAfterLast('/'))
                    }
                }
            }
        })
    }

    /** Pauses or resumes SABnzbd: all of it, or the download the queue item [item] is. */
    protected suspend fun controlOf(request: Control): Said {
        val sab = sab ?: throw Refusal.unsupported()
        if (request.action != "pause" && request.action != "resume") throw Refusal.badRequest("A control is pause or resume.")
        val job = request.item?.let { item -> queueItem(item)["downloadId"].str() ?: throw Refusal.cannot("That download isn't in the downloader yet.") }
        sab.control(request.action, job)
        return Said(
            when {
                job == null && request.action == "pause" -> "Downloads are paused."
                job == null -> "Downloads are going again."
                request.action == "pause" -> "That download is paused."
                else -> "That download is going again."
            },
        )
    }

    /** Waits a moment for what the app does after an add (reading its catalogue). */
    protected suspend fun handOff(attempt: Int) = delay((HAND_OFF * (attempt + 1)).milliseconds)

    companion object {
        private const val QUEUE_PAGE = 200
        private const val NOT_FOUND = 404
        private const val RENAMES_SHOWN = 30
        private const val HAND_OFF = 250L

        /** How often a command is looked at, and how many times: 25 seconds for a search, 10 for a refresh (two at most) and 35 for an import, inside the 2 minutes Couchdog gives an action. */
        private const val LOOK_AGAIN = 250L
        private const val REFRESH_LOOKS = 40
        private const val IMPORT_LOOKS = 140
        private const val SEARCH_LOOKS = 100
        private val RUNNING = setOf("queued", "started")

        /** The commands that search, for titles they name or for all that's missing, and those that add a title, which end by searching for it. */
        private val SEARCHES = setOf(
            "MoviesSearch", "SeriesSearch", "SeasonSearch", "EpisodeSearch",
            "MissingMoviesSearch", "CutoffUnmetMoviesSearch", "MissingEpisodeSearch", "CutoffUnmetEpisodeSearch",
        )
        private val ADDS = setOf("RefreshMovie", "RefreshSeries")

        /** The settings a downloader's test can fail for once it has answered. */
        private val SET_UP = Regex("Category|Priority|Directory|SeedTime")

        /** A queue item being imported, or about to be, or stuck and so perhaps being imported by hand; and the commands that import. */
        private val IMPORTING = setOf("importing", "importPending", "importBlocked")
        private val IMPORTS = setOf("ProcessMonitoredDownloads", "ManualImport")

        /** A search by name's time, with room for the answer to travel: Couchdog waits 10 s for it (spec §6.5). */
        val LOOKUP_WITHIN = 9.seconds
        private val VIDEO_EXTENSIONS = setOf("mkv", "mp4", "avi", "m4v", "ts", "mov")
        val EPISODE_NUMBER = Regex("""[Ss](\d{1,2})[Ee](\d{1,3})""")
    }
}

/** SABnzbd, paused and resumed (`controls_downloads`), its key in a form. */
class SabnzbdControl(private val client: ApiClient, private val apiKey: String) {
    suspend fun control(action: String, job: String?) {
        val params = if (job == null) arrayOf<Pair<String, Any?>>("mode" to action) else arrayOf("mode" to "queue", "name" to action, "value" to job)
        val reply = client.form("/api", *params, "output" to "json", "apikey" to apiKey)
        reply["error"].str()?.let { throw Refusal.cannot("SABnzbd: $it") }
        if (reply["status"].bool() == false) throw Refusal.cannot("SABnzbd refused to $action.")
    }
}
