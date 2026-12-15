package app.couchdog.launcher

import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.name

/** An app the launcher started ([Apps.start]). */
interface RunningApp {
    val alive: Boolean

    /** Waits until it stops; its exit code. */
    fun await(): Int

    /** Waits up to [millis] for it to stop; whether it has. */
    fun await(millis: Long): Boolean

    /** Ends it, and what it started, at once: a version on trial that isn't healthy, which is being gone back from. */
    fun end()

    /** Passes a stop the launcher was sent on to it, where the system doesn't already (below). */
    fun passStop()
}

/** How the launcher starts a version, in its folder, with [env] added to its own environment. */
fun interface Apps {
    fun start(dir: Path, env: Map<String, String>): RunningApp
}

/** Whether the app of version [code] (null: unknown) is healthy now; it must end by itself (a request with a timeout). */
fun interface HealthCheck {
    fun healthy(dir: Path, code: Int?): Boolean
}

/** Time, for the trial: milliseconds that only grow, and a pause. */
interface Ticker {
    fun now(): Long
    fun sleep(millis: Long)

    object System : Ticker {
        override fun now() = java.lang.System.nanoTime() / 1_000_000
        override fun sleep(millis: Long) = Thread.sleep(millis)
    }
}

/** The launcher's settings (docs/app-updates.md, "The launcher", and "The launcher on Windows"). */
data class Settings(
    val app: String,
    val home: Path,
    val run: Path,
    val bundled: Path,
    val healthTimeoutSeconds: Long,
    val runtime: Int,
    val runtimeKey: String,
)

/**
 * The launcher (docs/app-updates.md), as `server/launcher/app-launcher.sh` is for Linux and to the same spec, in Kotlin on the
 * runtime it's installed with: Windows' service runs it. Each time it starts, and each time the app stops with a bundle
 * staged:
 * 1. tidies what a stop or a power cut left half done;
 * 2. takes in a bundle the app staged, the copy it checked kept as `versions/<code>/`, or refuses it;
 * 3. runs the newest version it has that checks out (each kept one checked again, from one read of its bytes, and
 *    unpacked into a folder of [Settings.run] made for this start), or the one it was installed with;
 * 4. gives a version that hasn't been healthy here yet its trial: not healthy in time, or stopped before, and it's ended,
 *    removed, and the one before runs; healthy, and it's marked good, and only it and the good one before it are kept;
 * 5. writes what came of a bundle in `outcome`.
 * When the app stops otherwise, it stops too, with the app's exit code. A stop it's sent ([stop]) before the app starts
 * ends it there; once the app runs, it's passed on.
 */
