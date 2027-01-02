package relayarr.server

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import relayarr.arr.ApiException
import relayarr.pairing.PairedSource
import relayarr.pairing.Pairing
import relayarr.pairing.Pairings
import relayarr.protocol.Episodes
import relayarr.protocol.EventPage
import relayarr.protocol.Files
import relayarr.protocol.Handshake
import relayarr.protocol.HandshakeSource
import relayarr.protocol.Health
import relayarr.protocol.Imports
import relayarr.protocol.PairAnswer
import relayarr.protocol.PairRequest
import relayarr.protocol.PairingPage
import relayarr.protocol.ProtocolJson
import relayarr.protocol.REVISION
import relayarr.protocol.Refusal
import relayarr.protocol.SPOKEN_MAJORS
import relayarr.protocol.ShowOf
import relayarr.protocol.Said
import relayarr.protocol.GetRequest
import relayarr.protocol.GetAnswer
import relayarr.protocol.StopRequest
import relayarr.protocol.Replace
import relayarr.protocol.Search
import relayarr.protocol.RecycleBin
import relayarr.protocol.DeleteFiles
import relayarr.protocol.Qualities
import relayarr.protocol.SetQuality
import relayarr.protocol.ChooseEpisodes
import relayarr.protocol.ChooseSeason
import relayarr.protocol.FoundList
import relayarr.protocol.Fix
import relayarr.protocol.Rename
import relayarr.protocol.Control
import relayarr.protocol.Follow
import relayarr.protocol.Refs
import relayarr.protocol.Ref
import relayarr.protocol.Statuses
import relayarr.protocol.DownloadRef
import relayarr.protocol.Card
import kotlinx.serialization.json.jsonPrimitive
import relayarr.protocol.TitlePage
import relayarr.protocol.Titles
import relayarr.protocol.UpcomingList
import relayarr.protocol.WireError
import relayarr.source.Source
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException

/** The connector as the protocol reaches it: its [sources] and its [pairings]. [certificateCheck] when it's on https. */
class Connector(
    val pairings: Pairings,
    sources: List<Source>,
    val certificateCheck: String? = null,
    val clock: Clock = Clock.systemUTC(),
    /** What couldn't be set up of the apps a source runs on, in words, for its health. */
    val setupProblems: (Source) -> List<String> = { emptyList() },
    /** What a source says itself that [setupProblems] says better now. */
    val saidAlready: (Source) -> Set<String> = { emptySet() },
    /** What to say of a title asked for that waits for a drive, or null. */
    val asked: (Source, Int) -> String? = { _, _ -> null },
    /** What the household has yet to give for a source to do its job (a Usenet provider, an indexer, a key), in words. */
    val needsSetup: (Source) -> List<String> = { emptyList() },
    /** Each stream's events, and their delivery (spec §7). */
    val streams: Streams? = null,
    val idempotency: Idempotency = Idempotency(),
    /** The sources it has now, when they change as it runs (the household's choices on Relayarr's page). */
    private val liveSources: (() -> List<Source>)? = null,
    /** Its name, as its handshake gives it (`RELAYARR_NAME`, or set on its page). */
    val name: () -> String = { NAME },
    /** What every source's health says besides its own state, in words (a newer Relayarr, with its link). */
    val notices: () -> List<String> = { emptyList() },
    /** Its own update, which Couchdog reads and asks for (`/couchdog/v1/update`); null: it doesn't answer it (404). */
    val selfUpdate: relayarr.update.SelfUpdate? = null,
    /** Where its pairing code is shown (spec §5): Relayarr's own page ([Admin.PAIRING_PAGE]), or the small one ([SMALL_PAGE]). */
    val pairingPage: PairingPage = SMALL_PAGE,
) {
    private val fixedSources = sources
    val sources: List<Source> get() = liveSources?.invoke() ?: fixedSources

    /** When each stream's test events of the last hour were asked for (at most 30 an hour). */
    private val tests = java.util.concurrent.ConcurrentHashMap<String, ArrayDeque<java.time.Instant>>()

    /** Counts a test event for [stream]; the seconds to wait when it's past 30 this hour, else null. */
    fun testTooSoon(stream: String): Long? {
        val now = clock.instant()
        val asked = tests.getOrPut(stream) { ArrayDeque() }
        synchronized(asked) {
            while (asked.isNotEmpty() && asked.first().plus(Duration.ofHours(1)) <= now) asked.removeFirst()
            if (asked.size >= TESTS_AN_HOUR) return Duration.between(now, asked.first().plus(Duration.ofHours(1))).seconds.coerceAtLeast(1)
            asked.addLast(now)
        }
        return null
    }

    fun handshake() = Handshake(
        protocol = SPOKEN_MAJORS,
        revision = REVISION,
        instance = pairings.instance,
        name = name(),
        sources = sources.map { HandshakeSource(it.key, it.kind, it.name, speed = "later", gives = "library_file", pieces = it.pieces, setup = it.setup) },
        // Under the launcher, Couchdog decides when it updates; elsewhere (the jar run by hand) it only says.
        update = selfUpdate?.let { if (it.canUpdateItself) "updates_itself" else "reports" },
        pairing = pairingPage,
    )

    companion object {
        const val NAME = "Relayarr"
        const val TESTS_AN_HOUR = 30

        /** The small page at `/` with the code ([page]), with no sign-in: where there's no Relayarr page ([Admin]). */
        val SMALL_PAGE = PairingPage("/", "Open Relayarr's page; it shows the code.")
    }
}

