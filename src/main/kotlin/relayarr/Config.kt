package relayarr

import relayarr.setup.Indexer
import relayarr.setup.Usenet
import relayarr.source.PathMap
import java.net.URI
import java.nio.file.Path

/** One of the apps: where it is, and its API key. */
data class App(val url: String, val apiKey: String) {
    val host: String get() = URI(url).host
    val port: Int get() = URI(url).let { if (it.port > 0) it.port else if (it.scheme == "https") HTTPS else HTTP }
    val https: Boolean get() = url.startsWith("https://")

    private companion object {
        const val HTTP = 80
        const val HTTPS = 443
    }
}

/**
 * Relayarr's settings, from its environment (the README's table has each):
 * - `RELAYARR_DATA`, `RELAYARR_PORT`, `RELAYARR_HTTPS_PORT`, `RELAYARR_PATHS`, `RELAYARR_ADOPTS`,
 *   `RELAYARR_COUCHDOG_ADDRESSES`, `RELAYARR_BEHIND_FORWARDING`: the adapter itself.
 * - `SONARR_URL` and `SONARR_API_KEY`, likewise `RADARR_`, `PROWLARR_`, `SABNZBD_` (with `SABNZBD_NZB_KEY`): the apps,
 *   each only when it's there. Their addresses are also where they reach each other, on one network.
 * - `RELAYARR_SONARR_PROFILE`, `RELAYARR_RADARR_PROFILE`: the
 *   household's profile for what Relayarr adds to their apps; `RELAYARR_TV_FOLDER`, `RELAYARR_MOVIES_FOLDER`,
 *   `RELAYARR_RECYCLE_FOLDER`, `RELAYARR_USENET_FOLDER`: where, in the apps.
 * - `USENET_HOST` (and `_PORT`, `_SSL`, `_USERNAME`, `_PASSWORD`, `_CONNECTIONS`), `INDEXER`, `INDEXER_API_KEY`,
 *   `INDEXER_URL`: the household's Usenet provider and indexer, asked of it, never signed up for.
 * - For `prepare`: `RELAYARR_SABNZBD_CONFIG` (SABnzbd's config folder, as mounted here), `RELAYARR_MEDIA` (the media
 *   folder, as mounted here: where the apps' `/data` is), `PUID` and `PGID`.
 */
class Config(env: Map<String, String>) {
    /** Its data folder (`RELAYARR_DATA`): on Windows `%LOCALAPPDATA%\Relayarr` by default, as Setup has it. */
    val data: Path = Path.of(
        env["RELAYARR_DATA"]?.takeIf { it.isNotBlank() }
            ?: if (relayarr.apps.Manifest.windows) "${System.getenv("LOCALAPPDATA") ?: "${System.getProperty("user.home")}\\AppData\\Local"}\\Relayarr" else "data",
    )
    val port: Int = env["RELAYARR_PORT"]?.toInt() ?: DEFAULT_PORT

    /** The address it listens on (`RELAYARR_HOST`): every one by default; `127.0.0.1` for this machine alone. */
    val host: String = env["RELAYARR_HOST"]?.takeIf { it.isNotBlank() } ?: "0.0.0.0"
    /**
     * Where Couchdog reaches it over HTTPS (`RELAYARR_HTTPS_PORT`): 8790 by default (spec §5), with a certificate of
     * its own whose check pairing shows; `off` for none. Couchdog on another machine pairs only over HTTPS; its own
     * page, and a Couchdog on the same machine or its containers' network, use plain HTTP on [port].
     */
    val httpsPort: Int? = if (env["RELAYARR_HTTPS"]?.trim()?.lowercase() in OFF) null else when (val given = env["RELAYARR_HTTPS_PORT"]?.trim()?.lowercase()) {
        null, "" -> DEFAULT_HTTPS_PORT
        in OFF -> null
        else -> given.toIntOrNull() ?: error("RELAYARR_HTTPS_PORT: \"$given\" isn't a port (RELAYARR_HTTPS=off turns HTTPS off)")
    }

    /**
     * Where the apps' own pages open through Relayarr, each on a port of its own so each is its own origin
     * ([relayarr.server.AppProxy]): from `RELAYARR_APPS_PORT` (8791 by default) Sonarr, Radarr, Prowlarr and SABnzbd in
     * turn, over plain HTTP; `off` for none.
     */
    val appPorts: Map<relayarr.apps.OwnApp, Int> = portsFrom(env["RELAYARR_APPS_PORT"], DEFAULT_APPS_PORT, "RELAYARR_APPS_PORT")

