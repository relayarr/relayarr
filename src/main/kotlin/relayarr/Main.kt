package relayarr

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.netty.Netty
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import relayarr.arr.ApiClient
import relayarr.arr.RadarrFilms
import relayarr.arr.SonarrShows
import relayarr.arr.SonarrActions
import relayarr.arr.RadarrActions
import relayarr.arr.SabnzbdControl
import relayarr.pairing.Pairings
import relayarr.pairing.StateStore
import relayarr.pairing.Tls
import relayarr.server.Connector
import relayarr.server.connector
import relayarr.setup.ArrRecipe
import relayarr.setup.ArrSignIn
import relayarr.setup.Prepare
import relayarr.setup.ProwlarrRecipe
import relayarr.setup.PushedTo
import relayarr.setup.Recipe
import relayarr.setup.SabTarget
import relayarr.setup.SabnzbdFile
import relayarr.setup.SabnzbdRecipe
import relayarr.setup.SabnzbdSettingsFile
import relayarr.setup.SetUpRecord
import relayarr.setup.Secrets
import relayarr.setup.Setup
import relayarr.apps.OwnApp
import relayarr.apps.OwnApps
import relayarr.apps.Supervisor
import relayarr.source.Source
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import io.ktor.server.routing.Route
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import relayarr.downloads.FinishedWatch
import relayarr.downloads.RadarrDownloads
import relayarr.downloads.Sabnzbd
import relayarr.downloads.SonarrDownloads
import relayarr.events.Delivery
import relayarr.events.EventLog
import relayarr.events.Events
import relayarr.events.HistoryCatchUp
import relayarr.events.Seen
import relayarr.events.hookRoutes
import relayarr.server.Idempotency
import relayarr.server.Streams
import relayarr.setup.HookTarget
import relayarr.settings.SettingsStore
import relayarr.server.Admin
import relayarr.discovery.Advertise
import relayarr.discovery.homeNetworks

private val log = LoggerFactory.getLogger("relayarr")

/** What stops Relayarr from starting ends it: what it had begun would go on otherwise, answering nobody, and nothing would start it again. */
fun main(args: Array<String>) {
    try {
        relayarr(args)
    } catch (e: CantListen) {
        log.error("Relayarr can't start. {}", e.message)
        kotlin.system.exitProcess(1)
    } catch (e: Throwable) {
        log.error("Relayarr can't start", e)
        kotlin.system.exitProcess(1)
    }
}

