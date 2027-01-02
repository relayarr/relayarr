package relayarr.source

import relayarr.protocol.ChangeFolders
import relayarr.protocol.Folder
import relayarr.protocol.Folders

/** What a source says of its folders beside where its titles are (spec §5, revision 11). */
class FolderNotes(
    /** Where Relayarr's own apps put what isn't a title to watch: downloads under way, deleted files. In Couchdog's space. */
    val skip: List<String> = emptyList(),
    /** Where someone changes its folders, in a sentence. */
    val change: String? = null,
    /** How Relayarr is told where Couchdog sees its folders, in sentences. */
    val map: String? = null,
    /**
     * Whether a folder, as written in Couchdog's space, may be another one where Couchdog runs: its app is in a container,
     * or on another computer, and no mapping says where it is there. Asked with whether Couchdog is on this computer.
     */
    val unmapped: (folder: String, here: Boolean) -> Boolean = { _, _ -> false },
)

/**
 * [titles], the folders each source keeps or puts titles in, as a Couchdog is told of them: one that plays
 * from [plays], on this computer or not ([here]). With them, what it should skip, and where they're changed. What it
 * plays from already is the same folder to both, mapped or not.
 */
fun foldersSaid(titles: Map<Source, List<String>>, plays: List<String>, here: Boolean): Folders {
    fun unsure(source: Source, folder: String) = plays.none { PathMap.isIn(folder, it) } && source.folderNotes.unmapped(folder, here)
    val skip = titles.keys.flatMap { source -> source.folderNotes.skip.filter { !unsure(source, it) } }
        .filter { skipped -> plain(skipped) && titles.values.flatten().none { PathMap.isIn(it, skipped) } }
    return Folders(
        titles = titles.flatMap { (source, folders) -> folders.filter(::plain).map { Folder(source.kind, it, unmapped = true.takeIf { _ -> unsure(source, it) }) } }
            .distinct().take(AT_MOST),
        skip = skip.distinct().take(AT_MOST),
        change = titles.keys.mapNotNull { it.folderNotes.change }.distinct().joinToString(" ").ifEmpty { null }?.let { ChangeFolders(said = it) },
    )
}

/** Without what the spec keeps out of a path shown: control characters, and those that turn text round. */
private fun plain(path: String): Boolean = path.isNotBlank() && path.length <= LONGEST && !NOT_PLAIN.containsMatchIn(path)

private val NOT_PLAIN = Regex("[\\u0000-\\u001f\\u007f-\\u009f\\u061c\\u200e\\u200f\\u2028-\\u202e\\u2066-\\u2069]")
private const val LONGEST = 4096
private const val AT_MOST = 200