    /** The same over HTTPS, while HTTPS is on: from `RELAYARR_APPS_HTTPS_PORT` (8795 by default); `off` for none. */
    val appHttpsPorts: Map<relayarr.apps.OwnApp, Int> = if (httpsPort == null) emptyMap() else portsFrom(env["RELAYARR_APPS_HTTPS_PORT"], DEFAULT_APPS_HTTPS_PORT, "RELAYARR_APPS_HTTPS_PORT")

    /** Where compose publishes the apps' ports (`RELAYARR_PUBLISH_APPS`, `RELAYARR_PUBLISH_APPS_HTTPS`: `8791-8794:8791-8794`). */
    val publishApps: String? = env["RELAYARR_PUBLISH_APPS"]?.takeIf { it.isNotBlank() }
    val publishAppsHttps: String? = env["RELAYARR_PUBLISH_APPS_HTTPS"]?.takeIf { it.isNotBlank() }

    /** Each app's port as a browser reaches it: as published on this machine, else the one it listens on. */
    val appPortsPublished: Map<relayarr.apps.OwnApp, Int> get() = published(appPorts, publishApps)
    val appHttpsPortsPublished: Map<relayarr.apps.OwnApp, Int> get() = published(appHttpsPorts, publishAppsHttps)

    private fun published(ports: Map<relayarr.apps.OwnApp, Int>, mapping: String?): Map<relayarr.apps.OwnApp, Int> {
        val host = rangeStartOf(mapping, host = true) ?: return ports
        val first = ports.values.minOrNull() ?: return ports
        return ports.mapValues { (_, p) -> host + (p - first) }
    }

    /** Where compose publishes each port (`RELAYARR_PUBLISH`, `RELAYARR_PUBLISH_HTTPS`), as given: null when not. */
    val publish: String? = env["RELAYARR_PUBLISH"]?.takeIf { it.isNotBlank() }
    val publishHttps: String? = env["RELAYARR_PUBLISH_HTTPS"]?.takeIf { it.isNotBlank() }

    /** The HTTPS address's port on this machine, as published (else its own): null when HTTPS is off. */
    val httpsPublishedPort: Int? get() = httpsPort?.let { hostPortOf(publishHttps) ?: it }

    /**
     * How it listens, in words for its log at start: each port and where it's published, the address the Connect page
     * gives Couchdog, and warnings where the published port isn't the one it listens on (pairing would fail unexplained).
     */
    fun portsSaid(): List<Pair<Boolean, String>> = buildList {
        add(false to "Relayarr's page: plain HTTP on port $port${hostPortOf(publish)?.let { " (published on this machine as $it)" } ?: ""}")
        if (appPorts.isNotEmpty() || appHttpsPorts.isNotEmpty()) {
            val ports = { m: Map<relayarr.apps.OwnApp, Int> -> m.entries.joinToString { "${it.key.title} ${it.value}" } }
            add(false to "The apps' own pages, opened from Relayarr's page: ${ports(appPorts).ifEmpty { "none" }} over plain HTTP${if (appHttpsPorts.isNotEmpty()) "; ${ports(appHttpsPorts)} over HTTPS" else ""}")
        }
        val https = httpsPort
        if (https == null) {
            add(false to "HTTPS is off: only a Couchdog on this same machine (or its containers' network) can pair, over plain HTTP")
        } else {
            add(false to "Couchdog: HTTPS on port $https${hostPortOf(publishHttps)?.let { " (published on this machine as $it)" } ?: ""}; the Connect page gives https://<this machine>:$httpsPublishedPort")
            containerPortOf(publishHttps)?.takeIf { it != https }?.let {
                add(true to "RELAYARR_PUBLISH_HTTPS publishes container port $it, but HTTPS listens on $https: Couchdog on another machine can't reach it. Set RELAYARR_PUBLISH_HTTPS to <port>:$https, or leave it unset.")
            }
        }
        for ((name, mapping, ports) in listOf(Triple("RELAYARR_PUBLISH_APPS", publishApps, appPorts), Triple("RELAYARR_PUBLISH_APPS_HTTPS", publishAppsHttps, appHttpsPorts))) {
            val first = ports.values.minOrNull() ?: continue
            rangeStartOf(mapping, host = false)?.takeIf { it != first }?.let {
                add(true to "$name publishes container ports from $it, but the apps' pages listen from $first: set it to <ports>:$first-${first + ports.size - 1}, or move RELAYARR_APPS_PORT and it together.")
            }
        }
        containerPortOf(publish)?.takeIf { it != port }?.let {
            add(true to "RELAYARR_PUBLISH publishes container port $it, but Relayarr's page listens on $port: set RELAYARR_PUBLISH to <port>:$port.")
        }
    }
    val sonarr: App? = app(env, "SONARR")
    val radarr: App? = app(env, "RADARR")
    val prowlarr: App? = app(env, "PROWLARR")
    val sabnzbd: App? = app(env, "SABNZBD")
    val sabnzbdNzbKey: String? = env["SABNZBD_NZB_KEY"]?.takeIf { it.isNotBlank() }
    private val pathsRead = PathMap.read(env["RELAYARR_PATHS"])
    val paths: PathMap = pathsRead.map

