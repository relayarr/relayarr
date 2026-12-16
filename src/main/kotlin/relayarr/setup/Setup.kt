package relayarr.setup

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
 * How Relayarr sets the apps up, on every start (`RELAYARR_SETUP`):
 * - [OWN]: they're Relayarr's own (its compose file made them): every setting of its recipe is set to the recipe's
 *   value, and anything else the household changed stays.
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

    /**
     * Whether Relayarr may act on the apps at all: its own, or the household's once they've chosen to let it ([ADOPT]).
     * In [PLAN] and [OFF] it only reads them: no setting, and no command either.
     */
    val acts: Boolean get() = this == OWN || this == ADOPT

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
 */
class Step(val what: String, val suggestion: Boolean = false, val run: suspend () -> Unit)

/** A recipe for an app Relayarr runs itself: its own, set up as [SetupMode.OWN] whatever `RELAYARR_SETUP` says. */
interface Owned

/** What one app needs, as of now: each [Step] still to take (none once it's set up). */
interface Recipe {
    /** The app's name, as the log and health say it. */
    val app: String

    /** The steps still to take, read from the app as it is now: none when nothing's missing. */
    suspend fun steps(): List<Step>
}

/**
 * Runs each recipe, on every start: steps until there are none left (a step can make another needed, as a custom
 * format added must then be scored), each app waited for while it's starting. What went wrong, and what's only
 * suggested, is kept by app for the sources' health.
 */
class Setup(
    private val recipes: List<Recipe>,
    private val mode: SetupMode,
    private val retryEvery: Duration = 10.seconds,
    private val attempts: Int = 60,
) {
    private val failed = ConcurrentHashMap<String, String>()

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
    fun problemsFor(key: String): List<String> = failed.filterKeys(appsOf(key)).values.toList()

    /** The steps [app] refused outright this start: what Relayarr asked ("add the indexer NZBgeek") to the app's words. */
    fun refusalsOf(app: String): Map<String, String> = refusedSteps[app].orEmpty()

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

    private suspend fun runOne(recipe: Recipe) {
        // Steps an app refused outright are left out for the rest of this start, whatever happens to the others:
        // asking again won't change its mind, and may ask a third party (an indexer) each time.
        val refused = mutableMapOf<String, String>()
        // Asked afresh: what it refused last time is said again only if it's refused again.
        refusedSteps.remove(recipe.app)
        var attempt = 0
        while (true) {
            try {
                apply(recipe, refused)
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
                failed[recipe.app] = "Relayarr couldn't finish setting up ${recipe.app}: it tries again by itself."
                details[recipe.app] = "Relayarr couldn't set ${recipe.app} up: ${said(e)}"
                if (++attempt >= attempts) {
                    log.warn("Couldn't set {} up: {}", recipe.app, said(e))
                    return
                }
                if (attempt == 1) log.info("{} isn't ready to be set up yet ({}): trying again", recipe.app, said(e))
                delay(retryEvery)
            }
        }
    }

    private suspend fun apply(recipe: Recipe, refused: MutableMap<String, String>) {
        // An app Relayarr runs is its own; the household's are as RELAYARR_SETUP says.
        val mode = if (recipe is Owned) SetupMode.OWN else mode
        var taken = 0
        repeat(ROUNDS) {
            val all = recipe.steps()
            val suggestions = all.filter { it.suggestion && !mode.owns }
            suggested[recipe.app] = suggestions.map { "Relayarr suggests that ${recipe.app} ${it.what}" }
            val steps = all.filter { (!it.suggestion || mode.owns) && it.what !in refused }
            if (mode == SetupMode.PLAN) {
                steps.forEach { log.info("Would {} in {}", it.what, recipe.app) }
                suggestions.forEach { log.info("Would suggest that {} {}", recipe.app, it.what) }
                suggested[recipe.app] = suggested.getValue(recipe.app) + steps.map { "Relayarr would ${it.what} in ${recipe.app}" }
                return
            }
            suggestions.forEach { log.info("Suggested, not done: {} {}", recipe.app, it.what) }
            if (steps.isEmpty()) {
                if (taken == 0 && refused.isEmpty()) log.info("{} is set up: nothing to change", recipe.app)
                if (refused.isNotEmpty()) throw Final("refused what Relayarr set: ${refused.values.joinToString("; ")}")
                return
            }
            // Each step on its own: one that fails never stops the others.
            val failures = steps.mapNotNull { step ->
                log.info("{}: {}", recipe.app, step.what)
                try {
                    step.run()
                    taken++
                    null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    step to e
                }
            }
            failures.filter { (_, e) -> e is ApiException && e.status in REFUSED }.forEach { (step, e) ->
                refused[step.what] = "couldn't ${step.what} (${said(e)})"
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
