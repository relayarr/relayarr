package relayarr.discovery

import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** An address of this machine, on the network its first [prefix] bits name. */
internal data class Address(val ip: InetAddress, val prefix: Int) {
    /** Whether [other] is on the same network. */
    fun besides(other: Address): Boolean {
        val bits = minOf(prefix, other.prefix)
        return (bits(ip) xor bits(other.ip)) ushr (32 - bits) == 0L
    }

    private fun bits(ip: InetAddress) = ip.address.fold(0L) { all, byte -> (all shl 8) or (byte.toLong() and 0xff) }
}

/**
 * What [homeNetworks] looks at of a network interface that's up. A [tunnel] leads to somewhere else, as a VPN's does. One
 * [inside] this machine leads to its own containers or virtual machines.
 */
internal data class Interface(
    val addresses: List<Address>,
    val loopback: Boolean = false,
    val multicast: Boolean = true,
    val tunnel: Boolean = false,
    val inside: Boolean = false,
)

/**
 * The home networks this machine is on now, each with its addresses there: those where a Relayarr listening on [host] answers,
 * so none for 127.0.0.1.
 */
fun homeNetworks(host: String): List<List<InetAddress>> {
    val listening = InetAddress.getByName(host).takeUnless { it.isAnyLocalAddress }
    if (listening?.isLoopbackAddress == true) return emptyList()
    val interfaces = NetworkInterface.networkInterfaces().toList().mapNotNull { one ->
        val addresses = one.interfaceAddresses.filterNotNull().filter { it.address.isHome }.map { Address(it.address, it.networkPrefixLength.toInt()) }
        if (addresses.isEmpty() || !one.isUp) return@mapNotNull null
        val name = one.name
        val described = one.displayName.orEmpty()
        Interface(
            addresses, one.isLoopback, one.supportsMulticast(),
            tunnel = one.isPointToPoint || isTunnel(name, described),
            inside = isInside(name, described, one.hardwareAddress),
        )
    }
    return homeNetworksOf(interfaces, listening, outgoing())
}

/**
 * Of [interfaces], the networks a home's other machines could reach this one at: where it has a private IPv4 address (10/8,
 * 172.16/12, 192.168/16) and takes multicast, never a tunnel, nor one inside this machine unless it's the one it goes out by
 * ([outgoing]). In doubt it's one of them: announced once too often does less harm than not being found.
 */
internal fun homeNetworksOf(interfaces: List<Interface>, listening: InetAddress? = null, outgoing: InetAddress? = null): List<List<InetAddress>> {
    val networks = mutableListOf<MutableList<Address>>()
    interfaces
        .filter { one -> !one.loopback && one.multicast && !one.tunnel && (!one.inside || one.addresses.any { it.ip == outgoing }) }
        .flatMap { it.addresses }
        .filter { it.ip.isHome && (listening == null || it.ip == listening) }
        // One whose network isn't known is on one of its own.
        .map { if (it.prefix in 1..32) it else it.copy(prefix = 32) }
        .distinctBy { it.ip }
        .forEach { address -> networks.find { it.first().besides(address) }?.add(address) ?: networks.add(mutableListOf(address)) }
    return networks.map { network -> network.map { it.ip } }
}

private val InetAddress.isHome get() = this is Inet4Address && isSiteLocalAddress

/** The address this machine goes out to the internet by, if it does. Nothing is sent: it only asks which it would be. */
private fun outgoing(): InetAddress? = runCatching {
    DatagramSocket().use { socket ->
        socket.connect(InetSocketAddress("192.0.2.1", 9))
        socket.localAddress
    }
}.getOrNull()

/**
 * A VPN's adapter that isn't point to point. Linux says which are TUN/TAP ones, and Windows which are their maker's own kind
 * (WireGuard's, Tailscale's: Java names it by the number of that kind, 53). The rest pass for a network card, so only what
 * they're called tells: on a Mac ZeroTier's is a "fake Ethernet" one, and on Windows many VPNs' have their maker's name.
 */
internal fun isTunnel(name: String, described: String, sys: Path = SYS): Boolean =
    there(sys.resolve(name).resolve("tun_flags")) || TUNNELS.containsMatchIn(name) || VPNS.containsMatchIn(described)

/**
 * Whether interface [name] leads only to this machine's own containers or virtual machines:
 * - on Linux a bridge with no network card behind it, as Docker's, Podman's, libvirt's and LXC's are; a home server's own
 *   bridge has its card in it;
 * - on a Mac a bridge with only virtual machines on it (Internet Sharing's has the network shared to);
 * - on Windows, Hyper-V's own adapter (WSL's too) with an address Hyper-V made up ([mac]); where the home network's card was
 *   given to Hyper-V, its adapter has that card's;
 * - VMware's and VirtualBox's, which only what they're called tells.
 */
internal fun isInside(name: String, described: String, mac: ByteArray?, sys: Path = SYS, members: (String) -> List<String> = ::bridged): Boolean = when {
    there(sys.resolve(name).resolve("bridge")) -> !hasCard(name, sys)
    name.startsWith("bridge") -> members(name).let { all -> all.isNotEmpty() && all.all { it.startsWith("vmenet") } }
    described.startsWith("Hyper-V Virtual Ethernet Adapter") -> mac != null && mac.take(3) == HYPER_V
    else -> HOSTS_ONLY.containsMatchIn(name) || HOSTS_ONLY.containsMatchIn(described)
}

/** Whether there's a network card behind [name]: its own, or that of one it's made on (a bridge's, a bond's, a VLAN's). */
private fun hasCard(name: String, sys: Path, depth: Int = 0): Boolean {
    val one = sys.resolve(name)
    if (there(one.resolve("device"))) return true
    if (depth > 4) return false
    val below = runCatching { Files.list(one).use { all -> all.map { it.fileName.toString() }.filter { it.startsWith("lower_") }.toList() } }.getOrDefault(emptyList())
    return below.any { hasCard(it.removePrefix("lower_"), sys, depth + 1) }
}

private fun there(path: Path) = Files.exists(path, LinkOption.NOFOLLOW_LINKS)

/** What's on a Mac's bridge [name], as ifconfig says it; none elsewhere, or when it can't be told. */
private fun bridged(name: String): List<String> {
    if (!Files.isExecutable(IFCONFIG)) return emptyList()
    return runCatching {
        val ifconfig = ProcessBuilder(IFCONFIG.toString(), name).redirectErrorStream(true).start()
        val said = ifconfig.inputStream.bufferedReader().use { it.readText() }
        if (!ifconfig.waitFor(5, TimeUnit.SECONDS)) ifconfig.destroyForcibly()
        membersSaid(said)
    }.getOrDefault(emptyList())
}

internal fun membersSaid(ifconfig: String): List<String> = MEMBER.findAll(ifconfig).map { it.groupValues[1] }.toList()

private val SYS = Path.of("/sys/class/net")
private val IFCONFIG = Path.of("/sbin/ifconfig")
private val MEMBER = Regex("""(?m)^\s*member: (\S+)""")
private val HYPER_V = listOf<Byte>(0x00, 0x15, 0x5d)
private val TUNNELS = Regex("^(iftype53_|feth)")
private val VPNS = Regex("""VPN|\bTAP\b|ZeroTier|AnyConnect|PANGP|Fortinet""")
private val HOSTS_ONLY = Regex("^(vmnet|vboxnet|VMware Virtual Ethernet Adapter|VirtualBox Host-Only)")
