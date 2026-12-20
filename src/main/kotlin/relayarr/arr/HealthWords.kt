package relayarr.arr

/**
 * Sonarr's and Radarr's own health checks in the household's words: Couchdog shows a source's health as its own, so
 * each check that matters becomes one short, plain sentence written by Relayarr (an app's download client failing, its
 * library folder gone, its indexers down), and the rest, noise for a household (update notices, a proxy, system time,
 * "allowed hosts"), is left to Relayarr's log and page, where the apps' own lines are kept in full. An error it has no
 * sentence for is said in the app's own words, as a TV showing them has no way to open Relayarr's page.
 */
object HealthWords {
    /** One of the app's health checks: its [source] (the check's name), [type] and [message], as its API gives them. */
    data class Check(val source: String?, val type: String?, val message: String?)

    /** The sentences for [checks] of [app] ("Sonarr"), each once, in the order of the checks. */
    fun of(app: String, checks: List<Check>): List<String> = checks.mapNotNull { said(app, it) }.distinct()

    /** Said when the app has no indexer it can search with: left out while Relayarr's own setup line already says it. */
    fun noIndexer(app: String) = "$app has no indexer to search with, so it can't find downloads."

    private fun said(app: String, check: Check): String? = when (check.source) {
        "DownloadClientCheck", "DownloadClientStatusCheck" -> "$app can't reach its download client, so nothing downloads."
        "DownloadClientRootFolderCheck", "ImportMechanismCheck", "RemotePathMappingCheck", "DownloadClientSortingCheck" ->
            "$app can't move finished downloads into the library."
        "RootFolderCheck", "MountCheck" -> "$app's library folder is missing or can't be written to."
        "IndexerStatusCheck", "IndexerLongTermStatusCheck" -> "$app's indexers aren't answering, so it can't find downloads."
        "IndexerRssCheck", "IndexerSearchCheck" -> noIndexer(app)
        "RecyclingBinCheck" -> "$app can't write to its recycle bin, so deleted files aren't kept."
        "RemovedSeriesCheck" -> gone(app, check.message, "tvdbid", "TheTVDB", "shows")
        "RemovedMovieCheck" -> gone(app, check.message, "tmdbid", "TMDb", "films")
        // Never the household's business: said in Relayarr's log and on its page alone.
        "UpdateCheck", "ProxyCheck", "SystemTimeCheck", "PackageGlobalMessageCheck", "ApiKeyValidationCheck", "AppDataLocationCheck",
        "IndexerJackettAllCheck", "ImportListStatusCheck", "NotificationStatusCheck", "DotnetVersionCheck", "MonoVersionCheck" -> null
        // Another error: that something's wrong, in the app's own words; another warning, only on Relayarr's page.
        else -> if (check.type != "error") null
        else check.message?.trim()?.takeIf { it.isNotEmpty() }?.let { "$app reports a problem: ${it.removeSuffix(".")}." }
            ?: "$app reports a problem. Relayarr's page has the details."
    }

    /**
     * Titles the app has that its catalogue ([catalogue], by its [idName] ids) no longer lists, by name: "Series A (tvdbid
     * 1), B (tvdbid 2) were removed from TheTVDB" says A and B. Without names in it, how many of its [kind].
     */
    private fun gone(app: String, message: String?, idName: String, catalogue: String, kind: String): String {
        val names = Regex("""(?:^\S+ |, )(.+?) \($idName \d+\)""").findAll(message.orEmpty()).map { it.groupValues[1] }.toList()
        return when (names.size) {
            0 -> "Some of $app's $kind are no longer on $catalogue, so $app can't keep them up to date."
            1 -> "${names.single()} is no longer on $catalogue, so $app can't keep it up to date."
            else -> "${names.dropLast(1).joinToString(", ")} and ${names.last()} are no longer on $catalogue, so $app can't keep them up to date."
        }
    }

    /** The library's disk nearly full: under 5% or under 10 GB free. */
    fun diskNearlyFull(freeBytes: Long, totalBytes: Long): String? {
        if (totalBytes <= 0) return null
        val gb = freeBytes / GB
        return if (freeBytes * PERCENT < totalBytes * LOW_PERCENT || freeBytes < LOW_BYTES) "The library's disk is nearly full ($gb GB free)." else null
    }

    private const val GB = 1_000_000_000L
    private const val PERCENT = 100
    private const val LOW_PERCENT = 5
    private const val LOW_BYTES = 10 * GB
}
