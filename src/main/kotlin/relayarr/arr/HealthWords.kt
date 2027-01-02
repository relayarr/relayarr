package relayarr.arr

/**
 * Sonarr's and Radarr's own health checks in the household's words: Couchdog shows a source's health as its own, so
 * each check that matters becomes one short, plain sentence written by Relayarr (an app's download client failing, its
 * library folder gone, its indexers down), and the rest, noise for a household (update notices, a proxy, system time,
 * "allowed hosts"), is left to Relayarr's log and page, where the apps' own lines are kept in full. An error it has no
 * sentence for is said in the app's own words, as an app showing them on a TV has no way to open Relayarr's page.
 */
object HealthWords {
    /** One of the app's health checks: its [source] (the check's name), [type] and [message], as its API gives them. */
    data class Check(val source: String?, val type: String?, val message: String?)

    /**
     * The sentences for [checks] of [app] ("Sonarr"), each once, in the order of the checks. [gone]: by check (its
     * source), the titles it's about, read from the app's own list: its messages are translated into its UI language.
     */
    fun of(app: String, checks: List<Check>, gone: Map<String, List<String>> = emptyMap()): List<String> =
        checks.mapNotNull { said(app, it, gone[it.source].orEmpty()) }.distinct()

    /** The checks about titles gone from the app's catalogue, and where the app lists its titles (each with its status). */
    val removedChecks = mapOf("RemovedSeriesCheck" to "/api/v3/series", "RemovedMovieCheck" to "/api/v3/movie")

    /** Said when the app has no indexer it can search with: left out while Relayarr's own setup line already says it. */
    fun noIndexer(app: String) = "Can't find ${titles(app)} to download. $app has no indexer."

    /** What [app] says while the folder [whose] saves in is away: the drive is what's wrong. */
    fun whileAway(whose: String, app: String): List<String> =
        (if (whose == "SABnzbd") listOf("DownloadClientCheck", "RemotePathMappingCheck") else listOf("RootFolderCheck", "RecyclingBinCheck", "ImportMechanismCheck"))
            .mapNotNull { said(app, Check(it, null, null), emptyList()) }

    /** What [app] gets. */
    private fun titles(app: String) = if (app == "Radarr") "movies" else "shows"

    private fun said(app: String, check: Check, gone: List<String>): String? = when (check.source) {
        "DownloadClientCheck", "DownloadClientStatusCheck" -> "Can't download ${titles(app)}. $app can't reach its download app."
        "DownloadClientRootFolderCheck", "ImportMechanismCheck", "RemotePathMappingCheck", "DownloadClientSortingCheck" ->
            "$app can't move finished downloads into the library."
        "RootFolderCheck", "MountCheck" -> "$app's library folder is missing or can't be written to."
        "IndexerStatusCheck", "IndexerLongTermStatusCheck" -> "Can't find ${titles(app)} to download. $app's indexers aren't responding."
        "IndexerRssCheck", "IndexerSearchCheck" -> noIndexer(app)
        "RecyclingBinCheck" -> "$app can't write to its recycle bin, so deleted files aren't kept."
        "RemovedSeriesCheck" -> gone(app, gone, "TheTVDB", "shows")
        "RemovedMovieCheck" -> gone(app, gone, "TMDb", "movies")
        // Never the household's business: said in Relayarr's log and on its page alone.
        "UpdateCheck", "ProxyCheck", "SystemTimeCheck", "PackageGlobalMessageCheck", "ApiKeyValidationCheck", "AppDataLocationCheck",
        "IndexerJackettAllCheck", "ImportListStatusCheck", "NotificationStatusCheck", "DotnetVersionCheck", "MonoVersionCheck" -> null
        // Another error: that something's wrong, in the app's own words; another warning, only on Relayarr's page.
        else -> if (check.type != "error") null else own(app, check.message)
    }

    /**
     * Titles the app has that its [catalogue] no longer lists ([names]), named: three at most, the rest counted. Without
     * names (its list couldn't be read), that some of its [kind] are.
     */
    private fun gone(app: String, names: List<String>, catalogue: String, kind: String): String {
        val them = "so $app can't keep them up to date."
        return when (names.size) {
            0 -> "Some of $app's $kind are no longer on $catalogue, $them"
            1 -> "${names.single()} is no longer on $catalogue, so $app can't keep it up to date."
            2, 3 -> "${names.dropLast(1).joinToString(", ")} and ${names.last()} are no longer on $catalogue, $them"
            else -> "${names.take(2).joinToString(", ")} and ${names.size - 2} others are no longer on $catalogue, $them"
        }
    }

    /** An error in the app's own words, on one line, cut at [OWN_MAX] characters, ending as a sentence ends. */
    private fun own(app: String, message: String?): String {
        val said = message.orEmpty().replace(Regex("\\s+"), " ").trim()
        if (said.isEmpty()) return "$app reports a problem. Relayarr's page has the details."
        val cut = if (said.length > OWN_MAX) said.take(OWN_MAX - 1).trimEnd() + "…" else said
        return "$app reports a problem: $cut" + if (cut.last() in ".!?…") "" else "."
    }

    private const val OWN_MAX = 200

    /**
     * The drive new titles go on nearly full: under 5% or under 10 GB free. Said the same by both apps when they share
     * it, so it's named by where it starts: its letter on Windows, else its folder, or the titles' own on the main drive.
     */
    fun driveNearlyFull(drive: NewTitles.Drive): String? {
        val starts = drive.path.trimEnd('/', '\\')
        return driveNearlyFull(starts.ifEmpty { drive.folder }, drive.disk)
    }

    /** The same of any folder's drive: [where] is the drive's start, or the folder. */
    fun driveNearlyFull(where: String, disk: relayarr.protocol.Disk): String? {
        val (free, total) = disk
        if (total <= 0 || (free * PERCENT >= total * LOW_PERCENT && free >= LOW_BYTES)) return null
        val name = if (LETTER.containsMatchIn(where)) "Drive ${where.take(2).uppercase()}" else "The drive with $where"
        return "$name is nearly full (${free / GB} GB free). Free up some space there so new downloads fit."
    }

    private val LETTER = Regex("^[A-Za-z]:")

    private const val GB = 1_000_000_000L
    private const val PERCENT = 100
    private const val LOW_PERCENT = 5
    private const val LOW_BYTES = 10 * GB
}
