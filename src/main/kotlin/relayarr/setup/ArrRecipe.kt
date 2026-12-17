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
import relayarr.popular.ArrSettings

/** Where Sonarr's or Radarr's webhook reaches Relayarr ([url], as `…/hooks/sonarr`), and the password it signs in with. */
data class HookTarget(val url: String, val secret: String)

/** Where SABnzbd is, as Sonarr and Radarr reach it, and its key. */
data class SabTarget(val host: String, val port: Int, val useSsl: Boolean, val apiKey: String)

/**
 * Sonarr's or Radarr's recipe:
 * - its root folder, [folder];
 * - hardlinks on, and the recycle bin in [recycle], kept 7 days;
 * - owning, Relayarr's own two profiles ([PROFILES]): "Relayarr HD-1080p", the best copy there is, 1080p first, else
 *   720p, else DVD or SD (never cinema copies, disc images, remuxes or 4K), upgrading until WEB 1080p (not Blu-ray,
 *   which would fetch every web 1080p film again); and "Relayarr 4K", the same with 2160p first, upgrading until WEB
 *   2160p. In both, "only the original language" and "prefer smaller files (x265)" on ([ArrSettings]); and with
 *   [avoidOpus] (`RELAYARR_AVOID_OPUS`, for TV devices that can't play Opus audio), the custom format "Relayarr Opus
 *   audio" (release title `\bOPUS\b`), scored -10000;
 * - SABnzbd ([sab]) as its download client, in its category.
 *
 * Owning ([SetupMode.owns]), each is set to the recipe's value the first time ([managed]: what the [Setup] then keeps
 * as it is). Its root folder, download client and webhook are what Relayarr needs to work: changed later, they're put
 * back by a repair; the rest are preferences, left as the household changes them. Adopting, nothing of the
 * household's is edited: what Relayarr adds is its own, named so (its download client where there's none at all, a
 * root folder where there's none at all), and the rest (hardlinks, the recycle bin) is only suggested. Adopting adds
 * no profile: titles get the household's own ([relayarr.arr.AddProfile]), and Relayarr's profile, where an older Relayarr added one, is removed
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

    private val hookUrl: String? get() = hook?.url?.trimEnd('/')?.plus(if (films) "/radarr" else "/sonarr")
    private val category: String get() = if (films) "movies" else "tv"

    override fun managed(): Map<String, String> = if (!mode.owns) emptyMap() else buildMap {
        put(ROOT, folder)
        put(HARDLINKS, "on")
        put(RECYCLE, "$recycle $RECYCLE_DAYS")
        put(PROFILE_1080_KEY, "")
        put(PROFILE_4K_KEY, "")
        put(LANGUAGE_KEY, "on")
        put(X265_KEY, "on")
        if (avoidOpus) put(OPUS_KEY, "on")
        put(OPUS_SCORE_KEY, (if (avoidOpus) OPUS_SCORE else 0).toString())
        sab?.let { put(DOWNLOAD_CLIENT, listOf(it.host, it.port, it.useSsl, it.apiKey, category).joinToString(" ")) }
        hook?.let { put(WEBHOOK, "$hookUrl $HOOK_USER ${it.secret}") }
        if (hook != null) HOOK_EVENTS.forEach { put(eventKey(it), "on") }
    }

    /** All but Relayarr's 4K profile, which an earlier Relayarr didn't add: it's added on upgrading. */
    override fun migrated(): Set<String> = managed().keys - PROFILE_4K_KEY

    override suspend fun steps(): List<Step> = buildList {
        rootFolder()?.let(::add)
        addAll(mediaManagement())
        addAll(formatAndProfile())
        downloadClient()?.let(::add)
        addAll(webhook())
    }

    /**
     * The "Relayarr" connection: the app's webhook to Relayarr, on everything that changes a download or the library
     * (spec §7's events). Relayarr's own, so it's kept as it should be when adopting too, beside the household's.
     */
    private suspend fun webhook(): List<Step> {
        val hook = hook ?: return emptyList()
        val url = hookUrl!!
        val want = mapOf(
            "url" to JsonPrimitive(url),
            "method" to JsonPrimitive(1),
            "username" to JsonPrimitive(HOOK_USER),
            "password" to JsonPrimitive(hook.secret),
        )
        val secretKey = "$app:webhook"
        val ours = client.get("/api/v3/notification").arr().firstOrNull { it["name"].str() == HOOK_NAME }
        if (ours == null) {
            return listOf(Step("add the \"$HOOK_NAME\" webhook, to $url", keys = setOf(WEBHOOK) + HOOK_EVENTS.map(::eventKey), repair = "Its link to Relayarr, which tells Relayarr what it downloads, was removed.") {
                val schema = client.get("/api/v3/notification/schema").arr().first { it["implementation"].str() == "Webhook" }.jsonObject
                client.post("/api/v3/notification", withEvents(JsonObject(schema.withFields(want) + ("name" to JsonPrimitive(HOOK_NAME)))), "forceSave" to true)
                secrets.set("$secretKey:password", want.getValue("password").toString())
            })
        }
        val differing = fieldsDiffering(ours, want, secrets, secretKey)
        val missing = missingEvents(ours.jsonObject)
        return buildList {
            if (differing.isNotEmpty()) {
                add(Step("set the \"$HOOK_NAME\" webhook's ${differing.joinToString()}", keys = setOf(WEBHOOK), repair = "Its link to Relayarr, which tells Relayarr what it downloads, was changed.") {
                    client.put("/api/v3/notification/${ours["id"].int()}", withEvents(ours.jsonObject.withFields(want)), "forceSave" to true)
                    secrets.set("$secretKey:password", want.getValue("password").toString())
                })
            }
            // Each event on its own: one a newer Relayarr follows is turned on by itself, as it was never set up.
            if (missing.isNotEmpty()) {
                add(Step("set the \"$HOOK_NAME\" webhook's events", keys = missing.map(::eventKey).toSet(), repair = "Its link to Relayarr was changed, so Relayarr isn't told everything it does.") {
                    val now = client.get("/api/v3/notification").arr().first { it["name"].str() == HOOK_NAME }.jsonObject
                    client.put("/api/v3/notification/${now["id"].int()}", withEvents(now), "forceSave" to true)
                })
            }
        }
    }

    /** The events Relayarr follows that [notification] has and doesn't send. */
    private fun missingEvents(notification: JsonObject): List<String> =
        HOOK_EVENTS.filter { notification["supports" + it.replaceFirstChar(Char::uppercase)].bool() == true && notification[it].bool() != true }

    /** [notification] on the events Relayarr follows, each one the app has. */
    private fun withEvents(notification: JsonObject): JsonObject =
        JsonObject(notification + HOOK_EVENTS.filter { notification["supports" + it.replaceFirstChar(Char::uppercase)].bool() == true }.associateWith { JsonPrimitive(true) })

    /** Its root folder: owning, always; adopting, only where it has none at all. */
    private suspend fun rootFolder(): Step? {
        val roots = client.get("/api/v3/rootfolder").arr()
        if (roots.any { it["path"].str()?.trimEnd('/') == folder.trimEnd('/') }) return null
        if (!mode.owns && roots.isNotEmpty()) return null
        return Step("add the root folder $folder", keys = setOf(ROOT), repair = "Its library folder, $folder, was removed.") {
            client.post("/api/v3/rootfolder", buildJsonObject { put("path", folder) })
        }
    }

    /** Hardlinks and the recycle bin: set owning, only suggested adopting. */
    private suspend fun mediaManagement(): List<Step> {
        val settings = client.get("/api/v3/config/mediamanagement").jsonObject
        fun set(what: String, key: String, change: Map<String, JsonElement>) = Step(what, suggestion = !mode.owns, keys = setOf(key)) {
            client.put("/api/v3/config/mediamanagement", JsonObject(client.get("/api/v3/config/mediamanagement").jsonObject + change))
        }
        return buildList {
            if (settings["copyUsingHardlinks"].bool() != true) {
                add(set("use hardlinks for imports, so a download takes no space twice", HARDLINKS, mapOf("copyUsingHardlinks" to JsonPrimitive(true))))
            }
            val bin = settings["recycleBin"].str()
            if (mode.owns && (bin != recycle || settings["recycleBinCleanupDays"].int() != RECYCLE_DAYS)) {
                add(set("keep deleted files in $recycle for $RECYCLE_DAYS days", RECYCLE, mapOf("recycleBin" to JsonPrimitive(recycle), "recycleBinCleanupDays" to JsonPrimitive(RECYCLE_DAYS))))
            } else if (!mode.owns && bin.isNullOrBlank()) {
                add(set("keep deleted files in a recycle bin for $RECYCLE_DAYS days", RECYCLE, emptyMap()))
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

    /**
     * Owning, Relayarr's own profiles as the recipe has them; Opus's format and score in them as [avoidOpus] says; and
     * the two popular settings on in both, once the profiles are there.
     */
    private suspend fun ownFormatAndProfile(): List<Step> = buildList {
        val formats = client.get("/api/v3/customformat").arr()
        val opus = formats.firstOrNull { it["name"].str() == OPUS }
        if (avoidOpus && opus == null) {
            add(Step("add the custom format \"$OPUS\"", keys = setOf(OPUS_KEY)) { client.post("/api/v3/customformat", opusFormat()) })
        } else if (avoidOpus && opus != null && specified(opus) != specified(opusFormat())) {
            add(Step("set the custom format \"$OPUS\" to release titles with OPUS", keys = setOf(OPUS_KEY)) {
                client.put("/api/v3/customformat/${opus["id"].int()}", JsonObject(opus.jsonObject + ("specifications" to opusFormat()["specifications"]!!)))
            })
        }

        val profiles = client.get("/api/v3/qualityprofile").arr()
        val ours = OWN_PROFILES.mapNotNull { own -> profiles.firstOrNull { it["name"].str() == own.name }?.let { own to it } }
        for (own in OWN_PROFILES) {
            val there = ours.firstOrNull { it.first == own }?.second
            if (there == null) {
                add(Step("add the profile \"${own.name}\"", keys = setOf(own.key)) {
                    val template = profiles.firstOrNull()?.jsonObject ?: client.get("/api/v3/qualityprofile/schema").jsonObject
                    // Every custom format there is now (the app takes a profile only with all of them), each scored
                    // nothing but Opus where it's avoided.
                    val scores = client.get("/api/v3/customformat").arr().mapNotNull { f ->
                        val id = f["id"].int() ?: return@mapNotNull null
                        val name = f["name"].str().orEmpty()
                        formatItem(id, name, if (name == OPUS && avoidOpus) OPUS_SCORE else 0)
                    }
                    client.post("/api/v3/qualityprofile", own.shape(JsonObject(template - "id" + ("name" to JsonPrimitive(own.name)) + ("formatItems" to JsonArray(scores)))))
                })
            } else if (own.shape(there.jsonObject) != there) {
                add(Step("set the profile \"${own.name}\"'s qualities, upgrading until ${own.upgradesUntil}", keys = setOf(own.key)) {
                    client.put("/api/v3/qualityprofile/${there["id"].int()}", own.shape(there.jsonObject))
                })
            }
        }

        // Opus's score in Relayarr's profiles alone: -10000 where it's avoided, else nothing.
        val opusId = opus?.get("id").int()
        val want = if (avoidOpus) OPUS_SCORE else 0
        val off = ours.filter { (_, p) -> (p["formatItems"].arr().firstOrNull { it["format"].int() == opusId }?.get("score").int() ?: 0) != want }
        if (opusId != null && off.isNotEmpty()) {
            add(Step("score \"$OPUS\" $want in ${off.joinToString { "\"${it.first.name}\"" }}", keys = setOf(OPUS_SCORE_KEY)) {
                off.forEach { (own, _) -> scoreOpus(want, own.name) }
            })
        }

        // The popular settings on in both, once both are there.
        if (ours.size == OWN_PROFILES.size) {
            for ((format, key) in listOf(ArrSettings.Format.LANGUAGE to LANGUAGE_KEY, ArrSettings.Format.X265 to X265_KEY)) {
                val settings = ours.map { (_, p) -> ArrSettings(client, profileId = { p["id"].int()!! }) }
                if (settings.all { it.changes(format, true).isEmpty() }) continue
                add(Step("turn on \"${format.title}\" in Relayarr's profiles", keys = setOf(key)) {
                    // One profile after the other: the format, added for the first, is then found for the second.
                    settings.forEach { setting -> setting.changes(format, true).forEach { it.run() } }
                })
            }
        }
    }

    /** What a custom format matches, as the app answers it (with labels and help of its own) or as it's sent. */
    private fun specified(format: JsonElement): List<List<Any?>> = format["specifications"].arr().map { spec ->
        listOf(spec["implementation"].str(), spec["negate"].bool() == true, spec["required"].bool() == true, spec.field("value").str())
    }

    /** Scores the Opus format [score] in Relayarr's profile [name]. */
    private suspend fun scoreOpus(score: Int, name: String) {
        val id = client.get("/api/v3/customformat").arr().firstOrNull { it["name"].str() == OPUS }?.get("id").int() ?: error("there's no \"$OPUS\"")
        val profile = client.get("/api/v3/qualityprofile").arr().firstOrNull { it["name"].str() == name } ?: error("there's no \"$name\"")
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
        val want = mapOf(
            "host" to JsonPrimitive(sab.host),
            "port" to JsonPrimitive(sab.port),
            "useSsl" to JsonPrimitive(sab.useSsl),
            "apiKey" to JsonPrimitive(sab.apiKey),
            (if (films) "movieCategory" else "tvCategory") to JsonPrimitive(category),
        )
        val secretKey = "$app:sabnzbd"
        val ours = clients.firstOrNull { it["name"].str() == SABNZBD_NAME } ?: clients.firstOrNull { mode.owns && it["implementation"].str() == SABNZBD }
        if (ours == null) {
            // Adopting, the household's own download client stays the only one.
            if (!mode.owns && clients.isNotEmpty()) return null
            return Step("add SABnzbd at ${sab.host}:${sab.port} as its download client", keys = setOf(DOWNLOAD_CLIENT), repair = "Its link to SABnzbd, which downloads for it, was removed.") {
                val schema = client.get("/api/v3/downloadclient/schema").arr().first { it["implementation"].str() == SABNZBD }.jsonObject
                val made = JsonObject(schema.withFields(want) + ("name" to JsonPrimitive(SABNZBD_NAME)) + ("enable" to JsonPrimitive(true)))
                client.post("/api/v3/downloadclient", made, "forceSave" to true)
                secrets.set("$secretKey:apiKey", want.getValue("apiKey").toString())
            }
        }
        val differing = fieldsDiffering(ours, want, secrets, secretKey)
        val enabled = ours["enable"].bool() == true
        if (differing.isEmpty() && enabled) return null
        return Step("set SABnzbd's ${(differing + if (enabled) emptyList() else listOf("enable")).joinToString()}", keys = setOf(DOWNLOAD_CLIENT), repair = "Its link to SABnzbd, which downloads for it, was changed.") {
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
        const val PROFILE_1080 = "Relayarr HD-1080p"
        const val PROFILE_4K = "Relayarr 4K"

        /** Relayarr's 1080p profile: the one its own apps' titles get unless another is chosen. */
        const val PROFILE = PROFILE_1080

        /** Relayarr's own profiles, in the order the page lists them, each with its plain name there. */
        val PROFILES: List<OwnProfile> = listOf(OwnProfile(PROFILE_1080, "1080p"), OwnProfile(PROFILE_4K, "4K when there is one"))

        /**
         * The profiles Sonarr and Radarr come with: not offered for an app Relayarr owns, where Relayarr's own two stand
         * in for them, so the page offers only those and the profiles made in the app.
         */
        val STOCK_PROFILES: Set<String> = setOf("Any", "SD", "HD-720p", "HD-1080p", "Ultra-HD", "HD - 720p/1080p")

        // The things the recipe sets up, by their keys in the record ([SetUpRecord]): kept as they are once there.
        private const val ROOT = "rootfolder"
        private const val HARDLINKS = "hardlinks"
        private const val RECYCLE = "recycle"
        private const val PROFILE_1080_KEY = "profile:1080p"
        private const val PROFILE_4K_KEY = "profile:4k"
        private const val LANGUAGE_KEY = "default:language"
        private const val X265_KEY = "default:x265"
        private const val OPUS_KEY = "opus"
        private const val OPUS_SCORE_KEY = "opus:score"
        private const val DOWNLOAD_CLIENT = "downloadclient"
        private const val WEBHOOK = "webhook"
        private fun eventKey(event: String) = "webhook:$event"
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

        /** What the 1080p profile upgrades until: WEB 1080p (its group, where the qualities are grouped). */
        private const val CUTOFF = "WEBDL-1080p"

        /** The 4K profile's qualities: the 1080p one's, and 2160p from television, the web or Blu-ray (no remux). */
        val ALLOWED_4K = ALLOWED + setOf("HDTV-2160p", "WEBDL-2160p", "WEBRip-2160p", "Bluray-2160p")

        /** What the 4K profile upgrades until: WEB 2160p. */
        private const val CUTOFF_4K = "WEBDL-2160p"

        private val OWN_PROFILES = listOf(
            Shaped(PROFILE_1080, PROFILE_1080_KEY, "WEB 1080p") { hdProfile(it) },
            Shaped(PROFILE_4K, PROFILE_4K_KEY, "WEB 2160p") { uhdProfile(it) },
        )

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
        fun hdProfile(profile: JsonObject): JsonObject = shaped(profile, ALLOWED, CUTOFF)

        /** [profile] as Relayarr's 4K profile has it: [ALLOWED_4K], its cutoff WEB 2160p, as [hdProfile] otherwise. */
        fun uhdProfile(profile: JsonObject): JsonObject = shaped(profile, ALLOWED_4K, CUTOFF_4K)

        private fun shaped(profile: JsonObject, allowedNames: Set<String>, cutoffName: String): JsonObject {
            var cutoff: Int? = null
            val items = profile["items"].arr().map { item ->
                val quality = item["quality"]
                if (quality is JsonObject) {
                    val name = quality["name"].str()
                    if (name == cutoffName) cutoff = quality["id"].int()
                    JsonObject(item.jsonObject + ("allowed" to JsonPrimitive(name in allowedNames)))
                } else {
                    val members = item["items"].arr()
                    val allowed = members.isNotEmpty() && members.all { it["quality"]["name"].str() in allowedNames }
                    if (members.any { it["quality"]["name"].str() == cutoffName }) cutoff = item["id"].int()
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

/** One of Relayarr's own quality profiles: its [name] in the apps, and what the page calls it ([said]). */
data class OwnProfile(val name: String, val said: String)

/** One of Relayarr's own profiles as the recipe makes it: its [key] in the record, and its [shape]. */
private class Shaped(val name: String, val key: String, val upgradesUntil: String, val shape: (JsonObject) -> JsonObject)
