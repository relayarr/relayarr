package relayarr.setup

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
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

/** Where Sonarr's or Radarr's webhook reaches Relayarr ([url], as `…/hooks/sonarr`), and the password it signs in with. */
data class HookTarget(val url: String, val secret: String)

/** Where SABnzbd is, as Sonarr and Radarr reach it, and its key. */
data class SabTarget(val host: String, val port: Int, val useSsl: Boolean, val apiKey: String)

/**
 * Sonarr's or Radarr's recipe:
 * - its root folder, [folder];
 * - hardlinks on, and the recycle bin in [recycle], kept 7 days;
 * - owning, Relayarr's own profile, "Relayarr HD-1080p": the best copy there is, 1080p first, else 720p, else DVD or
 *   SD (never cinema copies, disc images, remuxes or 4K), upgrading until WEB 1080p (not Blu-ray, which would fetch
 *   every web 1080p film again); and with [avoidOpus] (`RELAYARR_AVOID_OPUS`, for TV devices that can't play Opus
 *   audio), the custom format "Relayarr Opus audio" (release title `\bOPUS\b`), scored -10000 in it;
 * - SABnzbd ([sab]) as its download client, in its category.
 *
 * Owning ([SetupMode.owns]), each is set to the recipe's value. Adopting, nothing of the household's is edited: what
 * Relayarr adds is its own, named so (its download client where there's none at all, a root folder where there's none
 * at all), and the rest (hardlinks, the recycle bin) is only suggested. Adopting adds no profile: titles get the
 * household's own ([relayarr.arr.AddProfile]), and Relayarr's profile, where an older Relayarr added one, is removed
 * once no title uses it. A key it sets, which the app then masks, is set again when it changed ([secrets]).
 */
