package relayarr.update

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import relayarr.ReleaseCheck
import java.io.IOException
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Relayarr updating itself under the [launcher] (spec §9, and the launcher's `README.md`, "The program's side"), in two
 * steps that never wait for each other:
 *
 * - **Getting an update** restarts nothing: the newest release's signed app bundle is downloaded in the background,
 *   resumed where it stopped (even across restarts), checked ([BundleCheck]) and kept **ready** in `ready/`.
 * - **Switching** is only when asked ([update]): a ready update that's still the newest is renamed to the launcher's
 *   `staged/`, and Relayarr stops ([exit]); the launcher checks it again, runs it, and goes back to this version if it
 *   doesn't become healthy, writing what came of it ([Launcher.outcome]).
 *
 * **Couchdog decides when** once Relayarr is paired: its first `POST /couchdog/v1/update` starts getting the update,
 * and one once it's ready switches. Unpaired, Relayarr does both by itself at night, 3 to 6 in its own `TZ`, while
 * looking for releases is on ([start]).
 *
 * In `LAUNCHER_HOME`, beside the launcher's own names, it keeps `getting/` (the download under way, named by its
 * release's code and sha256), `ready/` and `switched` (the release it last switched to).
 */
class SelfUpdate(
    private val http: HttpClient,
    private val releases: ReleaseCheck,
    /** The launcher it runs under; null where there's none (the jar run by hand): it can't update itself. */
    private val launcher: Launcher?,
    /** Whether anything is paired with it: Couchdog then decides when it updates. */
    private val paired: () -> Boolean,
    /** Whether looking for its releases is on: its nightly look only runs while it is. */
    private val looking: () -> Boolean,
    private val clock: Clock = Clock.systemDefaultZone(),
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    private val exit: () -> Unit = ::exitSoon,
    /** Where the download runs: off any request's thread. */
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    /** Waits between tries after a failure of the network (a test's records them). */
    private val pause: suspend (Duration) -> Unit = { delay(it) },
    /** The bytes free where [path] is, or null when it can't tell. */
    private val freeSpace: (Path) -> Long? = { path -> runCatching { Files.getFileStore(path).usableSpace }.getOrNull() },
    /** Whether the Linux command installed it, which then is what updates its image. */
    private val byCommand: Boolean = installedByCommand(),
) {
    /** Where Relayarr's own update stands: `calls.json#/$defs/Update` (spec §9). */
    @Serializable
    data class State(
        val version: String,
        val code: Int? = null,
        val latest: String? = null,
        val latestCode: Int? = null,
        val behind: Boolean = false,
        val download: Download? = null,
        val problem: String? = null,
        val blocked: String? = null,
    )

    /** An update it's getting or holds: `waiting` (until [retryAt] after a failure), `downloading` or `ready`. */
    @Serializable
    data class Download(
        val state: String,
        val done: Long? = null,
        val total: Long? = null,
        /** When it tries again, in UTC (`2026-12-15T04:00:00Z`). */
        val retryAt: String? = null,
    )

    /** What a ready update is, as `ready/info` says it. */
    private data class Ready(val code: Int, val sha256: String, val version: String, val minRuntime: Int) {
        fun of(list: UpdateList): Boolean = sameRelease(list, code, sha256)
    }

    /** The download under way, of [list]'s [bundle]; [thenSwitch] once ready, when the nightly look started it. */
    private class Getting(val list: UpdateList, val bundle: UpdateList.Bundle, @Volatile var thenSwitch: Boolean) {
        @Volatile
        var download = Download(WAITING)
        lateinit var job: Job

        /** Wakes its wait to try again (a POST meanwhile). */
        val wake = Channel<Unit>(Channel.CONFLATED)
        fun of(other: UpdateList): Boolean = sameRelease(other, list.versionCode, bundle.sha256)
    }

    /** A download that isn't what its release says, or can't be written: not tried again until the list changes. */
    private data class Failure(val code: Int, val sha256: String, val why: String) {
        fun of(list: UpdateList): Boolean = sameRelease(list, code, sha256)
    }

    /** Held while `ready/` is made, replaced, dropped or switched to: nobody sees one half made. */
    private val lock = Mutex()

    @Volatile
    private var getting: Getting? = null

    @Volatile
    private var ready: Ready? = null

    @Volatile
    private var failure: Failure? = null

    /** A switch to a ready release that couldn't be made, in words: until one is made, or the release changes. */
    @Volatile
    private var switchFailure: Failure? = null

    /** The list couldn't be read: when it's said to be read again, until a read after [Unread.reads] succeeds. */
    private data class Unread(val reads: Long, val retryAt: String)

    @Volatile
    private var unread: Unread? = null

    /** Answered `202`, and stopping. */
    @Volatile
    private var switching = false

    /** The night it last looked for itself, unpaired: once a night. */
    @Volatile
    private var checkedOn: LocalDate? = null

    /** This version's code: its build's, else what the launcher says it runs. */
    private val code: Int? get() = releases.code ?: launcher?.appCode

    val canUpdateItself: Boolean get() = launcher != null && code != null

    private val readyDir: Path? get() = launcher?.home?.resolve(READY)
    private val gettingDir: Path? get() = launcher?.home?.resolve(GETTING)

    init {
        if (canUpdateItself) atStart()
    }

    fun state(): State {
        val latest = releases.latest
        val behind = latest != null && releases.isNewer(latest)
        val download = getting?.takeIf { !it.job.isCompleted }?.download
            ?: ready?.takeIf { latest == null || it.of(latest) }?.let { Download(READY_STATE) }
            // Its list couldn't be read: waiting, while it's behind as far as it knows (or it has never heard).
            ?: unread?.takeIf { it.reads == releases.reads && (latest == null || behind) }?.let { Download(WAITING, retryAt = it.retryAt) }
        return State(
            version = releases.version,
            // From 1, a release's: a build that isn't one says none (spec §9).
            code = code?.takeIf { it > 0 },
            latest = latest?.versionName,
            latestCode = latest?.versionCode,
            behind = behind,
            download = download.takeIf { canUpdateItself && !switching },
            problem = latest?.takeIf { behind }?.let {
                failure?.takeIf { f -> f.of(it) }?.why ?: switchFailure?.takeIf { f -> f.of(it) && ready != null }?.why ?: launcherProblem(it)
            },
            blocked = latest?.takeIf { behind }?.let { blocked(it) },
        )
    }

    /** What the launcher said of the last bundle, when it went back from or refused [latest]'s. */
    private fun launcherProblem(latest: UpdateList): String? {
        val outcome = failedOutcome(latest) ?: return null
        val version = "Relayarr ${latest.versionName}"
        return when (outcome.result) {
            "rolled-back" -> "$version didn't start well (${outcome.reason}), so Relayarr went back to ${outcome.from.ifBlank { "the version before" }}. Relayarr's log says more."
            "refused" -> "Relayarr's launcher refused $version: ${outcome.reason}."
            else -> null
        }
    }

    /**
     * The launcher's last word when it went back from or refused [latest]'s bundle: that release isn't fetched or
     * switched to again. A failure of an older release, since passed by a newer one, isn't this one's.
     */
    private fun failedOutcome(latest: UpdateList): Launcher.Outcome? {
        val outcome = launcher?.outcome()?.takeIf { it.result == "rolled-back" || it.result == "refused" } ?: return null
        return outcome.takeIf { outcomeVersion(it) == latest.versionName }
    }

    /** The release an outcome is about: its own word, else (refused before the launcher could read which) the one it switched to. */
    private fun outcomeVersion(outcome: Launcher.Outcome): String? =
        outcome.version.takeIf { it.isNotBlank() } ?: launcher?.home?.resolve(SWITCHED)?.let(::readInfo)?.get("version")

    /** When [list]'s release needs a newer runtime than this image (or Windows' Setup, or a Mac's install) has: what to do instead. */
    private fun blocked(list: UpdateList): String? {
        val launcher = launcher ?: return null
        val bundle = list.linux ?: return null
        if (launcher.needs(bundle) <= launcher.runtime) return null
        if (launcher.windows) {
            return "Relayarr ${list.versionName} needs a newer Relayarr Setup than the one installed on this PC. To " +
                "update, run Relayarr-Setup-${list.versionName}.exe from its release: its data and settings are kept, " +
                "and from then on it updates itself again."
        }
        if (launcher.mac) {
            return "To update to Relayarr ${list.versionName}, install it again on the Mac it runs on. Your data and settings are " +
                "kept. Open Terminal there, paste this and press Return: $MAC_INSTALL"
        }
        if (byCommand) {
            return "To update to Relayarr ${list.versionName}, install it again on the computer it runs on. Your data and settings are " +
                "kept. Open a terminal there, paste this and press Enter: $LINUX_INSTALL"
        }
        return "Relayarr ${list.versionName} needs a newer image than this one. To update, run `git pull` and then " +
            "`./install.sh` in the folder you installed it from: its data and settings are kept, and from then on it " +
            "updates itself again."
    }

    /**
     * Asked to update (`POST /couchdog/v1/update`): reads the list afresh, and switches (true: answer `202`, and it
     * stops a moment later) when what's ready is still the newest and runs here; otherwise drops a stale one and
     * starts or goes on getting the newest (false: `409`, with `download`), or there's nothing to do (`409` without).
     * Never waits for a download.
     */
    suspend fun update(): Pair<Boolean, State> = update(thenSwitch = false)

    private suspend fun update(thenSwitch: Boolean): Pair<Boolean, State> {
        val launcher = launcher
        val code = code
        if (launcher == null || code == null || switching) return false to state()
        val list = when (val heard = withTimeoutOrNull(LIST_READ) { releases.read() }) {
            is ReleaseCheck.Heard.List -> heard.list
            // Nothing published: nothing to do.
            ReleaseCheck.Heard.None -> return false to state()
            // Unread: it can't tell whether what it holds is still the newest, so it keeps it without switching, and
            // says it's waiting (spec §9).
            is ReleaseCheck.Heard.Failed, null -> {
                couldNotRead()
                return false to unread()
            }
        }
        val switched = lock.withLock {
            if (switching) return@withLock false
            val bundle = list.linux
            val newer = releases.isNewer(list)
            if (!newer || bundle == null || blocked(list) != null || failure?.of(list) == true || failedOutcome(list) != null) {
                // Nothing to get: up to date, a release it can't take, or one whose problem stands.
                stopGetting()
                dropReady()
                if (newer && bundle == null) failure = Failure(list.versionCode, "", "Relayarr ${list.versionName} has no bundle to update with.")
                return@withLock false
            }
            val held = ready
            if (held != null && held.of(list)) {
                // Its own nightly switch, and a pairing came meanwhile: Couchdog's to say when now.
                if (thenSwitch && paired()) return@withLock false
                val why = withContext(Dispatchers.IO) { switchable(held, bundle, launcher, code) }
                if (why == null) return@withLock withContext(Dispatchers.IO) { stage(launcher.home, list, held) }
                log.warn("Relayarr {}'s ready update isn't switched to ({}): getting it again", held.version, why)
            }
            dropReady()
            startGetting(list, bundle, thenSwitch)
            false
        }
        return switched to state()
    }

    /** Notes that its list couldn't be read just now: said as `waiting` until a read after this one succeeds. */
    private fun couldNotRead() {
        unread = Unread(releases.reads, clock.instant().plusSeconds(LIST_AGAIN.inWholeSeconds).truncatedTo(ChronoUnit.SECONDS).toString())
    }

    /** Its state when the list couldn't be read: as [state] says, and `ready` while it holds one (kept, not switched to). */
    private fun unread(): State {
        val state = state()
        if (switching || state.download != null) return state
        return state.copy(download = ready?.let { Download(READY_STATE) })
    }

    /** Why [held] can't be switched to now (its code, its runtime, its bytes checked again), or null when it can. */
    private fun switchable(held: Ready, bundle: UpdateList.Bundle, launcher: Launcher, code: Int): String? {
        if (code > 0 && held.code <= code) return "it's no newer than this Relayarr"
        if (held.minRuntime > launcher.runtime) return "it needs a newer ${launcher.runtimeName}"
        val dir = readyDir ?: return "it isn't there"
        return try {
            val signature = Files.readString(dir.resolve(SIGNATURE)).trim()
            BundleCheck.check(dir.resolve(BUNDLE), bundle.copy(signature = signature), held.code, code, key(launcher))
        } catch (e: IOException) {
            "it doesn't read: ${e.message}"
        } catch (e: Exception) {
            "the key it's checked with doesn't read"
        }
    }

    /**
     * Switches to [held]: notes which release it is (`switched`, for an outcome the launcher couldn't name), renames
     * `ready/` to the launcher's `staged/` in one step (one staged before and never taken in is replaced), and stops.
     * True once it's stopping. Anything failing before the rename stages nothing; a stop that can't be made takes
     * `staged/` back, so Relayarr never runs on with an update staged. Under [lock].
     */
    private fun stage(home: Path, list: UpdateList, held: Ready): Boolean {
        val readyAt = home.resolve(READY)
        val staged = home.resolve(Launcher.STAGED)
        val note = home.resolve(SWITCHED)
        val noted = runCatching { if (Files.isRegularFile(note)) Files.readString(note) else null }.getOrNull()
        try {
            writeWhole(note, "version=${list.versionName}\ncode=${list.versionCode}\n")
            if (Files.exists(staged)) staged.toFile().deleteRecursively()
            move(readyAt, staged)
        } catch (e: IOException) {
            restoreNote(note, noted)
            return cantSwitch(list, "couldn't be put where its launcher takes it in: ${said(e)}")
        }
        ready = null
        switching = true
        try {
            log.info("Relayarr {} is staged for the launcher: stopping so it starts", list.versionName)
            exit()
        } catch (e: Exception) {
            switching = false
            try {
                move(staged, readyAt)
                ready = held
            } catch (e: IOException) {
                staged.toFile().deleteRecursively()
            }
            restoreNote(note, noted)
            return cantSwitch(list, "Relayarr couldn't stop to switch to it: ${e.message ?: e::class.simpleName}")
        }
        switchFailure = null
        stopGetting()
        return true
    }

    /** A switch to [list]'s ready release that couldn't be made: its `problem`, while it's kept ready to try again. */
    private fun cantSwitch(list: UpdateList, why: String): Boolean {
        log.warn("Relayarr {} is ready, but wasn't switched to: {}", list.versionName, why)
        switchFailure = Failure(list.versionCode, list.linux?.sha256.orEmpty(), "Relayarr ${list.versionName} is ready, but $why.")
        return false
    }

    /** `switched` as it was before a switch that didn't happen, so it never names a release that wasn't staged. */
    private fun restoreNote(note: Path, noted: String?) {
        try {
            if (noted != null) writeWhole(note, noted) else if (Files.isRegularFile(note)) Files.delete(note)
        } catch (e: IOException) {
            log.warn("Couldn't put back {}: {}", note, e.toString())
        }
    }

    /**
     * Starts getting [list]'s bundle, unless a download of it is under way. One that stopped (or another release's) is
     * replaced, and the new one waits for the old to end, so two never write at once. Under [lock].
     */
    private fun startGetting(list: UpdateList, bundle: UpdateList.Bundle, thenSwitch: Boolean) {
        getting?.let { current ->
            if (current.of(list) && !current.job.isCompleted) {
                if (thenSwitch) current.thenSwitch = true
                // Waiting to try again: asked now, it tries now (the network may be back).
                if (current.download.state == WAITING) current.wake.trySend(Unit)
                return
            }
        }
        val previous = getting?.job
        stopGetting()
        val next = Getting(list, bundle, thenSwitch)
        next.job = scope.launch(start = CoroutineStart.LAZY) {
            previous?.join()
            get(next)
        }
        getting = next
        log.info("Getting Relayarr {}, to switch to when asked", list.versionName)
        next.job.start()
    }

    private fun stopGetting() {
        getting?.job?.cancel()
        getting = null
    }

    private fun dropReady() {
        val dir = readyDir
        if (dir != null && Files.exists(dir)) dir.toFile().deleteRecursively()
        ready = null
    }

    /**
     * Gets [g]'s bundle until it's ready, trying again after failures of the network (or anything else that isn't the
     * release's fault), or it fails for good. Never ends with [g] still said to be under way.
     */
    private suspend fun get(g: Getting) {
        val made = try {
            download(g)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("Getting Relayarr {} stopped", g.list.versionName, e)
            false
        } finally {
            if (getting === g) withContext(NonCancellable) { lock.withLock { if (getting === g) getting = null } }
        }
        // Unpaired, its timing is its own: switched to once ready (unless a pairing came meanwhile).
        if (made && g.thenSwitch && !paired()) {
            try {
                update(thenSwitch = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("Relayarr couldn't switch to {}", g.list.versionName, e)
            }
        }
    }

    /** Tries until [g]'s bundle is ready (true) or fails for good (false). */
    private suspend fun download(g: Getting): Boolean {
        var failures = 0
        while (true) {
            val tried = try {
                when (val got = attempt(g)) {
                    is Try.Done -> finish(g, got.file)
                    else -> got
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Connecting, timing out, a dropped body, a file gone from under it: tried again.
                Try.Again(e.message ?: e::class.simpleName.orEmpty(), progressed = false)
            }
            when (tried) {
                is Try.Done -> return true
                is Try.Failed -> {
                    fail(g, tried.why)
                    return false
                }
                is Try.Again -> {
                    if (tried.progressed) failures = 0
                    val wait = minOf(FIRST_RETRY * (1 shl minOf(failures, 10)), LAST_RETRY)
                    failures++
                    val at = clock.instant().plusSeconds(wait.inWholeSeconds).truncatedTo(ChronoUnit.SECONDS)
                    log.info("Couldn't get Relayarr {} ({}): trying again at {}", g.list.versionName, tried.why, at)
                    g.wake.tryReceive()
                    g.download = Download(WAITING, done = partialLength(g), total = g.bundle.size, retryAt = at.toString())
                    coroutineScope {
                        val waited = launch { pause(wait) }
                        val woken = launch { g.wake.receive() }
                        select {
                            waited.onJoin {}
                            woken.onJoin { log.info("Asked to update: trying Relayarr {} again now", g.list.versionName) }
                        }
                        waited.cancel()
                        woken.cancel()
                    }
                }
            }
        }
    }

    private sealed interface Try {
        data class Done(val file: Path) : Try
        data class Again(val why: String, val progressed: Boolean) : Try
        data class Failed(val why: String) : Try
    }

    /** The partial download of [g]'s release: named by its code and sha256, so a changed release starts afresh. */
    private fun partialOf(g: Getting): Path = gettingDir!!.resolve("${g.list.versionCode}-${g.bundle.sha256.lowercase()}$PART")

    private fun partialLength(g: Getting): Long = runCatching { Files.size(partialOf(g)) }.getOrDefault(0L)

    /** One try at the rest of [g]'s bundle, from its list's address (never a redirect's, which may have expired). */
    private suspend fun attempt(g: Getting): Try {
        val size = g.bundle.size
        val name = g.list.versionName
        val dir = gettingDir!!
        val partial = partialOf(g)
        try {
            Files.createDirectories(dir)
            // Another release's partial: not this one's.
            Files.list(dir).use { files -> files.filter { it != partial }.toList() }.forEach { it.toFile().deleteRecursively() }
            if (Files.exists(partial) && Files.size(partial) > size) Files.delete(partial)
        } catch (e: IOException) {
            return Try.Failed(cantSave(name, e))
        }
        val have = if (Files.exists(partial)) Files.size(partial) else 0L
        // Already whole: straight to the checks, without asking.
        if (have == size) return Try.Done(partial)
        val free = freeSpace(dir)
        if (free != null && free < size - have) return Try.Failed(noRoom(name, size))
        g.download = Download(DOWNLOADING, done = have, total = size)
        val url = releases.base.trimEnd('/') + "/" + g.bundle.path.trimStart('/')
        return http.prepareGet(url) {
            header(HttpHeaders.UserAgent, "Relayarr/${releases.version}")
            if (have > 0) header(HttpHeaders.Range, "bytes=$have-")
        }.execute { response ->
            when (response.status) {
                HttpStatusCode.PartialContent -> {
                    val said = response.headers[HttpHeaders.ContentRange]
                    val range = said?.let(::contentRange)
                    if (range == null || range.first != have || range.second != size) {
                        Files.deleteIfExists(partial)
                        Try.Again("its server resumed it at the wrong place ($said)", progressed = false)
                    } else {
                        receive(g, response.bodyAsChannel(), partial, have)
                    }
                }
                HttpStatusCode.OK -> {
                    // Not the size its list says: not its bundle (a captive portal's page, a proxy's), tried again.
                    val length = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                    if (length != null && length != size) Try.Again("its server sent $length bytes, not the $size its list says", progressed = false)
                    else receive(g, response.bodyAsChannel(), partial, 0)
                }
                HttpStatusCode.RequestedRangeNotSatisfiable -> {
                    // Asked for the rest of a file that has no rest: it isn't this file.
                    Files.deleteIfExists(partial)
                    Try.Again("its server couldn't resume it", progressed = false)
                }
                else -> Try.Again("GitHub answered ${response.status.value}", progressed = false)
            }
        }
    }

    /**
     * Writes [body] to [partial] from [from] (appending, or from nothing), stopping as soon as the download is stopped,
     * so a stopped one never writes again. A failure of the disk is the machine's own (a problem until it restarts);
     * more than the list's size isn't its bundle, and is tried again.
     */
    private suspend fun receive(g: Getting, body: ByteReadChannel, partial: Path, from: Long): Try {
        val size = g.bundle.size
        val name = g.list.versionName
        val out: OutputStream = try {
            if (from > 0) Files.newOutputStream(partial, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
            else Files.newOutputStream(partial, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)
        } catch (e: IOException) {
            return Try.Failed(cantSave(name, e))
        }
        var done = from
        val buffer = ByteArray(BUFFER)
        var tooLong = false
        out.use {
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = try {
                    body.readAvailable(buffer, 0, buffer.size)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return Try.Again(e.message ?: e::class.simpleName.orEmpty(), progressed = done > from)
                }
                if (read == -1) break
                if (read == 0) continue
                if (done + read > size) {
                    tooLong = true
                    break
                }
                currentCoroutineContext().ensureActive()
                try {
                    out.write(buffer, 0, read)
                } catch (e: IOException) {
                    return Try.Failed(cantSave(name, e))
                }
                done += read
                g.download = Download(DOWNLOADING, done = done, total = size)
            }
        }
        if (tooLong) {
            body.cancel()
            Files.deleteIfExists(partial)
            return Try.Again("its server sent more than the $size bytes its list says", progressed = false)
        }
        return if (done == size) Try.Done(partial) else Try.Again("its download stopped at $done of $size bytes", progressed = done > from)
    }

    /** Checks the whole download and makes it `ready/` (done); a bundle that isn't what its release says is final. */
    private suspend fun finish(g: Getting, file: Path): Try {
        val launcher = launcher ?: return Try.Done(file)
        val name = g.list.versionName
        val key = try {
            key(launcher)
        } catch (e: Exception) {
            return Try.Failed("Couldn't read the key Relayarr's updates are checked with (${launcher.publicKey}).")
        }
        BundleCheck.check(file, g.bundle, g.list.versionCode, code, key)?.let { why ->
            Files.deleteIfExists(file)
            return Try.Failed("Relayarr $name's download isn't what its release says: $why")
        }
        return lock.withLock {
            // Asked to switch, or to get another, meanwhile: this one is no longer wanted.
            if (getting !== g) throw CancellationException("superseded")
            try {
                makeReady(launcher, file, g)
            } catch (e: IOException) {
                return@withLock Try.Failed(cantSave(name, e))
            }
            getting = null
            log.info("Relayarr {} is ready, to switch to when asked", name)
            Try.Done(file)
        }
    }

    /** The checked bundle, its signature and what it is, in a folder made whole and renamed to `ready/`. Under [lock]. */
    private fun makeReady(launcher: Launcher, file: Path, g: Getting) {
        val home = launcher.home
        val made = Files.createTempDirectory(home, ".staging.ready-")
        try {
            Files.move(file, made.resolve(BUNDLE))
            Files.writeString(made.resolve(SIGNATURE), g.bundle.signature)
            // The runtime it needs here: the image's, Windows' Setup's or a Mac's.
            val its = Ready(g.list.versionCode, g.bundle.sha256.lowercase(), g.list.versionName, launcher.needs(g.bundle))
            Files.writeString(made.resolve(INFO), "code=${its.code}\nsha256=${its.sha256}\nversion=${its.version}\nminRuntime=${its.minRuntime}\n")
            dropReady()
            move(made, home.resolve(READY))
            ready = its
        } finally {
            if (Files.exists(made)) made.toFile().deleteRecursively()
        }
        gettingDir?.toFile()?.deleteRecursively()
    }

    private suspend fun fail(g: Getting, why: String) {
        log.warn("Relayarr {} won't be got again until its release changes: {}", g.list.versionName, why)
        lock.withLock {
            if (getting !== g) return
            failure = Failure(g.list.versionCode, g.bundle.sha256, why)
            getting = null
        }
    }

    /**
     * At start: what's ready is dropped, with any partial download, when it's no newer than this version (a newer image
     * came), needs a newer runtime, or isn't signed with this image's key.
     */
    private fun atStart() {
        val launcher = launcher ?: return
        val code = code ?: return
        val dir = readyDir!!
        val held = readInfo(dir.resolve(INFO))?.let {
            runCatching { Ready(it.getValue("code").toInt(), it.getValue("sha256"), it.getValue("version"), it.getValue("minRuntime").toInt()) }.getOrNull()
        }
        val why: String? = when {
            !Files.exists(dir) -> null
            held == null -> "it doesn't say what it is"
            code > 0 && held.code <= code -> "it's no newer than this Relayarr"
            held.minRuntime > launcher.runtime -> "it needs a newer ${launcher.runtimeName}"
            else -> try {
                val bundle = dir.resolve(BUNDLE)
                val signature = Files.readString(dir.resolve(SIGNATURE)).trim()
                BundleCheck.check(bundle, UpdateList.Bundle("", Files.size(bundle), held.sha256, signature, held.minRuntime), held.code, code, key(launcher))
            } catch (e: Exception) {
                "it doesn't read: ${e.message}"
            }
        }
        if (why != null) {
            log.info("Dropping the update that was ready: {}", why)
            dir.toFile().deleteRecursively()
        } else if (held != null) {
            ready = held
        }
        // A partial download of a release no newer than this one, or beside a ready one that was dropped: not wanted.
        val partials = gettingDir?.takeIf { Files.exists(it) }?.let { d -> Files.list(d).use { it.toList() } }.orEmpty()
        partials.filter { file ->
            val its = file.fileName.toString().substringBefore('-').toIntOrNull()
            why != null || its == null || (code > 0 && its <= code)
        }.forEach { it.toFile().deleteRecursively() }
    }

    /**
     * Unpaired, it looks for itself once a night, 3 to 6 in its own time zone, while looking for releases is on: gets
     * the newest release, and switches to it once it's ready (its timing is its own). Once paired, Couchdog says when.
     */
    suspend fun nightly() {
        if (!canUpdateItself || paired() || !looking()) return
        val now = clock.instant().atZone(zone())
        if (now.hour !in NIGHT) return
        if (checkedOn == now.toLocalDate()) return
        // A list it couldn't read doesn't count as tonight's look: it tries again in a few minutes.
        val heard = withTimeoutOrNull(LIST_READ) { releases.read() }
        if (heard == null || heard is ReleaseCheck.Heard.Failed) {
            if (releases.latest?.let(releases::isNewer) == true) couldNotRead()
            return
        }
        checkedOn = now.toLocalDate()
        update(thenSwitch = true)
    }

    /** Its nightly look, every few minutes, while [scope] lasts. */
    fun start(scope: CoroutineScope): Job = scope.launch {
        while (true) {
            try {
                nightly()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("Relayarr's nightly update check failed", e)
            }
            delay(NIGHTLY_LOOK)
        }
    }

    /** Waits until no download is under way (tests). */
    internal suspend fun awaitDownload() {
        while (true) {
            val job = getting?.job ?: return
            job.join()
            if (getting?.job === job) return
        }
    }

    private fun said(e: Exception): String = when (e) {
        is java.nio.file.FileSystemException -> listOfNotNull(e.reason, e.file).joinToString(": ").ifEmpty { e::class.simpleName.orEmpty() }
        else -> e.message ?: e::class.simpleName.orEmpty()
    }

    private fun key(launcher: Launcher) = BundleCheck.publicKey(Files.readString(launcher.publicKey))

    private fun cantSave(name: String, e: IOException): String {
        val said = e.message.orEmpty()
        return if (said.contains("No space left", ignoreCase = true) || said.contains("not enough space", ignoreCase = true)) {
            noRoom(name, null)
        } else {
            "Couldn't save Relayarr $name's download where Relayarr keeps its data ($said)."
        }
    }

    private fun noRoom(name: String, size: Long?): String =
        "There isn't room for Relayarr $name's download${size?.let { " (${(it + MB - 1) / MB} MB)" }.orEmpty()} where " +
            "Relayarr keeps its data. Once there is, it's tried again with the next release, or when Relayarr restarts."

    companion object {
        private val log = LoggerFactory.getLogger(SelfUpdate::class.java)
        private const val BUFFER = 1024 * 1024
        private const val MB = 1024L * 1024
        private val NIGHT = 3..5
        private val NIGHTLY_LOOK = 10.minutes

        /** Reading the list when asked: well inside Couchdog's 30 s for the answer (spec §6.5). */
        private val LIST_READ = 15.seconds
        private val FIRST_RETRY = 1.minutes

        /** When a list it couldn't read is said to be read again: Couchdog asks again every few minutes. */
        private val LIST_AGAIN = 5.minutes

        /** Never more than an hour between tries (spec §9). */
        private val LAST_RETRY = 1.hours

        /** Its own names in `LAUNCHER_HOME`: never the launcher's (`.download.*`, `.staging.*`), which it deletes. */
        const val GETTING = "getting"
        const val READY = "ready"
        const val SWITCHED = "switched"
        private const val PART = ".part"
        private const val BUNDLE = "bundle.tar.gz"
        private const val SIGNATURE = "bundle.sig"
        private const val INFO = "info"

        private const val WAITING = "waiting"
        private const val DOWNLOADING = "downloading"
        private const val READY_STATE = "ready"

        private fun sameRelease(list: UpdateList, code: Int, sha256: String): Boolean =
            list.versionCode == code && (list.linux?.sha256 ?: "").equals(sha256, ignoreCase = true)

        /** `bytes <first>-<last>/<total>`: the first byte and the total; null when it isn't that. */
        internal fun contentRange(header: String): Pair<Long, Long>? {
            val match = Regex("""^\s*bytes\s+(\d+)-(\d+)/(\d+)\s*$""").find(header) ?: return null
            return match.groupValues[1].toLong() to match.groupValues[3].toLong()
        }

        private fun readInfo(file: Path): Map<String, String>? = try {
            Files.readAllLines(file).filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
        } catch (e: IOException) {
            null
        }

        private fun move(from: Path, to: Path) {
            try {
                Files.move(from, to, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(from, to)
            }
        }

        /** [text] in [file], written beside it and renamed over it. */
        private fun writeWhole(file: Path, text: String) {
            val tmp = file.resolveSibling(".staging.${file.fileName}")
            Files.writeString(tmp, text)
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
            }
        }

        /** Stops Relayarr a moment from now, so the answer under way (Couchdog's `202`) still goes out. */
        private fun exitSoon() {
            Thread({
                Thread.sleep(2_000)
                Runtime.getRuntime().exit(0)
            }, "update-exit").apply { isDaemon = true }.start()
        }
    }
}