/** The events side (spec §7): each stream's [log], its [delivery], and what writes to it ([events]). */
class Streams(val log: relayarr.events.EventLog, val delivery: relayarr.events.Delivery, private val eventsNow: () -> relayarr.events.Events) {
    constructor(log: relayarr.events.EventLog, delivery: relayarr.events.Delivery, events: relayarr.events.Events) : this(log, delivery, { events })

    val events: relayarr.events.Events get() = eventsNow()
}

private val log = LoggerFactory.getLogger("relayarr.server")

/** The protocol's routes (spec §2, §5, §6), its errors as the spec's `Error`, and the connector's own small page. */
fun Application.connector(connector: Connector, page: Boolean = true, more: io.ktor.server.routing.Route.() -> Unit = {}) {
    // The apps' pages opened through Relayarr keep their live updates (Sonarr's and Radarr's SignalR).
    install(io.ktor.server.websocket.WebSockets)
    install(StatusPages) {
        exception<Refusal> { call, e ->
            e.retryAfterSeconds?.let { call.response.header("Retry-After", it.toString()) }
            call.respondError(e.status, WireError(e.error, e.said, e.from, e.folders))
        }
        exception<ApiException> { call, e ->
            log.warn("{}", e.message)
            call.respondError(HttpStatusCode.ServiceUnavailable, WireError("not_ready", "${e.service} isn't answering as it should (HTTP ${e.status})."))
        }
        exception<java.io.IOException> { call, e ->
            log.warn("An app isn't answering: {}", e.toString())
            call.respondError(HttpStatusCode.ServiceUnavailable, WireError("not_ready", "One of the connector's apps isn't answering."))
        }
        exception<SerializationException> { call, e ->
            call.respondError(HttpStatusCode.BadRequest, WireError("bad_request", e.message?.take(ERROR_SHOWN)))
        }
        exception<IllegalArgumentException> { call, e ->
            call.respondError(HttpStatusCode.BadRequest, WireError("bad_request", e.message?.take(ERROR_SHOWN)))
        }
        exception<BadRequestException> { call, e ->
            call.respondError(HttpStatusCode.BadRequest, WireError("bad_request", e.message?.take(ERROR_SHOWN)))
        }
    }
    routing {
        // The small page with the code; Relayarr's own page, behind its sign-in, takes its place ([Admin]).
        if (page) get("/") { call.respondText(page(connector), ContentType.Text.Html) }
        get("/couchdog/source") { respond(Handshake.serializer(), connector.handshake()) }
        // The launcher's health check on Windows (windows/relayarr.xml): this build's own code, so a version on
        // trial is proved only by itself answering, never by another program on the port.
        get("/health") {
            call.respondText("{\"app\":\"relayarr\",\"versionCode\":${relayarr.ReleaseCheck.thisCode ?: 0}}", ContentType.Application.Json)
        }
        post("/couchdog/pair") {
            val request = ProtocolJson.decodeFromString(PairRequest.serializer(), call.receiveText())
            // Where it came from: the connection's own address, never a header anyone could set (spec §5).
            respond(PairAnswer.serializer(), connector.pairings.pair(request, from = call.request.local.remoteAddress))
        }
        delete("/couchdog/pair") {
            val token = bearer() ?: throw Refusal.unauthorized()
            if (!connector.pairings.unpair(token)) throw Refusal.unauthorized()
            call.respond(HttpStatusCode.NoContent)
        }
        post("/couchdog/v1/folders") {
            val token = bearer() ?: throw Refusal.unauthorized()
            if (connector.pairings.byToken(token) == null) throw Refusal.unauthorized()
            val told = body(relayarr.protocol.FoldersRequest.serializer())
            respond(relayarr.protocol.FoldersAnswer.serializer(), connector.pairings.folders(token, told.space) ?: throw Refusal.unauthorized())
        }
        route("/couchdog/v1/sources/{sourceId}") { sourceRoutes(connector) }
        connector.selfUpdate?.let { updates -> route("/couchdog/v1/update") { updateRoutes(connector, updates) } }
        // Sonarr's and Radarr's webhooks, and anything else the connector answers.
        more()
        // Anything else is the protocol's not_found, in JSON like every other answer.
        route("{...}") { handle { throw Refusal.notFound() } }
    }
}

