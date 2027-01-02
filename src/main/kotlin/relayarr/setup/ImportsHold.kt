package relayarr.setup

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import relayarr.arr.ApiClient
import relayarr.arr.bool
import relayarr.arr.get
import java.nio.file.Files
import java.nio.file.Path

/**
 * Keeps [client]'s app, one Relayarr installed, from moving finished downloads into its library while that's away: where a
 * drive leaves an empty folder behind, they'd go on another drive. Its own setting, turned off and then on again, and never
 * turned on where the person turned it off: [noted], a file, says that Relayarr did, or was about to. Asked again and again
 * ([keep]), so what the app didn't take is tried until it does.
 */
class ImportsHold(private val client: ApiClient, private val noted: Path) {
    suspend fun keep(away: Boolean) {
        if (!away && !Files.exists(noted)) return
        val now = client.get(PATH).jsonObject
        if (away) {
            if (now[SETTING].bool() != true) return
            Files.write(noted, ByteArray(0))
            set(now, false)
        } else {
            set(now, true)
            Files.delete(noted)
        }
    }

    private suspend fun set(now: JsonObject, on: Boolean) {
        client.put("$PATH/${now["id"]}", JsonObject(now + (SETTING to JsonPrimitive(on))))
    }

    private companion object {
        const val PATH = "/api/v3/config/downloadclient"
        const val SETTING = "enableCompletedDownloadHandling"
    }
}
