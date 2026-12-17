package relayarr.popular

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import relayarr.arr.ApiClient
import relayarr.arr.arr
import relayarr.arr.bool
import relayarr.arr.get
import relayarr.arr.int
import relayarr.arr.str

/**
 * Sonarr's or Radarr's popular settings, each scored in the profile the titles Relayarr adds get ([profileId]):
 * - "Only the title's original language": a custom format matching any language but the title's original one
 *   ([LANGUAGE]), scored [LANGUAGE_SCORE], so such releases are turned down; off, scored 0.
 * - "Prefer smaller files": a custom format for x265/HEVC releases ([X265]), scored [X265_SCORE]; off, 0.
 *
 * A format is found by what it matches, never by its name, so the household's own equivalent is used rather than a
 * second one added beside it; one is added only where there's none. Formats stay once added: Sonarr and Radarr list
 * every format in every profile, so turning one off is its score back to 0.
 *
 * A switch is scored the same in the [others] profiles too (Relayarr's other profile, in an app it owns), so choosing
 * another of them keeps what was switched; a score the household gave there itself stays as it is.
 */
class ArrSettings(
    private val client: ApiClient,
    private val profileId: suspend () -> Int,
    private val others: suspend () -> List<Int> = { emptyList() },
) {
    /** One of the two formats: how it's recognised, how it's made, and its score when on. */
    enum class Format(val title: String, val formatName: String, val onScore: Int) {
        LANGUAGE("Only the title's original language", "Not original language", LANGUAGE_SCORE),
        X265("Prefer smaller files (x265)", "x265", X265_SCORE);

        val key: String get() = name.lowercase()

        /** Whether [format] matches what this one does: its one condition, as the app answers it. */
        fun matches(format: JsonElement): Boolean {
            val specs = format["specifications"].arr()
            if (specs.size != 1) return false
            val spec = specs.single()
            val negate = spec["negate"].bool() == true
            val value = spec.fieldValue()
            return when (this) {
                LANGUAGE -> spec["implementation"].str() == "LanguageSpecification" && negate && value.int() == ORIGINAL_LANGUAGE &&
                    spec.field("exceptLanguage").bool() != true
                X265 -> spec["implementation"].str() == "ReleaseTitleSpecification" && !negate && value.str()?.let(::findsX265) == true
            }
        }

        /** The format as Relayarr adds it, named [name]. */
        fun made(name: String) = buildJsonObject {
            put("name", name)
            put("includeCustomFormatWhenRenaming", false)
            putJsonArray("specifications") {
                add(buildJsonObject {
                    when (this@Format) {
                        LANGUAGE -> {
                            put("name", "Not original language")
                            put("implementation", "LanguageSpecification")
                            put("negate", true)
                            put("required", true)
                            putJsonArray("fields") { add(buildJsonObject { put("name", "value"); put("value", ORIGINAL_LANGUAGE) }) }
                        }
                        X265 -> {
                            put("name", "x265")
                            put("implementation", "ReleaseTitleSpecification")
                            put("negate", false)
                            put("required", true)
                            putJsonArray("fields") { add(buildJsonObject { put("name", "value"); put("value", X265_TITLE) }) }
                        }
                    }
                })
            }
        }
    }

    /**
     * How a format stands now: the profile it's read in, the household's format that matches (if any) and its score
     * there. On is Relayarr's score, off is none; any other is the household's own ([own]), which only an explicit
     * On or Off changes.
     */
    data class State(val profile: String, val format: String?, val score: Int, val onScore: Int) {
        val on: Boolean get() = format != null && score == onScore
        val own: Boolean get() = format != null && score != 0 && score != onScore
    }

    /** [format] as it stands now, read from the app. */
    suspend fun read(format: Format): State {
        val profile = client.get("/api/v3/qualityprofile/${profileId()}")
        val found = client.get("/api/v3/customformat").arr().firstOrNull(format::matches)
        val score = found?.let { f -> profile["formatItems"].arr().firstOrNull { it["format"].int() == f["id"].int() }?.get("score").int() } ?: 0
        return State(profile["name"].str().orEmpty(), found?.get("name").str(), score, format.onScore)
    }

    /** The changes turning [format] [on] (or off) takes: none when it's already so. */
    suspend fun changes(format: Format, on: Boolean): List<Change> {
        val id = profileId()
        val profile = client.get("/api/v3/qualityprofile/$id")
        val profileName = profile["name"].str().orEmpty()
        val formats = client.get("/api/v3/customformat").arr()
        val found = formats.firstOrNull(format::matches)
        val want = if (on) format.onScore else 0
        val alike = (others() - id).distinct().map { client.get("/api/v3/qualityprofile/$it") }
        if (found == null) {
            if (!on) return emptyList()
            val taken = formats.mapNotNull { it["name"].str()?.lowercase() }.toSet()
            val name = listOf(format.formatName, "${format.formatName} (Relayarr)").firstOrNull { it.lowercase() !in taken } ?: "${format.formatName} (Relayarr ${formats.size})"
            val made = suspend { client.get("/api/v3/customformat").arr().firstOrNull { it["name"].str() == name }?.get("id").int() ?: error("the custom format \"$name\" wasn't there once added") }
            return listOf(Change("add the custom format \"$name\"") { client.post("/api/v3/customformat", format.made(name)) }) +
                (listOf(profile) + alike).map { p ->
                    Change("score \"$name\" $want in the profile \"${p["name"].str().orEmpty()}\"") { score(p["id"].int()!!, made(), name, want) }
                }
        }
        val name = found["name"].str().orEmpty()
        val formatId = found["id"].int()!!
        fun scoreIn(p: JsonElement) = p["formatItems"].arr().firstOrNull { it["format"].int() == formatId }?.get("score").int() ?: 0
        val now = scoreIn(profile)
        // The others follow unless the household scored the format its own way there.
        val following = alike.filter { scoreIn(it) != want && scoreIn(it) in setOf(0, format.onScore) }
        return (listOf(profile).takeIf { now != want }.orEmpty() + following).map { p ->
            Change("score \"$name\" $want in the profile \"${p["name"].str().orEmpty()}\" (it was ${scoreIn(p)})") { score(p["id"].int()!!, formatId, name, want) }
        }
    }

    /** Scores the format [formatId] [score] in the profile [profileId], read afresh, everything else in it as it was. */
    private suspend fun score(profileId: Int, formatId: Int, name: String, score: Int) {
        val profile = client.get("/api/v3/qualityprofile/$profileId").jsonObject
        val items = profile["formatItems"].arr()
        val scored = items.map { item -> if (item["format"].int() == formatId) JsonObject(item.jsonObject + ("score" to JsonPrimitive(score))) else item }
            .let { list ->
                if (list.any { it["format"].int() == formatId }) list
                else list + buildJsonObject { put("format", formatId); put("name", name); put("score", score) }
            }
        client.put("/api/v3/qualityprofile/$profileId", JsonObject(profile + ("formatItems" to JsonArray(scored))))
    }

    companion object {
        /** The language the apps call "Original": the title's own. */
        const val ORIGINAL_LANGUAGE = -2
        const val LANGUAGE_SCORE = -10000

        /** A nudge, not a rule: among releases otherwise alike, the x265 one. */
        const val X265_SCORE = 50
        const val X265_TITLE = """[xh][ ._-]?265|\bHEVC(\b|\d)"""

        private fun JsonElement.fieldValue(): JsonElement? = field("value")

        private val X265_TITLES = listOf("Show.S01E01.1080p.WEB.x265-GRP", "Film.2024.1080p.BluRay.HEVC-GRP", "Show.S01E01.1080p.WEB.h265-GRP")
        private val OTHER_TITLES = listOf("Show.S01E01.1080p.WEB.x264-GRP", "Film.2024.1080p.BluRay.AVC-GRP")

        /**
         * Whether a release-title [pattern] finds x265 releases: one plainly about x265, HEVC or h265 (no lookaround,
         * which can mean the opposite), matching sample x265 titles and not others, as the apps match (ignoring case).
         */
        fun findsX265(pattern: String): Boolean {
            val lower = pattern.lowercase()
            if ("(?" in lower.replace("(?i)", "").replace("(?:", "")) return false
            if (listOf("265", "hevc").none { it in lower }) return false
            val regex = runCatching { Regex(pattern, RegexOption.IGNORE_CASE) }.getOrNull() ?: return false
            return X265_TITLES.any { regex.containsMatchIn(it) } && OTHER_TITLES.none { regex.containsMatchIn(it) }
        }

        private fun JsonElement.field(name: String): JsonElement? = this["fields"].arr().firstOrNull { it["name"].str() == name }?.get("value")
    }
}