    /** Why `RELAYARR_PATHS` was ignored, when it was a bad value: said on Relayarr's page and in its log, never stopping it. */
    val pathsIgnored: String? = pathsRead.ignored
    val adopts: Map<String, String> = pairs(env["RELAYARR_ADOPTS"], "RELAYARR_ADOPTS")

    /**
     * Couchdog addresses a pairing may name besides the one its request came from (`RELAYARR_COUCHDOG_ADDRESSES`, spec
     * §5): each a whole scheme, host and port, separated by commas. None by default.
     */
    val couchdogAddresses: List<String> = relayarr.pairing.CouchdogAddresses.parse(env[relayarr.pairing.CouchdogAddresses.SETTING])
        // Each one checked now: one that isn't a whole address stops Relayarr at start, naming it.
        .also { relayarr.pairing.CouchdogAddresses(it) }

    /**
     * Whether requests reach it through forwarding (`RELAYARR_BEHIND_FORWARDING`, spec §5): `on` (behind a reverse
     * proxy), `off`, or unset: in a container, what comes from its default gateway.
     */
    val behindForwarding: relayarr.pairing.Forwarding.Mode = relayarr.pairing.Forwarding.parse(env[relayarr.pairing.Forwarding.SETTING])

    /** Set by an older Relayarr's install (`RELAYARR_SETUP`), no longer read: the apps Relayarr installed are its own, and only they. */
    val retiredSetup: Boolean = !env["RELAYARR_SETUP"].isNullOrBlank()

    /** The apps Relayarr runs itself (`RELAYARR_RUN`: sonarr, radarr, prowlarr, sabnzbd, or all). */
    val run: Set<relayarr.apps.OwnApp> = relayarr.apps.OwnApp.parse(env["RELAYARR_RUN"])

    /** The Python SABnzbd runs on, when Relayarr runs it (its image's own, with SABnzbd's requirements). */
    val python: String = env["RELAYARR_PYTHON"]?.takeIf { it.isNotBlank() } ?: "python3"

    /** Where Sonarr and Radarr reach Relayarr's webhooks (`http://relayarr:8789/hooks` in the compose file); none without. */
    val hooksUrl: String? = env["RELAYARR_HOOKS_URL"]?.takeIf { it.isNotBlank() }?.trimEnd('/')

    /**
     * Whether Relayarr's own profile turns down Opus audio, which some TV devices can't play (`RELAYARR_AVOID_OPUS`): in
     * the apps that are Relayarr's own alone, as the household's keep their own profiles.
     */
    val avoidOpus: Boolean = env["RELAYARR_AVOID_OPUS"]?.takeIf { it.isNotBlank() }?.toBooleanStrict() ?: false

    /**
     * The household's quality profile, by name, that the shows (`RELAYARR_SONARR_PROFILE`) and films
     * (`RELAYARR_RADARR_PROFILE`) Relayarr adds to their own Sonarr and Radarr get: unset, the one most of their titles
     * use ([relayarr.arr.AddProfile]). Its page's choice wins.
     */
    val sonarrProfile: String? = env[PROFILE_SETTING.getValue("SONARR")]?.trim()?.takeIf { it.isNotEmpty() }
    val radarrProfile: String? = env[PROFILE_SETTING.getValue("RADARR")]?.trim()?.takeIf { it.isNotEmpty() }

