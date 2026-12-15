package relayarr.source

/**
 * How the apps' paths map into the path space Couchdog names at pairing (spec §5): where Sonarr's container sees `/tv`
 * for what the library calls `/data/tv`. Each mapping is a folder in the apps (left) and the same folder in Couchdog's
 * space (right), matched by whole path segments (`/tv` holds `/tv/Show`, never `/tv2`). A path no mapping holds is
 * the same in both. Set with `RELAYARR_PATHS=/tv=/data/tv,/movies=/data/movies`.
 */
class PathMap(mappings: List<Pair<String, String>> = emptyList()) {
    /** The most specific first: `/data/tv` before `/data`, whatever order they were given in. */
    private val mappings = mappings.sortedByDescending { it.first.trimEnd('/').length }

    /** [appPath] in Couchdog's space. */
    fun toSpace(appPath: String): String {
        for ((app, space) in mappings) {
            if (isIn(appPath, app)) return space.trimEnd('/') + appPath.removePrefix(app.trimEnd('/'))
        }
        return appPath
    }

    companion object {
        /** `from=to` pairs, separated by commas; blank is none. */
        fun parse(text: String?): PathMap = PathMap(
            text.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { pair ->
                val (from, to) = pair.split('=', limit = 2).also {
                    require(it.size == 2 && it[0].startsWith("/") && it[1].startsWith("/")) {
                        "RELAYARR_PATHS: \"$pair\" isn't /app/folder=/couchdog/folder"
                    }
                }
                from to to
            },
        )

        /** Whether [path] is [folder] or inside it, by whole segments. */
        fun isIn(path: String, folder: String): Boolean {
            val f = folder.trimEnd('/')
            if (f.isEmpty()) return path.startsWith("/")
            return path == f || path.startsWith("$f/")
        }
    }
}