/**
 * Relayarr's own update, connector-wide, for any pairing's token (spec §9): `GET` where it stands; `POST` asks it to
 * update: `202` when an update it got and checked is ready and still the newest, and it's about to stop and switch to
 * it; `409` otherwise, with `download` while it's getting one (this call started it if nothing had), without when
 * there's nothing to do. Never waits for a download.
 */
private fun io.ktor.server.routing.Route.updateRoutes(connector: Connector, updates: relayarr.update.SelfUpdate) {
    get {
        pairing(connector)
        respond(relayarr.update.SelfUpdate.State.serializer(), updates.state())
    }
    post {
        pairing(connector)
        val (switching, state) = updates.update()
        val status = if (switching) HttpStatusCode.Accepted else HttpStatusCode.Conflict
        call.respondText(ProtocolJson.encodeToString(relayarr.update.SelfUpdate.State.serializer(), state), ContentType.Application.Json, status)
    }
}

/** A source's calls (spec §6.1), each for a token paired for that source. */
private fun io.ktor.server.routing.Route.sourceRoutes(connector: Connector) {
    get("titles") {
        val (_, _, source) = paired(connector)
        call.request.queryParameters["ids"]?.let { text ->
            val ids = ids(text)
            return@get respond(Titles.serializer(), Titles(source.titlesByIds(ids)))
        }
        val after = call.request.queryParameters["after"]?.let { number(it, "after") } ?: 0
        val limit = (call.request.queryParameters["limit"]?.let { number(it, "limit") } ?: DEFAULT_PAGE).coerceIn(1, MAX_PAGE)
        val rest = source.titles().filter { it.id > after }
        val page = rest.take(limit)
        respond(TitlePage.serializer(), TitlePage(page, next = page.lastOrNull()?.id?.takeIf { rest.size > limit }))
    }
    get("titles/{id}") {
        val (_, _, source) = paired(connector)
        val title = source.title(pathId()) ?: throw Refusal.notFound()
        respond(relayarr.protocol.Title.serializer(), title)
    }
    get("titles/{id}/episodes") {
        val (_, _, source) = paired(connector)
        val pictures = call.request.queryParameters["pictures"]?.toBooleanStrictOrNull() ?: false
        respond(Episodes.serializer(), Episodes(source.episodes(pathId(), pictures) ?: throw Refusal.notFound()))
    }
    get("titles/{id}/files") {
        val (_, _, source) = paired(connector)
        respond(Files.serializer(), Files(source.files(pathId()) ?: throw Refusal.notFound()))
    }
    get("episodes/{id}/show") {
        val (_, _, source) = paired(connector)
        respond(ShowOf.serializer(), ShowOf(source.showOf(pathId()) ?: throw Refusal.notFound()))
    }
    get("disk") {
        val (_, _, source) = paired(connector)
        respond(relayarr.protocol.Disk.serializer(), source.disk() ?: throw Refusal.notFound("It can't say."))
    }
    get("imports") {
        val (_, _, source) = paired(connector)
        val since = call.request.queryParameters["since"]?.let { instant(it, "since") } ?: throw Refusal.badRequest("Say since when.")
        // And before until, when given (spec #6): what fell between two events Couchdog has.
        val until = call.request.queryParameters["until"]?.let { instant(it, "until") }
        // From since itself (inclusive), whatever the app's own `since` does at the edge: asked from a moment before,
        // and what's before since left out here.
        val imports = source.importsSince(since.minusMillis(1))
            .filter { !java.time.Instant.parse(it.at).isBefore(since) && (until == null || java.time.Instant.parse(it.at).isBefore(until)) }
        respond(Imports.serializer(), Imports(imports))
    }
    get("upcoming") {
        val (_, _, source) = paired(connector)
        val from = call.request.queryParameters["from"]?.let { instant(it, "from") } ?: connector.clock.instant()
        val to = call.request.queryParameters["to"]?.let { instant(it, "to") } ?: from.plus(UPCOMING_FOR)
        if (to.isBefore(from)) throw Refusal.badRequest("to is before from.")
        respond(UpcomingList.serializer(), UpcomingList(source.upcoming(from, to)))
    }
    get("health") {
        val (pairing, paired, source) = paired(connector)
        // It works, but can't do its job until the household gives it something (revision 2): needs_setup, whatever else
        // is wrong (revision 11). An app with no indexer, while that's what's missing, is the same thing said twice.
        val needs = connector.needsSetup(source)
        // Together, as health has 5 s in all.
        val (own, folders) = coroutineScope {
            val folders = async { connector.pairings.foldersOf(pairing, paired, source) }
            source.problems() to folders.await()
        }
        val problems = (own - connector.saidAlready(source) + connector.setupProblems(source))
            .filterNot { needs.isNotEmpty() && it == relayarr.arr.HealthWords.noIndexer(if (source.key == "films") "Radarr" else "Sonarr") }
        val streams = connector.streams
        respond(
            Health.serializer(),
            Health(
                state = when {
                    needs.isNotEmpty() -> "needs_setup"
                    problems.isNotEmpty() -> "problems"
                    else -> "fine"
                },
                said = needs + problems + connector.notices(),
                reachesCouchdog = streams?.delivery?.reaches(paired.stream) ?: true,
                eventsSent = mapOf(paired.stream to (streams?.log?.stream(paired.stream)?.last ?: 0L)),
                folders = folders,
            ),
        )
    }
    get("events") {
        val (_, paired, _) = paired(connector)
        val stream = call.request.queryParameters["stream"] ?: throw Refusal.badRequest("Say which stream.")
        if (stream != paired.stream) throw Refusal.unknownStream()
        val after = call.request.queryParameters["after"]?.let { number(it, "after") }?.toLong() ?: 0L
        val log = connector.streams?.log ?: return@get respond(EventPage.serializer(), EventPage(emptyList()))
        val page = log.after(stream, after, EVENTS_PAGE + 1)
            ?: throw Refusal(HttpStatusCode.Gone, "gone", "Those events are older than the 7 days kept.", from = log.first(stream))
        val shown = page.take(EVENTS_PAGE)
        val next = if (page.size > EVENTS_PAGE) shown.last()["seq"]?.jsonPrimitive?.content?.toLong() else null
        respond(EventPage.serializer(), EventPage(shown, next))
    }
    post("events/test") {
        action(connector, supported = { _, _ -> connector.streams != null }) { (_, paired, _) ->
            val streams = connector.streams ?: throw Refusal.unsupported()
            connector.testTooSoon(paired.stream)?.let { throw Refusal.tooMany(it) }
            streams.events.test(paired.stream) ?: throw Refusal.unknownStream()
            HttpStatusCode.OK to ProtocolJson.encodeToString(Said.serializer(), Said("Test event sent"))
        }
    }
    // Actions (spec §6.1, §6.4): each its Idempotency-Key, after the token and before anything else.
    post("get") {
        action(connector, supported = { source, body -> source.actions != null && (!asksFuture(body) || has(source, "follows_future")) }) { (_, _, source) ->
            val actions = source.actions ?: throw Refusal.unsupported()
            val request = body(GetRequest.serializer())
            if (request.ids.isEmpty()) throw Refusal.badRequest("Name the title by at least one id.")
            if (request.episode != null && (request.seasons.all || request.seasons.numbers.size != 1)) throw Refusal.badRequest("An episode is asked for with its one season.")
            val answer = actions.get(request)
            val waits = if (answer.claim.alreadyHere) null else connector.asked(source, answer.title)
            ok(GetAnswer.serializer(), if (waits == null) answer else answer.copy(said = listOfNotNull(answer.said, waits).joinToString(" ")))
        }
    }
    post("stop") {
        action(connector, supported = { s, _ -> s.actions != null }) { (_, _, source) ->
            val actions = source.actions ?: throw Refusal.unsupported()
            val request = body(StopRequest.serializer())
            if (request.ids.isEmpty()) throw Refusal.badRequest("Name the title by at least one id.")
            ok(Said.serializer(), actions.stop(request))
        }
    }
    // The pieces' actions and reads (spec §6.2): only those the source lists, else unsupported.
    post("titles/{id}/replace") {
        action(connector, supported = { s, _ -> has(s, "replaces_copies") }) { (_, _, source) -> ok(Said.serializer(), piece(source, "replaces_copies").replace(pathId(), body(Replace.serializer(), "{}"))) }
    }
    post("titles/{id}/search") {
        action(connector, supported = { s, _ -> has(s, "searches_again") }) { (_, _, source) -> ok(Said.serializer(), piece(source, "searches_again").search(pathId(), body(Search.serializer(), "{}"))) }
    }
    get("recycle-bin") {
        val (_, _, source) = paired(connector)
        respond(RecycleBin.serializer(), piece(source, "deletes").recycleBin())
    }
    delete("titles/{id}") {
        action(connector, supported = { s, _ -> has(s, "deletes") }) { (_, _, source) -> ok(Said.serializer(), piece(source, "deletes").deleteTitle(pathId())) }
    }
    delete("titles/{id}/seasons/{n}") {
        action(connector, supported = { s, _ -> has(s, "deletes") }) { (_, _, source) -> ok(Said.serializer(), piece(source, "deletes").deleteSeason(pathId(), season())) }
    }
    post("titles/{id}/delete-files") {
        action(connector, supported = { s, _ -> has(s, "deletes") }) { (_, _, source) ->
            val request = body(DeleteFiles.serializer())
            if (request.episodeFiles.isEmpty()) throw Refusal.badRequest("Name the files to delete.")
            ok(Said.serializer(), piece(source, "deletes").deleteFiles(pathId(), request))
        }
    }
    get("qualities") {
        val (_, _, source) = paired(connector)
        respond(Qualities.serializer(), piece(source, "changes_quality").qualities())
    }
    post("titles/{id}/quality") {
        action(connector, supported = { s, _ -> has(s, "changes_quality") }) { (_, _, source) -> ok(Said.serializer(), piece(source, "changes_quality").setQuality(pathId(), body(SetQuality.serializer()))) }
    }
    post("episodes/choose") {
        action(connector, supported = { s, _ -> has(s, "chooses_episodes") }) { (_, _, source) ->
            val request = body(ChooseEpisodes.serializer())
            if (request.episodes.isEmpty()) throw Refusal.badRequest("Name the episodes.")
            ok(Said.serializer(), piece(source, "chooses_episodes").chooseEpisodes(request))
        }
    }
    post("titles/{id}/seasons/{n}/choose") {
        action(connector, supported = { s, _ -> has(s, "chooses_episodes") }) { (_, _, source) -> ok(Said.serializer(), piece(source, "chooses_episodes").chooseSeason(pathId(), season(), body(ChooseSeason.serializer()))) }
    }
    // Two pieces' call, told apart by its query (spec §6.2): with q, finds_titles; with tvdb, follows_tvdb.
    get("lookup") {
        val (_, _, source) = paired(connector)
        val tvdb = call.request.queryParameters["tvdb"]
        val q = call.request.queryParameters["q"]
        val found = when {
            tvdb != null -> piece(source, "follows_tvdb").lookupTvdb(tvdb.toIntOrNull()?.takeIf { it > 0 } ?: throw Refusal.badRequest("tvdb isn't an id."))
            !q.isNullOrBlank() -> piece(source, "finds_titles").lookup(q, call.request.queryParameters["kind"])
            else -> throw Refusal.badRequest("Say what to look up: q, or tvdb.")
        }
        respond(FoundList.serializer(), found)
    }
    post("queue/{item}/fix") {
        action(connector, supported = { s, _ -> has(s, "fixes_stuck") }) { (_, _, source) ->
            val item = call.parameters["item"]?.toIntOrNull()?.takeIf { it > 0 } ?: throw Refusal.notFound()
            ok(Said.serializer(), piece(source, "fixes_stuck").fix(item, body(Fix.serializer())))
        }
    }
    post("titles/{id}/rename") {
        action(connector, supported = { s, _ -> has(s, "renames") }) { (_, _, source) -> ok(Said.serializer(), piece(source, "renames").rename(pathId(), body(Rename.serializer(), "{}"))) }
    }
    post("downloads/control") {
        action(connector, supported = { s, _ -> has(s, "controls_downloads") }) { (_, _, source) -> ok(Said.serializer(), piece(source, "controls_downloads").control(body(Control.serializer()))) }
    }
    post("follow") {
        action(connector, supported = { source, body -> has(source, "follows_tvdb") && (!asksFuture(body) || has(source, "follows_future")) }) { (_, _, source) ->
            val request = body(Follow.serializer())
            ok(GetAnswer.serializer(), piece(source, "follows_tvdb").follow(request))
        }
    }
    // The downloads piece (spec §6.2, §6.3): reads sent as POST for their bodies, needing no key.
    post("downloads/status") {
        val downloads = downloads(connector)
        val refs = ProtocolJson.decodeFromString(Refs.serializer(), call.receiveText()).refs
        respond(Statuses.serializer(), Statuses(downloads.status(refs)))
    }
    post("downloads/progress") {
        val downloads = downloads(connector)
        val statuses = ProtocolJson.decodeFromString(Statuses.serializer(), call.receiveText()).statuses
        respond(Statuses.serializer(), Statuses(downloads.progress(statuses)))
    }
    post("downloads/describe") {
        val downloads = downloads(connector)
        val ref = ProtocolJson.decodeFromString(Ref.serializer(), call.receiveText()).ref
        respond(DownloadRef.serializer(), downloads.describe(ref))
    }
    get("titles/{id}/card") {
        val downloads = downloads(connector)
        respond(Card.serializer(), downloads.card(pathId()) ?: throw Refusal.notFound())
    }
    // Everything else under a source: a call it doesn't have yet.
    route("{rest...}") {
        handle {
            paired(connector)
            throw Refusal.unsupported()
        }
    }
}