    /** Which of their own Sonarr's and Radarr's folders new titles go in, as the app writes it: its first when unset. */
    val sonarrFolder: String? = env[FOLDER_SETTING.getValue("SONARR")]?.trim()?.takeIf { it.isNotEmpty() }
    val radarrFolder: String? = env[FOLDER_SETTING.getValue("RADARR")]?.trim()?.takeIf { it.isNotEmpty() }

    /** Whether Relayarr runs on Windows, where the apps' paths are Windows' own (`RELAYARR_WINDOWS` says so in tests). */
    val windows: Boolean = env["RELAYARR_WINDOWS"]?.isNotBlank() == true || relayarr.apps.Manifest.windows

    /** Whether Relayarr runs on a Mac (`RELAYARR_MAC` says so in tests). */
    val mac: Boolean = env["RELAYARR_MAC"]?.isNotBlank() == true || relayarr.apps.Manifest.mac

    /**
     * The library's folder as the apps see it: `/data` in the container (the media folder's mount); on Windows and a Mac
     * the media folder itself, as the apps run beside Relayarr on the same disks (`RELAYARR_MEDIA`; by default `C:\Media`,
     * and on a Mac `Media` in the home folder of whoever runs it).
     */
    val appMedia: String = env["RELAYARR_APP_MEDIA"]?.takeIf { it.isNotBlank() }
        ?: if (windows) (env["RELAYARR_MEDIA"]?.takeIf { it.isNotBlank() } ?: DEFAULT_WINDOWS_MEDIA).replace('/', '\\').trimEnd('\\')
        else if (mac) macMedia(env) else "/data"

    /** [child] in the apps' folder [base], as the apps write paths (`\` on Windows). */
    fun join(base: String, child: String): String = if (windows) base.trimEnd('\\', '/') + "\\" + child else base.trimEnd('/') + "/" + child

    val tvFolder: String = env["RELAYARR_TV_FOLDER"]?.takeIf { it.isNotBlank() } ?: join(appMedia, "tv")
    val moviesFolder: String = env["RELAYARR_MOVIES_FOLDER"]?.takeIf { it.isNotBlank() } ?: join(appMedia, "movies")

    /**
     * The folder downloads were given (`RELAYARR_DOWNLOADS_FOLDER`), as its installers do, with one for movies and one for
     * shows, each on any drive: deleted files are then kept beside each. Without it, as in installs from before, all of it is
     * in the one library folder.
     */
    private val downloads: String? = env["RELAYARR_DOWNLOADS_FOLDER"]?.takeIf { it.isNotBlank() }

    /** [name] beside [folder], on its drive; in it, where it's a whole share (`\\nas\movies`), with nothing beside it. */
    private fun beside(folder: String, name: String): String {
        val end = folder.trimEnd('/', '\\')
        if (WHOLE_SHARE.matches(end)) return join(end, name)
        return join(end.substring(0, end.indexOfLast { it == '/' || it == '\\' }.coerceAtLeast(0)), name)
    }

    val usenetFolder: String = env["RELAYARR_USENET_FOLDER"]?.takeIf { it.isNotBlank() } ?: downloads ?: join(appMedia, "usenet")

    /** Where Sonarr's deleted files are kept, and Radarr's: each on its titles' own drive, so nothing is copied to another. */
    val tvRecycle: String = recycle(tvFolder, "tv", env)
    val moviesRecycle: String = recycle(moviesFolder, "movies", env)
    private fun recycle(folder: String, kind: String, env: Map<String, String>): String =
        join(env["RELAYARR_RECYCLE_FOLDER"]?.takeIf { it.isNotBlank() } ?: if (downloads != null) beside(folder, RECYCLE) else join(appMedia, "recycle"), kind)

    /** Whether its container is started again whenever it ends, as compose.yaml says beside that policy; Docker's, as Podman won't start one whose folder is missing. */
    val startsAgain: Boolean = env["RELAYARR_STARTS_AGAIN"] == "true" && java.nio.file.Files.exists(Path.of("/.dockerenv"))

