package relayarr.setup

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory
import relayarr.arr.ApiException
import relayarr.arr.arr
import relayarr.arr.get
import relayarr.arr.str
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** A step refused outright, or settings that won't stay set: final for this start. */
private class Final(message: String) : Exception(message)

/**
 * One change to one app: [what] it is, in words for the log, and how it's made. One Relayarr needs to work has [need]:
 * what it puts in place, in a few words for someone who doesn't know the app ("its link to SABnzbd"). In the household's
 * own app, only those are made, and only when they ask; the rest are Relayarr's preferences, for the apps it installed.
 *
 * In an app Relayarr installed, [keys] are the things it sets up ([Recipe.managed]): once they're set up
 * ([SetUpRecord]), the step is made again only when Relayarr wants other values for them, or by a repair when it has a
 * [need]; one without is left as the household changed it. One without [keys] is made whenever it's needed. A
 * [blocking] one keeps the rest of the recipe from being read until it's made (the app answers nothing else), so
 * nothing else is recorded as set up meanwhile.
 */
class Step(
    val what: String,
    val keys: Set<String> = emptySet(),
    val need: String? = null,
    /**
     * Whether it changes an app of the household's, though it's made in one Relayarr installed (Prowlarr pushing
     * indexers to their Sonarr): made only when they ask, as in their own app, never by itself.
     */
    val theirs: Boolean = false,
    val blocking: Boolean = false,
    val run: suspend () -> Unit,
)

/** A recipe for an app Relayarr installed: set up by itself ([Setup]). Any other is the household's, only checked. */
interface Owned

/** What one app needs, as of now: each [Step] still to take (none once it's set up). */
interface Recipe {
    /** The app's name, as the log and health say it. */
    val app: String

    /** The steps still to take, read from the app as it is now: none when nothing's missing. */
    suspend fun steps(): List<Step>

    /**
     * In an app Relayarr installed, every thing it sets up, by its key ([Step.keys]), to the values Relayarr wants it set up with, in words of
     * its own (a setting saved on Relayarr's page changes them): known without asking the app.
     */
    fun managed(): Map<String, String> = emptyMap()

    /** Of [managed], what an install from before [SetUpRecord] has set up already: all but what's new since. */
    fun migrated(): Set<String> = managed().keys
}

/**
 * Runs each recipe, on every start and every few minutes. An app Relayarr installed ([Owned]) is set up by itself: steps
 * until there are none left (a step can make another needed, as a custom format added must then be scored), waited for
 * while it's starting, and only what [record] doesn't have as set up already; what it needs that was set up and then
 * changed waits for a [repair]. The household's own app is only read: what Relayarr needs there and it lacks waits too,
 * added by the same [repair] when they ask, and nothing else of it is ever changed. What went wrong, and what's needed,
 * is kept by app for the page and the sources' health.
 */
