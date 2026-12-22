package relayarr.pairing

import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path

/**
 * Whether a request reached Relayarr through forwarding that every request comes through (spec §5): a reverse proxy,
 * or a container's port forwarding that shows every request as from its gateway. Such a request's address says nothing
 * of who sent it, so a pairing from it is taken only for an address `RELAYARR_COUCHDOG_ADDRESSES` names.
 *
 * `RELAYARR_BEHIND_FORWARDING`: `on`, every request is forwarded (behind a reverse proxy); `off`, none is; unset
 * ([Mode.AUTO]), only inside a container, a request from one of its default gateways is: read each time from
 * [route] (`/proc/net/route`, IPv4) and [route6] (`/proc/net/ipv6_route`, the route to `::/0`).
 */
class Forwarding(
    private val mode: Mode = Mode.AUTO,
    /** Whether Relayarr runs in a container. */
    val inContainer: Boolean = runningInContainer(),
    private val route: Path = Path.of("/proc/net/route"),
    private val route6: Path = Path.of("/proc/net/ipv6_route"),
) {
    enum class Mode { ON, OFF, AUTO }

    /** Whether it was said to be behind a reverse proxy (every request is forwarded). */
    val behindProxy: Boolean get() = mode == Mode.ON

    /** Whether a request from [from] came through forwarding. */
    fun forwarded(from: InetAddress): Boolean = when (mode) {
        Mode.ON -> true
        Mode.OFF -> false
        Mode.AUTO -> inContainer && CouchdogAddresses.canonical(from) in gateways()
    }

    /** The container's default gateways now, IPv4 and IPv6. */
    fun gateways(): Set<InetAddress> = (ipv4Gateways(read(route)) + ipv6Gateways(read(route6))).toSet()

    private fun read(file: Path): List<String> = runCatching { Files.readAllLines(file) }.getOrDefault(emptyList())

    companion object {
        const val SETTING = "RELAYARR_BEHIND_FORWARDING"
        private const val RTF_GATEWAY = 0x2

        /** The setting's value: `on`, `off`, or unset for [Mode.AUTO]; anything else stops Relayarr at start, naming it. */
        fun parse(text: String?): Mode = when (text?.trim()?.lowercase()) {
            null, "" -> Mode.AUTO
            "on", "true", "yes", "1" -> Mode.ON
            "off", "false", "no", "0" -> Mode.OFF
            else -> throw IllegalArgumentException("$SETTING: \"$text\" isn't on or off (leave it unset to tell by itself)")
        }

        /** Whether Relayarr runs in a container (Docker's `/.dockerenv`, Podman's `/run/.containerenv` or `container`). */
        fun runningInContainer(): Boolean =
            Files.exists(Path.of("/.dockerenv")) || Files.exists(Path.of("/run/.containerenv")) || !System.getenv("container").isNullOrBlank()

        /** `/proc/net/route`'s default routes' gateways: destination 0, the gateway flag, the address in little-endian hex. */
        fun ipv4Gateways(lines: List<String>): List<InetAddress> = lines.drop(1).mapNotNull { line ->
            val f = line.trim().split(Regex("\\s+"))
            if (f.size < 4 || f[1] != "00000000") return@mapNotNull null
            val flags = f[3].toIntOrNull(16) ?: return@mapNotNull null
            val hex = f[2].takeIf { it.length == 8 && flags and RTF_GATEWAY != 0 } ?: return@mapNotNull null
            val bytes = hex.chunked(2).map { it.toInt(16).toByte() }.reversed().toByteArray()
            InetAddress.getByAddress(bytes).takeIf { !it.isAnyLocalAddress }
        }

        /** `/proc/net/ipv6_route`'s routes to `::/0`: their next hop, when there's one. */
        fun ipv6Gateways(lines: List<String>): List<InetAddress> = lines.mapNotNull { line ->
            val f = line.trim().split(Regex("\\s+"))
            if (f.size < 5 || f[0] != "0".repeat(32) || f[1] != "00") return@mapNotNull null
            val hop = f[4].takeIf { it.length == 32 && it != "0".repeat(32) } ?: return@mapNotNull null
            CouchdogAddresses.canonical(InetAddress.getByAddress(hop.chunked(2).map { it.toInt(16).toByte() }.toByteArray()))
        }
    }
}