    /** What's made in each folder, for the app that uses it: what's away with one drive is known from what's away with another. */
    val places: List<Place> get() = listOf(
        Place(Place.Of.MOVIES, here(moviesFolder), listOf(here(moviesRecycle))),
        Place(Place.Of.SHOWS, here(tvFolder), listOf(here(tvRecycle))),
        Place(Place.Of.DOWNLOADS, here(usenetFolder), listOf("incomplete", "complete").map { here(join(usenetFolder, it)) }),
    )

    /** A folder Relayarr's apps save in, and the others ([with]) made with it. */
    data class Place(val of: Of, val folder: Path, val with: List<Path>) {
        /** Each with the source it's for alone: both use the downloads. */
        enum class Of(val source: String?) { MOVIES("films"), SHOWS("shows"), DOWNLOADS(null) }
    }

    /** [folder], as the apps write it, as Relayarr does: the same but where the library folder is mounted elsewhere for it. */
    fun here(folder: String): Path {
        val inMedia = runCatching { Path.of(appMedia).relativize(Path.of(folder)) }.getOrNull()?.takeIf { !it.startsWith("..") && it.toString().isNotEmpty() }
        return inMedia?.let { media.resolve(it.toString()) } ?: Path.of(folder)
    }

    val usenet: Usenet? = env["USENET_HOST"]?.takeIf { it.isNotBlank() }?.let { host ->
        Usenet(
            host = host,
            port = env["USENET_PORT"]?.takeIf { it.isNotBlank() }?.toInt() ?: Usenet.DEFAULT_PORT,
            ssl = env["USENET_SSL"]?.takeIf { it.isNotBlank() }?.toBooleanStrict() ?: true,
            username = env["USENET_USERNAME"]?.takeIf { it.isNotBlank() },
            password = env["USENET_PASSWORD"]?.takeIf { it.isNotBlank() },
            connections = env["USENET_CONNECTIONS"]?.takeIf { it.isNotBlank() }?.toInt() ?: Usenet.DEFAULT_CONNECTIONS,
        )
    }
    /** The household's indexers: those set on Relayarr's page (`RELAYARR_INDEXERS`), else `INDEXER` and its key. */
    val indexers: List<Indexer> = env["RELAYARR_INDEXERS"]?.takeIf { it.isNotBlank() }?.let { json ->
        relayarr.protocol.ProtocolJson.decodeFromString(kotlinx.serialization.builtins.ListSerializer(relayarr.settings.IndexerSettings.serializer()), json)
            .map { Indexer(it.name, it.apiKey, it.url?.takeIf { u -> u.isNotBlank() }) }
    } ?: listOfNotNull(env["INDEXER"]?.takeIf { it.isNotBlank() }?.let { name ->
        Indexer(
            name = name,
            apiKey = env["INDEXER_API_KEY"]?.takeIf { it.isNotBlank() } ?: error("INDEXER is set without INDEXER_API_KEY"),
            url = env["INDEXER_URL"]?.takeIf { it.isNotBlank() },
        )
    })

    /** Its name, as Couchdog shows it (`RELAYARR_NAME`, at most 40 characters): "Relayarr" by default. */
    val name: String = env["RELAYARR_NAME"]?.trim()?.takeIf { it.isNotEmpty() }?.take(relayarr.settings.Settings.NAME_MAX) ?: "Relayarr"

    /** Whether it advertises itself by mDNS (`RELAYARR_MDNS`, on by default). */
    val mdns: Boolean = env["RELAYARR_MDNS"]?.takeIf { it.isNotBlank() }?.toBooleanStrict() ?: true

    val sabnzbdConfig: Path = Path.of(env["RELAYARR_SABNZBD_CONFIG"] ?: "/sabnzbd")
    val media: Path = Path.of(env["RELAYARR_MEDIA"]?.takeIf { it.isNotBlank() } ?: if (windows) DEFAULT_WINDOWS_MEDIA else if (mac) macMedia(env) else "/data")

    /** Whom what it makes for the apps is given to; null on a Mac, where it all runs as one person, whose it already is. */
    val puid: Int? = if (mac) null else env["PUID"]?.takeIf { it.isNotBlank() }?.toInt() ?: DEFAULT_ID
    val pgid: Int? = if (mac) null else env["PGID"]?.takeIf { it.isNotBlank() }?.toInt() ?: DEFAULT_ID