private fun relayarr(args: Array<String>) {
    // `relayarr tree <folder>`: an unpacked build's tree hash, for a new pin in apps.json.
    // `relayarr tree <folder or .zip>`: an unpacked build's tree hash, for a new pin in apps.json (a zip unpacked as
    // Relayarr unpacks it, so the hash is the one it will check).
    if (args.firstOrNull() == "tree") {
        val given = java.nio.file.Path.of(args.getOrNull(1) ?: error("relayarr tree <folder or .zip>"))
        val folder = if (given.toString().endsWith(".zip", ignoreCase = true)) {
            java.nio.file.Files.createTempDirectory("relayarr-tree").also { relayarr.apps.AppFetch.unzip(given, it) }
        } else {
            given
        }
        println(relayarr.apps.TreeHash.of(folder))
        return
    }
    // `relayarr tree-of <app> <platform>`: a build made as Relayarr makes it (every part checked by its sha256), and its
    // tree hash, for apps.json: how a new pin's tree is worked out.
    if (args.firstOrNull() == "tree-of") {
        val name = args.getOrNull(1) ?: error("relayarr tree-of <app> <platform>")
        val build = relayarr.apps.Manifest.apps[name] ?: error("No $name in apps.json")
        val into = java.nio.file.Files.createTempDirectory("relayarr-tree-of")
        val fetch = relayarr.apps.AppFetch(name, build, args.getOrNull(2), into, HttpClient(OkHttp),
            retryAfter = { error("couldn't make $name (the log says why)") }, checkTree = false)
        kotlinx.coroutines.runBlocking { fetch.fetch() }
        println(relayarr.apps.TreeHash.of(fetch.installed))
        relayarr.apps.AppFetch.deleteTree(into)
        return
    }
    // Its environment, and the settings file beside its data where there's one (relayarr.env: what Windows' Setup
    // found, as compose's .env is on Linux); the environment's own win.
    val given = EnvFile.withFile(System.getenv())
    // `relayarr reset-password`: a new password for the page's account, typed here, on the machine Relayarr runs on;
    // with --window, in a small window of its own (the Start menu's Relayarr › Reset password, on Windows).
    if (args.firstOrNull() == "reset-password") {
        val store = SettingsStore(Config(given).data)
        if ("--window" in args) {
            ResetWindow(store, address = ResetWindow.pageAddress(Config(given))).show()
            return
        }
        kotlin.system.exitProcess(ResetPassword(store).run(System.console(), System.out))
    }
    // Before anything is started or announced, and before a move from the service is taken as having worked.
    val env = Ports().settle(given)
    val windowsInstall = WindowsInstall(env, Config(env).data)
    windowsInstall.arrived()
    writable(Config(env).data)
    val http = HttpClient(OkHttp) {
        install(HttpTimeout) {
            connectTimeoutMillis = 10.seconds.inWholeMilliseconds
            // Inside Couchdog's 30 s for a read (spec §6.5).
            requestTimeoutMillis = 25.seconds.inWholeMilliseconds
        }
    }
    val data = Config(env).data
    // What's set on Relayarr's page, laid over its environment (the installer's findings, an older .env).
    val settings = SettingsStore(data)
    fun effective() = settings.get().asEnv(env)
    // The apps Relayarr runs itself: fetched from upstream's builds, run as its own children, each at its own address in
    // Relayarr's container with a key Relayarr made, set up as its own; which ones changes on its page, at once.
    val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Relayarr's own new releases, looked for once a day unless the page's setting or RELAYARR_RELEASE_CHECK says not.
    val releaseCheckOn = { settings.get().releaseCheck ?: (env["RELAYARR_RELEASE_CHECK"]?.trim()?.lowercase() !in setOf("off", "false", "no", "0")) }
    val releases = ReleaseCheck(http, ReleaseCheck.thisVersion, releaseCheckOn, env["RELAYARR_RELEASE_REPO"]?.trim()?.ifEmpty { null } ?: ReleaseCheck.REPO, code = ReleaseCheck.thisCode, listUrl = env["LAUNCHER_RELEASES"])
    // The launcher it runs under (relaunch: launcher/relaunch.sh in its container, relaunch.jar under Windows' starter
    // and a Mac's launch agent), through which it updates itself. Under the jar it stops when the launcher asks (its
    // input ends), or is gone.
    val launcher = relayarr.update.Launcher.fromEnv(env)
    relayarr.update.stopWithLauncher(env, jar = relayarr.apps.Manifest.windows || relayarr.apps.Manifest.mac)
    if (relayarr.apps.Manifest.mac && launcher != null) relayarr.update.keepMacAwake()
    val supervisor = Supervisor(background)
    val bare = Config(effective())
    // Fetching takes longer than a read: its own client, no overall limit, only one on waiting for bytes.
    val fetching = HttpClient(OkHttp) { install(HttpTimeout) { connectTimeoutMillis = 30.seconds.inWholeMilliseconds; socketTimeoutMillis = 60.seconds.inWholeMilliseconds } }
    lateinit var runtime: Runtime
    lateinit var own: OwnApps
    own = OwnApps(
        bare.run, data, fetching, supervisor, bare.python,
        writeSabnzbd = { folder -> prepareOwn(runtime.core.config, own, folder, library = !runtime.core.config.mac) },
        household = Runtime.householdOf(effective(), bare.run),
        address = env["RELAYARR_ADDRESS"]?.takeIf { it.isNotBlank() } ?: OwnApps.defaultAddress(relayarr.pairing.Forwarding.runningInContainer()),
        scope = background,
        trusted = { what -> launcher?.awaitTrusted(what) },
        sharedApps = env["RELAYARR_APPS_DIR"]?.trim()?.ifEmpty { null }?.let { java.nio.file.Path.of(it) },
        library = bare.media,
    )
    val tls = bare.httpsPort?.let { Tls(data) }
    lateinit var pairings: Pairings
    val forwarding = relayarr.pairing.Forwarding(bare.behindForwarding)
    val couchdogAddresses = relayarr.pairing.CouchdogAddresses(bare.couchdogAddresses, forwarding = forwarding)
    couchdogAddresses.warnings.forEach { log.warn(it) }
    pairings = Pairings(
        StateStore(data), { runtime.core.sources }, bare.adopts, certificateCheck = tls?.check,
        addresses = couchdogAddresses, mappingIgnored = bare.pathsIgnored != null,
    )
    // Events (spec §7): each stream's log, sent as it's written, and what's missed caught up from the apps' history.
    val eventsFolder = data.resolve("events")
    val eventLog = EventLog(eventsFolder)
    val delivery = Delivery(eventLog, background)
    pairings.onChange = delivery::sync
    delivery.sync(pairings.pairings)
    runtime = Runtime(http, own, { pairings }, eventLog, delivery, eventsFolder, background)
    // Couchdog says when once it's paired; unpaired, it looks for itself at night.
    val selfUpdate = relayarr.update.SelfUpdate(fetching, releases, launcher, paired = { pairings.pairings.isNotEmpty() }, looking = releaseCheckOn)
    try {
        kotlinx.coroutines.runBlocking { runtime.build(effective()) }
    } catch (e: java.nio.file.AccessDeniedException) {
        cantWrite("the media folder's ${e.file}", e, "Give the media folder (MEDIA_DIR) to this user, or set PUID and PGID to its owner.")
    }
    val connector = Connector(
        pairings, emptyList(), tls?.check,
        pairingPage = relayarr.server.Admin.PAIRING_PAGE,
        setupProblems = { source -> listOfNotNull(runtime.libraryProblem) + own.problemsFor(source.key) + runtime.core.setup.problemsFor(source.key) + runtime.core.catchUp.problemsFor(source.key) },
        needsSetup = { runtime.core.missing },
        streams = Streams(eventLog, delivery) { runtime.core.events },
        idempotency = Idempotency(data),
        liveSources = { runtime.core.sources },
        name = { runtime.core.config.name },
        notices = { listOfNotNull(releases.said(), windowsInstall.said()) },
        selfUpdate = selfUpdate,
    )
    val hookRoutes: Route.() -> Unit = {
        hookRoutes(pairings.hookSecret, { runtime.core.events }, mapOf("sonarr" to "shows", "radarr" to "films")) {
            listOfNotNull(runtime.core.sonarr?.let { "sonarr" to it }, runtime.core.radarr?.let { "radarr" to it }).toMap()
        }
    }
    val config = runtime.core.config
    // How it listens, and where it's published: said once at start, loudly where the two don't match.
    config.portsSaid().forEach { (warn, said) -> if (warn) log.warn(said) else log.info(said) }
    log.info("Relayarr {} ({}) with {}", pairings.instance, config.name, runtime.core.sources.joinToString { it.name }.ifEmpty { "no sources" })
    config.pathsIgnored?.let { log.warn(it) }
    if (config.retiredSetup) log.warn("RELAYARR_SETUP is no longer used: Relayarr sets up only the apps it installed, and adds what it needs to yours when you ask on its page")
    // Advertised on the network by mDNS (spec §5), as its name: again when the name changes.
    val ports = Advertise.portsOf(config)
    var advertised: Advertise? = null
    fun advertise(name: String) {
        if (!config.mdns) return
        advertised?.close()
        advertised = Advertise(name, ports, networks = { homeNetworks(config.host) }).also { it.start() }
    }
    background.launch { advertise(config.name) }
    releases.start(background)
    selfUpdate.start(background)
    // Until the account exists, making it needs the one-time setup code: the installer's, or one made here, and the
    // link with it said in the log at every start.
    val setupCode = relayarr.server.SetupCode(data, env["RELAYARR_SETUP_CODE"])
    if (settings.get().account == null) {
        log.info("Relayarr isn't set up yet. To set it up, open http://<this machine>:{}/welcome?code={}", config.port, setupCode.code)
    } else {
        setupCode.used()
    }
    val couchdogHere = relayarr.pairing.CouchdogHere(http)
    val contained = relayarr.pairing.Forwarding.runningInContainer()
    val admin = Admin(
        settings, connector, own, env, http, runtime = { runtime.core },
        platform = if (config.windows) Admin.Platform.WINDOWS else if (config.mac) Admin.Platform.MAC
        else if (relayarr.update.installedByCommand()) Admin.Platform.LINUX_COMMAND else Admin.Platform.CONTAINER,
        setupCode = setupCode,
        retry = runtime::retry,
        recheck = runtime::recheck,
        lastFailure = { runtime.lastFailure },
        libraryProblem = { runtime.libraryProblem },
        release = { releases.newer },
        releaseCheckOn = releaseCheckOn,
        updatesItself = selfUpdate.canUpdateItself,
        aboutInstall = { windowsInstall.onPage() },
        // In a container, 127.0.0.1 and its addresses are the container's own.
        couchdogHere = { host ->
            if (contained || forwarding.behindProxy || !relayarr.pairing.CouchdogHere.isThisComputer(host)) null else couchdogHere.look()
        },
        homeAddress = { if (contained) null else homeNetworks(config.host).firstOrNull()?.firstOrNull()?.hostAddress },
    )
    // A change on the page (or by reset-password, beside it): a new core, and the name advertised as it now is.
    settings.onChange = {
        background.launch {
            val before = runtime.core.config.name
            runtime.rebuild(effective())
            if (runtime.core.config.name != before) advertise(runtime.core.config.name)
            admin.applyWaiting()
            releases.settingsChanged()
        }
    }

    embeddedServer(
        Netty,
        environment = applicationEnvironment { this.log = LoggerFactory.getLogger("relayarr.http") },
        configure = { listeners(config, tls) },
    ) {
        serve(admin, connector, hookRoutes)
        // Relayarr's own apps fetched (the first time) and started; stopped with it.
        own.start()
        java.lang.Runtime.getRuntime().addShutdownHook(Thread {
            kotlinx.coroutines.runBlocking { supervisor.stopAll() }
            log.info("Relayarr stopped cleanly")
        })
        // The apps set up as they come up, on every start, while the protocol already answers.
        runtime.whenSetUp = { app -> admin.applyWaiting(app) }
        runtime.start()
        if (config.mac) launch(Dispatchers.IO) { runtime.watchLibrary() }
        launch { admin.applyWaiting() }
        launch {
            while (true) {
                if (relayarr.apps.Manifest.mac && launcher != null) relayarr.update.startMacLogAfresh(data)
                delay(PRUNE_EVERY)
                eventLog.prune()
            }
        }
        // A new code shows (and is logged) as the last one expires, whether or not anyone looks at the page; and the
        // settings read again should reset-password have written them beside the running Relayarr.
        launch {
            while (true) {
                pairings.currentCode()
                settings.get()
                delay(CODE_LOOK)
            }
        }
    }.start(wait = true)
}

