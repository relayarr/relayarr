package relayarr.pairing

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import relayarr.protocol.Refusal
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URI
import java.net.UnknownHostException

/**
 * Where a pairing's events may go (spec §5, revision 5): back only to the Couchdog that paired. The address a pairing
 * request names (`couchdog.address`) must be the address the request came from, or a name that resolves to it; a
 * request from this machine (over loopback, or from one of its own addresses) may name any of this machine's own
 * addresses. Events then go to the address that was checked, never to the name looked up again.
 *
 * Relayarr takes where a request came from from its connection alone, never from a header a proxy (or anyone) could
 * set. A request that came through forwarding ([forwarding]: a reverse proxy, or a container's gateway forwarding its
 * published ports) says nothing of who sent it, so a pairing from it is taken only for an address [allowed] names.
 */
class CouchdogAddresses(
    /**
     * Other Couchdog addresses whoever runs Relayarr allows (`RELAYARR_COUCHDOG_ADDRESSES`), each a whole scheme, host
     * and port: never a host on any port. Events to one of these go to it as named.
     */
    allowed: List<String> = emptyList(),
    /** A name's addresses, looked up once at pairing. */
    private val resolve: suspend (String) -> List<InetAddress> = { name -> withContext(Dispatchers.IO) { InetAddress.getAllByName(name).toList() } },
    /** This machine's own addresses (in a container, the container's). */
    private val own: () -> Collection<InetAddress> = ::machineAddresses,
    /** Which requests came through forwarding (`RELAYARR_BEHIND_FORWARDING`). */
    private val forwarding: Forwarding = Forwarding(),
) {
    /**
     * What to do, in plain words, for a Couchdog at [address]: the README has how, in the section for where Relayarr
     * is (behind a reverse proxy, else beside Couchdog), so no setting is named to people.
     */
    private fun tell(address: String) =
        "Can't pair with this Couchdog yet. Relayarr needs to be told its address, $address. Relayarr's README says how, under " +
            "\"${if (forwarding.behindProxy) "Behind a reverse proxy" else "A Couchdog on the same machine"}\"."

    /** Refused with [said], and [why] in the log: who it came from and what it named help only whoever runs Relayarr. */
    private fun refused(why: String, said: String): Refusal {
        log.info("A pairing was refused: {}", why)
        return Refusal.badRequest(said)
    }

    private val allowed: Set<String> = allowed.map { given ->
        whole(given)?.takeIf { URI(given.trim()).let { it.rawPath.isNullOrEmpty() || it.rawPath == "/" } }
            ?: throw IllegalArgumentException("$SETTING: \"$given\" isn't a scheme, host and port, like http://192.0.2.10:8797")
    }.toSet()

    /**
     * What's wrong with the setting, for the log at start (never refusing to start): in a container, a loopback entry
     * names the container itself, so events sent there go nowhere. (A Couchdog sharing the container's network pairs
     * over loopback without the setting anyway.)
     */
    val warnings: List<String> = if (!forwarding.inContainer) emptyList() else this.allowed.filter { loopback(URI(it).host.removeSurrounding("[", "]")) }.map {
        "$SETTING names $it, which in Relayarr's container is the container itself: events sent there go nowhere. " +
            "Name a Couchdog on this same machine by host.docker.internal instead (${it.replaceFirst(Regex("//[^/]*:"), "//host.docker.internal:")})."
    }

    /**
     * Where the events of a pairing that names [named], from a request that came from [from], go: [named] with the
     * address that was checked in place of its host (as named when that's already an address, or when [allowed] names
     * it). Refused (`bad_request`, saying what was named, where the request came from, and what to do) when [named]
     * isn't where the request came from, or when the request came through forwarding and [allowed] doesn't name it.
     * The words never name an environment variable: they say what to do.
     */
    suspend fun check(named: String, from: String): String {
        val uri = runCatching { URI(named) }.getOrNull()
        val host = uri?.host?.removeSurrounding("[", "]")
        val key = whole(named)
        if (uri == null || host.isNullOrEmpty() || key == null) throw Refusal.badRequest("Couchdog's address, $named, isn't a whole address. It starts with http:// or https://.")
        if (key in allowed) return named

        val sender = runCatching { canonical(InetAddress.getByName(from.removeSurrounding("[", "]"))) }.getOrNull()
            ?: throw Refusal.badRequest("Can't pair with this Couchdog. Relayarr can't tell which address it's at.")
        if (forwarding.forwarded(sender)) {
            val why = "This pairing request came through forwarding (from ${sender.hostAddress}: a proxy, or the container's gateway), " +
                "which says nothing of who sent it, so Relayarr pairs only with a Couchdog address it has been told."
            // In a container, loopback is the container itself: never the address to add.
            if (forwarding.inContainer && loopback(host)) {
                val machine = key.replaceFirst(Regex("//[^/]*:"), "//host.docker.internal:")
                throw refused(
                    "$why $named names Relayarr's container itself, not Couchdog's machine",
                    "${tell(machine)} In Couchdog, enter that as Couchdog's address too.",
                )
            }
            throw refused("$why It named $named", tell(key))
        }
        val literal = literal(host)
        val addresses = literal?.let(::listOf) ?: try {
            resolve(host).map(::canonical)
        } catch (e: UnknownHostException) {
            throw refused("$named names $host, which can't be looked up from here, and it came from ${sender.hostAddress}", tell(key))
        }
        val mine = own().map(::canonical).toSet()
        val fromHere = sender.isLoopbackAddress || sender in mine
        val checked = addresses.firstOrNull { it == sender }
            ?: if (fromHere) addresses.firstOrNull { it.isLoopbackAddress || it in mine } else null
        if (checked != null) return if (literal != null) named else withHost(uri, checked)

        val resolved = if (literal == null) " (${addresses.joinToString { it.hostAddress }})" else ""
        throw refused(
            "$named names $host$resolved, but it came from ${sender.hostAddress}, and events go only back to the Couchdog that paired", tell(key),
        )
    }

    /** Whether the Couchdog events go to at [sendTo] is on this computer: in a container, in the same one. */
    fun here(sendTo: String): Boolean {
        val host = runCatching { URI(sendTo) }.getOrNull()?.host?.removeSurrounding("[", "]") ?: return false
        return loopback(host) || literal(host)?.let { it in own().map(::canonical) } == true
    }

    companion object {
        private val log = org.slf4j.LoggerFactory.getLogger(CouchdogAddresses::class.java)
        const val SETTING = "RELAYARR_COUCHDOG_ADDRESSES"

        /** The setting's addresses: separated by commas or spaces. */
        fun parse(text: String?): List<String> = text.orEmpty().split(',', ' ', '\n', '\t').map { it.trim() }.filter { it.isNotEmpty() }

        /**
         * [address] as `scheme://host:port`, the scheme and a name in lower case, an IP address as Java writes it (an
         * IPv4-mapped IPv6 one as its IPv4 address), the port the scheme's own when not given; null when it isn't an
         * http or https address with a host.
         */
        fun whole(address: String): String? {
            val uri = runCatching { URI(address.trim()) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase()?.takeIf { it == "http" || it == "https" } ?: return null
            if (uri.rawUserInfo != null) return null
            val host = uri.host?.removeSurrounding("[", "]")?.takeIf { it.isNotEmpty() } ?: return null
            val port = if (uri.port != -1) uri.port else if (scheme == "https") HTTPS else HTTP
            val written = literal(host)?.let(::hostOf) ?: host.lowercase()
            return "$scheme://$written:$port"
        }

        /** Whether [host] is this machine's loopback: `localhost`, or an address in 127.0.0.0/8 or ::1. */
        fun loopback(host: String): Boolean =
            host.equals("localhost", ignoreCase = true) || host.lowercase().endsWith(".localhost") || literal(host)?.isLoopbackAddress == true

        /** [host] as an address when it's written as one (looking nothing up), else null. */
        private fun literal(host: String): InetAddress? =
            if (':' in host || IPV4.matches(host)) runCatching { canonical(InetAddress.getByName(host)) }.getOrNull() else null

        /** An IPv4-mapped IPv6 address (`::ffff:192.0.2.5`) as its IPv4 address; any other as it is. */
        fun canonical(address: InetAddress): InetAddress {
            val bytes = address.address
            val mapped = bytes.size == 16 && (0 until 10).all { bytes[it] == 0.toByte() } && bytes[10] == 0xff.toByte() && bytes[11] == 0xff.toByte()
            return if (mapped) InetAddress.getByAddress(bytes.copyOfRange(12, 16)) else address
        }

        /** [address] as a URL's host: an IPv6 one in brackets, with no zone. */
        private fun hostOf(address: InetAddress): String = when (address) {
            is Inet6Address -> "[" + InetAddress.getByAddress(address.address).hostAddress + "]"
            is Inet4Address -> address.hostAddress
            else -> address.hostAddress
        }

        private fun withHost(uri: URI, address: InetAddress): String {
            val port = if (uri.port != -1) ":${uri.port}" else ""
            return "${uri.scheme}://${hostOf(address)}$port${uri.rawPath.orEmpty()}"
        }

        /** Every address of this machine's network interfaces, loopback included. */
        fun machineAddresses(): List<InetAddress> = runCatching {
            NetworkInterface.networkInterfaces().flatMap { it.inetAddresses() }.toList()
        }.getOrDefault(emptyList())

        private val IPV4 = Regex("^[0-9]+(\\.[0-9]+){3}$")
        private const val HTTP = 80
        private const val HTTPS = 443
    }
}