class Setup(
    private val recipes: List<Recipe>,
    private val retryEvery: Duration = 10.seconds,
    private val attempts: Int = 60,
    private val record: SetUpRecord = SetUpRecord(),
    /** Told an app's name each time a run of its recipe ends with nothing failed or refused. */
    private val setUp: suspend (app: String) -> Unit = {},
) {
    init {
        record.migrate(recipes.filter { it is Owned })
    }

    private val failed = ConcurrentHashMap<String, String>()

    /** What Relayarr needs in each app and it lacks now ([Step.need]): what a [repair] puts in place. */
    private val repairs = ConcurrentHashMap<String, List<String>>()

    /** Of [repairs], what changes an app of the household's ([Step.theirs]): added when they ask, not repaired. */
    private val asked = ConcurrentHashMap<String, List<String>>()

    /** One app's setup at a time: a repair waits for a run under way, and the other way round. */
    private val locks = ConcurrentHashMap<String, Mutex>()

    /** What went wrong setting each app up, in full: for Relayarr's log and page, never Couchdog. */
    private val details = ConcurrentHashMap<String, String>()

    /** The steps each app refused outright (what Relayarr asked, and the app's own words), for the page. */
    private val refusedSteps = ConcurrentHashMap<String, Map<String, String>>()

    /** What couldn't be set up, by app, in words; empty when everything was. */
    val problems: Map<String, String> get() = failed.toMap()

    /**
     * What couldn't be set up of the apps the source [key] runs on (Sonarr for `shows`, Radarr for `films`, and
     * Prowlarr and SABnzbd for both): real failures alone, for its health.
     */
    fun problemsFor(key: String): List<String> = failed.filterKeys(appsOf(key)).values.toList() +
        repairs.filter { (app, said) -> appsOf(key)(app) && said.isNotEmpty() && !failed.containsKey(app) }.keys.sorted()
            .map { "$it needs ${if (installed(it)) "a repair" else "setting up"} on Relayarr's page." }

    /**
     * What Relayarr needs in [app] that it lacks now, in a few words each ("its link to SABnzbd"): in one it installed,
     * what was set up and then changed or removed; in the household's own, what was never added. What [repair] puts in
     * place; empty when nothing's needed.
     */
    fun repairsOf(app: String): List<String> = repairs[app].orEmpty()

    /**
     * Puts in place now what [app] needs ([repairsOf]), and in one Relayarr installed anything never set up, then reads
     * it again. True when nothing's needed any more and nothing was refused ([refusalsOf] and [detailsOf] say what was);
     * false too for an app Relayarr doesn't use.
     */
    suspend fun repair(app: String): Boolean {
        val recipe = recipes.firstOrNull { it.app == app } ?: return false
        runOne(recipe, repairing = true, tries = 1)
        return repairsOf(app).isEmpty() && !failed.containsKey(app)
    }

    /** Of [repairsOf], what changes an app of the household's: Add, not Repair. Every one, in the household's own app. */
    fun asksOf(app: String): List<String> = asked[app].orEmpty()

    /** Whether Relayarr installed [app], so sets it up itself (else it's the household's, only checked). */
    fun installed(app: String): Boolean = recipes.any { it.app == app && it is Owned }

    /** The steps [app] refused outright this start: what Relayarr asked ("add the indexer NZBgeek") to the app's words. */
    fun refusalsOf(app: String): Map<String, String> = refusedSteps[app].orEmpty()

    /**
     * True while [app] hasn't answered yet and is tried again (one starting with Relayarr does so for a while): what
     * [detailsOf] says meanwhile isn't a failure for Relayarr's page to show.
     */
    fun waitingFor(app: String): Boolean = app in waiting

    private val waiting: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** What went wrong setting [app] up, in full, for Relayarr's page; null when nothing did. */
    fun detailsOf(app: String): String? = details[app]

    private fun appsOf(key: String): (String) -> Boolean {
        val own = if (key == "films") "Radarr" else "Sonarr"
        return { app -> app == own || app == "Prowlarr" || app == "SABnzbd" }
    }

    /**
     * Runs every recipe, each app on its own, and waits for them: an app whose run (or repair) is still under way is
     * left to it, so one that's slow to come up, or refuses a step, never holds up the others, now or next time.
     */
    suspend fun run() {
        coroutineScope { start(this) }
    }

    /**
     * Starts every app's run in [scope], as [run] does, without waiting for any: what a loop calls, so none holds it up.
     * Returns the runs started, by app: one whose last is still under way has none.
     */
    fun start(scope: kotlinx.coroutines.CoroutineScope): Map<String, kotlinx.coroutines.Job> = buildMap {
        for (recipe in recipes) {
            val lock = locks.computeIfAbsent(recipe.app) { Mutex() }
            if (!lock.tryLock()) continue
            val run = scope.launch {
                try {
                    runLocked(recipe, repairing = false, tries = attempts)
                } finally {
                    lock.unlock()
                }
            }
            put(recipe.app, run)
        }
    }

    /** The apps whose last Add or Repair didn't work: what it was told is kept, through the checks after it, until the next. */
    private val toldByRepair: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private suspend fun runOne(recipe: Recipe, repairing: Boolean = false, tries: Int = attempts) =
        locks.computeIfAbsent(recipe.app) { Mutex() }.withLock { runLocked(recipe, repairing, tries) }

    private suspend fun runLocked(recipe: Recipe, repairing: Boolean, tries: Int) {
        // Steps an app refused outright are left out for the rest of this start, whatever happens to the others:
        // asking again won't change its mind, and may ask a third party (an indexer) each time.
        val refused = mutableMapOf<String, String>()
        val refusedKeys = mutableSetOf<String>()
        // Asked afresh: what it refused last time is said again only if it's refused again. After an Add or Repair that
        // didn't work, a check in between keeps what it was told, so the page still says why, until the next one.
        if (repairing) toldByRepair -= recipe.app
        val asks = repairing || (recipe is Owned && recipe.app !in toldByRepair)
        if (asks) refusedSteps.remove(recipe.app)
        var attempt = 0
        try {
            while (true) {
                try {
                    apply(recipe, refused, refusedKeys, repairing)
                    if (refused.isEmpty() && (asks || repairsOf(recipe.app).isEmpty())) {
                        toldByRepair -= recipe.app
                        failed.remove(recipe.app)
                        details.remove(recipe.app)
                        refusedSteps.remove(recipe.app)
                        try {
                            setUp(recipe.app)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            log.warn("{} is set up, but what waited for it failed: {}", recipe.app, said(e))
                        }
                    }
                    return
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Final) {
                    if (repairing) toldByRepair += recipe.app
                    failed[recipe.app] = "Relayarr couldn't finish setting up ${recipe.app}. Relayarr's page has the details."
                    details[recipe.app] = "${recipe.app}: ${e.message}"
                    log.warn("{}: {}", recipe.app, e.message)
                    return
                } catch (e: Exception) {
                    if (repairing) toldByRepair += recipe.app
                    failed[recipe.app] = if (repairing) "Relayarr couldn't repair ${recipe.app}. Relayarr's page has the details."
                    else "Relayarr couldn't finish setting up ${recipe.app}: it tries again by itself."
                    details[recipe.app] = if (repairing) "Relayarr couldn't repair ${recipe.app}: ${said(e)}" else "Relayarr couldn't set ${recipe.app} up: ${said(e)}"
                    if (++attempt >= tries) {
                        log.warn("Couldn't set {} up: {}", recipe.app, said(e))
                        return
                    }
                    if (attempt == 1) log.info("{} isn't ready to be set up yet ({}): trying again", recipe.app, said(e))
                    waiting += recipe.app
                    delay(retryEvery)
                }
            }
        } finally {
            waiting -= recipe.app
        }
    }

    private suspend fun apply(recipe: Recipe, refused: MutableMap<String, String>, refusedKeys: MutableSet<String>, repairing: Boolean) {
        val owns = recipe is Owned
        val managed = if (owns) recipe.managed() else emptyMap()
        var taken = 0
        repeat(ROUNDS) {
            // In the household's own app, only what Relayarr needs, and only when they ask.
            // A step changing the household's app ([Step.theirs]) waits for them too, in an app Relayarr installed.
            val all = recipe.steps().filter { owns || it.need != null }
            val wanted = all.filter { it.what !in refused }
            val (steps, held) = wanted.partition { step ->
                if (!owns || step.theirs) repairing
                else step.keys.isEmpty() || (repairing && step.need != null) ||
                    step.keys.any { record.state(recipe.app, it, managed[it].orEmpty()) != SetUpRecord.State.SET_UP }
            }
            // What's needed stays said while it's being put in place: one that fails, or is refused, is still needed.
            val needed = held + steps.filter { repairing } + all.filter { it.what in refused }
            repairs[recipe.app] = needed.mapNotNull { it.need }.distinct()
            asked[recipe.app] = needed.filter { it.theirs || !owns }.mapNotNull { it.need }.distinct()
            if (owns) held.filter { it.need == null }.forEach { log.debug("{}: left as it was changed there: {}", recipe.app, it.what) }
            if (steps.isEmpty()) {
                // Everything else is as set up now, or kept as the household changed it: recorded, so it stays so.
                if (owns && held.none { it.blocking }) record.record(recipe.app, managed - refusedKeys - held.filter { it.theirs }.flatMap { it.keys }.toSet())
                repairs[recipe.app].orEmpty().forEach { log.warn("{} needs {}: {} it on Relayarr's page", recipe.app, it, if (it in asksOf(recipe.app)) "add" else "repair") }
                if (taken == 0 && refused.isEmpty()) log.debug("{} is set up: nothing to change", recipe.app)
                if (refused.isNotEmpty()) throw Final("refused what Relayarr set: ${refused.values.joinToString("; ")}")
                return
            }
            // Each step on its own: one that fails never stops the others.
            val failures = steps.mapNotNull { step ->
                log.info("{}: {}", recipe.app, step.what)
                try {
                    step.run()
                    taken++
                    if (owns) record.record(recipe.app, step.keys.associateWith { managed[it].orEmpty() })
                    null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    step to e
                }
            }
            failures.filter { (_, e) -> e is ApiException && e.status in REFUSED }.forEach { (step, e) ->
                refused[step.what] = "couldn't ${step.what} (${said(e)})"
                refusedKeys += step.keys
                refusedSteps[recipe.app] = refusedSteps[recipe.app].orEmpty() + (step.what to said(e))
                log.warn("{} refused: couldn't {} ({})", recipe.app, step.what, said(e))
            }
            val transient = failures.filterNot { (_, e) -> e is ApiException && e.status in REFUSED }
            if (transient.isNotEmpty()) error(transient.joinToString("; ") { (step, e) -> "couldn't ${step.what} (${said(e)})" })
        }
        // A setting that's set and set again: final for this start, never retried.
        throw Final("its settings keep changing back after Relayarr sets them" + refused.values.joinToString("") { "; $it" })
    }

    private companion object {
        val log = LoggerFactory.getLogger(Setup::class.java)

        /** Rounds of steps before giving up: each round's steps can need a few more, never many. */
        const val ROUNDS = 4

        /** An app's answers that mean it looked and said no. */
        val REFUSED = 400..499
    }
}

