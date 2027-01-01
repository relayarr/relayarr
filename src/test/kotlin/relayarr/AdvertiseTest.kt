package relayarr

import relayarr.discovery.Advertise
import relayarr.discovery.Interface
import relayarr.discovery.homeAddressesOf
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** Where Relayarr is advertised by mDNS, and that it stays so. */
class AdvertiseTest {
    private fun ip(text: String): InetAddress = InetAddress.getByName(text)
    private fun nic(name: String, vararg addresses: String, up: Boolean = true, loopback: Boolean = false, multicast: Boolean = true) =
        Interface(name, up, loopback, multicast, addresses.map(::ip))

    @Test
    fun `it's advertised on a home network's addresses, never this machine's own or its containers'`() {
        val all = listOf(
            nic("lo0", "127.0.0.1", "192.168.9.9", loopback = true),
            nic("en0", "192.168.1.20", "fe80::1"),
            nic("eth0", "172.18.0.2"),
            nic("en1", "10.0.0.5", up = false),
            nic("utun3", "10.8.0.2", multicast = false),
            nic("docker0", "172.17.0.1"),
            nic("br-0123456789ab", "172.19.0.1"),
            nic("en5", "203.0.113.9"),
        )
        assertEquals(listOf(ip("192.168.1.20"), ip("172.18.0.2")), homeAddressesOf(all))
    }

    /** A network, and what's announced on it now. */
    private class Network {
        val on = mutableListOf<InetAddress>()
        var announcements = 0
        var lost = false
        var fails = false
        fun announce(address: InetAddress): Advertise.Announced {
            if (fails) throw IOException("no route")
            announcements++
            on += address
            return object : Advertise.Announced {
                override val taken get() = !this@Network.lost
                override val lost get() = this@Network.lost
                override fun close() { on -= address }
            }
        }
    }

    private val ports = mapOf(8789 to false, 8790 to true)

    @Test
    fun `an address that comes later, or changes, is followed, and one that failed is tried again`() {
        val network = Network().apply { fails = true }
        var now = emptyList<InetAddress>()
        val advertise = Advertise("Relayarr", ports, addresses = { now }, announceOn = network::announce)
        advertise.look()
        now = listOf(ip("192.168.1.20"))
        advertise.look()
        assertEquals(emptyList(), network.on)
        network.fails = false
        repeat(3) { advertise.look() }
        assertEquals(now, network.on)
        assertEquals(1, network.announcements, "once, however often it looks")
        now = listOf(ip("192.168.1.30"))
        advertise.look()
        assertEquals(now, network.on)
        advertise.close()
        assertEquals(emptyList(), network.on)
    }

    @Test
    fun `refused by the network, as on a Mac until it's allowed, it's announced afresh until it's taken`() {
        val network = Network()
        val here = ip("192.168.1.20")
        val advertise = Advertise("Relayarr", ports, addresses = { listOf(here) }, announceOn = network::announce)
        advertise.look()
        network.lost = true
        repeat(2) { advertise.look() }
        assertEquals(3, network.announcements)
        assertEquals(listOf(here), network.on, "those refused are let go")
        network.lost = false
        repeat(2) { advertise.look() }
        assertEquals(3, network.announcements, "taken, it's left alone")
        advertise.close()
    }

    @Test
    fun `once started it looks by itself, and closed while it announces, it lets that go too`() {
        val network = Network()
        val looks = CountDownLatch(3)
        val going = Advertise("Relayarr", ports, addresses = { looks.countDown(); emptyList() }, every = 1.milliseconds)
        going.start()
        assertTrue(looks.await(10, TimeUnit.SECONDS))
        going.close()

        lateinit var closing: Advertise
        closing = Advertise("Relayarr", ports, addresses = { listOf(ip("192.168.1.20")) }, announceOn = { address ->
            network.announce(address).also { closing.close() }
        })
        closing.look()
        assertEquals(emptyList(), network.on)
    }
}