/** The pairing and source a call is for: its token must be a pairing's, and that pairing must have paired the source. */
private fun RoutingContext.paired(connector: Connector): Triple<Pairing, PairedSource, Source> = sourceOf(connector, pairing(connector))

/** The pairing a call's token was given at; `unauthorized` without one. */
private fun RoutingContext.pairing(connector: Connector): Pairing {
    val token = bearer() ?: throw Refusal.unauthorized()
    return connector.pairings.byToken(token) ?: throw Refusal.unauthorized()
}

/** The source a call is for: one its pairing paired, else `forbidden`. */
private fun RoutingContext.pairedSource(pairing: Pairing): PairedSource {
    val sourceId = call.parameters["sourceId"] ?: throw Refusal.forbidden()
    return pairing.sources.firstOrNull { it.sourceId == sourceId } ?: throw Refusal.forbidden()
}

private fun RoutingContext.sourceOf(connector: Connector, pairing: Pairing): Triple<Pairing, PairedSource, Source> {
    val paired = pairedSource(pairing)
    val source = connector.sources.firstOrNull { it.key == paired.key } ?: throw Refusal.notReady("This source isn't set up any more.")
    return Triple(pairing, paired, source)
}

/** [source]'s actions for [name], a piece it lists; `unsupported` otherwise. */
/** Whether an action's body asks for the seasons to come (`future: true`, revision 2). */
private fun asksFuture(body: String): Boolean =
    runCatching { ProtocolJson.parseToJsonElement(body).jsonObject["future"]?.jsonPrimitive?.booleanOrNull }.getOrNull() == true

