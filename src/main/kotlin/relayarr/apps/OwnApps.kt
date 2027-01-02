package relayarr.apps

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.http.isSuccess
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.forms.submitForm
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.slf4j.LoggerFactory
import relayarr.protocol.ProtocolJson
import relayarr.setup.Recipe
import relayarr.setup.Step
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom

/** One app Relayarr can run itself: how it's called, its [port], and the sources it serves. */
enum class OwnApp(val title: String, val port: Int, val source: List<String>) {
    SONARR("Sonarr", 8989, listOf("shows")),
    RADARR("Radarr", 7878, listOf("films")),
    PROWLARR("Prowlarr", 9696, listOf("shows", "films")),
    SABNZBD("SABnzbd", 8080, listOf("shows", "films"));

    val key: String get() = name.lowercase()

    /** Where Relayarr and the other apps it runs reach it: in its own container. */
    val url: String get() = "http://127.0.0.1:$port"

    companion object {
        /**
         * `RELAYARR_RUN`: the apps Relayarr runs itself, by name, or `all`. Unset, it's none (Relayarr uses the
         * household's, given by their `_URL`); Relayarr's `compose.yaml` sets it to `all`.
         */
        fun parse(text: String?): Set<OwnApp> {
            val names = text.orEmpty().split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            if (names == listOf("all")) return entries.toSet()
            return names.map { n -> entries.firstOrNull { it.key == n } ?: error("RELAYARR_RUN: \"$n\" isn't sonarr, radarr, prowlarr, sabnzbd or all") }.toSet()
        }
    }
}

/**
 * The apps Relayarr runs itself ([chosen]): each fetched from upstream's own builds ([Manifest], [AppFetch]) into
 * `apps/<app>-<version>` in [data] (or in a folder shared with other Relayarrs, `RELAYARR_APPS_DIR`), then run by the [supervisor] with its own data in `<data>/<app>/`, with an API key
 * Relayarr makes once and keeps (`apps/keys.json`, owner-only). SABnzbd runs on [python], its settings file written
 * before it starts ([writeSabnzbd]), with RARLAB's unrar beside it where RARLAB builds one.
 *
 * Each listens in Relayarr's container alone, unless one of the household's apps ([household]) must reach it: SABnzbd
 * and Prowlarr for the household's Sonarr or Radarr, Sonarr and Radarr for the household's Prowlarr. That one also
 * listens on the container's own interface (never published; its API key guards it), and the household's apps are
 * given it at [address] ([handedUrl]), the name other containers reach Relayarr by.
 *
 * Before every start, its install is checked against the tree hash pinned ([AppFetch.verify]): one that isn't the build
 * pinned isn't started, and is fetched afresh. A new pin's build is fetched while the previous pin's install (when
 * it's there and checks) goes on running, and the app is restarted into it once it's fetched and checked. The highest version run on an app's data
 * is kept beside it (`relayarr-version`), and an older build is never started on it; a newer one only once this
 * Relayarr is [trusted], so an update the launcher goes back from never leaves an app on data its build can't read.
 */
