package relayarr

import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import relayarr.apps.OwnApp
import relayarr.apps.OwnApps
import relayarr.arr.ApiClient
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
import relayarr.pairing.Pairings
import relayarr.setup.Setup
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
) {
    /** Its work, in [scope]: ended with [Job.cancel] when the next one takes over. */
    fun start(scope: CoroutineScope): Job = scope.launch {
        launch { setup.run() }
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
) {
    private val lock = Mutex()
    private var job: Job? = null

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
        if (own.chosen.isNotEmpty()) prepareOwn(config, own, null)
        core = coreOf(config)
        return core
    }


    /** Starts the core built last. */
    fun start() {
        job = core.start(scope)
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

    private fun coreOf(config: Config): Core {
        val sonarr = config.sonarr?.let { ApiClient(http, "Sonarr", it.url, it.apiKey) }
        val radarr = config.radarr?.let { ApiClient(http, "Radarr", it.url, it.apiKey) }
        val sab = config.sabnzbd?.let { Sabnzbd(ApiClient(http, "SABnzbd", it.url, ""), it.apiKey) }
        val control = config.sabnzbd?.let { SabnzbdControl(ApiClient(http, "SABnzbd", it.url, ""), it.apiKey) }
        val sources = buildList<Source> {
            sonarr?.let { add(SonarrShows(it, config.paths, downloads = SonarrDownloads(it, sab), actions = SonarrActions(it, control, owns = config.setup.owns || own.runs(OwnApp.SONARR)))) }
            radarr?.let { add(RadarrFilms(it, config.paths, downloads = RadarrDownloads(it, sab), actions = RadarrActions(it, control))) }
        }
        val pairings = pairings()
        val hooks = Hooks(config, own, pairings.hookSecret)
        if (hooks.of(OwnApp.SONARR) == null && sonarr != null || hooks.of(OwnApp.RADARR) == null && radarr != null) {
            log.warn("RELAYARR_HOOKS_URL isn't set: Sonarr and Radarr can't tell Relayarr what happens, so only their history is followed")
        }
        val setup = Setup(recipes(config, http, sonarr, radarr, hooks, own), config.setup)
        val events = Events(eventLog, delivery, { pairings.pairings }, config.paths, Seen(eventsFolder))
        val catchUp = HistoryCatchUp(
            listOfNotNull(sonarr?.let { HistoryCatchUp.Watched(it, "shows", films = false) }, radarr?.let { HistoryCatchUp.Watched(it, "films", films = true) }),
            events,
            eventsFolder,
        )
        // Told only to the apps Relayarr may act on: in plan (and off) it sends them nothing, a command included.
        val told = toldOfFinished(config.setup, own::runs, sonarr, radarr)
        val watch = config.sabnzbd?.takeIf { told.isNotEmpty() }?.let { FinishedWatch(ApiClient(http, "SABnzbd", it.url, ""), it.apiKey, told) }
        return Core(config, sonarr, radarr, sources, setup, catchUp, events, stillMissing(config, own), watch)
    }

    companion object {
        private val log = LoggerFactory.getLogger("relayarr")

        /**
         * The apps SABnzbd's finished jobs are told to ([FinishedWatch], a `RefreshMonitoredDownloads` command): those
         * Relayarr may act on, its own ([runs]) or the household's once [setup] lets it ([SetupMode.acts]); none in plan.
         */
        internal fun toldOfFinished(setup: relayarr.setup.SetupMode, runs: (OwnApp) -> Boolean, sonarr: ApiClient?, radarr: ApiClient?): List<ApiClient> =
            listOfNotNull(sonarr?.takeIf { runs(OwnApp.SONARR) || setup.acts }, radarr?.takeIf { runs(OwnApp.RADARR) || setup.acts })

        /** The household's own apps in [env], beside the ones Relayarr runs ([run]). */
        fun householdOf(env: Map<String, String>, run: Set<OwnApp>): Set<OwnApp> =
            OwnApp.entries.filter { it !in run && !env["${it.name}_URL"].isNullOrBlank() }.toSet()
    }
}
