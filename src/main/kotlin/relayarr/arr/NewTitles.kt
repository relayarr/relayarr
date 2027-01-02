package relayarr.arr

import relayarr.protocol.Disk
import relayarr.protocol.Refusal
import relayarr.source.PathMap

/**
 * Where new titles go in [client]'s app, and how full that drive is. In an app Relayarr installed, [chosen] is the
 * folder picked for them, but only once every Couchdog paired with plays from it ([plays]): it ignores files outside the
 * folders it was paired with. Until then they go where they did, and the page says so ([waiting]). In the household's own
 * app nothing is chosen, and they go in its first root folder.
 */
class NewTitles(
    private val client: ApiClient,
    private val paths: PathMap,
    /** As the app writes it. */
    private val chosen: String? = null,
    /** Whether every Couchdog paired with plays from a folder, in Couchdog's space. */
    private val plays: (String) -> Boolean = { true },
) {
    /** The folder new titles go in, as the app writes it, or null while it has none. */
    suspend fun folder(): String? = pick(roots())

    /** [folder], or the refusal for an app with none. */
    suspend fun folderOrRefuse(): String = folder() ?: throw Refusal.notReady("${client.name} has no root folder yet.")

    /** The folder chosen and the one still used in its place, in Couchdog's space. */
    class Waiting(val chosen: String, val used: String) {
        /** For Relayarr's page, of its [titles] ("movies"). */
        fun said(titles: String): String = "New $titles still go to $used, because Couchdog doesn't play from $chosen yet. " +
            "In Couchdog, add $chosen under Plays from in This Couchdog. Then connect Couchdog to Relayarr again."
    }

    /** Set while the folder chosen waits for Couchdog to play from it. The app is asked only when it may be. */
    suspend fun waiting(): Waiting? {
        if (chosen == null || plays(paths.toSpace(chosen))) return null
        val used = folder()?.takeIf { !same(it, chosen) } ?: return null
        return Waiting(paths.toSpace(chosen), paths.toSpace(used))
    }

    /** A drive ([path]: where it starts, in Couchdog's space) with new titles going to [folder] on it. */
    class Drive(val path: String, val folder: String, val disk: Disk)

    /** The drive new titles go on: of those the app reports, the one [folder] is on. Null when it reports none that is. */
    suspend fun drive(): Drive? {
        val folder = folder() ?: return null
        val on = client.get("/api/v3/diskspace").arr()
            .filter { drive -> drive["path"].str()?.let { PathMap.isIn(folder, trimmed(it)) } == true }
            .maxByOrNull { trimmed(it["path"].str()!!).length } ?: return null
        val disk = Disk(freeBytes = on["freeSpace"].long() ?: 0, totalBytes = on["totalSpace"].long() ?: 0)
        return Drive(paths.toSpace(on["path"].str()!!), paths.toSpace(folder), disk)
    }

    private suspend fun roots(): List<String> = client.get("/api/v3/rootfolder").arr().mapNotNull { it["path"].str() }

    private fun pick(roots: List<String>): String? {
        if (chosen == null) return roots.firstOrNull()
        val played = roots.filter { plays(paths.toSpace(trimmed(it))) }
        return played.firstOrNull { same(it, chosen) } ?: played.firstOrNull() ?: roots.firstOrNull()
    }

    companion object {
        private fun trimmed(path: String): String = path.trimEnd('/', '\\')

        /** Whether [a] and [b] are one folder, however they end and, on Windows, whatever their case. */
        private fun same(a: String, b: String): Boolean = trimmed(a).let { x -> trimmed(b).let { y -> PathMap.isIn(x, y) && PathMap.isIn(y, x) } }
    }
}
