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

    /** Whether it says nothing: every path is the same in both. */
    val isEmpty: Boolean get() = mappings.isEmpty()

    /** [appPath] in Couchdog's space. */
    fun toSpace(appPath: String): String {
        for ((app, space) in mappings) {
            if (isIn(appPath, app)) return space.trimEnd('/') + appPath.removePrefix(app.trimEnd('/'))
        }
        return appPath
    }

    /** Whether a mapping says where [spacePath] is for Couchdog. */
    fun reaches(spacePath: String): Boolean = mappings.any { (_, space) -> isIn(spacePath, space) }

    /** A mapping read from the setting, or the empty one and why the setting was [ignored] (null when it was fine). */
    class Read(val map: PathMap, val ignored: String?)

    companion object {
        /**
         * [parse] for the setting at start: a bad value never stops Relayarr, which carries on with no mapping (the apps'
         * paths as they are) and says, for its page, which value it ignored and why.
         */
        fun read(text: String?): Read = try {
            Read(parse(text), null)
        } catch (e: IllegalArgumentException) {
            val why = e.message.orEmpty().removePrefix("RELAYARR_PATHS: ")
            Read(PathMap(), "The folder mapping set for Relayarr (\"${text.orEmpty().trim()}\") couldn't be read, so it's ignored: $why. " +
                "Until that's fixed and Relayarr restarted, it uses the apps' folders as they are.")
        }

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

        /**
         * Whether [path] is [folder] or inside it, by whole segments. A Windows path (a drive's, or a share's) is told
         * by its drive letter or its two backslashes: either slash separates, and case doesn't matter. Not taken for
         * Windows paths, so compared as written, case and all: a share written with forward slashes (`//nas/share`). A
         * long path (`\\?\C:\...`) is one by its backslashes but isn't the same folder as its drive-letter form
         * (`C:\...`). A Windows path is never inside a Linux one, nor the reverse.
         */
        fun isIn(path: String, folder: String): Boolean {
            if (windows(path) || windows(folder)) return isInNormal(path.replace('\\', '/').lowercase(), folder.replace('\\', '/').lowercase())
            return isInNormal(path, folder)
        }

        /** Whether [a] and [b] are one folder, however they end and, on Windows, whatever their case. */
        fun same(a: String, b: String): Boolean = a.trimEnd('/', '\\').let { x -> b.trimEnd('/', '\\').let { y -> isIn(x, y) && isIn(y, x) } }

        /** Whether [path] is on a network share, as Windows writes it: the same folder from any computer. */
        fun shared(path: String): Boolean = path.startsWith("\\\\")

        /** Whether [path] is written as Windows writes one. */
        fun windows(path: String): Boolean = DRIVE.containsMatchIn(path) || path.startsWith("\\\\")

        private val DRIVE = Regex("^[A-Za-z]:")

        private fun isInNormal(path: String, folder: String): Boolean {
            val f = folder.trimEnd('/')
            if (f.isEmpty()) return path.startsWith("/")
            return path == f || path.startsWith("$f/")
        }
    }
}
