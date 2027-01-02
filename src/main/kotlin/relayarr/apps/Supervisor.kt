package relayarr.apps

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.io.Closeable
import java.io.OutputStream
import java.time.Clock
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * How one app runs: its [command] in its [workDir], with [env] added, its output kept in [log]. [check] runs before
 * each start and says why it mustn't (its install isn't the build pinned, its data is from a newer version), or null.
 */
data class Launch(
    val command: List<String>,
    val workDir: Path,
    val env: Map<String, String>,
    val log: Path,
    val check: suspend () -> String? = { null },
    /**
     * How it's asked to end, where a signal can't (Windows ends a process outright): its own API's shutdown. Without
     * one, it's asked by the platform's own way (SIGTERM).
     */
    val askToStop: (suspend () -> Unit)? = null,
    /**
     * Whether a process, by its program (its full path) and its arguments, is one of this app's own: one that isn't the
     * Supervisor's own child was left behind (Relayarr ended without ending it), and is ended before this app starts
     * again, so it doesn't hold the app's port and database. Null for none.
     */
    val owns: ((program: Path, arguments: List<String>) -> Boolean)? = null,
    /** What's done beside it from each start, until it's done or the app ends. */
    val besides: (suspend () -> Unit)? = null,
)

/**
 * The apps Relayarr runs itself, as child processes (by name): started with Relayarr, stopped with it (all at once,
 * each asked first and ended after its grace), restarted after a crash (after 1 s, 2, 5, 15, 30, then every minute; the
 * count starts over once one has run 10 minutes). Each start takes its launch afresh, so a newly fetched build runs
 * from the app's next start. Each one's output goes through Relayarr into its log, which is rotated as it's written
 * past [logCap] (one older copy kept, `.1`). One whose check refuses it is held, said in its sources' health, and
 * handed to [onRefused]; one that won't stay up is said there too, never left quietly down.
 */