private val CODE_LOOK = 15.seconds
private val PRUNE_EVERY = 1.hours

/**
 * Where Sonarr or Radarr tells Relayarr what happens: one Relayarr runs, in its container; the household's, at
 * `RELAYARR_HOOKS_URL`, or, beside apps Relayarr runs, at the address other containers reach it by.
 */
internal class Hooks(private val config: Config, private val own: OwnApps, private val secret: String) {
    fun of(app: OwnApp): HookTarget? {
        val url = when {
            own.runs(app) -> "http://127.0.0.1:${config.port}/hooks"
            config.hooksUrl != null -> config.hooksUrl
            own.chosen.isNotEmpty() -> "http://${own.address}:${config.port}/hooks"
            else -> null
        }
        return url?.let { HookTarget(it, secret) }
    }
}

/** The profile pickers for what Relayarr adds to Sonarr ([shows]) and Radarr ([films]), shared by setup and the adds. */
/**
 * Where Relayarr listens: its page over plain HTTP, Couchdog's HTTPS, and each app's own pages on a port of its own (its
 * own origin), over HTTPS too while HTTPS is on.
 */
internal fun io.ktor.server.engine.ApplicationEngine.Configuration.listeners(config: Config, tls: Tls?) {
    connector { port = config.port; host = config.host }
    val httpsPort = config.httpsPort
    // Each connector its own copy of the password: one that's read is cleared, which would leave the next none.
    if (tls != null && httpsPort != null) {
        sslConnector(tls.keyStore, Tls.ALIAS, { tls.password.copyOf() }, { tls.password.copyOf() }) { port = httpsPort; host = config.host }
    }
    for (appPort in config.appPorts.values) connector { port = appPort; host = config.host }
    if (tls != null) {
        for (appPort in config.appHttpsPorts.values) sslConnector(tls.keyStore, Tls.ALIAS, { tls.password.copyOf() }, { tls.password.copyOf() }) { port = appPort; host = config.host }
    }
}

