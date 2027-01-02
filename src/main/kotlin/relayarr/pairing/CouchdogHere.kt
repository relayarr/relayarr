package relayarr.pairing

import io.ktor.client.HttpClient
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlin.time.Duration.Companion.seconds

/**
 * A Couchdog on this same computer, at the port it has unless someone changed it, so Relayarr's page can open it. Only this
 * computer is asked: one announced on the network could be anything, and it would be sent someone with a pairing code.
 */
class CouchdogHere(private val http: HttpClient, val port: Int = PORT) {
    /** Whether it's [settingUp]: nobody is in it yet, so it has no Sources page to open. */
    data class Found(val port: Int, val settingUp: Boolean) {
        /** Where a browser that reaches this computer at [host] opens it: at its Sources, once it has them. */
        fun address(host: String) = "http://$host:$port" + if (settingUp) "/" else SOURCES
    }

    /** The one that answers here now, or null. */
    suspend fun look(): Found? = try {
        withTimeoutOrNull(WITHIN) {
            http.prepareGet("http://127.0.0.1:$port$ABOUT").execute { response ->
                if (response.status.value != OK) return@execute null
                val bytes = response.bodyAsChannel().readBuffer(MOST).readByteArray()
                val about = Json.parseToJsonElement(bytes.decodeToString()) as? JsonObject ?: return@execute null
                val settingUp = (about["settingUp"] as? JsonPrimitive)?.booleanOrNull
                if (settingUp == null && about["id"] !is JsonPrimitive) null else Found(port, settingUp == true)
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null // Nothing there, or something else.
    }

    private companion object {
        const val PORT = 8787
        /** What Couchdog says of itself to anyone, and its page for connecting a source. */
        const val ABOUT = "/household/about"
        const val SOURCES = "/you/sources"
        const val OK = 200
        const val MOST = 16_384L
        val WITHIN = 1.seconds
    }
}
