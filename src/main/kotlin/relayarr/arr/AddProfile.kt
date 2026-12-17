package relayarr.arr

import kotlinx.serialization.json.JsonElement
import org.slf4j.LoggerFactory
import relayarr.setup.ArrRecipe

/**
 * The quality profile a title Relayarr adds to [client] gets ([titles] is where the app lists its titles:
 * `/api/v3/series` or `/api/v3/movie`):
 * - in an app that's Relayarr's own ([owns]), its own profile, "Relayarr HD-1080p" (else the app's first);
 * - in the household's, the household's own profiles, never Relayarr's: the one [chosen] names (on Relayarr's page,
 *   or `RELAYARR_SONARR_PROFILE` / `RELAYARR_RADARR_PROFILE`), else the one most of its titles use (a tie goes to the
 *   one the app lists first), else, with no titles yet, its "HD-1080p" (Sonarr's and Radarr's stock one), else the
 *   first it lists.
 */
class AddProfile(
    private val client: ApiClient,
    private val titles: String,
    private val owns: Boolean,
    private val chosen: String? = null,
) {
    @Volatile private var saidMissing: String? = null

    /** The profile's id, read from the app as it is now. */
    suspend fun id(): Int {
        val profiles = client.get("/api/v3/qualityprofile").arr()
        if (owns) return (profiles.firstOrNull { it["name"].str() == ArrRecipe.PROFILE } ?: profiles.first())["id"].int()!!
        val wanted = chosen?.trim()?.takeIf { it.isNotEmpty() }
        val named = wanted?.let { name -> profiles.firstOrNull { it["name"].str().equals(name, ignoreCase = true) } }
        if (wanted != null && named == null && saidMissing != wanted) {
            saidMissing = wanted
            log.warn("{} has no quality profile called \"{}\" ({}): titles are added with the one most of its titles use", client.name, wanted, profiles.mapNotNull { it["name"].str() }.joinToString())
        }
        // Its titles are read only when they decide it.
        return (named ?: pick(profiles, client.get(titles).arr().map { it["qualityProfileId"].int() }))!!["id"].int()!!
    }

    companion object {
        private val log = LoggerFactory.getLogger(AddProfile::class.java)

        /** The profile stock Sonarr and Radarr both start with, picked when the household has no titles yet. */
        const val STOCK = "HD-1080p"

        /**
         * The household's profile, of [profiles] (in the app's order), when none is chosen: the one most of [used]
         * (each title's profile id) is, else [STOCK], else the first. Relayarr's own profile is never picked unless
         * it's the only one. Null only when there are no profiles at all.
         */
        fun pick(profiles: List<JsonElement>, used: List<Int?>): JsonElement? {
            val theirs = profiles.filter { it["name"].str() != ArrRecipe.PROFILE }.ifEmpty { profiles }
            val counts = used.filterNotNull().groupingBy { it }.eachCount()
            // maxByOrNull keeps the first of equals: a tie goes to the one the app lists first.
            return theirs.filter { (counts[it["id"].int()] ?: 0) > 0 }.maxByOrNull { counts.getValue(it["id"].int()!!) }
                ?: theirs.firstOrNull { it["name"].str() == STOCK }
                ?: theirs.firstOrNull()
        }
    }
}
