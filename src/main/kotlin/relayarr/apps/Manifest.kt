package relayarr.apps

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import relayarr.protocol.ProtocolJson

/**
 * One app's build as Relayarr fetches it (`apps.json`, in its jar): upstream's own release, pinned by [version], and
 * per platform where it's had ([builds]), checked by size and sha256, and once unpacked by its tree hash. [run] is what
 * runs, and [licence] its licence, each a path in the archive; [source] is upstream's source at that version.
 * [previous] is the pin before this one, kept so its install can go on running while this one is fetched.
 */
@Serializable
data class AppBuild(
    val version: String,
    val source: String,
    val licence: String,
    val run: String,
    val builds: Map<String, Download>,
    val previous: AppBuild? = null,
) {
    /**
     * The build for [platform], else the one that runs anywhere (`any`: SABnzbd's source, run by the machine's Python):
     * on Windows and a Mac, SABnzbd's source with a Python, unrar and par2 of its own.
     */
    fun forPlatform(platform: String?): Download? = platform?.let { builds[it] } ?: builds["any"]
}

/**
 * One archive: the first of [urls] that has it whole, [size] bytes with this [sha256]; unpacked, its files hash to
 * [tree] ([TreeHash]), checked before every start.
 */
@Serializable
data class Download(
    val urls: List<String>,
    val sha256: String,
    val size: Long,
    val tree: String,
    /** What runs in this build, where it's not the app's [AppBuild.run] (on Windows, `Sonarr/Sonarr.Console.exe`). */
    val run: String? = null,
    /** Its licence, where it's not at the app's [AppBuild.licence]. */
    val licence: String? = null,
    /**
     * The Python in this build that runs [run], where the build brings its own (SABnzbd on Windows: python.org's
     * embeddable Python, `python/python.exe`; on a Mac, a standalone one), rather than the machine's.
     */
    val python: String? = null,
    /** More archives this build is made of, each checked as this one is and put where it says, in order. */
    val parts: List<Part> = emptyList(),
    /** Wheels from a lock file in Relayarr's jar ([LockFile]), unpacked where it says, after [parts]. */
    val lock: Lock? = null,
    /** Files written in it last, by their path in it (an embeddable Python's `._pth`). */
    val files: Map<String, String> = emptyMap(),
) {
    /** What's downloaded for it in all: its own archive, its parts and its lock's wheels. */
    val wholeSize: Long get() = size + parts.sumOf { it.size } + (lock?.let(LockFile::parts)?.sumOf { it.size } ?: 0)
}

/**
 * One more archive a build is made of: the first of [urls] that has it whole, [size] bytes with this [sha256]; unpacked
 * into [into] (a folder in the build), all of it, or only the file or folder at [take] in it (kept by its own name).
 * [what] is how it's named on the page while it's fetched. One that isn't an archive has [file]: kept as it is in [into], by
 * that name, runnable.
 */
@Serializable
data class Part(
    val urls: List<String>,
    val sha256: String,
    val size: Long,
    val into: String = "",
    val take: String? = null,
    val what: String? = null,
    val file: String? = null,
)

/** A lock file of wheels in Relayarr's jar ([file], under `/`), each unpacked into [into]; [what] names them on the page. */
@Serializable
data class Lock(val file: String, val into: String, val what: String? = null)

/**
 * A lock file as `tools/lock-sabnzbd.py` writes it, and as pip reads it with `--require-hashes`: one wheel a line,
 * `name @ <url> --hash=sha256:<hex>  # size: <bytes>`; `#` lines are notes.
 */
object LockFile {
    private val line = Regex("""^\s*([A-Za-z0-9._-]+)\s*@\s*(\S+)\s+--hash=sha256:([0-9a-f]{64})\s+#\s*size:\s*(\d+)\s*$""")

    fun parts(text: String, lock: Lock): List<Part> = text.lines().filter { it.isNotBlank() && !it.trimStart().startsWith("#") }.map { entry ->
        val (_, url, sha256, size) = line.matchEntire(entry)?.destructured ?: error("${lock.file}: not a wheel with its hash and size: $entry")
        require(url.startsWith("https://files.pythonhosted.org/") && url.endsWith(".whl")) { "${lock.file}: only PyPI's own wheels: $url" }
        Part(listOf(url), sha256, size.toLong(), lock.into, what = lock.what)
    }

    fun parts(lock: Lock): List<Part> =
        parts(LockFile::class.java.getResource("/" + lock.file)?.readText() ?: error("No ${lock.file} in Relayarr"), lock)
}

/** The apps Relayarr can run itself, by name (`sonarr`, `radarr`, `prowlarr`, `sabnzbd`, and `unrar` beside SABnzbd), as this release pins them. */
object Manifest {
    val apps: Map<String, AppBuild> by lazy { parse(Manifest::class.java.getResource("/apps.json")!!.readText()) }

    fun parse(text: String): Map<String, AppBuild> = ProtocolJson.decodeFromString(MapSerializer(String.serializer(), AppBuild.serializer()), text)

    /** Whether Relayarr runs on Windows. */
    val windows: Boolean = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

    /** Whether Relayarr runs on a Mac (`mac/`: installed for whoever runs it, with no container). */
    val mac: Boolean = System.getProperty("os.name").startsWith("Mac", ignoreCase = true)

    /** This machine's name in the builds (`linux-x64`, `macos-arm64`), or null for one with no build of its own. */
    fun platformOf(osName: String = System.getProperty("os.name"), osArch: String = System.getProperty("os.arch")): String? {
        val arch = when (osArch.lowercase()) {
            "amd64", "x86_64" -> "x64"
            "aarch64", "arm64" -> "arm64"
            else -> return null
        }
        return when {
            osName.startsWith("Linux", ignoreCase = true) -> "linux-$arch"
            osName.startsWith("Windows", ignoreCase = true) -> "windows-$arch"
            osName.startsWith("Mac", ignoreCase = true) -> "macos-$arch"
            else -> null
        }
    }
}
