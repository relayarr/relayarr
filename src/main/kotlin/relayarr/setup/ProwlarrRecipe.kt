package relayarr.setup

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import relayarr.arr.ApiClient
import relayarr.arr.arr
import relayarr.arr.get
import relayarr.arr.int
import relayarr.arr.str

/**
 * An app Prowlarr pushes indexers to: its kind (`Sonarr`, `Radarr`), where Prowlarr reaches it, and its key; and,
 * when it differs from the recipe's, where that app reaches Prowlarr ([prowlarrUrl]).
 */
/**
 * An app Prowlarr pushes indexers to: [theirs] when it's the household's own, so Prowlarr's connection to it, which
 * writes indexers in it, is made only when they ask ([Step.theirs]).
 */
data class PushedTo(val implementation: String, val url: String, val apiKey: String, val prowlarrUrl: String? = null, val theirs: Boolean = false)

/**
 * The household's indexer, entered once in Prowlarr: [name] as Prowlarr's own list has it ("NZBgeek", or "Generic
 * Newznab" with its [url]), and its [apiKey]. Asked of the household, never signed up for.
 */
data class Indexer(val name: String, val apiKey: String, val url: String? = null)

/**
 * Prowlarr's recipe: Sonarr and Radarr as its applications ([apps]), so the indexers entered once in it are pushed to
 * both (fully synced), and the household's [indexers]. Prowlarr reaches itself at [prowlarrUrl] as the apps see it.
 * An application is matched by what it is (Sonarr, Radarr), never its address: there's never a second Sonarr pushed
 * to fully. In the household's Prowlarr, one is added, as Relayarr's, only where it has none of that kind; in its own,
 * Relayarr sets it up pointing where it should, and puts it back only by a repair ([Setup.repair]), as the indexers: each is
 * what Relayarr needs to work. Keys the app masks are set again when they changed ([secrets]).
 */
class ProwlarrRecipe(
    private val client: ApiClient,
    private val prowlarrUrl: String,
    private val apps: List<PushedTo>,
    private val indexers: List<Indexer>,
    /** Whether Relayarr installed it ([ArrRecipe.owns]). */
    private val owns: Boolean,
    private val secrets: Secrets = Secrets(),
) : Recipe {
    override val app: String get() = client.name

    override fun managed(): Map<String, String> = if (!owns) emptyMap() else buildMap {
        for (target in apps) put(appKey(target), listOf(target.prowlarrUrl ?: prowlarrUrl, target.url, target.apiKey).joinToString(" "))
        for (indexer in indexers) put(indexerKey(indexer), listOfNotNull(indexer.apiKey, indexer.url).joinToString(" "))
    }

    private fun appKey(target: PushedTo) = "app:${target.implementation.lowercase()}"
    private fun indexerKey(indexer: Indexer) = "indexer:${indexer.name.lowercase()}"

    override suspend fun steps(): List<Step> = buildList {
        val existing = client.get("/api/v1/applications").arr()
        for (target in apps) {
            val want = mapOf(
                "prowlarrUrl" to JsonPrimitive(target.prowlarrUrl ?: prowlarrUrl),
                "baseUrl" to JsonPrimitive(target.url),
                "apiKey" to JsonPrimitive(target.apiKey),
            )
            val secretKey = "Prowlarr:${target.implementation}"
            val kind = existing.filter { it["implementation"].str() == target.implementation }
            val ours = kind.firstOrNull { it["name"].str() == "Relayarr ${target.implementation}" } ?: kind.firstOrNull().takeIf { owns }
            if (kind.isEmpty()) {
                add(Step("add ${target.implementation} at ${target.url}, to push indexers to", keys = setOf(appKey(target)), need = "its connection to ${target.implementation}", theirs = target.theirs) {
                    val schema = client.get("/api/v1/applications/schema").arr().first { it["implementation"].str() == target.implementation }.jsonObject
                    val made = JsonObject(schema.withFields(want) + ("name" to JsonPrimitive("Relayarr ${target.implementation}")) + ("syncLevel" to JsonPrimitive(FULL_SYNC)))
                    client.post("/api/v1/applications", made, "forceSave" to true)
                    secrets.set("$secretKey:apiKey", want.getValue("apiKey").toString())
                })
            } else if (ours != null) {
                val differing = fieldsDiffering(ours, want, secrets, secretKey)
                val syncs = ours["syncLevel"].str() == FULL_SYNC
                if (differing.isNotEmpty() || !syncs) {
                    add(Step("set ${target.implementation}'s ${(differing + if (syncs) emptyList() else listOf("syncLevel")).joinToString()}", keys = setOf(appKey(target)), need = "its connection to ${target.implementation}", theirs = target.theirs) {
                        val made = JsonObject(ours.jsonObject.withFields(want) + ("syncLevel" to JsonPrimitive(FULL_SYNC)))
                        client.put("/api/v1/applications/${ours["id"].int()}", made, "forceSave" to true)
                        secrets.set("$secretKey:apiKey", want.getValue("apiKey").toString())
                    })
                }
            }
        }
        for (indexer in indexers) indexerStep(indexer)?.let(::add)
    }

    private suspend fun indexerStep(indexer: Indexer): Step? {
        val want = buildMap<String, JsonElement> {
            put("apiKey", JsonPrimitive(indexer.apiKey))
            indexer.url?.let { put("baseUrl", JsonPrimitive(it)) }
        }
        val secretKey = "Prowlarr:indexer:${indexer.name.lowercase()}"
        val ours = client.get("/api/v1/indexer").arr().firstOrNull { it["name"].str().equals(indexer.name, ignoreCase = true) }
        if (ours == null) {
            return Step("add the indexer ${indexer.name}", keys = setOf(indexerKey(indexer)), need = "your indexer ${indexer.name}") {
                val schema = client.get("/api/v1/indexer/schema").arr().firstOrNull { it["name"].str().equals(indexer.name, ignoreCase = true) }?.jsonObject
                    ?: error("Prowlarr has no indexer called \"${indexer.name}\"")
                val profile = client.get("/api/v1/appprofile").arr().firstOrNull()?.get("id").int() ?: 1
                val made = JsonObject(schema.withFields(want) + ("appProfileId" to JsonPrimitive(profile)) + ("enable" to JsonPrimitive(true)))
                client.post("/api/v1/indexer", made, "forceSave" to true)
                secrets.set("$secretKey:apiKey", want.getValue("apiKey").toString())
            }
        }
        if (!owns) return null
        val differing = fieldsDiffering(ours, want, secrets, secretKey)
        if (differing.isEmpty()) return null
        return Step("set the indexer ${indexer.name}'s ${differing.joinToString()}", keys = setOf(indexerKey(indexer)), need = "your indexer ${indexer.name}") {
            client.put("/api/v1/indexer/${ours["id"].int()}", ours.jsonObject.withFields(want), "forceSave" to true)
            secrets.set("$secretKey:apiKey", want.getValue("apiKey").toString())
        }
    }

    private companion object {
        const val FULL_SYNC = "fullSync"
    }
}