/** What Relayarr answers: the apps' own ports first (every request there is the app's), then the protocol and its page. */
internal fun io.ktor.server.application.Application.serve(admin: relayarr.server.Admin, connector: Connector, more: Route.() -> Unit = {}) {
    with(admin) { appPorts() }
    connector(connector, page = false) {
        more()
        with(admin) { routes() }
    }
}

data class AddProfiles(val shows: relayarr.arr.AddProfile?, val films: relayarr.arr.AddProfile?)

/**
 * Each app's recipe, for the apps it has. What one app is given of another is where that one reaches it: in
 * Relayarr's container between apps Relayarr runs, at its address when one is the household's ([OwnApps.handedUrl]).
 */
internal fun recipes(config: Config, http: HttpClient, sonarr: ApiClient?, radarr: ApiClient?, hooks: Hooks, own: OwnApps, profiles: AddProfiles = AddProfiles(null, null)): List<Recipe> = buildList {
    fun sabFor(arr: OwnApp) = config.sabnzbd?.let {
        if (own.runs(OwnApp.SABNZBD)) SabTarget(java.net.URI(own.handedUrl(OwnApp.SABNZBD, arr)).host, OwnApp.SABNZBD.port, false, it.apiKey)
        else SabTarget(it.host, it.port, it.https, it.apiKey)
    }
    val secrets = Secrets(config.data)
    // An app Relayarr runs signs in first (ArrSignIn; SABnzbd's is in its ini).
    fun ownOrNot(app: OwnApp, recipe: Recipe, needs: List<OwnApp> = emptyList(), client: ApiClient? = null) = if (own.runs(app)) {
        val signIn = client?.let { ArrSignIn(it, if (app == OwnApp.PROWLARR) "v1" else "v3", OwnApps.USERNAME, own.password(app), secrets) }
        own.once(app, recipe, needs, signIn)
    } else {
        recipe
    }
    // Sonarr and Radarr add SABnzbd as their download client, which they test as they add it: Relayarr's waits until it answers.
    sonarr?.let { add(ownOrNot(OwnApp.SONARR, ArrRecipe(it, films = false, config.tvFolder, config.join(config.recycleFolder, "tv"), sabFor(OwnApp.SONARR), own.runs(OwnApp.SONARR), config.avoidOpus, secrets, hooks.of(OwnApp.SONARR), profiles.shows), needs = listOf(OwnApp.SABNZBD), client = it)) }
    radarr?.let { add(ownOrNot(OwnApp.RADARR, ArrRecipe(it, films = true, config.moviesFolder, config.join(config.recycleFolder, "movies"), sabFor(OwnApp.RADARR), own.runs(OwnApp.RADARR), config.avoidOpus, secrets, hooks.of(OwnApp.RADARR), profiles.films), needs = listOf(OwnApp.SABNZBD), client = it)) }
    config.prowlarr?.let { prowlarr ->
        // Each side given the other where it reaches it: Prowlarr the app's address, the app Prowlarr's.
        fun urlOf(app: OwnApp, given: String, from: OwnApp) = if (own.runs(app)) own.handedUrl(app, from) else given
        val apps = listOfNotNull(
            config.sonarr?.let { PushedTo("Sonarr", urlOf(OwnApp.SONARR, it.url, OwnApp.PROWLARR), it.apiKey, urlOf(OwnApp.PROWLARR, prowlarr.url, OwnApp.SONARR), theirs = !own.runs(OwnApp.SONARR)) },
            config.radarr?.let { PushedTo("Radarr", urlOf(OwnApp.RADARR, it.url, OwnApp.PROWLARR), it.apiKey, urlOf(OwnApp.PROWLARR, prowlarr.url, OwnApp.RADARR), theirs = !own.runs(OwnApp.RADARR)) },
        )
        val client = ApiClient(http, "Prowlarr", prowlarr.url, prowlarr.apiKey)
        add(ownOrNot(OwnApp.PROWLARR, needs = listOf(OwnApp.SONARR, OwnApp.RADARR), recipe = ProwlarrRecipe(client, prowlarr.url, apps, config.indexers, own.runs(OwnApp.PROWLARR), secrets), client = client))
    }
    // SABnzbd is set up only where Relayarr installed it: the household's is theirs alone.
    if (own.runs(OwnApp.SABNZBD)) {
        // Its settings file, where Relayarr runs it: put back by starting it again, the file written before it starts.
        val file = if (own.runs(OwnApp.SABNZBD)) {
            SabnzbdSettingsFile(own.sabnzbdIni, sabnzbdFileOf(config, own)) {
                SetUpRecord.of(config.data).askRepair(Prepare.APP)
                own.restartAndWait(OwnApp.SABNZBD)
            }
        } else {
            null
        }
        config.sabnzbd?.let { add(ownOrNot(OwnApp.SABNZBD, SabnzbdRecipe(ApiClient(http, "SABnzbd", it.url, ""), it.apiKey, config.usenet, secrets, file))) }
    }
}