class Launcher(
    private val settings: Settings,
    private val bundles: Bundles,
    private val apps: Apps,
    private val health: HealthCheck,
    private val ticker: Ticker = Ticker.System,
    private val say: (String) -> Unit = { System.err.println("app-launcher: $it") },
) {
    private val home = settings.home
    private val versions = home.resolve("versions")
    private val staged = home.resolve("staged")
    private val lock = Any()

    @Volatile private var stopping = false
    private var child: RunningApp? = null

    /** The version the app was running, for outcome's `from=`. */
    private var current = ""

    /** A stop the launcher was sent (Ctrl+C, the service stopping): it starts nothing more, and the app is told. */
    fun stop() {
        val running = synchronized(lock) {
            stopping = true
            child
        }
        running?.passStop()
    }

    /** Runs until the app stops for good, or the launcher is stopped; the exit code to end with. */
    fun run(): Int {
        // One launcher per home: a second (a service started again while the last one's launcher is still ending)
        // waits for the first to finish, as two would unpack, take in and tidy over each other.
        if (!holdLock()) {
            say("another launcher still runs $home: not starting ${settings.app} beside it")
            return BUSY
        }
        try {
            return runHoldingLock()
        } finally {
            homeLock?.let { runCatching { it.release(); it.channel().close() } }
            homeLock = null
        }
    }

    private fun runHoldingLock(): Int {
        val updates = try {
            Files.createDirectories(versions)
            true
        } catch (e: IOException) {
            say("can't write $home: running what it was installed with, and no updates")
            false
        }
        var next: Pick? = null
        while (true) {
            if (stopping) return STOPPED
            val tookIn = updates && run { tidy(); takeStaged() }
            if (stopping) return STOPPED
            val began = ticker.now()
            val pick = next?.takeUnless { tookIn } ?: choose()
            next = null
            val trial = pick.code != null && !Files.exists(versions.resolve(pick.code.toString()).resolve(GOOD))
            say("starting ${settings.app} ${pick.version.ifEmpty { "(no version)" }} from ${pick.dir}${if (trial) ", on trial" else ""} (checked in ${(ticker.now() - began) / 1000} s)")
            val env = mapOf(
                "LAUNCHER_VERSION" to VERSION,
                "LAUNCHER_APP_DIR" to pick.dir.toString(),
                "LAUNCHER_APP_CODE" to pick.info.code?.toString().orEmpty(),
                "LAUNCHER_ON_TRIAL" to trial.toString(),
            )
            val app = synchronized(lock) {
                // A stop that came while it checked: nothing is started.
                if (stopping) return STOPPED
                apps.start(pick.dir, env).also { child = it }
            }
            if (trial) {
                val failed = trial(app, pick.dir, pick.code)
                if (failed != null && !stopping) {
                    app.end()
                    app.await()
                    synchronized(lock) { child = null }
                    // Going back: this one is gone, so it isn't tried again unless staged again, and the one before runs.
                    remove(versions.resolve(pick.code.toString()))
                    next = choose()
                    record("rolled-back", pick.version, next.version, failed)
                    continue
                }
                if (!stopping) {
                    try {
                        Files.writeString(versions.resolve(pick.code.toString()).resolve(GOOD), "")
                    } catch (e: IOException) {
                        say("couldn't mark ${pick.version} good: ${e.message}")
                    }
                    record("installed", pick.version, current, "")
                    prune(pick.code)
                }
            } else if (pick.code == null && updates) {
                // A newer install than the versions it kept: those before it go, but for the newest good one.
                prune(BundleInfo.of(settings.bundled).code ?: 0)
            }
            current = pick.version
            val status = app.await()
            synchronized(lock) { child = null }
            if (stopping) return status
            if (Files.isDirectory(staged)) {
                say("${settings.app} stopped with an update staged")
                continue
            }
            say("${settings.app} stopped ($status)")
            return status
        }
    }

    /** The lock on `launcher.lock` in [Settings.home], held until the launcher ends (the system lets it go then). */
    private var homeLock: java.nio.channels.FileLock? = null

    /**
     * Takes `launcher.lock`, waiting up to [LOCK_WAIT] for a launcher that's still ending; false if it's still held.
     * True too when the home can't be written: then nothing there is changed (no updates), so there's nothing to share.
     */
    private fun holdLock(): Boolean {
        val channel = try {
            Files.createDirectories(home)
            java.nio.channels.FileChannel.open(home.resolve(LOCK), java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE)
        } catch (e: IOException) {
            return true
        }
        val began = ticker.now()
        while (true) {
            val taken = try {
                channel.tryLock()
            } catch (e: java.nio.channels.OverlappingFileLockException) {
                null
            } catch (e: IOException) {
                null
            }
            if (taken != null) {
                homeLock = taken
                return true
            }
            if (ticker.now() - began >= LOCK_WAIT) {
                channel.close()
                return false
            }
            ticker.sleep(1_000)
        }
    }

    /** Null once [app] is healthy (or the launcher is stopping), else why it failed its trial. */
    private fun trial(app: RunningApp, dir: Path, code: Int?): String? {
        val began = ticker.now()
        val timeout = settings.healthTimeoutSeconds * 1000
        while (true) {
            if (stopping) return null
            if (!app.alive) return "it stopped before it was healthy"
            if (health.healthy(dir, code)) return null
            // Time since it started, the checks' own included: a check that hangs a while doesn't stretch the trial.
            if (ticker.now() - began >= timeout) return "it wasn't healthy within ${settings.healthTimeoutSeconds} seconds"
            // Two seconds, or less if it stops meanwhile.
            if (app.await(CHECK_EVERY) && !stopping) return "it stopped before it was healthy"
        }
    }

    private data class Pick(val dir: Path, val code: Int?, val info: BundleInfo) {
        val version: String get() = info.version
    }

    /**
     * The newest version it has that checks out, unpacked into a run folder of its own; else the one it was installed
     * with. A kept version that doesn't check out is said and removed; one for a newer runtime is kept for it.
     */
    private fun choose(): Pick {
        val installed = BundleInfo.of(settings.bundled)
        val installedCode = installed.code ?: 0
        clearRunFolders()
        for (code in kept().sortedDescending()) {
            if (code <= installedCode) break
            val into = runFolder() ?: break
            when (val checked = bundles.check(versions.resolve(code.toString()), into, code)) {
                is Checked.Good -> {
                    deleteQuietly(checked.bundle)
                    return Pick(checked.app, code, checked.info)
                }
                is Checked.NewerRuntime -> Unit
                is Checked.NotNow -> say("the version kept as ${versions.resolve(code.toString())} can't be checked now: ${checked.why}")
                is Checked.Refused -> {
                    record("refused", code.toString(), current, "the version kept as ${versions.resolve(code.toString())} was removed: ${checked.why}")
                    remove(versions.resolve(code.toString()))
                }
            }
            deleteQuietly(into)
        }
        return Pick(settings.bundled, null, installed)
    }

    /** Takes in a staged bundle, if there is one: the copy it checked is what's kept. Whether there was one. */
    private fun takeStaged(): Boolean {
        if (!Files.isDirectory(staged)) return false
        val into = runFolder()
        val checked = if (into == null) Checked.NotNow("there's no room to check it in ${settings.run}") else bundles.check(staged, into)
        when (checked) {
            is Checked.Good -> {
                val code = checked.info.code!!
                val taking = versions.resolve("$IN$code")
                try {
                    deleteQuietly(taking)
                    // The same version staged again is tried afresh.
                    remove(versions.resolve(code.toString()))
                    Files.createDirectories(taking)
                    Files.move(checked.bundle, taking.resolve(Bundles.BUNDLE))
                    Files.move(checked.signature, taking.resolve(Bundles.SIGNATURE))
                    rename(taking, versions.resolve(code.toString()))
                    say("took in ${checked.info.version} as ${versions.resolve(code.toString())}")
                } catch (e: IOException) {
                    record("refused", checked.info.version, current, "it couldn't be kept in $versions")
                }
            }
            is Checked.Refused -> record("refused", "", current, checked.why)
            is Checked.NewerRuntime -> record("refused", "", current, checked.why)
            is Checked.NotNow -> record("refused", "", current, checked.why)
        }
        into?.let(::deleteQuietly)
        remove(staged)
        return true
    }

    /** Keeps [code] (good, and running) and the newest good version before it; the rest before it go. */
    private fun prune(code: Int) {
        val previous = kept().filter { it < code && Files.exists(versions.resolve(it.toString()).resolve(GOOD)) }.maxOrNull()
        for (dir in list(versions)) {
            val its = dir.name.toIntOrNull()
            if (its == null && !dir.name.startsWith(".")) remove(dir)
            else if (its != null && its < code && its != previous) remove(dir)
        }
    }

    /** What a stop or a power cut left half done: the app's downloads and stagings, and the launcher's own take-ins. */
    private fun tidy() {
        for (file in list(home)) if (file.name.startsWith(".download.") || file.name.startsWith(".staging.")) deleteQuietly(file)
        for (dir in list(versions)) if (dir.name.startsWith(IN) || dir.name.startsWith(GONE)) deleteQuietly(dir)
    }

    private fun kept(): List<Int> = list(versions).filter { Files.isDirectory(it) }.mapNotNull { dir ->
        dir.name.takeIf { name -> name.isNotEmpty() && name.all(Char::isDigit) }?.toIntOrNull()
    }

    /**
     * A new, empty folder in [Settings.run] for one version's check and run. A folder of its own each start, as Windows
     * can't delete one something still holds (a program left from the last start, its working folder there); those
     * left go once nothing holds them ([clearRunFolders]).
     */
    private fun runFolder(): Path? = try {
        Files.createDirectories(settings.run)
        Files.createTempDirectory(settings.run, "")
    } catch (e: IOException) {
        say("can't unpack in ${settings.run}: ${e.message}")
        null
    }

    private fun clearRunFolders() {
        for (dir in list(settings.run)) deleteQuietly(dir)
    }

    /** Takes [dir] out of the way in one step (renamed aside), then deletes it: a stop part way leaves nothing kept. */
    private fun remove(dir: Path) {
        if (!Files.exists(dir)) return
        val aside = dir.resolveSibling("$GONE${dir.name}.${System.nanoTime()}")
        try {
            rename(dir, aside)
            deleteQuietly(aside)
        } catch (e: IOException) {
            deleteQuietly(dir)
        }
    }

    /** What came of a bundle, replaced whole. */
    private fun record(result: String, version: String, from: String, reason: String) {
        try {
            val tmp = home.resolve("outcome.tmp")
            Files.writeString(tmp, "result=$result\nversion=$version\nfrom=$from\nreason=$reason\nat=${System.currentTimeMillis() / 1000}\n")
            rename(tmp, home.resolve("outcome"))
        } catch (e: IOException) {
            say("couldn't write ${home.resolve("outcome")}: ${e.message}")
        }
        say("$result $version${if (reason.isNotEmpty()) ": $reason" else ""}")
    }

    companion object {
        const val VERSION = "1"

        /** The exit code when it was stopped before the app ran: as a program ended by a stop. */
        const val STOPPED = 143

        /** The exit code when another launcher still runs the same home: a failure, so the service tries again. */
        const val BUSY = 75
        private const val LOCK = "launcher.lock"
        private const val LOCK_WAIT = 60_000L
        private const val GOOD = ".good"
        private const val IN = ".in-"
        private const val GONE = ".gone-"
        private const val CHECK_EVERY = 2_000L

        private fun list(dir: Path): List<Path> = try {
            Files.list(dir).use { it.toList() }
        } catch (e: IOException) {
            emptyList()
        }

        private fun rename(from: Path, to: Path) {
            try {
                Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
            }
        }

        /** Deletes [path] and all in it, as far as it can: what something still holds is left for next time. */
        fun deleteQuietly(path: Path) {
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
            try {
                Files.walk(path).use { paths ->
                    paths.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
                }
            } catch (e: IOException) {
                // Left for next time.
            }
        }
    }
}