/**
 * What an exception says, fit for the log and health: an app's own words for a refusal, "didn't answer" for a
 * timeout or a connection that failed, and never an address's query (which could carry a key).
 */
fun said(e: Throwable): String = when (e) {
    is ApiException -> "${e.service}: ${e.said.ifBlank { "HTTP ${e.status}" }}"
    is java.io.IOException, is kotlinx.coroutines.TimeoutCancellationException -> "it didn't answer"
    // An address's query (where SABnzbd's key would be) never: the address alone stays.
    else -> (e.message ?: e.toString()).replace(Regex("""(https?://[^\s?\]]+)\?[^\s\]]*"""), "$1")
}

/** What the apps answer in place of a secret they keep (an API key, a password). */
private val MASKED = Regex("^\\*+$")

/** A setting's value in an app's `fields` list, by its name. */
fun JsonElement?.field(name: String): JsonElement? = this["fields"].arr().firstOrNull { it["name"].str() == name }?.get("value")

/** [this] with its `fields` named in [values] set to them (others as they were). */
fun JsonObject.withFields(values: Map<String, JsonElement>): JsonObject = JsonObject(
    this + ("fields" to JsonArray(this["fields"].arr().map { f ->
        values[f["name"].str()]?.let { JsonObject(f.jsonObject + ("value" to it)) } ?: f
    })),
)

/** Whether [value] is what an app answers in place of a secret it keeps. */
fun masked(value: JsonElement?): Boolean = value is JsonPrimitive && value.isString && MASKED.matches(value.content)

/**
 * Which of [want] differ in [item]'s fields. A secret the app masks can't be read back, so it differs when it isn't
 * the one Relayarr last set there ([secrets], by [itemKey] and the field's name).
 */
fun fieldsDiffering(item: JsonElement, want: Map<String, JsonElement>, secrets: Secrets, itemKey: String): List<String> =
    want.filter { (name, value) ->
        val have = item.field(name)
        if (masked(have)) !secrets.isSet("$itemKey:$name", value.toString()) else have != value
    }.keys.toList()