private fun has(source: Source, name: String): Boolean = source.actions != null && name in source.pieces

private fun piece(source: Source, name: String): relayarr.arr.Actions =
    source.actions?.takeIf { name in source.pieces } ?: throw Refusal.unsupported()

private fun RoutingContext.season(): Int = call.parameters["n"]?.toIntOrNull()?.takeIf { it >= 0 } ?: throw Refusal.notFound()

/** The action's body, read once by [action]; [whenBlank] stands for a body left out. */
private suspend fun <T> RoutingContext.body(serializer: KSerializer<T>, whenBlank: String? = null): T {
    val text = call.attributes.getOrNull(BODY) ?: call.receiveText()
    return ProtocolJson.decodeFromString(serializer, text.ifBlank { whenBlank ?: throw Refusal.badRequest("This call needs a body.") })
}

private fun <T> ok(serializer: KSerializer<T>, value: T): Pair<HttpStatusCode, String> = HttpStatusCode.OK to ProtocolJson.encodeToString(serializer, value)

private val BODY = io.ktor.util.AttributeKey<String>("relayarr.body")

/** The source's downloads piece: `unsupported` when it hasn't got it. */
private fun RoutingContext.downloads(connector: Connector): relayarr.downloads.Downloads =
    paired(connector).third.downloads ?: throw Refusal.unsupported()

