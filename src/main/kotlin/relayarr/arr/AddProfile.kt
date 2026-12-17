package relayarr.arr

import kotlinx.serialization.json.JsonElement
import org.slf4j.LoggerFactory
import relayarr.setup.ArrRecipe
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.TimeSource

/**
 * The quality profile a title Relayarr adds to [client] gets ([titles] is where the app lists its titles:
 * `/api/v3/series` or `/api/v3/movie`):
 * - in an app that's Relayarr's own ([owns]), the one [chosen] names (one of Relayarr's two, [ArrRecipe.PROFILES], or
 *   any the household made there), where the app has it; else Relayarr's "Relayarr HD-1080p" (else the app's first);
 * - in the household's, the household's own profiles, never Relayarr's: the one [chosen] names (on Relayarr's page,
 *   or `RELAYARR_SONARR_PROFILE` / `RELAYARR_RADARR_PROFILE`), else the one most of its titles use (a tie goes to the
 *   one the app lists first), else, with no titles yet, its "HD-1080p" (Sonarr's and Radarr's stock one), else the
 *   first it lists.
 *
 * The most-used one is worked out at setup ([warm]) and kept by name for [KEPT_FOR]: an add reads only the profiles'
 * list, and the whole library again only once that's passed or the kept profile is gone.
 */
class AddProfile(
    private val client: ApiClient,
    private val titles: String,
    private val owns: Boolean,
    chosen: String? = null,
    private val keptFor: Duration = KEPT_FOR,
    private val time: TimeSource = TimeSource.Monotonic,
) {
    /** The profile chosen by name, or null for the one most of its titles use. */
    val chosen: String? = chosen?.trim()?.takeIf { it.isNotEmpty() }
    private val said = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /** The most-used pick, by name, and when it was worked out. */
    @Volatile private var keptName: String? = null
    @Volatile private var keptAt: kotlin.time.TimeMark? = null

    /** The profile's id, read from the app as it is now. */
    suspend fun id(): Int {
        val profiles = client.get("/api/v3/qualityprofile").arr()
        if (owns) {
            val named = chosen?.let { name -> profiles.firstOrNull { it["name"].str().equals(name, ignoreCase = true) } }
            if (chosen != null && named == null) once("missing:$chosen") { log.warn("{} has no quality profile called \"{}\": titles are added with \"{}\"", client.name, chosen, ArrRecipe.PROFILE_1080) }
            return (named ?: profiles.firstOrNull { it["name"].str() == ArrRecipe.PROFILE_1080 } ?: profiles.first())["id"].int()!!
        }
        return (named(profiles) ?: mostUsed(profiles))["id"].int()!!
    }

    /** Works out the most-used pick now, unless it's kept (setup does, so an add needn't read the library). */
    suspend fun warm() {
        if (owns) return
        val profiles = client.get("/api/v3/qualityprofile").arr()
        if (named(profiles) == null) mostUsed(profiles)
    }

    /** The chosen profile, where the household has it; Relayarr's own are never theirs. */
    private fun named(profiles: List<JsonElement>): JsonElement? {
        val name = chosen ?: return null
        if (ArrRecipe.PROFILES.any { name.equals(it.name, ignoreCase = true) }) {
            once("relayarr:$name") { log.warn("{}: \"{}\" is Relayarr's own profile, not one of yours: titles are added with the one most of your titles use", client.name, name) }
            return null
        }
        return profiles.firstOrNull { it["name"].str().equals(name, ignoreCase = true) } ?: run {
            once("missing:$name") { log.warn("{} has no quality profile called \"{}\" ({}): titles are added with the one most of its titles use", client.name, name, profiles.mapNotNull { it["name"].str() }.filter { n -> ArrRecipe.PROFILES.none { it.name == n } }.joinToString()) }
            null
        }
    }

    /** The most-used pick: kept by name while it's fresh and the app still has it, else worked out from the library. */
    private suspend fun mostUsed(profiles: List<JsonElement>): JsonElement {
        val name = keptName
        val fresh = keptAt?.let { it.elapsedNow() < keptFor } == true
        if (name != null && fresh) profiles.firstOrNull { it["name"].str() == name }?.let { return it }
        val picked = pick(profiles, client.get(titles).arr().map { it["qualityProfileId"].int() })!!
        val pickedName = picked["name"].str()!!
        if (pickedName != name) log.info("{}: what Relayarr adds gets the profile \"{}\"", client.name, pickedName)
        keptName = pickedName
        keptAt = time.markNow()
        return picked
    }

    private inline fun once(key: String, say: () -> Unit) {
        if (said.add(key)) say()
    }

    companion object {
        private val log = LoggerFactory.getLogger(AddProfile::class.java)

        /** The profile stock Sonarr and Radarr both start with, picked when the household has no titles yet. */
        const val STOCK = "HD-1080p"

        /** How long the most-used pick is kept before the library is read again. */
        val KEPT_FOR: Duration = 6.hours

        /**
         * The household's profile, of [profiles] (in the app's order), when none is chosen: the one most of [used]
         * (each title's profile id) is, else [STOCK], else the first. Relayarr's own profiles are never picked unless
         * they're the only ones. Null only when there are no profiles at all.
         */
        fun pick(profiles: List<JsonElement>, used: List<Int?>): JsonElement? {
            val theirs = profiles.filter { p -> ArrRecipe.PROFILES.none { it.name == p["name"].str() } }.ifEmpty { profiles }
            val counts = used.filterNotNull().groupingBy { it }.eachCount()
            // maxByOrNull keeps the first of equals: a tie goes to the one the app lists first.
            return theirs.filter { (counts[it["id"].int()] ?: 0) > 0 }.maxByOrNull { counts.getValue(it["id"].int()!!) }
                ?: theirs.firstOrNull { it["name"].str() == STOCK }
                ?: theirs.firstOrNull()
        }
    }
}
