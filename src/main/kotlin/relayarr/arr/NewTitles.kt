package relayarr.arr

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import relayarr.protocol.Disk
import relayarr.protocol.Refusal
import relayarr.source.PathMap
import kotlin.math.abs

/**
 * Where new titles go in [client]'s app, and how full that drive is. In an app Relayarr installed, [chosen] is the
 * folder picked for them, added where the app doesn't have it. But Couchdog ignores files outside the folders it was
 * connected with, so one it was connected with comes first, and the page says why ([waiting]). In the household's own app
 * they go in the one of its root folders [picked] on Relayarr's page, else its first.
 */
class NewTitles(
    private val client: ApiClient,
    private val paths: PathMap,
    /** As the app writes it. */
    private val chosen: String? = null,
    /** The Couchdogs that weren't connected with a folder (in Couchdog's space), as the page calls them. */
    private val without: (String) -> List<String> = { emptyList() },
    /** The folders to have again before Couchdog can be connected again, with the ones there are now ([relayarr.pairing.Pairings.lost]). */
    private val lost: (List<String>) -> List<String> = { emptyList() },
    private val picked: String? = null,
    /** Whether every Couchdog says when its folders change, so none has to be connected again. */
    private val follows: () -> Boolean = { false },
) {
    /** The folder [chosen], in Couchdog's space. */
    val chosenInSpace: String? get() = chosen?.let(paths::toSpace)

    /** A root folder of the app's, and how much is free there, where it says. */
    private class Root(val path: String, val free: Long?)

    /** The folder new titles go in, as the app writes it, or null while it has none. */
    suspend fun folder(): String? = pick(withChosen())?.path

    /** The app's folders, as it writes them, and the one new titles go in. */
    class Folders(val all: List<String>, val used: String?)

    suspend fun folders(): Folders = roots().let { roots -> Folders(roots.map { it.path }, pick(roots)?.path) }

    /** [folder], or the refusal for an app with none. */
    suspend fun folderOrRefuse(): String = folder() ?: throw Refusal.notReady("${client.name} has no root folder yet.")

    /** Why new titles don't go in the folder [chosen], or go where Couchdog ignores them. In Couchdog's space. */
    class Waiting(private val app: String, val chosen: String, val used: String?, private val missing: Boolean, private val withoutChosen: List<String>, private val withoutUsed: List<String>, private val follows: Boolean = false, private val lost: List<String> = emptyList()) {
        /** For Relayarr's page, of its [titles] ("movies"). */
        fun said(titles: String): String {
            if (follows && !missing) {
                return if (withoutUsed.isEmpty()) "New $titles still go to $used, because Couchdog doesn't play from $chosen yet. In Couchdog, add $chosen under Plays from in This Couchdog. New $titles then go there."
                else "Couchdog won't show new $titles, because it doesn't play from $chosen yet. In Couchdog, add it under Plays from in This Couchdog."
            }
            // Disconnecting now would end in a refusal. With the folder back, this says to connect again.
            val connect = if (lost.isNotEmpty()) "To fix this, first add ${lost.joinToString(" and ")} to $app again: in its Settings, under Media Management, choose Add Root Folder. Then load this page again." else "In Couchdog, make sure $chosen is under Plays from in This Couchdog. Then choose Disconnect on this page, and connect Couchdog again."
            return when {
                missing && used == null -> "$app can't use $chosen, so it has no folder for new $titles. $CHECK"
                missing && withoutUsed.isEmpty() -> "New $titles go to $used, because $app can't use $chosen. $CHECK"
                missing -> "New $titles go to $used, because $app can't use $chosen. ${names(withoutUsed).replaceFirstChar(Char::uppercase)} won't show them there. $CHECK"
                withoutUsed.isEmpty() -> "New $titles still go to $used, because ${names(withoutChosen)} ${wasnt(withoutChosen)} connected with $chosen. $connect"
                else -> "${names(withoutUsed).replaceFirstChar(Char::uppercase)} won't show new $titles. They go to $used, which ${if (withoutUsed.size == 1) "it" else "they"} ${wasnt(withoutUsed)} connected with. $connect"
            }
        }

        private fun names(couchdogs: List<String>) = couchdogs.joinToString(" and ")
        private fun wasnt(couchdogs: List<String>) = if (couchdogs.size == 1) "wasn't" else "weren't"

        private companion object {
            const val CHECK = "Check that the folder is there and its drive is connected."
        }
    }

    /** Set while new titles don't go in the folder chosen, or a Couchdog won't show them there. */
    suspend fun waiting(): Waiting? {
        if (chosen == null) return null
        val roots = withChosen()
        val used = pick(roots)?.path
        val missing = roots.none { same(it.path, chosen) }
        val withoutChosen = without(paths.toSpace(chosen))
        if (!missing && withoutChosen.isEmpty()) return null
        return Waiting(client.name, paths.toSpace(chosen), used?.let(paths::toSpace), missing, withoutChosen, used?.let(::withoutRoot).orEmpty(), follows(), lost(roots.map { paths.toSpace(trimmed(it.path)) }))
    }

    /** A drive ([path]: where it starts, in Couchdog's space) with new titles going to [folder] on it. */
    class Drive(val path: String, val folder: String, val disk: Disk)

    /**
     * The drive new titles go on: of those the app reports, the closest one [folder] is under. It leaves some out, and `/`
     * is above them all, so it's only that one when as much is free there as in the folder. Null when it can't be told.
     */
    suspend fun drive(): Drive? {
        val root = pick(roots()) ?: return null
        val free = root.free ?: return null
        val on = client.get("/api/v3/diskspace").arr()
            .filter { drive -> drive["path"].str()?.let { PathMap.isIn(root.path, trimmed(it)) } == true }
            .maxByOrNull { trimmed(it["path"].str()!!).length } ?: return null
        if (abs((on["freeSpace"].long() ?: return null) - free) > MEANWHILE) return null
        return Drive(paths.toSpace(on["path"].str()!!), paths.toSpace(root.path), Disk(freeBytes = free, totalBytes = on["totalSpace"].long() ?: 0))
    }

    private suspend fun roots(): List<Root> =
        client.get("/api/v3/rootfolder").arr().mapNotNull { root -> root["path"].str()?.let { Root(it, root["freeSpace"].long()) } }

    /** [roots], with the folder chosen added where it's missing: setup adds it too, but its drive may have been away then. */
    private suspend fun withChosen(): List<Root> {
        val roots = roots()
        if (chosen == null || roots.any { same(it.path, chosen) }) return roots
        try {
            client.post("/api/v3/rootfolder", buildJsonObject { put("path", chosen) })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return roots // not one it can use now: the page says so
        }
        return roots()
    }

    /** The one fewest Couchdogs are without, the one chosen before the others, else the first listed. */
    private fun pick(roots: List<Root>): Root? {
        if (chosen == null) return roots.firstOrNull { picked != null && same(it.path, picked) } ?: roots.firstOrNull()
        return roots.minWithOrNull(compareBy({ withoutRoot(it.path).size }, { !same(it.path, chosen) }))
    }

    private fun withoutRoot(path: String): List<String> = without(paths.toSpace(trimmed(path)))

    companion object {
        /** What downloads may fill between the app's two answers about one drive. */
        private const val MEANWHILE = 1_000_000_000L

        private fun trimmed(path: String): String = path.trimEnd('/', '\\')

        private fun same(a: String, b: String): Boolean = PathMap.same(a, b)
    }
}