/**
 * An action (spec §6.4), checked in its order: the token, and with it the source (else `forbidden`); its
 * `Idempotency-Key` (needed, at most 64 characters); whether the source has it at all ([supported]: else
 * `unsupported`); then [run] once for that key, its answer (an error included, but never `not_ready` or `too_many`) given again for
 * the same call, and `idempotency_conflict` for another.
 */
private suspend fun RoutingContext.action(
    connector: Connector,
    supported: (Source, String) -> Boolean = { _, _ -> true },
    run: suspend (Triple<Pairing, PairedSource, Source>) -> Pair<HttpStatusCode, String>,
) {
    val pairing = pairing(connector)
    // With the token, a source it didn't pair is forbidden: before the key, so never kept under one.
    val paired = pairedSource(pairing)
    val key = call.request.headers["Idempotency-Key"]?.takeIf { it.isNotBlank() } ?: throw Refusal.badRequest("An action needs an Idempotency-Key.")
    if (key.length > Idempotency.MAX_KEY) throw Refusal.badRequest("An Idempotency-Key is at most ${Idempotency.MAX_KEY} characters.")
    // Then unsupported, before the key's earlier use (spec §6.4's order): an action it hasn't got is never kept.
    val body = call.receiveText()
    connector.sources.firstOrNull { it.key == paired.key }?.let { if (!supported(it, body)) throw Refusal.unsupported() }
    call.attributes.put(BODY, body)
    val path = call.request.local.uri.substringBefore('?')
    // A not_ready or too_many answer isn't kept: asked again with the same key, it's tried afresh.
    val answer = connector.idempotency.once(pairing.tokenHash, key, call.request.local.method.value, path, body, keep = { it.status !in UNKEPT }) {
        try {
            val (status, text) = run(sourceOf(connector, pairing))
            Idempotency.Answer(status.value, text)
        } catch (e: Refusal) {
            Idempotency.Answer(e.status.value, ProtocolJson.encodeToString(WireError.serializer(), WireError(e.error, e.said)), e.retryAfterSeconds)
        } catch (e: ApiException) {
            val said = "${e.service} isn't answering as it should (HTTP ${e.status})."
            Idempotency.Answer(HttpStatusCode.ServiceUnavailable.value, ProtocolJson.encodeToString(WireError.serializer(), WireError("not_ready", said)))
        } catch (e: SerializationException) {
            Idempotency.Answer(HttpStatusCode.BadRequest.value, ProtocolJson.encodeToString(WireError.serializer(), WireError("bad_request", "The body isn't what this call takes.")))
        } catch (e: IllegalArgumentException) {
            Idempotency.Answer(HttpStatusCode.BadRequest.value, ProtocolJson.encodeToString(WireError.serializer(), WireError("bad_request", "The body isn't what this call takes.")))
        } catch (e: java.io.IOException) {
            val said = "One of the connector's apps isn't answering."
            Idempotency.Answer(HttpStatusCode.ServiceUnavailable.value, ProtocolJson.encodeToString(WireError.serializer(), WireError("not_ready", said)))
        }
    }
    answer.retryAfter?.let { call.response.header("Retry-After", it.toString()) }
    call.respondText(answer.body, ContentType.Application.Json, HttpStatusCode.fromValue(answer.status))
}

