package relayarr

import relayarr.discovery.Address
import relayarr.discovery.Interface
import relayarr.discovery.homeNetworks
import relayarr.discovery.homeNetworksOf
import relayarr.discovery.isInside
import relayarr.discovery.isTunnel
import relayarr.discovery.membersSaid
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Which of a machine's networks Relayarr is advertised on. */
class HomeNetworksTest {
    private fun ip(text: String): InetAddress = InetAddress.getByName(text)
    private fun on(vararg addresses: String) = Interface(addresses.map { Address(ip(it.substringBefore('/')), it.substringAfter('/').toInt()) })
    private fun networks(vararg all: List<String>) = all.map { it.map(::ip) }

    @Test
    fun `a home's networks are, a tunnel, this machine itself and its containers aren't`() {
        val all = listOf(
            on("192.168.9.9/24").copy(loopback = true),
            on("192.168.1.20/24", "203.0.113.9/24"),
            on("172.18.0.2/16"),
            on("10.9.0.5/24").copy(multicast = false),
            on("10.8.0.2/24").copy(tunnel = true),
            on("172.17.0.1/16").copy(inside = true),
        )
        assertEquals(networks(listOf("192.168.1.20"), listOf("172.18.0.2")), homeNetworksOf(all))
        assertEquals(networks(listOf("172.17.0.1")), homeNetworksOf(all.takeLast(1), outgoing = ip("172.17.0.1")), "what it goes out by is no dead end")
        assertEquals(emptyList(), homeNetworksOf(listOf(all[4]), outgoing = ip("10.8.0.2")), "a VPN everything goes through is still a VPN")
    }

    @Test
    fun `addresses on one network are together`() {
        val all = listOf(on("192.168.1.20/24"), on("192.168.2.20/24"), on("192.168.1.21/24", "10.1.2.3/8"), on("10.200.0.1/16"), on("172.16.0.1/0"), on("172.16.0.2/0"))
        assertEquals(
            networks(listOf("192.168.1.20", "192.168.1.21"), listOf("192.168.2.20"), listOf("10.1.2.3", "10.200.0.1"), listOf("172.16.0.1"), listOf("172.16.0.2")),
            homeNetworksOf(all),
        )
    }

    @Test
    fun `where it listens at one address, only that one is`() {
        val all = listOf(on("192.168.1.20/24", "192.168.1.21/24"), on("10.0.0.5/24"))
        assertEquals(networks(listOf("192.168.1.21")), homeNetworksOf(all, listening = ip("192.168.1.21")))
        assertEquals(emptyList(), homeNetworksOf(all, listening = ip("192.168.1.99")))
        for (host in listOf("127.0.0.1", "localhost", "::1")) assertEquals(emptyList(), homeNetworks(host), host)
        assertEquals(homeNetworks("0.0.0.0"), homeNetworks("::"))
        for (here in homeNetworks("0.0.0.0").flatten()) assertEquals(listOf(listOf(here)), homeNetworks(here.hostAddress))
    }

    @Test
    fun `Linux says which bridges have a network card behind them, and which are TUN or TAP`() {
        val sys = Files.createTempDirectory("net")
        fun has(vararg paths: String) = paths.forEach { Files.createDirectories(sys.resolve(it)) }
        // The home server's own bridge, on a bond of two cards, and a plain card.
        has("eth0/device", "eth1/device", "bond0/lower_eth0", "bond0/lower_eth1", "br0/bridge", "br0/lower_bond0", "br0/lower_veth1", "veth1")
        // Containers' and virtual machines'.
        has("docker0/bridge", "docker0/lower_veth2", "veth2", "virbr0/bridge", "virbr0/lower_vnet0", "vnet0/tun_flags", "br-0123456789ab/bridge")
        // In a container.
        has("eth9")
        fun inside(name: String) = isInside(name, name, null, sys)
        for (name in listOf("eth0", "bond0", "br0", "eth9")) assertFalse(inside(name), name)
        for (name in listOf("docker0", "virbr0", "br-0123456789ab")) assertTrue(inside(name), name)
        assertTrue(isTunnel("vnet0", "vnet0", sys))
        assertFalse(isTunnel("eth0", "eth0", sys))
        sys.toFile().deleteRecursively()
    }

    private val nowhere = Path.of("no", "such", "folder")

    @Test
    fun `a Mac's bridge with only virtual machines on it is inside it`() {
        fun inside(vararg members: String) = isInside("bridge100", "bridge100", null, nowhere) { members.toList() }
        assertTrue(inside("vmenet0", "vmenet1"))
        assertFalse(inside("vmenet0", "en0"))
        assertFalse(inside("ap1"))
        assertFalse(inside(), "when it can't be told, it's announced")
        val said = "bridge100: flags=8a63<UP,BROADCAST> mtu 1500\n\tether 02:00:5e:10:00:01\n\tmember: vmenet0 flags=10003<LEARNING,DISCOVER>\n\t        ifmaxaddr 0 port 22\n\tmember: en3 flags=3<LEARNING>\n"
        assertEquals(listOf("vmenet0", "en3"), membersSaid(said))
        assertTrue(isTunnel("feth1234", "feth1234", nowhere))
        assertFalse(isTunnel("en0", "en0", nowhere))
    }

    @Test
    fun `Windows' virtual adapters are told from its network cards`() {
        val card = byteArrayOf(0x02, 0x00, 0x5e, 1, 2, 3)
        val madeUp = byteArrayOf(0x00, 0x15, 0x5d, 1, 2, 3)
        fun inside(described: String, mac: ByteArray = card) = isInside("ethernet_32775", described, mac, nowhere)
        assertTrue(inside("Hyper-V Virtual Ethernet Adapter #2", madeUp))
        assertFalse(inside("Hyper-V Virtual Ethernet Adapter"), "it has the network card's own address: the home network goes through it")
        assertFalse(inside("Microsoft Hyper-V Network Adapter", madeUp), "in a virtual machine, that's its network card")
        assertTrue(inside("VMware Virtual Ethernet Adapter for VMnet8"))
        assertTrue(inside("VirtualBox Host-Only Ethernet Adapter"))
        assertFalse(inside("Intel(R) Ethernet Connection I219-V"))
        assertTrue(isTunnel("iftype53_32768", "Some Tunnel", nowhere))
        assertTrue(isTunnel("ethernet_32780", "TAP-Windows Adapter V9", nowhere))
        for (one in listOf("Intel(R) Wi-Fi 6 AX200 160MHz", "Microsoft Wi-Fi Direct Virtual Adapter")) assertFalse(isTunnel("wireless_32768", one, nowhere), one)
    }
}
