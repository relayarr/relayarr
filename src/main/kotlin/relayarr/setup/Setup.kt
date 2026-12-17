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

/**
 * How Relayarr sets the apps up (`RELAYARR_SETUP`):
 * - [OWN]: they're Relayarr's own (its compose file made them): the first time, every setting of its recipe is set to
 *   the recipe's value; after that, only what was never set up before is ([SetUpRecord]). What was set up and then
 *   changed in the app stays as it is: what Relayarr needs to work is said to need a repair ([Setup.repairsOf]).
 * - [PLAN]: the default, for apps it didn't make: it says in its log, and in its sources' health, what it would add
 *   and what it would suggest, changing nothing: a dry run.
 * - [ADOPT]: once the household has seen the plan. It never edits anything of theirs: it only adds what's missing,
 *   beside what's there, each addition named Relayarr's; what it would change of theirs it only suggests, in the log
 *   and in health.
 * - [OFF]: it doesn't touch them.
 */
enum class SetupMode {
    OWN, ADOPT, PLAN, OFF;

    /** Whether the recipe's values win over what's set (else only what's missing is added, beside theirs). */
    val owns: Boolean get() = this == OWN

    companion object {
        fun parse(text: String?): SetupMode = text?.takeIf { it.isNotBlank() }?.let { value ->
            entries.firstOrNull { it.name.equals(value.trim(), ignoreCase = true) }
                ?: error("RELAYARR_SETUP: \"$value\" isn't own, adopt, plan or off")
        } ?: PLAN
    }
}

/** A step refused outright, or settings that won't stay set: final for this start. */
private class Final(message: String) : Exception(message)

/**
 * One change to one app: [what] it is, in words for the log, and how it's made. A [suggestion] changes something of
 * the household's: never made when adopting, only said.
 *
 * Owning, [keys] are the things it sets up ([Recipe.managed]): once they're set up ([SetUpRecord]), the step is made
 * again only when Relayarr wants other values for them, or by a repair when Relayarr needs them to work ([repair]: what's
 * wrong, in a sentence for someone who doesn't know the app). One without [repair] is a preference: left as it is.
 * One without [keys] is made whenever it's needed. A [blocking] one keeps the rest of the recipe from being read until
 * it's made (the app answers nothing else), so nothing else is recorded as set up meanwhile.
 */
class Step(
    val what: String,
    val suggestion: Boolean = false,
    val keys: Set<String> = emptySet(),
    val repair: String? = null,
    val blocking: Boolean = false,
    val run: suspend () -> Unit,
)

/** A recipe for an app Relayarr runs itself: its own, set up as [SetupMode.OWN] whatever `RELAYARR_SETUP` says. */
interface Owned

/** What one app needs, as of now: each [Step] still to take (none once it's set up). */
interface Recipe {
    /** The app's name, as the log and health say it. */
    val app: String

    /** The steps still to take, read from the app as it is now: none when nothing's missing. */
    suspend fun steps(): List<Step>

    /**
     * Owning, every thing it sets up, by its key ([Step.keys]), to the values Relayarr wants it set up with, in words of
     * its own (a setting saved on Relayarr's page changes them): known without asking the app.
     */
    fun managed(): Map<String, String> = emptyMap()

    /** Of [managed], what an install from before [SetUpRecord] has set up already: all but what's new since. */
    fun migrated(): Set<String> = managed().keys
}

/**
 * Runs each recipe, on every start: steps until there are none left (a step can make another needed, as a custom
 * format added must then be scored), each app waited for while it's starting. Owning, only what [record] doesn't have
 * as set up already is set up; what Relayarr needs that was set up and then changed waits for a [repair]. What went
 * wrong, what needs a repair, and what's only suggested, is kept by app for the sources' health.
 */
