package relayarr

import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import relayarr.apps.OwnApp
import relayarr.apps.OwnApps
import relayarr.arr.AddProfile
import relayarr.arr.ApiClient
import relayarr.arr.NewTitles
import relayarr.arr.RadarrActions
import relayarr.arr.RadarrFilms
import relayarr.arr.SabnzbdControl
import relayarr.arr.SonarrActions
import relayarr.arr.SonarrShows
import relayarr.downloads.FinishedWatch
import relayarr.downloads.RadarrDownloads
import relayarr.downloads.Sabnzbd
import relayarr.downloads.SonarrDownloads
import relayarr.events.Delivery
import relayarr.events.EventLog
import relayarr.events.Events
import relayarr.events.HistoryCatchUp
import relayarr.events.Seen
import relayarr.pairing.CouchdogAddresses
import relayarr.pairing.Forwarding
import relayarr.pairing.Pairings
import relayarr.setup.Setup
import relayarr.source.EarlierFolders
import relayarr.source.FolderNotes
import relayarr.source.FoldersHere
import relayarr.source.PathMap
import relayarr.source.Source

/**
 * What Relayarr runs for one set of settings: the apps' clients, the sources over them, their setup, the history's
 * catch-up and SABnzbd's finished-job watch. Built afresh whenever the settings change on Relayarr's page, and the
 * one before stopped: switching an app between the household's and Relayarr's own takes effect at once.
 */
class Core(
    val config: Config,
    val sonarr: ApiClient?,
    val radarr: ApiClient?,
    val sources: List<Source>,
    val setup: Setup,
    val catchUp: HistoryCatchUp,
    val events: Events,
    val missing: List<String>,
    private val watch: FinishedWatch?,
    /** Which profile what Relayarr adds gets, worked out once and kept ([relayarr.arr.AddProfile]). */
    val profiles: AddProfiles = AddProfiles(null, null),
) {
    /** Its work, in [scope]: ended with [Job.cancel] when the next one takes over. */
    fun start(scope: CoroutineScope): Job = scope.launch {
        // Again now and then too, so what was removed in an app shows as needing a repair without a restart: each app on
        // its own, never waiting for one slow to answer.
        launch { while (true) { setup.start(this); delay(RECHECK_EVERY) } }
        launch { catchUp.run() }
        watch?.let { launch { it.run() } }
    }
}

/**
 * Relayarr's [Core] now, rebuilt from the settings each time they change ([rebuild]): the apps it runs started or
 * stopped first ([OwnApps.update]), so a new core finds them as they now are.
 */
