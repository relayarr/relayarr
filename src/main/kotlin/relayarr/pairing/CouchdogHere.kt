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
import java.net.InetAddress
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

    companion object {
        /**
         * Whether [host], which a page was opened by, is this computer: `localhost`, or one of its own [addresses] or [names].
         * Any other may be a reverse proxy's, where what has Couchdog's port is anyone's. Nothing is looked up.
         */
        fun isThisComputer(
            host: String,
            addresses: () -> Collection<InetAddress> = CouchdogAddresses::machineAddresses,
            names: () -> Collection<String> = ::ownNames,
        ): Boolean {
            val bare = host.removeSurrounding("[", "]")
            if (CouchdogAddresses.loopback(bare)) return true
            CouchdogAddresses.literal(bare)?.let { address -> return addresses().any { CouchdogAddresses.canonical(it).address.contentEquals(address.address) } }
            return names().any { bare.equals(it, ignoreCase = true) || bare.equals("$it.local", ignoreCase = true) }
        }

        private fun ownNames(): List<String> = listOfNotNull(runCatching { InetAddress.getLocalHost().hostName }.getOrNull()?.takeIf { it.isNotBlank() })

        /** What a proxy adds to what it passes on. */
        val FORWARDED = listOf("Forwarded", "X-Forwarded-For", "X-Forwarded-Host", "X-Real-IP", "Via")

        private const val PORT = 8787
        /** What Couchdog says of itself to anyone, and its page for connecting a source. */
        private const val ABOUT = "/household/about"
        private const val SOURCES = "/you/sources"
        private const val OK = 200
        private const val MOST = 16_384L
        private val WITHIN = 1.seconds
    }
}