class Setup(
    private val recipes: List<Recipe>,
    private val mode: SetupMode,
    private val retryEvery: Duration = 10.seconds,
    private val attempts: Int = 60,
    private val record: SetUpRecord = SetUpRecord(),
) {
    init {
        record.migrate(recipes.filter(::owning))
    }

    private val failed = ConcurrentHashMap<String, String>()

    /** What Relayarr needs in each app that was set up and then changed: a sentence each, for a repair. */
    private val repairs = ConcurrentHashMap<String, List<String>>()

    /** One app's setup at a time: a repair waits for a run under way, and the other way round. */
    private val locks = ConcurrentHashMap<String, Mutex>()

    /** What went wrong setting each app up, in full: for Relayarr's log and page, never Couchdog. */
    private val details = ConcurrentHashMap<String, String>()

    /** The steps each app refused outright (what Relayarr asked, and the app's own words), for the page. */
    private val refusedSteps = ConcurrentHashMap<String, Map<String, String>>()
    private val suggested = ConcurrentHashMap<String, List<String>>()

    /** What couldn't be set up, by app, in words; empty when everything was. */
    val problems: Map<String, String> get() = failed.toMap()

    /**
     * What couldn't be set up of the apps the source [key] runs on (Sonarr for `shows`, Radarr for `films`, and
     * Prowlarr and SABnzbd for both): real failures alone, for its health.
     */
    fun problemsFor(key: String): List<String> = failed.filterKeys(appsOf(key)).values.toList() +
        repairs.filter { (app, said) -> appsOf(key)(app) && said.isNotEmpty() && !failed.containsKey(app) }.keys.sorted().map { "$it needs a repair on Relayarr's page." }

    /**
     * What [app] needs that was set up and has been changed or removed in it since, in a sentence each for someone who
     * doesn't know the app ("Its link to SABnzbd was removed."): what [repair] puts back. Empty when nothing does.
     */
    fun repairsOf(app: String): List<String> = repairs[app].orEmpty()

    /**
     * Puts back now what [app] needs that was changed ([repairsOf]), and anything never set up, then reads it again.
     * True when nothing needs a repair any more and nothing was refused ([refusalsOf] and [detailsOf] say what was);
     * false too for an app Relayarr doesn't set up.
     */
    suspend fun repair(app: String): Boolean {
        val recipe = recipes.firstOrNull { it.app == app && owning(it) } ?: return false
        runOne(recipe, repairing = true, tries = 1)
        return repairsOf(app).isEmpty() && !failed.containsKey(app)
    }

    private fun owning(recipe: Recipe) = recipe is Owned || mode.owns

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

    /**
     * What's only suggested, or planned, for the apps the source [key] runs on: never a problem (a household's apps
     * that work are fine), so never in health; for the log and Relayarr's own page.
     */
    fun notesFor(key: String): List<String> = suggested.filterKeys(appsOf(key)).values.flatten()

    private fun appsOf(key: String): (String) -> Boolean {
        val own = if (key == "films") "Radarr" else "Sonarr"
        return { app -> app == own || app == "Prowlarr" || app == "SABnzbd" }
    }

    private val running = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Runs every recipe, each app on its own; false when a run is already under way (it does the same). */
    suspend fun run(): Boolean {
        if (!running.compareAndSet(false, true)) return false
        try {
            // Each app on its own: one that's slow to come up, or refuses a step, never holds up the others.
            coroutineScope { recipes.filter { it is Owned || mode != SetupMode.OFF }.forEach { launch { runOne(it) } } }
        } finally {
            running.set(false)
        }
        return true
    }

    private suspend fun runOne(recipe: Recipe, repairing: Boolean = false, tries: Int = attempts) =
        locks.computeIfAbsent(recipe.app) { Mutex() }.withLock { runLocked(recipe, repairing, tries) }

    private suspend fun runLocked(recipe: Recipe, repairing: Boolean, tries: Int) {
        // Steps an app refused outright are left out for the rest of this start, whatever happens to the others:
        // asking again won't change its mind, and may ask a third party (an indexer) each time.
        val refused = mutableMapOf<String, String>()
        val refusedKeys = mutableSetOf<String>()
        // Asked afresh: what it refused last time is said again only if it's refused again.
        refusedSteps.remove(recipe.app)
        var attempt = 0
        try {
            while (true) {
                try {
                    apply(recipe, refused, refusedKeys, repairing)
                    if (refused.isEmpty()) {
                        failed.remove(recipe.app)
                        details.remove(recipe.app)
                        refusedSteps.remove(recipe.app)
                    }
                    return
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Final) {
                    failed[recipe.app] = "Relayarr couldn't finish setting up ${recipe.app}. Relayarr's page has the details."
                    details[recipe.app] = "${recipe.app}: ${e.message}"
                    log.warn("{}: {}", recipe.app, e.message)
                    return
                } catch (e: Exception) {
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
        // An app Relayarr runs is its own; the household's are as RELAYARR_SETUP says.
        val mode = if (recipe is Owned) SetupMode.OWN else mode
        val managed = if (mode.owns) recipe.managed() else emptyMap()
        var taken = 0
        repeat(ROUNDS) {
            val all = recipe.steps()
            val suggestions = all.filter { it.suggestion && !mode.owns }
            suggested[recipe.app] = suggestions.map { "Relayarr suggests that ${recipe.app} ${it.what}" }
            val (steps, held) = all.filter { (!it.suggestion || mode.owns) && it.what !in refused }.partition { step ->
                !mode.owns || step.keys.isEmpty() || (repairing && step.repair != null) ||
                    step.keys.any { record.state(recipe.app, it, managed[it].orEmpty()) != SetUpRecord.State.SET_UP }
            }
            if (mode.owns) {
                repairs[recipe.app] = held.mapNotNull { it.repair }.distinct()
                held.filter { it.repair == null }.forEach { log.debug("{}: left as it was changed there: {}", recipe.app, it.what) }
            }
            if (mode == SetupMode.PLAN) {
                steps.forEach { log.info("Would {} in {}", it.what, recipe.app) }
                suggestions.forEach { log.info("Would suggest that {} {}", recipe.app, it.what) }
                suggested[recipe.app] = suggested.getValue(recipe.app) + steps.map { "Relayarr would ${it.what} in ${recipe.app}" }
                return
            }
            suggestions.forEach { log.info("Suggested, not done: {} {}", recipe.app, it.what) }
            if (steps.isEmpty()) {
                // Everything else is as set up now, or kept as the household changed it: recorded, so it stays so.
                if (mode.owns && held.none { it.blocking }) record.record(recipe.app, managed - refusedKeys)
                repairs[recipe.app].orEmpty().forEach { log.warn("{} needs a repair on Relayarr's page: {}", recipe.app, it) }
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
                    if (mode.owns) record.record(recipe.app, step.keys.associateWith { managed[it].orEmpty() })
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