class Runtime(
    private val http: HttpClient,
    private val own: OwnApps,
    private val pairings: () -> Pairings,
    private val eventLog: EventLog,
    private val delivery: Delivery,
    private val eventsFolder: java.nio.file.Path,
    private val scope: CoroutineScope,
    private val inContainer: Boolean = Forwarding.runningInContainer(),
) {
    private val lock = Mutex()
    private var job: Job? = null

    /** Told an app's name ("Sonarr") each time its setup ends with nothing failed or refused ([Setup]). */
    @Volatile
    var whenSetUp: suspend (app: String) -> Unit = {}

    @Volatile
    lateinit var core: Core
        private set

    /** Why the last rebuild failed (the core before it carries on), or null once one hasn't. */
    @Volatile
    var lastFailure: String? = null
        private set

    /** Builds the core for [env] (the environment with the page's settings laid over it), without starting it. */
    suspend fun build(env: Map<String, String>): Core = lock.withLock { buildLocked(env) }

    private suspend fun buildLocked(env: Map<String, String>): Core {
        val bare = Config(env)
        own.update(bare.run, householdOf(env, bare.run))
        val config = Config(env + ownSettings(env, own))
        if (config.mac) prepareLibrary(config) else if (own.chosen.isNotEmpty()) prepareOwn(config, own, null)
        core = coreOf(config)
        return core
    }


    /** A Mac's library, which may come later ([relayarr.setup.MacLibrary]). */
    private val library = relayarr.setup.MacLibrary()

    /** Why the library's folder can't be used now, or null. Only a Mac's: elsewhere Relayarr stops without it. */
    val libraryProblem: String? get() = library.problem?.takeIf { own.chosen.isNotEmpty() }

    private fun prepareLibrary(config: Config) {
        if (own.chosen.isNotEmpty()) library.prepare(config.media, listOf(config.tvFolder, config.moviesFolder, config.usenetFolder, config.recycleFolder).map { java.nio.file.Path.of(it) }) { prepareOwn(config, own, null) }
    }

    /** Looks again now and then whether a Mac's library can be used, and sets the apps up again once it can. */
    suspend fun watchLibrary() {
        while (true) {
            delay(LIBRARY_EVERY)
            if (own.chosen.isEmpty()) continue
            val before = libraryProblem
            val config = core.config
            if (before == null && java.nio.file.Files.isDirectory(config.media)) continue
            prepareLibrary(config)
            if (before != null && libraryProblem == null) retry()
        }
    }

    /** Starts the core built last. */
    fun start() {
        val started = core.start(scope)
        job = started
        CoroutineScope(scope.coroutineContext + started).launch { while (!pairings().noteApps()) delay(NOTE_EVERY) }
    }

    /**
     * The settings changed: a new core for [env], started in the old one's place, all of it under the lock, so two
     * changes close together end with one core. One that can't be built leaves the old one running, and says why
     * ([lastFailure]: in the log and on the page).
     */
    suspend fun rebuild(env: Map<String, String>) = lock.withLock {
        val before = job
        try {
            buildLocked(env)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            lastFailure = e.message ?: e.toString()
            log.warn("The settings changed, but Relayarr couldn't apply them: {}", lastFailure)
            return@withLock
        }
        lastFailure = null
        before?.cancel()
        start()
        log.info("Relayarr now has {}", core.sources.joinToString { it.name }.ifEmpty { "no sources" })
    }

    /** Sets the apps up again now, in the current core's work: a rebuild ends it with the rest. */
    fun retry() {
        val current = job ?: return
        val setup = core.setup
        CoroutineScope(scope.coroutineContext + current).launch { setup.run() }
    }

    /**
     * Reads the apps again now, as setup does (what was changed that needs a repair, what was never set up), and waits
     * for it: the home page shows them as they are. In the current core's work, so a caller giving up leaves it going.
     */
    suspend fun recheck() {
        val current = job ?: return
        val setup = core.setup
        CoroutineScope(scope.coroutineContext + current).launch { setup.run() }.join()
    }

    /** Where Relayarr's own apps put what isn't a title, now and before, in Couchdog's space: for both kinds, whichever is connected. */
    private fun skipped(config: Config): List<String> {
        if (own.chosen.isEmpty()) return emptyList()
        val now = buildList {
            // The two SABnzbd writes in, never the folder they're in, which may be the household's.
            if (own.runs(OwnApp.SABNZBD)) for (name in listOf("incomplete", "complete")) add(config.join(config.usenetFolder, name))
            for ((app, bin) in listOf(OwnApp.SONARR to "tv", OwnApp.RADARR to "movies")) if (own.runs(app)) add(config.join(config.recycleFolder, bin))
        }
        return EarlierFolders(config.data).with(now.map(config.paths::toSpace))
    }

    /** What [app]'s source (answering at [url]) says of its folders beside where its titles are. */
    private fun folderNotes(config: Config, app: OwnApp, url: String, skip: List<String>): FolderNotes {
        val ours = own.runs(app)
        val example = if (ours) "${config.appMedia}=/srv/media" else if (app == OwnApp.SONARR) "/tv=/srv/media/tv" else "/movies=/srv/media/movies"
        val map = when {
            inContainer -> "In Relayarr's .env file, set RELAYARR_PATHS to its folder and where Couchdog sees that, such as $example. $COMPOSE_UP"
            config.windows -> "On Windows, Relayarr can't be told where. Both need to use the same folder: one on this computer, or a shared one such as \\\\nas\\media."
            else -> "In Relayarr's relayarr.env file, set RELAYARR_PATHS to its folder and where Couchdog sees that, such as $example. Then start Relayarr again."
        }
        val change = when {
            !ours -> "To change the folders ${app.title} uses, open ${app.title}'s Settings, then Media Management."
            inContainer && config.paths.isEmpty -> "Relayarr's folder is ${config.appMedia} to it, which Couchdog may see somewhere else. $map To use another folder, change MEDIA_DIR there too."
            // Both lines: the installer leaves them as they are when it's run again.
            inContainer -> "To change Relayarr's folder, change it in both MEDIA_DIR and RELAYARR_PATHS in Relayarr's .env file. $COMPOSE_UP"
            config.windows -> "To change Relayarr's folder, run Relayarr's Setup again."
            else -> "Relayarr's README says how to change its library folder."
        }
        // The app sees this computer's own folders: Relayarr's beside it, or the household's answering on this computer.
        val beside = !inContainer && config.pathsIgnored == null &&
            (ours || runCatching { CouchdogAddresses.loopback(java.net.URI(url).host.removeSurrounding("[", "]")) }.getOrDefault(false))
        return FolderNotes(skip, change, map) { folder, here ->
            when {
                config.paths.reaches(folder) || PathMap.shared(folder) || config.windows && FoldersHere.onNetwork(folder) -> false
                !beside || !here -> true
                // The household's on this computer can be in a container, where its folders are its own: never a drive's.
                else -> !ours && !(config.windows && PathMap.windows(folder)) && !FoldersHere.has(folder)
            }
        }
    }

    private fun coreOf(config: Config): Core {
        val sonarr = config.sonarr?.let { ApiClient(http, "Sonarr", it.url, it.apiKey) }
        val radarr = config.radarr?.let { ApiClient(http, "Radarr", it.url, it.apiKey) }
        val sab = config.sabnzbd?.let { Sabnzbd(ApiClient(http, "SABnzbd", it.url, ""), it.apiKey) }
        val control = config.sabnzbd?.let { SabnzbdControl(ApiClient(http, "SABnzbd", it.url, ""), it.apiKey) }
        // Which profile what Relayarr adds gets: worked out at setup, kept for the adds.
        val profiles = AddProfiles(
            sonarr?.let { AddProfile(it, "/api/v3/series", owns = own.runs(OwnApp.SONARR), config.sonarrProfile) },
            radarr?.let { AddProfile(it, "/api/v3/movie", owns = own.runs(OwnApp.RADARR), config.radarrProfile) },
        )
        val pairings = pairings()
        // The folder chosen counts in the apps Relayarr installed: the household's own keep their first root folder.
        fun newTitles(client: ApiClient, app: OwnApp, folder: String, source: String) =
            NewTitles(client, config.paths, folder.takeIf { own.runs(app) }, without = { pairings.without(source, it) }, lost = { pairings.lost(source, it) }, follows = { pairings.follows })
        val newShows = sonarr?.let { newTitles(it, OwnApp.SONARR, config.tvFolder, "shows") }
        val newFilms = radarr?.let { newTitles(it, OwnApp.RADARR, config.moviesFolder, "films") }
        val skip = skipped(config)
        val sources = buildList<Source> {
            sonarr?.let { add(SonarrShows(it, config.paths, downloads = SonarrDownloads(it, sab), actions = SonarrActions(it, control, owns = own.runs(OwnApp.SONARR), addProfile = profiles.shows!!, newTitles = newShows!!), newTitles = newShows, own = own.runs(OwnApp.SONARR), folderNotes = folderNotes(config, OwnApp.SONARR, it.baseUrl, skip))) }
            radarr?.let { add(RadarrFilms(it, config.paths, downloads = RadarrDownloads(it, sab), actions = RadarrActions(it, control, addProfile = profiles.films!!, newTitles = newFilms!!), newTitles = newFilms, own = own.runs(OwnApp.RADARR), folderNotes = folderNotes(config, OwnApp.RADARR, it.baseUrl, skip))) }
        }
        val hooks = Hooks(config, own, pairings.hookSecret)
        if (hooks.of(OwnApp.SONARR) == null && sonarr != null || hooks.of(OwnApp.RADARR) == null && radarr != null) {
            log.warn("RELAYARR_HOOKS_URL isn't set: Sonarr and Radarr can't tell Relayarr what happens, so only their history is followed")
        }
        val setup = Setup(recipes(config, http, sonarr, radarr, hooks, own, profiles), record = relayarr.setup.SetUpRecord.of(config.data), setUp = { whenSetUp(it) })
        val events = Events(eventLog, delivery, { pairings.pairings }, config.paths, Seen(eventsFolder))
        val catchUp = HistoryCatchUp(
            listOfNotNull(sonarr?.let { HistoryCatchUp.Watched(it, "shows", films = false) }, radarr?.let { HistoryCatchUp.Watched(it, "films", films = true) }),
            events,
            eventsFolder,
        )
        val watch = config.sabnzbd?.let { FinishedWatch(ApiClient(http, "SABnzbd", it.url, ""), it.apiKey, listOfNotNull(sonarr, radarr)) }
        return Core(config, sonarr, radarr, sources, setup, catchUp, events, stillMissing(config, own), watch, profiles)
    }

    companion object {
        private val log = LoggerFactory.getLogger("relayarr")

        private const val COMPOSE_UP = "Then run docker compose up -d, or podman compose up -d, in the folder .env is in."

        /** The household's own apps in [env], beside the ones Relayarr runs ([run]). */
        fun householdOf(env: Map<String, String>, run: Set<OwnApp>): Set<OwnApp> =
            OwnApp.entries.filter { it !in run && !env["${it.name}_URL"].isNullOrBlank() }.toSet()
    }
}

/** How often the apps are read again as setup does, so what was removed in one shows as needing a repair. */
private val RECHECK_EVERY = 10.minutes

/** How often an app that isn't answering yet is asked again for what its pairing is to remember ([Pairings.noteApps]). */
private val NOTE_EVERY = 30.seconds

/** How often a Mac's library folder is looked for while it can't be used. */
private val LIBRARY_EVERY = 30.seconds