/**
 * What the household still has to give Relayarr, in words for its sources' health: only where the apps are its own.
 * Given in its install settings for now (`USENET_*`, `INDEXER*`); Couchdog never asks for them.
 */
internal fun stillMissing(config: Config, own: OwnApps): List<String> {
    val provider = config.sabnzbd != null && config.usenet == null && own.runs(OwnApp.SABNZBD)
    val indexer = config.prowlarr != null && config.indexers.isEmpty() && own.runs(OwnApp.PROWLARR)
    // One plain line, whatever's missing (Couchdog shows it as the source's own words); and an app found whose key
    // couldn't be read.
    return config.keyless.filter { it !in own.chosen }.map { "Give ${it.title}'s API key on Relayarr's page, under Apps." } + listOfNotNull(
        when {
            provider && indexer -> "Add an indexer and a Usenet provider on Relayarr's page."
            provider -> "Add a Usenet provider on Relayarr's page."
            indexer -> "Add an indexer on Relayarr's page."
            else -> null
        },
    )
}

/**
 * The settings of the apps Relayarr runs itself, as if given: each at its address in Relayarr's container with the key
 * Relayarr made. An app also given in the environment (its `_URL`) can't be both: Relayarr says so and stops.
 */
internal fun ownSettings(env: Map<String, String>, own: OwnApps): Map<String, String> = buildMap {
    for (app in own.chosen) {
        val prefix = app.name
        require(env["${prefix}_URL"].isNullOrBlank()) { "${app.title} is in RELAYARR_RUN and has ${prefix}_URL too: choose one" }
        put("${prefix}_URL", app.url)
        put("${prefix}_API_KEY", own.key(app))
    }
    if (own.runs(OwnApp.SABNZBD)) put("SABNZBD_NZB_KEY", own.sabnzbdNzbKey)
}

