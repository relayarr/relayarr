package relayarr.setup

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import relayarr.arr.ApiClient
import relayarr.arr.get
import relayarr.arr.str

/**
 * Real sign-in on a Sonarr, Radarr or Prowlarr Relayarr runs: Forms, required for every address (the containers'
 * network counts as local, so never "disabled for local addresses"), with [username] and a [password] Relayarr made
 * and keeps owner-only. Its UI, and the key its page hands out, then need that sign-in; calls by key go on working.
 * Launched with the same method and requirement ([relayarr.apps.OwnApps]), so it's never open in between; this sets
 * the account, and sets it again whenever it isn't the one Relayarr last set. The password is never logged.
 */
class ArrSignIn(
    private val client: ApiClient,
    private val api: String,
    private val username: String,
    private val password: String,
    private val secrets: Secrets,
) : Recipe {
    override val app: String get() = client.name

    private val secret get() = "$app:signin:password"

    override fun managed(): Map<String, String> = mapOf(KEY to "$username $password")

    override suspend fun steps(): List<Step> {
        val host = client.get("/api/$api/config/host").jsonObject
        val set = host["authenticationMethod"].str().equals(METHOD, ignoreCase = true) &&
            host["authenticationRequired"].str().equals(REQUIRED, ignoreCase = true) &&
            host["username"].str() == username && secrets.isSet(secret, password)
        if (set) return emptyList()
        return listOf(
            Step("require signing in, as $username with the password Relayarr made", keys = setOf(KEY), repair = "Its sign-in was changed, so Relayarr can't open it for you.", blocking = true) {
                client.put(
                    "/api/$api/config/host",
                    JsonObject(
                        host + mapOf(
                            "authenticationMethod" to JsonPrimitive(METHOD),
                            "authenticationRequired" to JsonPrimitive(REQUIRED),
                            "username" to JsonPrimitive(username),
                            "password" to JsonPrimitive(password),
                            "passwordConfirmation" to JsonPrimitive(password),
                        ),
                    ),
                )
                secrets.set(secret, password)
            },
        )
    }

    companion object {
        private const val KEY = "signin"
        const val METHOD = "forms"
        const val REQUIRED = "enabled"
    }
}
