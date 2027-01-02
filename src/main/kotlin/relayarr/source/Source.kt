package relayarr.source

import relayarr.protocol.Disk
import relayarr.protocol.Episode
import relayarr.protocol.FileOf
import relayarr.protocol.Import
import relayarr.protocol.Title
import relayarr.protocol.Upcoming
import java.time.Instant

/**
 * One of the connector's sources, as the protocol reads it (spec §6.1): its titles, episodes, files and the rest, in
 * the protocol's terms, every path in the connector's own path space (mapped from the app's by [PathMap]). Null where
 * the call names something it doesn't have.
 */
interface Source {
    /** Its key in the handshake, unique in the connector and never changing. */
    val key: String

    /** `show` or `movie`. */
    val kind: String

    /** Its name, as the handshake says it. */
    val name: String

    /**
     * The app it's pointed at (its address), which says whose ids its titles have: a source pointed at another app can't
     * take over the ids it had. Null where it can't say.
     */
    val app: String? get() = null

    /**
     * Whether Relayarr installed [app] and runs it: there's only ever one of it, so its titles keep their ids whatever
     * folders it uses. The household's own can be at the same address, so [app] doesn't say which it is.
     */
    val own: Boolean get() = false

    /** The pieces beyond the core it has (spec §6.2). */
    val pieces: List<String>

    /** What it does when asked (`get`, `stop` and its pieces' actions); null when it only reads. */
    val actions: relayarr.arr.Actions? get() = null

    /** Where its downloads stand (the `downloads` piece); null without it. */
    val downloads: relayarr.downloads.Downloads? get() = null

    /** What it still needs from the household (the handshake's `setup`): empty once it has everything. */
    val setup: List<relayarr.protocol.SetupField> get() = emptyList()

    /** Every title it keeps or wants, in order of id. */
    suspend fun titles(): List<Title>

    suspend fun title(id: Int): Title?

    /** The titles any of [ids] names (spec §4), usually one. */
    suspend fun titlesByIds(ids: Map<String, String>): List<Title>

    /** A show's episodes; empty for a film; null when there's no such title. */
    suspend fun episodes(titleId: Int, pictures: Boolean): List<Episode>?

    /** The title an episode is of; null when there's no such episode. */
    suspend fun showOf(episodeId: Int): Int?

    /** The disk its library is on; null when it can't say. */
    suspend fun disk(): Disk?

    /** What came into its library since [since]: the first copies still there, not upgrades. */
    suspend fun importsSince(since: Instant): List<Import>

    /** Its own word on how it is: problems in words, none when fine. */
    suspend fun problems(): List<String>

    /** What it expects to air or come out between [from] and [to]. */
    suspend fun upcoming(from: Instant, to: Instant): List<Upcoming>

    /** A title's files; null when there's no such title. */
    suspend fun files(titleId: Int): List<FileOf>?

    /** The folders its titles are kept in, in the connector's path space. */
    suspend fun roots(): List<String>

    /**
     * [roots], and the folder new titles are to go in where it isn't one yet: as last known while its app isn't answering,
     * and null when it hasn't answered yet.
     */
    suspend fun folders(): List<String>?

    /** What it says of its folders beside where its titles are. */
    val folderNotes: FolderNotes get() = FolderNotes()
}
