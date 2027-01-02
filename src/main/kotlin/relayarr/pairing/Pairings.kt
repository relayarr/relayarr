package relayarr.pairing

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import relayarr.protocol.Folders
import relayarr.protocol.FoldersAnswer
import relayarr.protocol.PairAnswer
import relayarr.protocol.PairRequest
import relayarr.protocol.PairedStream
import relayarr.protocol.PathSpace
import relayarr.protocol.ProtocolJson
import relayarr.protocol.Refusal
import relayarr.protocol.SourceRoots
import relayarr.source.PathMap
import relayarr.source.Source
import relayarr.source.foldersSaid
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64

/**
 * Pairing (spec §5): the code the connector shows, the pairings it keeps ([store]), and which pairing and source a
 * call's token is for. [adopts] are the Couchdog ids each source may take over though no pairing gave them before
 * (`RELAYARR_ADOPTS`: this connector is pointed at the same apps those ids were, as a household moving its own Sonarr
 * and Radarr over says). [addresses] checks that a pairing's events go back only to the Couchdog that paired.
 */
class Pairings(
    private val store: StateStore,
    /** The sources it has now (they change as the household changes its apps on Relayarr's page). */
    private val liveSources: () -> List<Source>,
    private val adopts: Map<String, String> = emptyMap(),
    private val clock: Clock = Clock.systemUTC(),
    private val random: SecureRandom = SecureRandom(),
    /** Said beside the code where the connector is reached over https: its certificate's check. */
    private val certificateCheck: String? = null,
    private val addresses: CouchdogAddresses = CouchdogAddresses(),
    /** Whether the folder mapping set for Relayarr couldn't be read: the apps' own folders are then not what Couchdog sees. */
    private val mappingIgnored: Boolean = false,
) {
    constructor(
        store: StateStore,
        sources: List<Source>,
        adopts: Map<String, String> = emptyMap(),
        clock: Clock = Clock.systemUTC(),
        random: SecureRandom = SecureRandom(),
        certificateCheck: String? = null,
        addresses: CouchdogAddresses = CouchdogAddresses(),
        mappingIgnored: Boolean = false,
    ) : this(store, { sources }, adopts, clock, random, certificateCheck, addresses, mappingIgnored)

    private val sources: List<Source> get() = liveSources()

    private val lock = Mutex()
    @Volatile
    private var state = store.load()

    /** The code shown now and when it was made. */
    private var code = newCode()

    /** Codes that ran out unused, so one entered late is told it expired rather than wrong (a used one is just wrong). */
    private val expired = ArrayDeque<String>()
    private var wrongTries = 0

    /** When each wrong code of the last hour came: the hourly limit counts only those. */
    private val calls = ArrayDeque<Instant>()

    /**
     * The answer each used code gave, so the same request repeated after a lost answer gets it again: only the whole
     * request ([Answered.request], the events token and all), only within the code's 10 minutes, and only while that
     * pairing still stands.
     */
    private val answered = mutableMapOf<String, Answered>()

    private class Answered(val codeMadeAt: Instant, val request: ByteArray, val tokenHash: String, val answer: PairAnswer)

    private class Code(val value: String, val madeAt: Instant)

    val instance: String get() = state.instance

    /** The password Sonarr's and Radarr's webhooks sign in to Relayarr with: made once, kept. */
    val hookSecret: String

    init {
        hookSecret = state.hookSecret ?: secret().also {
            state = state.copy(hookSecret = it)
            store.save(state)
        }
    }

    /** Told the pairings each time they change (a pairing made, replaced or ended): each stream's sender follows them. */
    @Volatile
    var onChange: (List<Pairing>) -> Unit = {}

    /** The pairings kept now. */
    val pairings: List<Pairing> get() = state.pairings

    /**
     * The Couchdogs paired with [source] that weren't paired with [folder] (in their space), so ignore what's in it, as the
     * page calls them: by address where there's more than one, as an older Relayarr could have.
     */
    fun without(source: String, folder: String): List<String> = state.pairings
        .filter { pairing -> pairing.sources.any { it.key == source && it.roots.none { root -> PathMap.isIn(folder, root) } } }
        .map { if (state.pairings.size == 1) "Couchdog" else "the Couchdog at ${it.address}" }

    /**
     * The folders a Couchdog was connected with for [source], while nothing shows it's the same app: whose it was isn't
     * known ([noteApps]), and none of them is among its [roots] now. Connecting again would be refused. In Couchdog's space.
     */
    fun lost(source: String, roots: List<String>): List<String> = state.pairings.flatMap { it.sources }
        .filter { it.key == source && it.own == null && it.had.none { had -> roots.any { root -> PathMap.same(had, root) } } }
        .flatMap { it.had }.distinct()

    /** The code to show now, made afresh once the last has expired. */
    suspend fun currentCode(): Pair<String, Instant> = lock.withLock {
        freshen()
        code.value to code.madeAt.plus(CODE_FOR)
    }

    /**
     * `POST /couchdog/pair`, from a request that came from [from] (the connection's address): checks the request and
     * where its events would go, then the code, then pairs (or pairs again), answering the token and streams. The
     * address is checked before the code (a name looked up, never while holding the lock), so a refusal for it neither
     * uses the code nor counts against it. The apps are asked for their folders between the code's two checks, never
     * while holding the lock, so a slow app holds up neither the page nor another pairing.
     */
    suspend fun pair(request: PairRequest, from: String): PairAnswer {
        check(request)
        val sendTo = addresses.check(request.couchdog.address.trimEnd('/'), from)
        lock.withLock { admit(request)?.let { return it } }
        val paired = sourcesFor(request, addresses.here(sendTo))
        return lock.withLock {
            // Used or run out while the apps were asked.
            freshen()
            if (request.code != code.value) throw Refusal.wrongCode()
            // One Couchdog at a time: another is disconnected on Relayarr's page first. The same one pairs again.
            if (state.pairings.any { it.couchdog != request.couchdog.instance }) {
                throw Refusal.cannot("This Relayarr is already connected to another Couchdog. Disconnect that one on Relayarr's page first.")
            }
            commit(request, paired, sendTo)
        }
    }

    /** The checks before anything is asked of the apps: the earlier answer to a repeated request, else null to go on. */
    private fun admit(request: PairRequest): PairAnswer? {
        val now = clock.instant()
        while (calls.isNotEmpty() && calls.first().plus(HOUR) <= now) calls.removeFirst()
        if (calls.size >= CALLS_AN_HOUR) throw Refusal.tooMany(Duration.between(now, calls.first().plus(HOUR)).seconds.coerceAtLeast(1))
        if (!CODE.matches(request.code)) {
            calls.addLast(now)
            throw Refusal.wrongCode()
        }

        answered[request.code]?.let { earlier ->
            val same = MessageDigest.isEqual(earlier.request, fingerprint(request))
            val stands = state.pairings.any { it.tokenHash == earlier.tokenHash }
            if (same && stands && now < earlier.codeMadeAt.plus(CODE_FOR)) return earlier.answer
        }
        freshen()
        if (request.code != code.value) {
            if (request.code in expired) throw Refusal.codeExpired()
            calls.addLast(now)
            if (++wrongTries >= WRONG_TRIES) {
                log.info("{} wrong codes: making a new one", wrongTries)
                renew()
            }
            throw Refusal.wrongCode()
        }
        return null
    }

    /** Each source named, checked: the connector's (all of them before anything's asked), adoptable, its folders inside Couchdog's. */
    private suspend fun sourcesFor(request: PairRequest, here: Boolean): List<PairedSource> {
        val named = request.sources.map { asked -> asked to (sources.firstOrNull { it.key == asked.key } ?: throw Refusal.unknownSource(asked.key)) }
        val rooted = named.map { (asked, source) ->
            val roots = try {
                source.roots()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                throw Refusal.notReady("${source.name} isn't answering, so its folders can't be checked: ${e.message}")
            }
            if (roots.isEmpty()) throw Refusal.notReady("${source.name} has no root folder yet.")
            Triple(asked, source, roots)
        }
        refuseMissing(rooted.associate { (_, source, roots) -> source to roots }, request.space.roots, here)
        return rooted.map { (asked, source, roots) ->
            // After its folders are read: they can say whether it's the same app.
            if (asked.adopt && !mayAdopt(request.couchdog.instance, source, roots, asked.sourceId)) {
                throw Refusal.cannotAdopt("${source.name} hasn't kept the titles \"${asked.sourceId}\" had, so it can't take its place.")
            }
            PairedSource(asked.key, asked.sourceId, newStream(asked.key), roots, source.app, source.own)
        }
    }

    /** Refuses, naming every one of [folders] that isn't in those Couchdog plays from, when any isn't. */
    private fun refuseMissing(folders: Map<Source, List<String>>, plays: List<String>, here: Boolean) {
        val missing = folders.mapValues { (_, its) -> its.filter { folder -> plays.none { PathMap.isIn(folder, it) } } }.filterValues { it.isNotEmpty() }
        if (missing.isEmpty()) return
        val names = missing.values.flatten().distinct()
        fun listed(names: List<String>) = if (names.size < 2) names.joinToString("") else names.dropLast(1).joinToString(", ") + " and " + names.last()
        val all = listed(names)
        // One Couchdog may see somewhere else is never one to add: Relayarr has to be told where first.
        val elsewhere = missing.flatMap { (source, its) -> its.filter { source.folderNotes.unmapped(it, here) } }.distinct()
        val add = names - elsewhere.toSet()
        val keeps = missing.keys.joinToString(" and ") { it.name } + (if (missing.size == 1) " keeps its" else " keep their") + " titles in $all"
        throw Refusal.pathMismatch(
            if (mappingIgnored) {
                "$keeps, which Couchdog doesn't play from, and the folder mapping set for Relayarr couldn't be read, so " +
                    "${if (names.size == 1) "that" else "those"} may not be where Couchdog sees them. See Relayarr's page, fix it, then pair again."
            } else {
                listOfNotNull(
                    "$keeps, which Couchdog doesn't play from (${plays.joinToString()}).",
                    "Couchdog may see ${listed(elsewhere)} somewhere else.".takeIf { elsewhere.isNotEmpty() },
                    missing.filter { (source, its) -> its.any(elsewhere::contains) }.keys.mapNotNull { it.folderNotes.map }.distinct().joinToString(" ").ifEmpty { null },
                    if (add.isEmpty()) "Then pair again." else "Add ${listed(add)} under Plays from in This Couchdog, then pair again.",
                ).joinToString(" ")
            },
            foldersSaid(missing, plays, here),
        )
    }

    /**
     * `POST /couchdog/v1/folders` (revision 11, spec §5): what Couchdog's folders are now, for the pairing [token] is for,
     * in place of those it was made with. Answers each source's root folders among them: one Couchdog doesn't have is left
     * out, never refused. Null when the token is for none.
     */
    suspend fun folders(token: String, space: PathSpace): FoldersAnswer? {
        if (space.roots.isEmpty()) throw Refusal.badRequest("Name Couchdog's folders.")
        val keys = byToken(token)?.sources?.map { it.key } ?: return null
        // Asked before the lock, as at pairing. An app that isn't answering has what it last had.
        val now = sources.filter { it.key in keys }.associateWith { it.folders() }
        return lock.withLock {
            val pairing = byToken(token) ?: return@withLock null
            val told = pairing.copy(
                space = space,
                follows = true,
                sources = pairing.sources.map { paired ->
                    val (source, known) = now.entries.firstOrNull { it.key.key == paired.key } ?: return@map paired
                    val has = known ?: paired.had
                    paired.copy(
                        roots = has.filter { folder -> space.roots.any { PathMap.isIn(folder, it) } },
                        // What tells later whether it's the same app: never another's folders.
                        library = if (isSameApp(source, has, paired.app, paired.own, paired.had)) has else paired.had,
                    )
                },
            )
            if (told != pairing) {
                state = state.copy(pairings = state.pairings.map { if (it == pairing) told else it })
                store.save(state)
                log.info("Couchdog {} now plays from {}", told.couchdog, space.roots.joinToString())
            }
            FoldersAnswer(told.sources.map { SourceRoots(it.key, it.roots) })
        }
    }

    /** What [pairing]'s Couchdog is told, in [source]'s health, of the folders it uses ([paired]: its own in that pairing). */
    suspend fun foldersOf(pairing: Pairing, paired: PairedSource, source: Source): Folders =
        foldersSaid(mapOf(source to (source.folders() ?: paired.had)), pairing.space.roots, pairing.here ?: addresses.here(pairing.eventsAddress))

    /** Whether every Couchdog connected says when its folders change ([folders]), so none has to be connected again for it. */
    val follows: Boolean get() = state.pairings.isNotEmpty() && state.pairings.all { it.follows }

    private fun commit(request: PairRequest, paired: List<PairedSource>, sendTo: String): PairAnswer {
        val now = clock.instant()
        val token = secret()
        val pairing = Pairing(
            couchdog = request.couchdog.instance,
            address = request.couchdog.address.trimEnd('/'),
            sendTo = sendTo,
            certificate = request.couchdog.certificate,
            tokenHash = sha256(token),
            eventsToken = request.eventsToken,
            pairedAt = now.toString(),
            space = request.space,
            sources = paired,
            here = addresses.here(sendTo),
            // The same Couchdog as before: it still says when they change.
            follows = state.pairings.any { it.couchdog == request.couchdog.instance && it.follows },
        )
        val old = state.pairings.firstOrNull { it.couchdog == pairing.couchdog }
        val replaced = old != null
        // A key this Couchdog pairs now, under its old id or a new one, has nothing more to take back from it: its records
        // go. The old pairing's sources this one leaves out are remembered.
        val leftOut = old?.let { ended(it) }.orEmpty().filter { u -> paired.none { it.key == u.key } }
        state = state.copy(
            pairings = state.pairings.filter { it.couchdog != pairing.couchdog } + pairing,
            unpaired = remember(
                state.unpaired.filterNot { u -> u.couchdog == pairing.couchdog && paired.any { it.key == u.key } },
                leftOut,
            ),
        )
        store.save(state)
        // Its own time at pairing: where Couchdog reads imports from when it took no event (spec §7).
        val answer = PairAnswer(token, paired.map { PairedStream(it.key, it.stream, it.roots) }, pairedAt = pairing.pairedAt)
        answered.entries.removeAll { now >= it.value.codeMadeAt.plus(CODE_FOR) }
        answered[request.code] = Answered(code.madeAt, fingerprint(request), pairing.tokenHash, answer)
        log.info(
            "{} Couchdog {} at {}{}: {}", if (replaced) "Paired again with" else "Paired with", pairing.couchdog, pairing.address,
            if (sendTo != pairing.address) " (events to $sendTo)" else "", paired.joinToString { "${it.key} as ${it.sourceId}" },
        )
        renew()
        onChange(state.pairings)
        return answer
    }

    /**
     * `DELETE /couchdog/pair`: forgets the pairing [token] is for, its tokens and streams, remembering only which id each
     * source had, so the same Couchdog pairing again can take them back. False when it's for none.
     */
    suspend fun unpair(token: String): Boolean = lock.withLock {
        val pairing = byToken(token) ?: return@withLock false
        state = state.copy(pairings = state.pairings - pairing, unpaired = remember(state.unpaired, ended(pairing)))
        store.save(state)
        log.info("Unpaired from Couchdog {} at {}", pairing.couchdog, pairing.address)
        onChange(state.pairings)
        true
    }

    /**
     * Disconnect, on Relayarr's page: forgets every pairing as [unpair] does, so Couchdog's next call is refused and it
     * shows the source as gone. False when there was none.
     */
    suspend fun disconnect(): Boolean = lock.withLock {
        if (state.pairings.isEmpty()) return@withLock false
        val ended = state.pairings
        state = state.copy(pairings = emptyList(), unpaired = remember(state.unpaired, ended.flatMap(::ended)))
        store.save(state)
        ended.forEach { log.info("Disconnected from Couchdog {} at {} on Relayarr's page", it.couchdog, it.address) }
        onChange(state.pairings)
        true
    }

    /** The pairing [token] was given at, if any. */
    fun byToken(token: String): Pairing? {
        val hash = sha256(token).toByteArray()
        return state.pairings.firstOrNull { MessageDigest.isEqual(it.tokenHash.toByteArray(), hash) }
    }

    private fun check(request: PairRequest) {
        if (request.eventsToken.length < MIN_TOKEN) throw Refusal.badRequest("The events token must be at least $MIN_TOKEN characters.")
        if (request.sources.isEmpty()) throw Refusal.badRequest("Name at least one source to pair.")
        if (request.sources.map { it.key }.toSet().size != request.sources.size) throw Refusal.badRequest("A source is named twice.")
        if (request.space.roots.isEmpty()) throw Refusal.badRequest("Name Couchdog's folders.")
        val address = request.couchdog.address
        if (!address.startsWith("http://") && !address.startsWith("https://")) throw Refusal.badRequest("Couchdog's address must be http or https.")
        if (address.startsWith("https://") && request.couchdog.certificate?.let { FINGERPRINT.matches(it) } != true) {
            throw Refusal.badRequest("An https Couchdog sends its certificate's SHA-256.")
        }
    }

    /**
     * Whether [source], its titles now in [roots], may take over [sourceId]: it's set to, or it had it in this Couchdog's
     * pairing, standing or ended (unpaired, then paired again, it keeps its ids), and is still the
     * same app, whose titles keep their ids ([isSameApp]).
     *
     * "This Couchdog" is the `couchdog.instance` the request names, taken on trust: anyone with the code can name any
     * instance. That's fine here, as adopting only links what the adopting Couchdog saved itself; the code is the gate.
     */
    private fun mayAdopt(couchdog: String, source: Source, roots: List<String>, sourceId: String): Boolean {
        return adopts[source.key] == sourceId ||
            state.pairings.any { p -> p.couchdog == couchdog && p.sources.any { it.key == source.key && it.sourceId == sourceId && isSameApp(source, roots, it.app, it.own, it.had) } } ||
            state.unpaired.any { it.couchdog == couchdog && it.key == source.key && it.sourceId == sourceId && isSameApp(source, roots, it.app, it.own, it.roots) }
    }

    /**
     * Whether [source], its titles now in [roots], is the app it was when it was at [app], with its titles in [then]. The
     * one Relayarr runs ([own]) is the same whatever its folders. The household's own, or one it isn't known of, must be
     * at the same address (where that's known) and still have a folder it had.
     */
    private fun isSameApp(source: Source, roots: List<String>, app: String?, own: Boolean?, then: List<String>): Boolean = when {
        own != null && own != source.own -> false
        own == true -> true
        else -> (app == null || source.app == null || app == source.app) && then.any { it in roots }
    }

    /**
     * Notes whose app each source paired before that was kept has, while its folders still show it's the same app: once
     * they've changed, nothing would. False while an app isn't answering, to be asked again.
     */
    suspend fun noteApps(): Boolean {
        val unknown = state.pairings.flatMap { it.sources }.filter { it.own == null }.map { it.key }.toSet()
        if (unknown.isEmpty()) return true
        val answers = sources.filter { it.key in unknown }.associateWith { source ->
            try {
                source.roots()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        }
        lock.withLock {
            fun noted(paired: PairedSource): PairedSource {
                if (paired.own != null) return paired
                val (source, roots) = answers.entries.firstOrNull { it.key.key == paired.key } ?: return paired
                return if (roots != null && isSameApp(source, roots, paired.app, null, paired.had)) paired.copy(own = source.own) else paired
            }
            val now = state.copy(pairings = state.pairings.map { p -> p.copy(sources = p.sources.map(::noted)) })
            if (now != state) {
                state = now
                store.save(state)
            }
        }
        return answers.values.none { it == null }
    }

    private fun ended(pairing: Pairing): List<UnpairedSource> =
        pairing.sources.map { UnpairedSource(pairing.couchdog, it.key, it.sourceId, it.app, it.had, it.own) }

    private fun remember(kept: List<UnpairedSource>, more: List<UnpairedSource>): List<UnpairedSource> = (kept + more).distinct()

    private fun freshen() {
        if (clock.instant() >= code.madeAt.plus(CODE_FOR)) renew(ranOut = true)
    }

    /** A new code in place of the one shown, which [ranOut] unused (else it was used, or guessed at too often). */
    private fun renew(ranOut: Boolean = false) {
        if (ranOut) expired.addLast(code.value)
        while (expired.size > EXPIRED_KEPT) expired.removeFirst()
        code = newCode()
        wrongTries = 0
    }

    private fun newCode(): Code {
        val value = "%06d".format(random.nextInt(MILLION))
        val made = Code(value, clock.instant())
        val check = certificateCheck?.let { ", certificate check $it" } ?: ""
        log.info("Pairing code: {} (for 10 minutes{})", PairingCode.show(value), check)
        return made
    }

    private fun newStream(key: String): String {
        val bytes = ByteArray(STREAM_BYTES).also(random::nextBytes)
        return "$key-" + bytes.joinToString("") { "%02x".format(it) }
    }

    private fun secret(): String {
        val bytes = ByteArray(TOKEN_BYTES).also(random::nextBytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    companion object {
        private val log = LoggerFactory.getLogger(Pairings::class.java)
        val CODE_FOR: Duration = Duration.ofMinutes(10)
        private val HOUR = Duration.ofHours(1)
        private const val CALLS_AN_HOUR = 20
        private const val WRONG_TRIES = 5
        private const val EXPIRED_KEPT = 10
        private const val MILLION = 1_000_000
        private const val MIN_TOKEN = 32
        private const val TOKEN_BYTES = 32
        private const val STREAM_BYTES = 6
        private val CODE = Regex("^[0-9]{6}$")
        private val FINGERPRINT = Regex("^[0-9a-f]{64}$")

        /** The whole request, as one value to compare a repeat with. */
        private fun fingerprint(request: PairRequest): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(ProtocolJson.encodeToString(PairRequest.serializer(), request).toByteArray())

        fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