/**
 * Before Relayarr's own apps start: the library's folders on its disk, and SABnzbd's settings file in [sabnzbdFolder]
 * (its own data folder) when it's one of them. Without [library], only that file (a Mac's, [relayarr.setup.MacLibrary]).
 */
internal fun prepareOwn(config: Config, own: OwnApps, sabnzbdFolder: java.nio.file.Path?, library: Boolean = true) {
    val usenet = config.usenetFolder
    val sabnzbd = if (sabnzbdFolder != null && own.runs(OwnApp.SABNZBD)) sabnzbdFileOf(config, own) else null
    Prepare(
        media = config.media,
        appMedia = config.appMedia,
        folders = if (!library) emptyList() else listOf(config.tvFolder, config.moviesFolder, config.join(usenet, "incomplete"), config.join(usenet, "complete"), config.join(config.recycleFolder, "tv"), config.join(config.recycleFolder, "movies")),
        sabnzbdConfig = sabnzbdFolder,
        sabnzbd = sabnzbd,
        uid = config.puid,
        gid = config.pgid,
        record = SetUpRecord.of(config.data),
    ).run()
}

/** What Relayarr writes in the settings file of the SABnzbd it runs. */
internal fun sabnzbdFileOf(config: Config, own: OwnApps): SabnzbdFile {
    val usenet = config.usenetFolder
    // Reached by name from the household's apps too, when it listens beyond Relayarr's container.
    val hosts = listOf("127.0.0.1", "localhost") + listOfNotNull(own.address.takeIf { OwnApp.SABNZBD in own.outside })
    return SabnzbdFile(own.key(OwnApp.SABNZBD), own.sabnzbdNzbKey, hosts, config.join(usenet, "incomplete"), config.join(usenet, "complete"), OwnApps.USERNAME, own.password(OwnApp.SABNZBD))
}

/** Relayarr's data folder, written to once at start: when it can't be, it says plainly which user it runs as, and stops. */
private fun writable(folder: java.nio.file.Path) {
    try {
        java.nio.file.Files.createDirectories(folder)
        val probe = java.nio.file.Files.createTempFile(folder, ".write", ".probe")
        java.nio.file.Files.delete(probe)
    } catch (e: java.io.IOException) {
        cantWrite("its data folder $folder", e, "Give that folder to this user, or set PUID and PGID to its owner.")
    }
}

/** Said plainly, with the user Relayarr runs as, and Relayarr stops. */
private fun cantWrite(what: String, e: Exception, fix: String): Nothing {
    val who = runCatching { ProcessBuilder("id").start().inputStream.bufferedReader().readText().trim() }.getOrDefault(System.getProperty("user.name"))
    System.err.println("Relayarr can't write $what as $who (${e.message}). $fix")
    kotlin.system.exitProcess(1)
}