    /** The apps given by their address without a key (found, but whose key couldn't be read): not used until it's given. */
    val keyless: List<relayarr.apps.OwnApp> = relayarr.apps.OwnApp.entries.filter { a ->
        !env["${a.name}_URL"].isNullOrBlank() && env["${a.name}_API_KEY"].isNullOrBlank()
    }

    private fun app(env: Map<String, String>, name: String): App? {
        val url = env["${name}_URL"]?.takeIf { it.isNotBlank() } ?: return null
        val key = env["${name}_API_KEY"]?.takeIf { it.isNotBlank() } ?: return null
        return App(url.trimEnd('/'), key)
    }

    private fun pairs(text: String?, name: String): Map<String, String> = text.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
        .associate { pair -> pair.split('=', limit = 2).let { require(it.size == 2) { "$name: \"$pair\" isn't key=id" }; it[0] to it[1] } }

    companion object {
        const val DEFAULT_PORT = 8789
        const val DEFAULT_HTTPS_PORT = 8790
        const val DEFAULT_APPS_PORT = 8791
        const val DEFAULT_APPS_HTTPS_PORT = 8795

        /** The apps' ports from [given] (the first one; `off` for none), one after another in the apps' order. */
        private fun portsFrom(given: String?, default: Int, name: String): Map<relayarr.apps.OwnApp, Int> {
            val first = when (val g = given?.trim()?.lowercase()) {
                null, "" -> default
                in OFF -> return emptyMap()
                else -> g.toIntOrNull()?.takeIf { it in 1..(MAX_PORT - relayarr.apps.OwnApp.entries.size + 1) } ?: error("$name: \"$given\" isn't a port (off for none)")
            }
            return relayarr.apps.OwnApp.entries.withIndex().associate { (i, app) -> app to first + i }
        }
        private const val MAX_PORT = 65535
        /** Named for Relayarr, as it's beside the person's own folders. */
        const val RECYCLE = "Relayarr deleted files"
        private val WHOLE_SHARE = Regex("""[\\/]{2}[^\\/]+[\\/][^\\/]+""")
        const val DEFAULT_WINDOWS_MEDIA = "C:\\Media"
        /** A Mac's library folder: the one given, else `Media` in the home folder, where Couchdog's own is by default. One that isn't
         * a whole path would be a folder in Relayarr's own program, which an update or an uninstall deletes. */
        private fun macMedia(env: Map<String, String>): String =
            env["RELAYARR_MEDIA"]?.takeIf { it.isNotBlank() }?.let { given ->
                require(given.startsWith("/")) { "RELAYARR_MEDIA: \"$given\" isn't a whole path (such as ${System.getProperty("user.home")}/Media)" }
                given.trimEnd('/').ifEmpty { "/" }
            } ?: "${System.getProperty("user.home")}/Media"

        private val OFF = setOf("off", "false", "0", "none", "no")

        /** Each app's profile setting, by the app's name (`SONARR`): only Sonarr and Radarr have profiles. */
        val PROFILE_SETTING = mapOf("SONARR" to "RELAYARR_SONARR_PROFILE", "RADARR" to "RELAYARR_RADARR_PROFILE")
        val FOLDER_SETTING = mapOf("SONARR" to "RELAYARR_SONARR_FOLDER", "RADARR" to "RELAYARR_RADARR_FOLDER")

        /** A compose mapping's port on this machine: `8790:8790`, `127.0.0.1:8790:8790`, `8790:8790/tcp` → 8790. */
        fun hostPortOf(mapping: String?): Int? = mapping?.substringBefore('/')?.split(':')?.let { parts ->
            if (parts.size >= 2) parts[parts.size - 2].toIntOrNull() else parts.single().toIntOrNull()
        }

        /** The first port of a compose mapping of a range (`9791-9794:8791-8794`): this machine's ([host]), or the container's. */
        fun rangeStartOf(mapping: String?, host: Boolean): Int? = mapping?.substringBefore('/')?.split(':')?.let { parts ->
            val part = if (host) parts.getOrNull(parts.size - 2) ?: parts.last() else parts.last()
            part.substringBefore('-').toIntOrNull()
        }

        /** A compose mapping's port in the container: its last part. */
        fun containerPortOf(mapping: String?): Int? = mapping?.substringBefore('/')?.substringAfterLast(':')?.toIntOrNull()
        private const val DEFAULT_ID = 1000
    }
}