class ArrRecipe(
    private val client: ApiClient,
    private val films: Boolean,
    private val folder: String,
    private val recycle: String,
    private val sab: SabTarget?,
    private val mode: SetupMode,
    private val avoidOpus: Boolean = false,
    private val secrets: Secrets = Secrets(),
    private val hook: HookTarget? = null,
    /** Which of the household's profiles what Relayarr adds gets: worked out here, adopting, so adds needn't read the library. */
    private val addProfile: relayarr.arr.AddProfile? = null,
) : Recipe {
    override val app: String get() = client.name

    override suspend fun steps(): List<Step> = buildList {
        rootFolder()?.let(::add)
        addAll(mediaManagement())
        addAll(formatAndProfile())
        downloadClient()?.let(::add)
        webhook()?.let(::add)
    }

    /**
     * The "Relayarr" connection: the app's webhook to Relayarr, on everything that changes a download or the library
     * (spec §7's events). Relayarr's own, so it's kept as it should be when adopting too, beside the household's.
     */
    private suspend fun webhook(): Step? {
        val hook = hook ?: return null
        val url = hook.url.trimEnd('/') + if (films) "/radarr" else "/sonarr"
        val want = mapOf(
            "url" to JsonPrimitive(url),
            "method" to JsonPrimitive(1),
            "username" to JsonPrimitive(HOOK_USER),
            "password" to JsonPrimitive(hook.secret),
        )
        val secretKey = "$app:webhook"
        val ours = client.get("/api/v3/notification").arr().firstOrNull { it["name"].str() == HOOK_NAME }
        if (ours == null) {
            return Step("add the \"$HOOK_NAME\" webhook, to $url") {
                val schema = client.get("/api/v3/notification/schema").arr().first { it["implementation"].str() == "Webhook" }.jsonObject
                client.post("/api/v3/notification", withEvents(JsonObject(schema.withFields(want) + ("name" to JsonPrimitive(HOOK_NAME)))), "forceSave" to true)
                secrets.set("$secretKey:password", want.getValue("password").toString())
            }
        }
        val differing = fieldsDiffering(ours, want, secrets, secretKey)
        val events = withEvents(ours.jsonObject) != ours
        if (differing.isEmpty() && !events) return null
        return Step("set the \"$HOOK_NAME\" webhook's ${(differing + if (events) listOf("events") else emptyList()).joinToString()}") {
            client.put("/api/v3/notification/${ours["id"].int()}", withEvents(ours.jsonObject.withFields(want)), "forceSave" to true)
            secrets.set("$secretKey:password", want.getValue("password").toString())
        }
    }

    /** [notification] on the events Relayarr follows, each one the app has. */
    private fun withEvents(notification: JsonObject): JsonObject =
        JsonObject(notification + HOOK_EVENTS.filter { notification["supports" + it.replaceFirstChar(Char::uppercase)].bool() == true }.associateWith { JsonPrimitive(true) })

    /** Its root folder: owning, always; adopting, only where it has none at all. */
    private suspend fun rootFolder(): Step? {
        val roots = client.get("/api/v3/rootfolder").arr()
        if (roots.any { it["path"].str()?.trimEnd('/') == folder.trimEnd('/') }) return null
        if (!mode.owns && roots.isNotEmpty()) return null
        return Step("add the root folder $folder") { client.post("/api/v3/rootfolder", buildJsonObject { put("path", folder) }) }
    }

    /** Hardlinks and the recycle bin: set owning, only suggested adopting. */
    private suspend fun mediaManagement(): List<Step> {
        val settings = client.get("/api/v3/config/mediamanagement").jsonObject
        fun set(what: String, change: Map<String, JsonElement>) = Step(what, suggestion = !mode.owns) {
            client.put("/api/v3/config/mediamanagement", JsonObject(client.get("/api/v3/config/mediamanagement").jsonObject + change))
        }
        return buildList {
            if (settings["copyUsingHardlinks"].bool() != true) {
                add(set("use hardlinks for imports, so a download takes no space twice", mapOf("copyUsingHardlinks" to JsonPrimitive(true))))
            }
            val bin = settings["recycleBin"].str()
            if (mode.owns && (bin != recycle || settings["recycleBinCleanupDays"].int() != RECYCLE_DAYS)) {
                add(set("keep deleted files in $recycle for $RECYCLE_DAYS days", mapOf("recycleBin" to JsonPrimitive(recycle), "recycleBinCleanupDays" to JsonPrimitive(RECYCLE_DAYS))))
            } else if (!mode.owns && bin.isNullOrBlank()) {
                add(set("keep deleted files in a recycle bin for $RECYCLE_DAYS days", emptyMap()))
            }
        }
    }

    /**
     * Adopting, Relayarr's own profile, left by an older Relayarr, removed: never one of theirs. Whether anything still
     * uses it (titles, an import list, a Radarr collection) the app checks itself, refusing to remove it: an optional
     * clean-up, so a refusal, or any failure, is only said in the log, once, and not asked again this start. Once it's
     * gone, or kept, it isn't looked for again.
     */
    private suspend fun oldProfile(): Step? {
        if (oldProfileSettled) return null
        val ours = client.get("/api/v3/qualityprofile").arr().firstOrNull { it["name"].str() == PROFILE }
        val id = ours?.get("id").int()
        if (id == null) {
            oldProfileSettled = true
            return null
        }
        return Step("remove the profile \"$PROFILE\", unless something still uses it") {
            oldProfileSettled = true
            try {
                client.delete("/api/v3/qualityprofile/$id")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                log.info("{}: keeping the profile \"{}\" an older Relayarr added ({}): change what uses it to one of yours, and it's removed on a later start", app, PROFILE, said(e))
            }
        }
    }

    @Volatile private var oldProfileSettled = false

    private suspend fun formatAndProfile(): List<Step> {
        if (mode.owns) return ownFormatAndProfile()
        // The household's profile for what Relayarr adds, worked out now: a failure leaves it to the first add.
        addProfile?.let { picker ->
            try {
                picker.warm()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                log.info("{}: couldn't work out which profile what Relayarr adds gets yet ({})", app, said(e))
            }
        }
        return listOfNotNull(oldProfile())
    }

    /** Owning, Relayarr's own profile as the recipe has it, and Opus's format and score in it as [avoidOpus] says. */
    private suspend fun ownFormatAndProfile(): List<Step> = buildList {
        val formats = client.get("/api/v3/customformat").arr()
        val opus = formats.firstOrNull { it["name"].str() == OPUS }
        if (avoidOpus && opus == null) {
            add(Step("add the custom format \"$OPUS\"") { client.post("/api/v3/customformat", opusFormat()) })
        } else if (avoidOpus && opus != null && specified(opus) != specified(opusFormat())) {
            add(Step("set the custom format \"$OPUS\" to release titles with OPUS") {
                client.put("/api/v3/customformat/${opus["id"].int()}", JsonObject(opus.jsonObject + ("specifications" to opusFormat()["specifications"]!!)))
            })
        }

        // Relayarr's own profile: it's Relayarr's, so it's kept as the recipe has it.
        val profiles = client.get("/api/v3/qualityprofile").arr()
        val hd = profiles.firstOrNull { it["name"].str() == PROFILE }
        if (hd == null) {
            add(Step("add the profile \"$PROFILE\"") {
                val template = profiles.firstOrNull()?.jsonObject ?: client.get("/api/v3/qualityprofile/schema").jsonObject
                // Every custom format there is now (the app takes a profile only with all of them), each scored
                // nothing but Opus where it's avoided.
                val scores = client.get("/api/v3/customformat").arr().mapNotNull { f ->
                    val id = f["id"].int() ?: return@mapNotNull null
                    val name = f["name"].str().orEmpty()
                    formatItem(id, name, if (name == OPUS && avoidOpus) OPUS_SCORE else 0)
                }
                client.post("/api/v3/qualityprofile", hdProfile(JsonObject(template - "id" + ("name" to JsonPrimitive(PROFILE)) + ("formatItems" to JsonArray(scores)))))
            })
        } else if (hdProfile(hd.jsonObject) != hd) {
            add(Step("set the profile \"$PROFILE\"'s qualities, upgrading until WEB 1080p") {
                client.put("/api/v3/qualityprofile/${hd["id"].int()}", hdProfile(hd.jsonObject))
            })
        }

        // Opus's score in Relayarr's profile alone: -10000 where it's avoided, else nothing.
        val opusId = opus?.get("id").int()
        val want = if (avoidOpus) OPUS_SCORE else 0
        val score = hd?.get("formatItems").arr().firstOrNull { it["format"].int() == opusId }?.get("score").int() ?: 0
        if (opusId != null && hd != null && score != want) {
            add(Step("score \"$OPUS\" $want in \"$PROFILE\"") { scoreOpus(want) })
        }
    }

    /** What a custom format matches, as the app answers it (with labels and help of its own) or as it's sent. */
    private fun specified(format: JsonElement): List<List<Any?>> = format["specifications"].arr().map { spec ->
        listOf(spec["implementation"].str(), spec["negate"].bool() == true, spec["required"].bool() == true, spec.field("value").str())
    }

    /** Scores the Opus format [score] in Relayarr's profile. */
    private suspend fun scoreOpus(score: Int) {
        val id = client.get("/api/v3/customformat").arr().firstOrNull { it["name"].str() == OPUS }?.get("id").int() ?: error("there's no \"$OPUS\"")
        val profile = client.get("/api/v3/qualityprofile").arr().firstOrNull { it["name"].str() == PROFILE } ?: error("there's no \"$PROFILE\"")
        val items = profile["formatItems"].arr()
        val scored = items.map { item -> if (item["format"].int() == id) JsonObject(item.jsonObject + ("score" to JsonPrimitive(score))) else item }
            .let { if (it.none { item -> item["format"].int() == id }) it + formatItem(id, OPUS, score) else it }
        client.put("/api/v3/qualityprofile/${profile["id"].int()}", JsonObject(profile.jsonObject + ("formatItems" to JsonArray(scored))))
    }

    private fun formatItem(id: Int, name: String, score: Int) = buildJsonObject {
        put("format", id)
        put("name", name)
        put("score", score)
    }

    /** SABnzbd as its download client: owning, any SABnzbd it has is kept pointing at it; adopting, added only where there's none at all. */
    private suspend fun downloadClient(): Step? {
        val sab = sab ?: return null
        val clients = client.get("/api/v3/downloadclient").arr()
        val category = if (films) "movieCategory" else "tvCategory"
        val want = mapOf(
            "host" to JsonPrimitive(sab.host),
            "port" to JsonPrimitive(sab.port),
            "useSsl" to JsonPrimitive(sab.useSsl),
            "apiKey" to JsonPrimitive(sab.apiKey),
            category to JsonPrimitive(if (films) "movies" else "tv"),
        )
        val secretKey = "$app:sabnzbd"
        val ours = clients.firstOrNull { it["name"].str() == SABNZBD_NAME } ?: clients.firstOrNull { mode.owns && it["implementation"].str() == SABNZBD }
        if (ours == null) {
            // Adopting, the household's own download client stays the only one.
            if (!mode.owns && clients.isNotEmpty()) return null
            return Step("add SABnzbd at ${sab.host}:${sab.port} as its download client") {
                val schema = client.get("/api/v3/downloadclient/schema").arr().first { it["implementation"].str() == SABNZBD }.jsonObject
                val made = JsonObject(schema.withFields(want) + ("name" to JsonPrimitive(SABNZBD_NAME)) + ("enable" to JsonPrimitive(true)))
                client.post("/api/v3/downloadclient", made, "forceSave" to true)
                secrets.set("$secretKey:apiKey", want.getValue("apiKey").toString())
            }
        }
        val differing = fieldsDiffering(ours, want, secrets, secretKey)
        val enabled = ours["enable"].bool() == true
        if (differing.isEmpty() && enabled) return null
        return Step("set SABnzbd's ${(differing + if (enabled) emptyList() else listOf("enable")).joinToString()}") {
            val made = JsonObject(ours.jsonObject.withFields(want) + ("enable" to JsonPrimitive(true)))
            client.put("/api/v3/downloadclient/${ours["id"].int()}", made, "forceSave" to true)
            secrets.set("$secretKey:apiKey", want.getValue("apiKey").toString())
        }
    }

    companion object {
        private val log = org.slf4j.LoggerFactory.getLogger(ArrRecipe::class.java)
        const val HOOK_NAME = "Relayarr"
        private const val HOOK_USER = "relayarr"

        /** What changes a download or the library: grabs, imports, upgrades, renames, deletions, downloads stuck. */
        private val HOOK_EVENTS = listOf(
            "onGrab", "onDownload", "onUpgrade", "onRename", "onSeriesDelete", "onEpisodeFileDelete", "onMovieDelete",
            "onMovieFileDelete", "onManualInteractionRequired",
        )
        const val PROFILE = "Relayarr HD-1080p"
        const val OPUS = "Relayarr Opus audio"
        const val OPUS_SCORE = -10000
        const val RECYCLE_DAYS = 7
        private const val SABNZBD = "Sabnzbd"
        private const val SABNZBD_NAME = "Relayarr SABnzbd"

        /**
         * The qualities the profile takes: 1080p, 720p, DVD and SD, from television, the web or Blu-ray. Not Unknown,
         * Raw-HD, remuxes, 4K, disc images, or cinema copies (CAM, TELESYNC, TELECINE, WORKPRINT, REGIONAL, DVDSCR,
         * DVD-R).
         */
        val ALLOWED = setOf(
            "SDTV", "DVD", "WEBDL-480p", "WEBRip-480p", "Bluray-480p", "Bluray-576p",
            "HDTV-720p", "WEBDL-720p", "WEBRip-720p", "Bluray-720p",
            "HDTV-1080p", "WEBDL-1080p", "WEBRip-1080p", "Bluray-1080p",
        )

        /** What it upgrades until: WEB 1080p (its group, where the qualities are grouped). */
        private const val CUTOFF = "WEBDL-1080p"

        /** The release-title format for Opus audio. */
        fun opusFormat() = buildJsonObject {
            put("name", OPUS)
            put("includeCustomFormatWhenRenaming", false)
            putJsonArray("specifications") {
                add(buildJsonObject {
                    put("name", "OPUS")
                    put("implementation", "ReleaseTitleSpecification")
                    put("negate", false)
                    put("required", true)
                    putJsonArray("fields") {
                        add(buildJsonObject {
                            put("name", "value")
                            put("value", "\\bOPUS\\b")
                        })
                    }
                })
            }
        }

        /**
         * [profile] as the recipe has it: its qualities allowed as [ALLOWED] says (a group when all of its are), its
         * cutoff WEB 1080p, upgrades on, and any custom format's score at least 0 to take a copy. Its order, name and
         * formats' scores as they were.
         */
        fun hdProfile(profile: JsonObject): JsonObject {
            var cutoff: Int? = null
            val items = profile["items"].arr().map { item ->
                val quality = item["quality"]
                if (quality is JsonObject) {
                    val name = quality["name"].str()
                    if (name == CUTOFF) cutoff = quality["id"].int()
                    JsonObject(item.jsonObject + ("allowed" to JsonPrimitive(name in ALLOWED)))
                } else {
                    val members = item["items"].arr()
                    val allowed = members.isNotEmpty() && members.all { it["quality"]["name"].str() in ALLOWED }
                    if (members.any { it["quality"]["name"].str() == CUTOFF }) cutoff = item["id"].int()
                    JsonObject(
                        item.jsonObject + ("allowed" to JsonPrimitive(allowed)) +
                            ("items" to buildJsonArray { members.forEach { add(JsonObject(it.jsonObject + ("allowed" to JsonPrimitive(allowed)))) } }),
                    )
                }
            }
            return JsonObject(
                profile + ("items" to JsonArray(items)) + ("upgradeAllowed" to JsonPrimitive(true)) +
                    ("minFormatScore" to JsonPrimitive(0)) + (cutoff?.let { mapOf("cutoff" to JsonPrimitive(it)) } ?: emptyMap()),
            )
        }
    }
}