private fun RoutingContext.bearer(): String? =
    call.request.headers["Authorization"]?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(BEARER.length)?.trim()?.takeIf { it.isNotEmpty() }

private fun RoutingContext.pathId(): Int = call.parameters["id"]?.toIntOrNull()?.takeIf { it > 0 } ?: throw Refusal.notFound()

private fun number(text: String, name: String): Int = text.toIntOrNull()?.takeIf { it >= 0 } ?: throw Refusal.badRequest("$name isn't a number.")

private fun instant(text: String, name: String): Instant = try {
    Instant.parse(text)
} catch (e: DateTimeParseException) {
    throw Refusal.badRequest("$name isn't an RFC 3339 time.")
}

/** `ids` in a query (spec §4): a JSON object of a catalogue's name to the title's id there. */
private fun ids(text: String): Map<String, String> {
    val obj = try {
        Json.parseToJsonElement(text) as? JsonObject
    } catch (e: SerializationException) {
        null
    } ?: throw Refusal.badRequest("ids isn't a JSON object.")
    val ids = obj.mapValues { (_, v) -> runCatching { v.jsonPrimitive.content }.getOrNull() ?: throw Refusal.badRequest("ids' values are strings.") }
    if (ids.isEmpty()) throw Refusal.badRequest("Name at least one id.")
    return ids
}

private suspend fun <T> RoutingContext.respond(serializer: KSerializer<T>, value: T) {
    call.respondText(ProtocolJson.encodeToString(serializer, value), ContentType.Application.Json)
}

private suspend fun ApplicationCall.respondError(status: HttpStatusCode, error: WireError) {
    respondText(ProtocolJson.encodeToString(WireError.serializer(), error), ContentType.Application.Json, status)
}

private const val BEARER = "Bearer "
private const val DEFAULT_PAGE = 500
private const val EVENTS_PAGE = 100
private const val MAX_PAGE = 1000
private const val ERROR_SHOWN = 300
private val UPCOMING_FOR: Duration = Duration.ofDays(7)

/** Answers never kept under their key: `not_ready` and `too_many` (spec §6.4). */
private val UNKEPT = setOf(HttpStatusCode.ServiceUnavailable.value, HttpStatusCode.TooManyRequests.value)