class OwnApps(
    chosen: Set<OwnApp>,
    private val data: Path,
    private val http: HttpClient,
    private val supervisor: Supervisor,
    private val python: String,
    private val manifest: Map<String, AppBuild> = Manifest.apps,
    private val platform: String? = Manifest.platformOf(),
    private val writeSabnzbd: (iniFolder: Path) -> Unit = {},
    household: Set<OwnApp> = emptySet(),
    val address: String = DEFAULT_ADDRESS,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    /**
     * Waits until this Relayarr is trusted to make a change an older one couldn't live with: under the launcher, until
     * it has started well, as the launcher may still go back to the version before ([relayarr.update.Launcher.awaitTrusted]).
     */
    private val trusted: suspend (what: String) -> Unit = {},
    /** Where the apps' builds are fetched (`RELAYARR_APPS_DIR`), when it's a folder shared with other Relayarrs; else `apps/` in [data]. */
    sharedApps: Path? = null,
    /** On a Mac, what keeps the apps from the person's own copies of them, given the library's folders ([MacApart]). */
    library: List<Path> = emptyList(),
    private val apart: MacApart? = MacApart.here(listOfNotNull(data, sharedApps) + library),
) {
    /** The apps Relayarr runs now: changed with [update] (on its page) and started or stopped at once. */
    @Volatile
    var chosen: Set<OwnApp> = chosen
        private set

    /** The apps the household runs itself that Relayarr uses beside its own. */
    @Volatile
    var household: Set<OwnApp> = household
        private set

    @Volatile
    private var started = false

    private val apps = data.resolve("apps")
    private val shared = sharedApps != null
    private val builds = sharedApps ?: apps
    private fun newFetch(name: String, build: AppBuild) = AppFetch(name, build, platform, builds, http, shared = shared)
    private val fetches = OwnApp.entries.filter { manifest.containsKey(it.key) }.associateWith { app -> newFetch(app.key, manifest.getValue(app.key)) }
    private val previous = OwnApp.entries.filter { manifest.containsKey(it.key) }.mapNotNull { app ->
        manifest.getValue(app.key).previous?.takeIf { it.forPlatform(platform) != null }?.let { app to newFetch(app.key, it) }
    }.toMap()

    /**
     * RARLAB's own unrar, beside SABnzbd: fetched as upstream ships it (its licence alongside), where RARLAB builds it
     * for this platform; elsewhere SABnzbd unpacks RAR with 7-Zip.
     */
    private val unrarFetch: AppFetch? = manifest["unrar"]
        ?.takeIf { it.forPlatform(platform) != null }
        ?.let { newFetch("unrar", it) }
    internal val unrar: AppFetch? get() = unrarFetch?.takeIf { OwnApp.SABNZBD in chosen }
    private val running = java.util.concurrent.ConcurrentHashMap(OwnApp.entries.associateWith { CompletableDeferred<Unit>() })
    private val afresh = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val fetchingNext = java.util.concurrent.ConcurrentHashMap.newKeySet<OwnApp>()
    private val keysFile = apps.resolve("keys.json")
    private val keys: MutableMap<String, String> = loadKeys()

    /** The apps Relayarr runs that one of the household's must reach, so they listen beyond its container. */
    val outside: Set<OwnApp> get() = buildSet {
        val householdArr = household.any { it == OwnApp.SONARR || it == OwnApp.RADARR }
        if (householdArr) addAll(listOf(OwnApp.SABNZBD, OwnApp.PROWLARR))
        if (OwnApp.PROWLARR in household) addAll(listOf(OwnApp.SONARR, OwnApp.RADARR))
    }.intersect(chosen)

    fun runs(app: OwnApp): Boolean = app in chosen

    /**
     * Where [app] listens: [every] only when one of the household's apps must reach it from elsewhere. Where they reach it on
     * this machine itself ([address], the Windows and Mac installs), nobody else is let at it, and a firewall has nothing
     * to ask the person about.
     */
    private fun listensOn(app: OwnApp, every: String) =
        if (app in outside && address != "localhost" && !address.startsWith("127.")) every else "127.0.0.1"

    /**
     * Where [app] (one Relayarr runs) is to be reached by [from]: in Relayarr's container by Relayarr and its own apps
     * ([OwnApp.url]), at [address] by one of the household's.
     */
    fun handedUrl(app: OwnApp, from: OwnApp?): String =
        if (from != null && from !in chosen && app in outside) "http://$address:${app.port}" else app.url

    /** The API key Relayarr gave [app] (made once, kept). */
    fun key(app: OwnApp): String = keyFor(app.key)

    /**
     * The password [app]'s sign-in takes, as [USERNAME] (made once, kept owner-only beside the keys, never logged):
     * every app Relayarr runs requires signing in to its UI, so one that listens beyond Relayarr's container isn't
     * open to the others there.
     */
    fun password(app: OwnApp): String = keyFor("${app.key}-password")

    /** SABnzbd's NZB key, beside its API key. */
    val sabnzbdNzbKey: String get() = keyFor("sabnzbd-nzb")

    /** Starts every chosen app: each fetched first, if it isn't there yet, then kept up by the supervisor. */
    fun start() {
        started = true
        if (shared) letGoOwnBuilds()
        for (app in chosen - held) supervisor.start(app.key) { launchFor(app) }
    }

    /** The apps whose drive is away: not running until it's back ([hold], [letGo]). */
    private val held = java.util.concurrent.ConcurrentHashMap.newKeySet<OwnApp>()

    fun isHeld(app: OwnApp): Boolean = app in held

    /**
     * Ends [app] at once, and keeps it from starting until [letGo]: its drive is away. Left running, SABnzbd saves to
     * another drive where the folder can be made there (Linux), and finishes what it was downloading with parts missing;
     * started without its drive, it forgets its downloads. So what it was downloading begins again ([BEGIN_AGAIN]).
     */
    suspend fun hold(app: OwnApp) {
        if (!held.add(app)) return
        if (app == OwnApp.SABNZBD) {
            val folder = data.resolve(app.key)
            Files.createDirectories(folder)
            Files.writeString(folder.resolve(BEGIN_AGAIN), "")
        }
        if (supervisor.endNow(app.key)) {
            log.info("Ended {}, as the drive it saves to is away", app.title)
            running[app] = CompletableDeferred()
        }
    }

    /** [app]'s drive is back. */
    fun letGo(app: OwnApp) {
        if (held.remove(app) && started && app in chosen) supervisor.start(app.key) { launchFor(app) }
    }

    /** With a shared folder, the builds fetched into the data folder's own `apps/` before it (its keys stay). */
    private fun letGoOwnBuilds() {
        if (!Files.isDirectory(apps) || (Files.exists(builds) && Files.isSameFile(apps, builds))) return
        val names = manifest.keys.map { "$it-" }
        Files.list(apps).use { paths -> paths.filter { p -> Files.isDirectory(p) && names.any { p.fileName.toString().startsWith(it) } }.toList() }
            .forEach { runCatching { AppFetch.deleteTree(it) }.onSuccess { _ -> log.info("Let go of {}: the apps are fetched into RELAYARR_APPS_DIR", it) } }
    }

    /**
     * Now runs [chosen] beside the household's [household]: an app no longer chosen is stopped, a newly chosen one
     * fetched (with its progress in health) and started, at once; one whose listening changes is started again.
     */
    suspend fun update(chosen: Set<OwnApp>, household: Set<OwnApp>) {
        val outsideBefore = outside
        val before = this.chosen
        this.chosen = chosen
        this.household = household
        if (!started) return
        for (app in before - chosen) {
            supervisor.stop(app.key)
            running[app] = CompletableDeferred()
        }
        for (app in chosen - before - held) supervisor.start(app.key) { launchFor(app) }
        // Listening beyond the container, or no longer: it binds as it starts.
        for (app in (chosen intersect before).filter { (it in outside) != (it in outsideBefore) }) supervisor.restart(app.key)
    }

    /** The fetch of [app], whether or not it's chosen now (for the page's progress). */
    fun fetchOf(app: OwnApp): AppFetch? = fetches[app]

    /** How [app], one Relayarr runs, stands now, for its page: downloading (how far), running, or what's wrong. */
    sealed interface Status {
        data class Downloading(val percent: Int?, val what: String) : Status
        data class Unpacking(val what: String) : Status
        data object Starting : Status
        data object Running : Status
        data class Restarting(val exitCode: Int) : Status

        /** Not running until the drive it saves to is back ([hold]). */
        data object Waiting : Status
        /** Its download failed: [said], in whole sentences, with whether it's tried again. */
        data class Failed(val said: String, val forGood: Boolean) : Status

        /** Not started: why, and what to do, in whole sentences. */
        data class Refused(val said: String) : Status
    }

    fun status(app: OwnApp): Status {
        if (app in held) return Status.Waiting
        when (val run = supervisor.state(app.key)) {
            is Supervisor.State.Running -> return Status.Running
            is Supervisor.State.Refused -> return Status.Refused(run.why)
            is Supervisor.State.Restarting -> if (fetches[app]?.state == AppFetch.State.Ready) return Status.Restarting(run.exitCode)
            else -> Unit
        }
        val own = fetches[app]?.state
        val unrarNext = unrar?.state?.takeIf { app == OwnApp.SABNZBD && own == AppFetch.State.Ready && it != AppFetch.State.Ready }
        val what = if (unrarNext != null) "unrar for ${app.title}" else "${app.title} ${fetches[app]?.version.orEmpty()}".trim()
        return when (val fetch = unrarNext ?: own) {
            // A build made of parts says which part ("SABnzbd 5.1.3: Python 3.14.6"), its percent of the whole build.
            is AppFetch.State.Fetching -> Status.Downloading((fetch.done * PERCENT / fetch.size.coerceAtLeast(1)).toInt(), fetch.what?.let { "$what: $it" } ?: what)
            is AppFetch.State.Unpacking -> Status.Unpacking(what)
            is AppFetch.State.Failed -> Status.Failed(failed(app, fetch), fetch.forGood)
            AppFetch.State.Waiting, null -> Status.Downloading(null, what)
            AppFetch.State.Ready -> Status.Starting
        }
    }

    internal fun started(app: OwnApp) {
        running[app]?.complete(Unit)
    }

    /** Waits until [app] has been started (fetched first). */
    suspend fun awaitStarted(app: OwnApp) = running[app]?.await()

    /**
     * [recipe], for an app Relayarr runs: set up once the app has been started, and once each of [needs] it runs
     * answers too (Prowlarr tests Sonarr and Radarr as it's given them, and refuses one that doesn't answer yet).
     */
    fun once(app: OwnApp, recipe: Recipe, needs: List<OwnApp> = emptyList(), first: Recipe? = null): Recipe = object : Recipe, relayarr.setup.Owned {
        override val app: String = recipe.app
        override fun managed(): Map<String, String> = first?.managed().orEmpty() + recipe.managed()
        override fun migrated(): Set<String> = first?.migrated().orEmpty() + recipe.migrated()
        override suspend fun steps(): List<Step> {
            awaitStarted(app)
            // Its sign-in before anything else ([first]): the rest waits for the apps it needs.
            first?.steps()?.takeIf { it.isNotEmpty() }?.let { return it }
            needs.filter(::runs).forEach { awaitAnswering(it) }
            return recipe.steps()
        }
    }

    /** Where SABnzbd, when Relayarr runs it, keeps its settings file. */
    val sabnzbdIni: Path get() = data.resolve(OwnApp.SABNZBD.key).resolve("sabnzbd.ini")

    /** Starts [app] (one Relayarr runs) again, and waits until it answers: what's written before it starts is written again. */
    suspend fun restartAndWait(app: OwnApp) {
        running[app] = CompletableDeferred()
        supervisor.restart(app.key)
        awaitAnswering(app)
    }

    /** Waits until [app] (one Relayarr runs) answers on its address: started, then its own `/ping` (or SABnzbd's page). */
    suspend fun awaitAnswering(app: OwnApp) {
        awaitStarted(app)
        val path = if (app == OwnApp.SABNZBD) "/" else "/ping"
        repeat(ANSWER_TRIES) {
            val answered = runCatching { http.get(app.url + path).status.value in OK }.getOrDefault(false)
            if (answered) return
            delay(ANSWER_EVERY)
        }
    }

    /** What's in the way of the apps Relayarr runs for the source [key], in words for its health. */
    fun problemsFor(key: String): List<String> = chosen.filter { key in it.source }.mapNotNull { app ->
        when (val run = supervisor.state(app.key)) {
            is Supervisor.State.Running -> return@mapNotNull null
            is Supervisor.State.Refused -> return@mapNotNull run.why
            is Supervisor.State.Restarting -> if (fetches.getValue(app).state == AppFetch.State.Ready) {
                return@mapNotNull stopped(app)
            }
            // Held, its drive is what's said.
            Supervisor.State.Stopped -> return@mapNotNull if (app in held) null else "${app.title} isn't running."
            null -> if (app in held) return@mapNotNull null
            else -> Unit
        }
        // SABnzbd starts once unrar is beside it, so until then, unrar is what's in the way.
        val own = fetches.getValue(app).state
        val unrarNext = unrar?.state?.takeIf { app == OwnApp.SABNZBD && own == AppFetch.State.Ready && it != AppFetch.State.Ready }
        when (val fetch = unrarNext ?: own) {
            is AppFetch.State.Fetching -> "Downloading ${app.title}. ${fetch.done * PERCENT / fetch.size.coerceAtLeast(1)}% done."
            is AppFetch.State.Unpacking -> "Installing ${app.title}."
            is AppFetch.State.Failed -> failed(app, fetch)
            AppFetch.State.Waiting -> "Waiting to download ${app.title}."
            AppFetch.State.Ready -> null
        }
    }

    /** SABnzbd finds unrar on its PATH: RARLAB's folder first, when it's been fetched. */
    internal fun sabnzbdEnv(): Map<String, String> {
        val folder = unrar?.takeIf { it.isReady() }?.run?.parent ?: return emptyMap()
        val path = System.getenv("PATH")
        return mapOf("PATH" to if (path.isNullOrEmpty()) folder.toString() else "$folder${java.io.File.pathSeparator}$path")
    }

    /** The version last recorded as run on [app]'s data, or null before it first runs. */
    internal fun ranOn(app: OwnApp): String? = ranFile(app).takeIf { Files.exists(it) }?.let { Files.readString(it).trim() }?.ifEmpty { null }

    private fun ranFile(app: OwnApp) = data.resolve(app.key).resolve("relayarr-version")

    /**
     * The build [app] starts from, fetched and checked: the pinned one when it's there; the previous pin's while the
     * pinned one is fetched (when it's there, checks, and isn't older than what ran on the app's data); otherwise the
     * pinned one, once fetched. An install that doesn't check is fetched afresh. Once the pinned one is fetched and
     * checked, the app is restarted into it.
     */
    internal suspend fun readyBuild(app: OwnApp): AppFetch {
        val pinned = fetches.getValue(app)
        if (!pinned.isReady()) {
            val before = previous[app]
            val ran = ranOn(app)
            if (before != null && before.isReady() && (ran == null || compareVersions(before.version, ran) >= 0) && before.verify() == null) {
                if (fetchingNext.add(app)) {
                    scope.launch {
                        pinned.fetch()
                        log.info("{} {} is ready: {} starts again from it", app.title, pinned.version, app.title)
                        supervisor.restart(app.key)
                    }
                }
                return before
            }
        }
        checked(pinned)
        return pinned
    }

    private suspend fun checked(fetch: AppFetch) {
        fetch.fetch()
    }

    /**
     * Why [build] mustn't start on [app]'s data, or null (recording its version as run there when it's newer): a build
     * older than what already ran there would meet data it doesn't know.
     */
    internal fun versionCheck(app: OwnApp, build: AppFetch): String? {
        val ran = ranOn(app)
        if (ran != null && compareVersions(build.version, ran) < 0) {
            return "Can't start ${app.title}. Its data is from a newer version. Update Relayarr."
        }
        if (ran == null || compareVersions(build.version, ran) > 0) {
            Files.createDirectories(ranFile(app).parent)
            Files.writeString(ranFile(app), build.version + "\n")
        }
        return null
    }

    /**
     * [readyBuild], once it may start: a newer build than ran on the app's data moves its data on for good (an older
     * build is never started on it again), so only once this Relayarr is [trusted], and the launcher going back from it
     * leaves the app running.
     */
    internal suspend fun startingBuild(app: OwnApp): AppFetch {
        val build = readyBuild(app)
        if (ranOn(app)?.let { compareVersions(build.version, it) > 0 } == true) trusted("${app.title} ${build.version}")
        return build
    }

    private suspend fun launchFor(app: OwnApp): Launch {
        val build = startingBuild(app)
        if (app == OwnApp.SABNZBD) unrar?.let { checked(it) }
        // Before it's started, so nobody else here has a moment at it: these three open their data to everyone as they start.
        if (Manifest.windows && app != OwnApp.SABNZBD) PrivateData.own(data.resolve(app.key).toAbsolutePath().normalize())
        val launch = launch(app, build).let { apart?.of(it, it.workDir) ?: it }
        started(app)
        return launch
    }

    private fun launch(app: OwnApp, build: AppFetch): Launch {
        // Whole, as a leftover in a shared folder is known by it (its arguments name this Relayarr's data).
        val appData = data.resolve(app.key).toAbsolutePath().normalize()
        val log = appData.resolve("relayarr-run.log")
        val check: suspend () -> String? = { versionCheck(app, build) ?: if (Manifest.windows || Manifest.mac) portCheck(app) else null }
        if (app == OwnApp.SABNZBD) {
            writeSabnzbd(appData)
            val bind = listensOn(app, "0.0.0.0")
            // Its source, on Python: the build's own where it brings one (on Windows, python.org's embeddable Python, as
            // SABnzbd's frozen Windows build exits when started under a service; on a Mac, a standalone one, as macOS has
            // none), else the machine's.
            val again = appData.resolve(BEGIN_AGAIN)
            val script = if (!Manifest.windows && !Files.exists(again)) build.run else appData.resolve("run-sabnzbd.py").also {
                // It starts the build's own SABnzbd.py, which its Python finds (`._pth` on Windows; given, elsewhere).
                Files.writeString(it, listOfNotNull("run-windows.py".takeIf { Manifest.windows }, "begin-again.py".takeIf { Files.exists(again) }, "run.py").joinToString("\n") { part ->
                    checkNotNull(OwnApps::class.java.getResourceAsStream("/sabnzbd/$part")).use { from -> from.readBytes().decodeToString() }
                })
            }
            val runs = sabnzbdCommand(build.python?.toString() ?: python, script.toString())
            return Launch(
                runs + listOf("--browser", "0", "--config-file", appData.resolve("sabnzbd.ini").toString(), "--server", "$bind:${app.port}"),
                appData,
                // Its install is read-only: no compiled files written into it.
                sabnzbdEnv() + ("PYTHONDONTWRITEBYTECODE" to "1") +
                    if (!Files.exists(again)) emptyMap() else mapOf("RELAYARR_BEGIN_AGAIN" to again.toString()) + if (Manifest.windows) emptyMap() else mapOf("RELAYARR_RUNS" to build.run.toString()),
                log,
                check,
                askToStop = stopByApi(app),
                owns = owns(app),
            )
        }
        val prefix = app.name
        return Launch(
            listOf(build.run.toString(), "-nobrowser", "-data=$appData"),
            appData,
            mapOf(
                "${prefix}__AUTH__APIKEY" to key(app),
                // Real sign-in from the first start (ArrSignIn sets the account): required for every address, as
                // the containers' network counts as local. Calls by key go on working.
                "${prefix}__AUTH__METHOD" to "Forms",
                "${prefix}__AUTH__REQUIRED" to "Enabled",
                "${prefix}__SERVER__BINDADDRESS" to listensOn(app, "*"),
                "${prefix}__SERVER__PORT" to app.port.toString(),
                // Relayarr moves their versions forward with its own releases: they never update themselves.
                "${prefix}__UPDATE__MECHANISM" to "Docker",
            ),
            log,
            check,
            askToStop = stopByApi(app),
            owns = owns(app),
            besides = if (Manifest.windows) ({ PrivateData.keep(appData) }) else null,
        )
    }

    /**
     * Whether a process is one of [app]'s: its program in one of [app]'s installs (any version's: `<app>-<version>/`), or
     * SABnzbd's unrar; and, where the installs are shared with other Relayarrs, run on this one's data for it, as
     * its arguments say (a process whose arguments can't be read is never taken for this one's).
     */
    private fun owns(app: OwnApp): (Path, List<String>) -> Boolean {
        val root = builds.toAbsolutePath().normalize()
        val prefixes = listOf("${app.key}-") + if (app == OwnApp.SABNZBD) listOf("unrar-") else emptyList()
        val appData = data.resolve(app.key).toAbsolutePath().normalize().toString()
        return { program, arguments ->
            program.startsWith(root) && program.nameCount > root.nameCount && prefixes.any { program.getName(root.nameCount).toString().startsWith(it) } &&
                (!shared || arguments.any { it.substringAfter('=').let { path -> path == appData || path.startsWith(appData + java.io.File.separator) } })
        }
    }

    /**
     * On Windows and a Mac the apps share the computer's ports with everything else on it (in the container each has its own): one
     * whose port another program has is refused with that said, rather than started to fail while Relayarr talks to
     * the other program there. (Relayarr's own leftovers are ended before this, so they don't count.)
     */
    private fun portCheck(app: OwnApp): String? = if (!portTaken(app.port)) null else portRefusal(app)

    /**
     * On Windows, where ending a process is outright, [app] is asked to shut down through its own API, so it finishes
     * writing its database first; elsewhere it's asked by SIGTERM, which it handles the same way.
     */
    private fun stopByApi(app: OwnApp): (suspend () -> Unit)? {
        if (!Manifest.windows) return null
        return {
            val response = if (app == OwnApp.SABNZBD) {
                http.submitForm(app.url + "/api", io.ktor.http.parameters { append("mode", "shutdown"); append("apikey", key(app)) })
            } else {
                http.post(app.url + "/api/${if (app == OwnApp.PROWLARR) "v1" else "v3"}/system/shutdown") { header("X-Api-Key", key(app)) }
            }
            if (!response.status.isSuccess()) error("${app.title} didn't take the shutdown (${response.status.value})")
        }
    }

    @Synchronized
    private fun keyFor(name: String): String = keys[name] ?: ByteArray(KEY_BYTES).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }.also {
        keys[name] = it
        saveKeys()
    }

    private fun loadKeys(): MutableMap<String, String> =
        if (Files.exists(keysFile)) ProtocolJson.decodeFromString(MapSerializer(String.serializer(), String.serializer()), Files.readString(keysFile)).toMutableMap() else mutableMapOf()

    private fun saveKeys() {
        Files.createDirectories(keysFile.parent)
        val temp = keysFile.resolveSibling("keys.json.new")
        Files.deleteIfExists(temp)
        val ownerOnly = runCatching { PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")) }.getOrNull()
        if (ownerOnly == null || runCatching { Files.createFile(temp, ownerOnly) }.isFailure) Files.createFile(temp)
        Files.writeString(temp, ProtocolJson.encodeToString(MapSerializer(String.serializer(), String.serializer()), keys))
        Files.move(temp, keysFile, StandardCopyOption.REPLACE_EXISTING)
    }

    companion object {
        /** The name other containers reach Relayarr by: its service in `compose.yaml` (`RELAYARR_ADDRESS` to change). */
        const val DEFAULT_ADDRESS = "relayarr"

        /**
         * Where the household's apps reach Relayarr's unless `RELAYARR_ADDRESS` says: in a container, by its compose
         * service's name; run on the machine itself (the Windows and Mac installs), on that machine, where it finds the
         * household's apps.
         */
        /** In SABnzbd's data, while what it was downloading is to begin again as it next starts: `begin-again.py` deletes it. */
        private const val BEGIN_AGAIN = "begin-again"

        fun defaultAddress(inContainer: Boolean): String = if (inContainer) DEFAULT_ADDRESS else "127.0.0.1"

        /** Whether something on this machine has [port]: it answers there, or it can't be listened on. */
        fun portTaken(port: Int): Boolean {
            val answers = runCatching { java.net.Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", port), PORT_CHECK_MS) } }.isSuccess
            if (answers) return true
            return listOf("127.0.0.1", "0.0.0.0").any { address ->
                runCatching { java.net.ServerSocket().use { it.bind(java.net.InetSocketAddress(address, port)) } }.isFailure
            }
        }

        /** Why [app] isn't started when another program has its port. */
        fun portRefusal(app: OwnApp, mac: Boolean = Manifest.mac): String =
            "Can't start ${app.title}. Another program on this ${if (mac) "Mac" else "PC"} is using port ${app.port}. Close it, or if it's your own " +
                "${app.title}, choose I have one."

        /** One wording for each, on Relayarr's page and in Couchdog. */
        fun stopped(app: OwnApp) = "${app.title} stopped. Restarting automatically."

        private fun failed(app: OwnApp, fetch: AppFetch.State.Failed) =
            if (fetch.forGood) "${app.title} can't be installed on this computer. Use one on another computer."
            else listOf("Couldn't download ${app.title}.", fetch.why, "Retrying automatically.").filter { it.isNotEmpty() }.joinToString(" ")

        private const val PORT_CHECK_MS = 500

        /**
         * SABnzbd run from its source: [python] running [script], with `-B` so no bytecode is written beside it. Its
         * install is checked by its tree hash before every start, and an embeddable Python's `._pth` makes it ignore
         * `PYTHONDONTWRITEBYTECODE` (and Windows lets a read-only folder take new files), so without `-B` its
         * `__pycache__` would fail the next start's check and have it fetched again.
         */
        fun sabnzbdCommand(python: String, script: String): List<String> = listOf(python, "-B", script)

        /** The username each app Relayarr runs signs in with. */
        const val USERNAME = "relayarr"

        /** Versions compared part by part, as numbers where they are (`4.0.20` before `4.1`). */
        fun compareVersions(a: String, b: String): Int {
            val x = a.split('.', '-')
            val y = b.split('.', '-')
            for (i in 0 until maxOf(x.size, y.size)) {
                val p = x.getOrElse(i) { "0" }
                val q = y.getOrElse(i) { "0" }
                val c = (p.toLongOrNull() to q.toLongOrNull()).let { (m, n) -> if (m != null && n != null) m.compareTo(n) else p.compareTo(q) }
                if (c != 0) return c
            }
            return 0
        }

        private val log = LoggerFactory.getLogger(OwnApps::class.java)
        private const val KEY_BYTES = 16
        private const val ANSWER_TRIES = 150
        private val ANSWER_EVERY = kotlin.time.Duration.parse("2s")
        private val OK = 200..399
        private const val PERCENT = 100
    }
}
