package relayarr.apps

import io.ktor.client.HttpClient
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Fetches one app's build ([build], for [platform]) into [folder] (`apps/<name>-<version>`), as Couchdog fetches its
 * ffmpeg: downloaded from the first of its places that has it whole, checked by size and sha256, unpacked beside its
 * place, checked by its pinned tree hash ([TreeHash]), made read-only and moved in only once whole, so what's there is
 * always a whole build. A download that fails is tried again by itself (after 1, 2, 5, 15, then every 30 minutes); one
 * that was whole is kept rather than downloaded again. What's installed is checked against its tree hash again before
 * every start ([verify]); one that no longer matches is fetched afresh. Once it's there, earlier versions are let go,
 * but for the previous pin's ([AppBuild.previous]), which goes on running while a new pin is fetched.
 *
 * A [shared] folder (`RELAYARR_APPS_DIR`) may be used by several Relayarrs on one machine at once: each fetch of a
 * version holds that version's lock file there (`<name>-<version>.lock`) while it checks what's there and fetches it, so
 * a second Relayarr waits for the first and uses its copy; nothing in it is let go, as another may still run it, and an
 * install that doesn't check is moved aside, never deleted, before it's fetched afresh.
 */
class AppFetch(
    val name: String,
    private val build: AppBuild,
    private val platform: String?,
    private val folder: Path,
    private val http: HttpClient,
    private val clock: Clock = Clock.systemUTC(),
    private val retryAfter: (attempt: Int) -> Duration = ::retryDelay,
    private val unpack: ((archive: Path, into: Path) -> Unit)? = null,
    /** False only to work out a new build's tree hash (`relayarr tree-of`): every part still checked by its sha256. */
    private val checkTree: Boolean = true,
    private val shared: Boolean = false,
) {
    sealed interface State {
        data object Waiting : State
        /** [done] of [size] bytes of the whole build; [what] the part of it being fetched, where it's one of several. */
        data class Fetching(val done: Long, val size: Long, val what: String? = null) : State
        data object Unpacking : State
        data object Ready : State
        data class Failed(val why: String, val nextTry: Instant) : State {
            /** Whether it's never tried again: there's no build for this computer. */
            val forGood: Boolean get() = nextTry == Instant.MAX
        }
    }

    @Volatile
    var state: State = State.Waiting
        private set

    /** Where this version is, once it's whole. */
    val installed: Path = folder.resolve("$name-${build.version}")

    private val download = build.forPlatform(platform)

    /** What runs, in it: this platform's build's own where it says, else the app's. */
    val run: Path get() = installed.resolve(download?.run ?: build.run)

    /** The Python in it that runs [run], where the build brings its own; else null (the machine's). */
    val python: Path? get() = download?.python?.let { installed.resolve(it) }

    /** Its licence, in it. */
    val licence: Path get() = installed.resolve(download?.licence ?: build.licence)

    /** Unpacked as its archive is: a zip (upstream's Windows builds) in Relayarr itself, else by tar. */
    private val unpacker: (Path, Path) -> Unit = unpack ?: if (download?.urls?.firstOrNull()?.endsWith(".zip", ignoreCase = true) == true) ::unzip else ::untar

    /** The version pinned. */
    val version: String get() = build.version

    /** Fetched already (a restart): unpacked, with what runs in it. */
    fun isReady(): Boolean = Files.isRegularFile(run)

    /**
     * Why what's installed isn't the build pinned, or null when it is: its files hashed again ([TreeHash]) against the
     * tree hash `apps.json` pins, so a file rewritten since it was unpacked (by one of the apps, or anything running as
     * their user) is caught before it runs.
     */
    suspend fun verify(): String? = withContext(Dispatchers.IO) {
        val want = download?.tree ?: return@withContext "$name has no build for this machine"
        if (!isReady()) return@withContext "$name ${build.version} isn't installed"
        val got = runCatching { TreeHash.of(installed) }.getOrElse { return@withContext "$name ${build.version} couldn't be read (${it.message})" }
        if (got == want) null else "$name ${build.version}'s files aren't the build pinned (tree $got)"
    }

    /** Fetches it until it's there and checked, trying again after a failure; returns once it's whole. */
    suspend fun fetch() {
        var attempt = 0
        while (true) {
            try {
                exclusive {
                    if (isReady()) {
                        val wrong = verify() ?: return@exclusive
                        log.warn("{}: fetching it afresh", wrong)
                        withContext(Dispatchers.IO) { clear(installed) }
                    }
                    val download = download ?: run {
                        val why = "$name has no build for this machine (${platform ?: "unknown"})"
                        state = State.Failed(why, Instant.MAX)
                        throw NoBuild(why)
                    }
                    once(download)
                }
                state = State.Ready
                if (!shared) tidy()
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: NoBuild) {
                throw IOException(e.message)
            } catch (e: Exception) {
                log.warn("Couldn't fetch {} {}: {}", name, build.version, e.message)
                val wait = retryAfter(attempt++)
                state = State.Failed(why(e), clock.instant().plusMillis(wait.inWholeMilliseconds))
                log.info("Fetching {} again in {}", name, wait)
                delay(wait)
            }
        }
    }

    private class NoBuild(why: String) : Exception(why)

    /**
     * [block] alone: in a [shared] folder, while holding this version's lock file there, which another Relayarr's
     * fetch of it holds too (and another fetch in this one, by [jvmLocks], as a lock file is held for a whole process).
     */
    private suspend fun exclusive(block: suspend () -> Unit) {
        if (!shared) return block()
        withContext(Dispatchers.IO) { Files.createDirectories(folder) }
        val file = folder.resolve("$name-${build.version}.lock").toAbsolutePath().normalize()
        jvmLocks.computeIfAbsent(file) { Mutex() }.withLock {
            FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
                // Interrupted when the fetch is cancelled, so a Relayarr stopping never waits on another's download.
                val lock = runInterruptible(Dispatchers.IO) { channel.lock() }
                try {
                    block()
                } finally {
                    lock.release()
                }
            }
        }
    }

    /**
     * An install that isn't whole or doesn't check, out of its place: deleted, or in a [shared] folder moved aside
     * (`<name>-<version>.bad-<n>`), as another Relayarr may be running it.
     */
    private fun clear(path: Path) {
        if (!Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
        if (!shared) return deleteTree(path)
        val aside = generateSequence(1) { it + 1 }.map { path.resolveSibling("${path.fileName}.bad-$it") }.first { !Files.exists(it, java.nio.file.LinkOption.NOFOLLOW_LINKS) }
        moveReadOnly(path, aside)
        log.warn("{} moved aside to {}", path, aside)
    }

    /** The archives this build is made of, in order: its own, then its [Download.parts], then its lock's wheels. */
    private fun partsOf(download: Download): List<Part> =
        listOf(Part(download.urls, download.sha256, download.size)) + download.parts + (download.lock?.let(LockFile::parts) ?: emptyList())

    private suspend fun once(download: Download) {
        Files.createDirectories(folder)
        val parts = partsOf(download)
        val total = parts.sumOf { it.size }
        var before = 0L
        val archives = parts.mapIndexed { i, part ->
            val archive = folder.resolve(if (i == 0) "$name-${build.version}.download" else "$name-${build.version}.part$i.download")
            if (!isWhole(archive, part.sha256, part.size)) {
                Files.deleteIfExists(archive)
                downloadChecked(part, archive, before, total)
            }
            before += part.size
            archive
        }
        state = State.Unpacking
        val unpacking = folder.resolve("$name-${build.version}.unpacking")
        withContext(Dispatchers.IO) {
            deleteTree(unpacking)
            Files.createDirectories(unpacking)
            parts.zip(archives).forEachIndexed { i, (part, archive) -> unpackPart(i, part, archive, unpacking) }
            for ((path, text) in download.files) {
                val file = inside(unpacking, path)
                Files.createDirectories(file.parent)
                Files.writeString(file, text)
            }
            val runs = download.run ?: build.run
            if (!Files.isRegularFile(unpacking.resolve(runs))) throw IOException("$name's archive has no $runs")
            val tree = TreeHash.of(unpacking)
            if (checkTree && tree != download.tree) throw IOException("its unpacked files aren't the build pinned (tree $tree)")
            makeReadOnly(unpacking)
            clear(installed)
            moveReadOnly(unpacking, installed)
            archives.forEach(Files::deleteIfExists)
        }
        log.info("{} {} is fetched and checked", name, build.version)
    }

    /**
     * Part [index] ([archive]) unpacked into the build ([root]): its own archive (0) as it always was; another, by its
     * kind (a zip or wheel, else a `.tar.gz`), into its [Part.into], all of it or only its [Part.take]; a [Part.file] as it is.
     */
    private fun unpackPart(index: Int, part: Part, archive: Path, root: Path) {
        if (index == 0) return unpacker(archive, root)
        val into = inside(root, part.into)
        Files.createDirectories(into)
        if (part.file != null) {
            val file = inside(into, part.file)
            Files.copy(archive, file, StandardCopyOption.REPLACE_EXISTING)
            file.toFile().setExecutable(true, false)
            return
        }
        val url = part.urls.first().lowercase()
        val unpack: (Path, Path) -> Unit = if (url.endsWith(".zip") || url.endsWith(".whl")) ::unzip else ::untar
        val take = part.take ?: return unpack(archive, into)
        val apart = root.resolveSibling(root.fileName.toString() + ".part")
        deleteTree(apart)
        Files.createDirectories(apart)
        try {
            unpack(archive, apart)
            val from = inside(apart, take)
            if (!Files.exists(from)) throw IOException("its part ${part.urls.first().substringAfterLast('/')} has no $take")
            copyTree(from, into.resolve(from.fileName.toString()))
        } finally {
            deleteTree(apart)
        }
    }

    private suspend fun downloadChecked(part: Part, to: Path, before: Long, total: Long) {
        var failed: IOException? = null
        for (url in part.urls) {
            try {
                downloadFrom(url, part, to, before, total)
                return
            } catch (e: IOException) {
                log.info("{} isn't to be had from {}: {}", name, url, e.message)
                failed = e
            }
        }
        throw failed ?: IOException("$name has nowhere to download it from")
    }

    private suspend fun downloadFrom(url: String, download: Part, to: Path, before: Long = 0, total: Long = download.size) {
        log.info("Fetching {} {} ({} MB) from {}", name, build.version, download.size / MB, url)
        state = State.Fetching(before, total, download.what)
        val digest = MessageDigest.getInstance("SHA-256")
        http.prepareGet(url).execute { response ->
            if (!response.status.isSuccess()) throw IOException("its download answered ${response.status}")
            val body = response.bodyAsChannel()
            withContext(Dispatchers.IO) {
                Files.newOutputStream(to).use { out ->
                    val buffer = ByteArray(BUFFER)
                    var done = 0L
                    while (true) {
                        val n = body.readAvailable(buffer, 0, buffer.size)
                        if (n < 0) break
                        done += n
                        if (done > download.size) throw IOException("its download is bigger than the ${download.size} bytes it should be")
                        digest.update(buffer, 0, n)
                        out.write(buffer, 0, n)
                        state = State.Fetching(before + done, total, download.what)
                    }
                    if (done != download.size) throw IOException("its download ended after $done of ${download.size} bytes")
                }
            }
        }
        val got = hex(digest.digest())
        if (!got.equals(download.sha256, ignoreCase = true)) {
            Files.deleteIfExists(to)
            throw IOException("its download isn't the build named (sha256 $got)")
        }
    }

    /** Earlier versions let go, but the previous pin's (it runs while a new pin is fetched). */
    private fun tidy() {
        val keep = setOfNotNull(installed, build.previous?.let { folder.resolve("$name-${it.version}") })
        val earlier = Files.list(folder).use { paths ->
            paths.filter { Files.isDirectory(it) && it.fileName.toString().startsWith("$name-") && it !in keep && !it.fileName.toString().endsWith(".unpacking") }.toList()
        }
        earlier.forEach { runCatching { deleteTree(it) } }
    }

    companion object {
        private val log = LoggerFactory.getLogger(AppFetch::class.java)
        private val jvmLocks = java.util.concurrent.ConcurrentHashMap<Path, Mutex>()
        private const val MB = 1_000_000
        private const val BUFFER = 64 * 1024
        private val RETRIES = listOf(1.minutes, 2.minutes, 5.minutes, 15.minutes, 30.minutes)

        fun retryDelay(attempt: Int): Duration = RETRIES.getOrElse(attempt) { RETRIES.last() }

        /**
         * Unpacks a `.tar.gz`: on Windows here ([untarHere]: Windows' own tar can't read every tarball's extended
         * headers, as SABnzbd's source's), elsewhere with the machine's own `tar` (in Relayarr's image).
         */
        fun untar(archive: Path, into: Path) {
            if (Manifest.windows) return untarHere(archive, into)
            val process = ProcessBuilder("tar", "-xzf", archive.toString(), "-C", into.toString()).redirectErrorStream(true).start()
            val said = process.inputStream.bufferedReader().readText()
            if (process.waitFor() != 0) throw IOException("its archive didn't unpack: ${said.take(SAID)}")
        }

        /**
         * A `.tar.gz` unpacked here: its files and folders (with their long and extended names, POSIX's and GNU's), every
         * one kept inside [into], never one that climbs out of it; links and anything else are left out.
         */
        fun untarHere(archive: Path, into: Path) {
            val root = into.toAbsolutePath().normalize()
            java.util.zip.GZIPInputStream(Files.newInputStream(archive).buffered()).use { tar ->
                val header = ByteArray(BLOCK)
                var longName: String? = null
                while (true) {
                    if (tar.readNBytes(header, 0, BLOCK) < BLOCK || header.all { it == 0.toByte() }) break
                    val size = octal(header, 124, 12)
                    val type = header[156].toInt().toChar()
                    val prefix = text(header, 345, 155)
                    val name = longName ?: (if (prefix.isEmpty()) "" else "$prefix/") + text(header, 0, 100)
                    longName = null
                    val padded = (size + BLOCK - 1) / BLOCK * BLOCK
                    when (type) {
                        // An extended header: its path stands for the next entry's name.
                        'x' -> longName = paxPath(String(tar.readNBytes(size.toInt()), Charsets.UTF_8)).also { tar.skipNBytes(padded - size) }
                        'L' -> longName = String(tar.readNBytes(size.toInt()), Charsets.UTF_8).trimEnd('\u0000').also { tar.skipNBytes(padded - size) }
                        '0', '\u0000', '5' -> {
                            val target = root.resolve(name.replace('\\', '/')).normalize()
                            if (!target.startsWith(root)) throw IOException("its archive has a file outside it: $name")
                            if (type == '5' || name.endsWith("/")) {
                                Files.createDirectories(target)
                                tar.skipNBytes(padded)
                            } else {
                                Files.createDirectories(target.parent)
                                Files.newOutputStream(target).use { out -> copyExactly(tar, out, size) }
                                tar.skipNBytes(padded - size)
                            }
                        }
                        else -> tar.skipNBytes(padded)
                    }
                }
            }
        }

        private const val BLOCK = 512

        private fun text(block: ByteArray, at: Int, length: Int): String {
            val end = (at until at + length).firstOrNull { block[it] == 0.toByte() } ?: (at + length)
            return String(block, at, end - at, Charsets.UTF_8)
        }

        private fun octal(block: ByteArray, at: Int, length: Int): Long = text(block, at, length).trim().ifEmpty { "0" }.toLong(8)

        /** The `path` of an extended header's records (each `<length> <key>=<value>` on a line), else null. */
        private fun paxPath(records: String): String? =
            records.lineSequence().map { it.substringAfter(' ') }.firstOrNull { it.startsWith("path=") }?.removePrefix("path=")

        private fun copyExactly(from: java.io.InputStream, to: java.io.OutputStream, size: Long) {
            val buffer = ByteArray(BUFFER)
            var left = size
            while (left > 0) {
                val n = from.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                if (n < 0) throw IOException("its archive ended early")
                to.write(buffer, 0, n)
                left -= n
            }
        }

        /** A zip, unpacked here: every entry kept inside [into], never one that climbs out of it. */
        fun unzip(archive: Path, into: Path) {
            val root = into.toAbsolutePath().normalize()
            java.util.zip.ZipInputStream(Files.newInputStream(archive).buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val target = root.resolve(entry.name.replace('\\', '/')).normalize()
                    if (!target.startsWith(root)) throw IOException("its archive has a file outside it: ${entry.name}")
                    if (entry.isDirectory) {
                        Files.createDirectories(target)
                    } else {
                        Files.createDirectories(target.parent)
                        Files.copy(zip, target, StandardCopyOption.REPLACE_EXISTING)
                    }
                }
            }
        }

        private const val SAID = 300

        fun isWhole(file: Path, download: Download): Boolean = isWhole(file, download.sha256, download.size)

        fun isWhole(file: Path, sha256: String, size: Long): Boolean {
            if (!Files.isRegularFile(file) || Files.size(file) != size) return false
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(file).use { input ->
                val buffer = ByteArray(BUFFER)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return hex(digest.digest()).equals(sha256, ignoreCase = true)
        }

        /** [path] in [root], refused if it would climb out of it. */
        fun inside(root: Path, path: String): Path {
            val base = root.toAbsolutePath().normalize()
            val resolved = base.resolve(path.replace('\\', '/')).normalize()
            if (!resolved.startsWith(base)) throw IOException("$path isn't inside the build")
            return resolved
        }

        /** [from] (a file, or a folder and all in it) copied to [to]. */
        fun copyTree(from: Path, to: Path) {
            Files.walk(from).use { paths ->
                paths.forEach { source ->
                    val target = to.resolve(from.relativize(source).toString())
                    if (Files.isDirectory(source)) Files.createDirectories(target) else {
                        Files.createDirectories(target.parent)
                        Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING)
                    }
                }
            }
        }

        /** Why a fetch failed, as a sentence for the page and health, or empty where there's nothing to do about it. */
        fun why(e: Throwable): String = when (e) {
            is java.net.UnknownHostException -> "Check this computer's internet connection."
            is java.net.ConnectException, is java.net.SocketTimeoutException -> "The download site isn't responding."
            // Nothing a person can act on: the log has it.
            else -> ""
        }

        /** Deletes [path] and all in it, read-only installs included (made writable first). */
        fun deleteTree(path: Path) {
            if (!Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
            Files.walk(path).use { paths ->
                paths.filter { !Files.isSymbolicLink(it) }.forEach { it.toFile().setWritable(true, true) }
            }
            Files.walk(path).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }

        /**
         * An install made read-only: no file or folder in it writable, so an app can't rewrite its own or another's
         * code in passing (the tree hash catches the rest, before each start).
         */
        fun makeReadOnly(root: Path) {
            Files.walk(root).use { paths ->
                paths.filter { !Files.isSymbolicLink(it) }.sorted(Comparator.reverseOrder()).forEach { it.toFile().setWritable(false, false) }
            }
        }

        /**
         * Renames a read-only install: its own folder made writable for as long as that takes, as some versions of macOS
         * (15 is one) won't rename one that isn't.
         */
        private fun moveReadOnly(from: Path, to: Path) {
            from.toFile().setWritable(true, true)
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE)
            to.toFile().setWritable(false, false)
        }

        private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    }
}