class Supervisor(
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.systemUTC(),
    private val backoff: (attempt: Int) -> Duration = ::restartDelay,
    private val steady: Duration = 10.minutes,
    private val logCap: Long = LOG_CAP,
    private val onRefused: (name: String, why: String) -> Unit = { _, _ -> },
) {
    sealed interface State {
        data object Starting : State
        data class Running(val since: Instant) : State
        data class Restarting(val exitCode: Int, val at: Instant) : State
        data object Stopped : State
        data class Refused(val why: String) : State
    }

    private class Child {
        @Volatile var job: Job? = null
        @Volatile var process: Process? = null
        @Volatile var launch: Launch? = null
        @Volatile var renew = false
        /** Set by [stop], which ends the process itself: the job it cancels leaves it alone, so it's asked once. */
        @Volatile var stopping = false
    }

    init {
        // On Windows, every app (and what it starts) ends with Relayarr's process, however that ends.
        EndWithRelayarr.install()
    }

    private val children = ConcurrentHashMap<String, Child>()
    private val states = ConcurrentHashMap<String, State>()

    fun state(name: String): State? = states[name]

    /** Starts [name] ([launch]) and keeps it up until [stop]. */
    fun start(name: String, launch: Launch) = start(name) { launch }

    /** Starts [name], taking its launch afresh for each start, and keeps it up until [stop]. */
    fun start(name: String, launch: suspend () -> Launch) {
        if (children.containsKey(name)) return
        states[name] = State.Starting
        val child = Child()
        children[name] = child
        child.job = scope.launch(Dispatchers.IO) { keepUp(name, launch, child) }
    }

    /** Stops [name]: asked to end, then ended after [grace]. */
    suspend fun stop(name: String, grace: Duration = GRACE) {
        val child = children.remove(name) ?: return
        child.stopping = true
        child.job?.cancel()
        child.process?.let { end(it, grace, child.launch?.askToStop) }
        states[name] = State.Stopped
    }

    /** Ends [name], and what it started, now, without asking: nothing more of what it's doing is wanted. Whether it ran. */
    suspend fun endNow(name: String): Boolean {
        val child = children.remove(name) ?: return false
        child.stopping = true
        child.job?.cancel()
        states[name] = State.Stopped
        val process = child.process?.takeIf { it.isAlive } ?: return false
        val started = process.descendants().toList()
        process.destroyForcibly()
        started.forEach { it.destroyForcibly() }
        runInterruptible(Dispatchers.IO) { process.waitFor(LEFTOVER_WAIT.inWholeMilliseconds, TimeUnit.MILLISECONDS) }
        return true
    }

    /**
     * Restarts [name] at once, from a fresh launch (a new build fetched): asked to end, ended after [grace], and started
     * again without the wait a crash gets.
     */
    suspend fun restart(name: String, grace: Duration = GRACE) {
        val child = children[name] ?: return
        child.renew = true
        child.process?.let { end(it, grace, child.launch?.askToStop) }
    }

    /** Stops every app at once (Relayarr stopping): each asked to end, then ended after [grace]. */
    suspend fun stopAll(grace: Duration = GRACE) = coroutineScope {
        children.keys.toList().map { name -> async { stop(name, grace) } }.awaitAll()
        Unit
    }

    private suspend fun keepUp(name: String, launchOf: suspend () -> Launch, child: Child) {
        var attempt = 0
        while (true) {
            val (launch, refused) = try {
                launchOf().let { endLeftovers(name, it); it to it.check() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("{} couldn't be readied to start: {}", name, e.message)
                null to null
            }
            if (refused != null) {
                children.remove(name, child)
                log.warn("{} isn't started: {}", name, refused)
                onRefused(name, refused)
                states[name] = State.Refused(refused)
                return
            }
            val started = clock.instant()
            val process = if (launch == null) null else try {
                Files.createDirectories(launch.workDir)
                Files.createDirectories(launch.log.parent)
                ProcessBuilder(launch.command).directory(launch.workDir.toFile()).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.PIPE)
                    .also { it.environment().putAll(launch.env) }.start()
                    .also { keepOutput(name, it, launch.log) }
            } catch (e: Exception) {
                log.warn("{} didn't start: {}", name, e.message)
                null
            }
            val code = if (process == null) START_FAILED else {
                child.process = process
                child.launch = launch
                states[name] = State.Running(started)
                log.info("{} is running (pid {})", name, process.pid())
                val beside = launch?.besides?.let { scope.launch(Dispatchers.IO) { runCatching { it() }.onFailure { e -> if (e !is CancellationException) log.warn("{}: {}", name, e.toString()) } } }
                try {
                    runInterruptible { process.waitFor() }
                } catch (e: CancellationException) {
                    // Cancelled with Relayarr's scope rather than by stop, which ends it itself.
                    if (!child.stopping) end(process, GRACE, launch?.askToStop)
                    throw e
                } finally {
                    beside?.cancel()
                }
            }
            if (child.renew) {
                child.renew = false
                attempt = 0
                log.info("{} ended ({}) to start again from its new build", name, code)
                continue
            }
            if (java.time.Duration.between(started, clock.instant()) >= java.time.Duration.ofMillis(steady.inWholeMilliseconds)) attempt = 0
            val wait = backoff(attempt++)
            states[name] = State.Restarting(code, clock.instant().plusMillis(wait.inWholeMilliseconds))
            log.warn("{} ended ({}): starting it again in {}", name, code, wait)
            delay(wait)
        }
    }

    /** Ends what runs a program [Launch.owns] that isn't a child of this Supervisor: what an earlier Relayarr left. */
    private suspend fun endLeftovers(name: String, launch: Launch) {
        val owns = launch.owns ?: return
        val ours = children.values.mapNotNull { it.process?.pid() }.toSet()
        val leftovers = running(owns).filter { it.pid() !in ours }
        for (process in leftovers) {
            log.warn("{}: ending {} (pid {}), left running by an earlier Relayarr", name, process.info().command().orElse("?"), process.pid())
            process.destroyForcibly()
        }
        for (process in leftovers) runInterruptible(Dispatchers.IO) { runCatching { process.onExit().get(LEFTOVER_WAIT.inWholeMilliseconds, TimeUnit.MILLISECONDS) } }
    }

    private suspend fun end(process: Process, grace: Duration, askToStop: (suspend () -> Unit)? = null) {
        if (!process.isAlive) return
        // Asked its own way where there is one (Windows), so it finishes writing; else the platform's (SIGTERM).
        val asked = askToStop?.let { ask -> runCatching { kotlinx.coroutines.withTimeout(ASK_WITHIN) { ask() } }.isSuccess } == true
        if (!asked) process.destroy()
        // On a thread of its own (IO): waiting here blocks, and the apps stopped all at once each wait at the same time,
        // whatever thread their stop was called on (the shutdown hook's runBlocking has only one).
        val ended = runInterruptible(Dispatchers.IO) { process.waitFor(grace.inWholeMilliseconds, TimeUnit.MILLISECONDS) }
        if (!ended) process.destroyForcibly()
    }

    /** The child's output, read as it comes, into its [RotatingLog]: on a thread of its own, ending with the process. */
    private fun keepOutput(name: String, process: Process, file: Path) {
        Thread({
            RotatingLog(file, logCap).use { out ->
                runCatching {
                    process.inputStream.use { input ->
                        val buffer = ByteArray(OUTPUT_BUFFER)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, n)
                        }
                    }
                }
            }
        }, "$name-output").apply { isDaemon = true }.start()
    }

    companion object {
        private val log = LoggerFactory.getLogger(Supervisor::class.java)
        private val RESTARTS = listOf(1.seconds, 2.seconds, 5.seconds, 15.seconds, 30.seconds, 60.seconds)
        private val GRACE = 20.seconds
        private const val LOG_CAP = 10L * 1024 * 1024
        private const val START_FAILED = -1
        private const val OUTPUT_BUFFER = 8 * 1024
        private val ASK_WITHIN = 5.seconds
        private val LEFTOVER_WAIT = 10.seconds

        /** The processes (other than this one) that [owns] says are its, by their program and arguments. */
        fun running(owns: (Path, List<String>) -> Boolean): List<ProcessHandle> = ProcessHandle.allProcesses().toList().filter { process ->
            val info = process.info()
            val arguments = info.arguments().map { it.toList() }.orElse(emptyList())
            process.pid() != ProcessHandle.current().pid() &&
                info.command().map { runCatching { owns(Path.of(it).toAbsolutePath().normalize(), arguments) }.getOrDefault(false) }.orElse(false)
        }

        fun restartDelay(attempt: Int): Duration = RESTARTS.getOrElse(attempt) { RESTARTS.last() }
    }
}

/**
 * A log written as it comes and rotated past [cap]: the file moved to `<name>.1` (the one older copy, replacing the
 * last) and a new one begun, so an app that stays up for months keeps at most twice [cap] on disk.
 */
class RotatingLog(private val file: Path, private val cap: Long) : Closeable {
    private val older: Path = file.resolveSibling(file.fileName.toString() + ".1")
    private var out: OutputStream = open()
    private var size: Long = Files.size(file)

    private fun open(): OutputStream = Files.newOutputStream(file, StandardOpenOption.CREATE, StandardOpenOption.APPEND)

    @Synchronized
    fun write(bytes: ByteArray, length: Int) {
        if (size > 0 && size + length > cap) rotate()
        out.write(bytes, 0, length)
        out.flush()
        size += length
    }

    private fun rotate() {
        out.close()
        Files.move(file, older, StandardCopyOption.REPLACE_EXISTING)
        out = open()
        size = 0
    }

    @Synchronized
    override fun close() = out.close()
}
