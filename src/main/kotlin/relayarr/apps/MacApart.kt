package relayarr.apps

import java.nio.file.Files
import java.nio.file.Path

/**
 * Keeps the apps Relayarr runs on a Mac away from the person's own copies of them. An app there looks in its person's home
 * folder, whatever `-data` says: Radarr 7 and Prowlarr 3 move `~/.config/Radarr` and `~/.config/Prowlarr` into the data
 * folder they're given on their first start, and delete the originals. Nothing here is about that move in particular, as a
 * later version may bring another:
 *
 * - each app has a home folder of its own (`home` in its data folder), by `HOME` and by what macOS's own libraries go by;
 * - and macOS itself (`sandbox-exec`) refuses it, and whatever it starts, everything in the real home's `Library` and hidden
 *   folders, where programs keep their settings, however it finds the way there: neither read, changed, moved nor deleted.
 *   Only [keep] in them (Relayarr's own data, the apps' programs, and the library where it's in one) is left to it.
 *
 * Without `sandbox-exec`, an app doesn't start.
 */
class MacApart(private val homes: List<Path>, private val keep: List<Path>) {
    /** [launch], of the app whose data is in [appData], apart: what macOS refuses it is written there afresh each time. */
    fun of(launch: Launch, appData: Path): Launch {
        val home = Files.createDirectories(appData.resolve("home")).toString()
        val profile = appData.resolve("relayarr.sb")
        Files.writeString(profile, profile())
        return launch.copy(
            // It becomes the app, in the same process.
            command = listOf("/usr/bin/sandbox-exec", "-f", profile.toString()) + launch.command,
            env = launch.env + mapOf("HOME" to home, "CFFIXED_USER_HOME" to home),
        )
    }

    /** In macOS's own words; the last rule that fits is the one that counts, by each file's real path. */
    internal fun profile(): String {
        val homes = homes.map(::real).distinct()
        val kept = keep.map(::real).distinct().filter { path -> homes.any { refused(it, path) } && homes.none { refusedWhole(it, path) } }
        // Seen, not listed or read, so a path to what's kept can be followed.
        val above = kept.flatMap { path -> generateSequence(path.parent) { it.parent }.filter { folder -> homes.any { refused(it, folder) } } }.distinct()
        return buildString {
            appendLine("(version 1)")
            appendLine("(allow default)")
            for (home in homes) {
                appendLine("(deny file-read* file-write* (subpath ${quoted(home.resolve("Library").toString())}))")
                appendLine("(deny file-read* file-write* (regex ${quoted("^" + escaped("$home/") + "\\.")}))")
            }
            for (folder in above) appendLine("(allow file-read-metadata (literal ${quoted(folder.toString())}))")
            for (path in kept) appendLine("(allow file-read* file-write* (subpath ${quoted(path.toString())}))")
        }
    }

    /** Whether [path] is in what [home] refuses. */
    private fun refused(home: Path, path: Path): Boolean =
        path.startsWith(home) && path != home && path.getName(home.nameCount).toString().let { it.equals("Library", ignoreCase = true) || it.startsWith(".") }

    /** Whether leaving [path] to an app would leave it other programs' settings too. */
    private fun refusedWhole(home: Path, path: Path): Boolean =
        listOf("Library", "Library/Application Support", "Library/Preferences", ".config").any { home.resolve(it).startsWith(path) }

    private fun quoted(text: String) = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun escaped(text: String) = text.replace(Regex("[^A-Za-z0-9/ _-]")) { if (it.value.single().code < ASCII_END) "\\" + it.value else it.value }

    companion object {
        private const val ASCII_END = 128

        /** On a Mac: the home folder of whoever runs Relayarr, as the account has it and as its environment says. */
        fun here(keep: List<Path>): MacApart? = if (!Manifest.mac) null else
            MacApart(listOfNotNull(System.getProperty("user.home"), System.getenv("HOME")).filter { it.startsWith("/") }.map { Path.of(it) }, keep)

        /** [path] with every link in it followed, as far as it exists. */
        private fun real(path: Path): Path {
            val whole = path.toAbsolutePath().normalize()
            var at: Path? = whole
            while (at != null) {
                val there = runCatching { at.toRealPath() }.getOrNull()
                if (there != null) return there.resolve(at.relativize(whole)).normalize()
                at = at.parent
            }
            return whole
        }
    }
}
