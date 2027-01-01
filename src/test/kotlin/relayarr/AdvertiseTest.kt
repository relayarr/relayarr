package relayarr

import relayarr.discovery.Advertise
import relayarr.discovery.Mdns
import java.io.IOException
import java.net.DatagramPacket
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.jmdns.impl.DNSIncoming
import javax.jmdns.impl.DNSOutgoing
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** Where Relayarr is advertised by mDNS, and that it stays so. */
class AdvertiseTest {
    private fun ip(text: String): InetAddress = InetAddress.getByName(text)

    /** A network, and what's announced on it now. */
    private class Network {
        val on = mutableListOf<InetAddress>()
        var announcements = 0
        var lost = false
        var fails = false
        val refuses = mutableSetOf<InetAddress>()
        fun announce(address: InetAddress): Advertise.Announced {
            if (fails) throw IllegalStateException("not only an IOException")
            announcements++
            on += address
            return object : Advertise.Announced {
                override val taken get() = !lost
                override val lost get() = this@Network.lost || address in refuses
                override fun close() { on -= address }
            }
        }
    }

    private val ports = mapOf(8789 to false, 8790 to true)

    @Test
    fun `an address that comes later, or changes, is followed, and one that failed is tried again`() {
        val network = Network().apply { fails = true }
        var now = emptyList<InetAddress>()
        val advertise = Advertise("Relayarr", ports, networks = { now.map(::listOf) }, announceOn = network::announce)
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
        val advertise = Advertise("Relayarr", ports, networks = { listOf(listOf(here)) }, announceOn = network::announce)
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
        val going = Advertise("Relayarr", ports, networks = { looks.countDown(); error("whatever goes wrong in a look") }, every = 1.milliseconds)
        going.start()
        assertTrue(looks.await(10, TimeUnit.SECONDS))
        going.close()

        lateinit var closing: Advertise
        closing = Advertise("Relayarr", ports, networks = { listOf(listOf(ip("192.168.1.20"))) }, announceOn = { address ->
            network.announce(address).also { closing.close() }
        })
        closing.look()
        assertEquals(emptyList(), network.on)
    }

    @Test
    fun `on one network it's announced at one address, the same while that lasts, and at the next when that's refused or gone`() {
        val network = Network()
        val (wifi, cable, other) = listOf(ip("192.168.1.20"), ip("192.168.1.21"), ip("10.0.0.5"))
        var now = listOf(listOf(wifi, cable), listOf(other))
        val advertise = Advertise("Relayarr", ports, networks = { now }, announceOn = network::announce)
        advertise.look()
        assertEquals(listOf(wifi, other), network.on)
        now = listOf(listOf(cable, wifi), listOf(other))
        advertise.look()
        assertEquals(2, network.announcements, "listed in another order, it stays")
        network.refuses += wifi
        advertise.look()
        assertEquals(setOf(cable, other), network.on.toSet())
        network.refuses += cable
        network.refuses -= wifi
        advertise.look()
        assertEquals(setOf(wifi, other), network.on.toSet())
        now = listOf(listOf(cable), listOf(other))
        network.refuses.clear()
        advertise.look()
        assertEquals(setOf(cable, other), network.on.toSet())
        advertise.close()
    }

    /** The real JmDNS, on a network that refuses everything it's given. */
    private class Refused(private val sent: () -> Unit) : Mdns(InetAddress.getLoopbackAddress()) {
        override fun transmit(out: DNSOutgoing) {
            sent()
            throw IOException("No route to host")
        }
    }

    @Test
    fun `however often the network refuses it, no thread is left behind`() {
        fun threads() = Thread.getAllStackTraces().keys.filter { it.isAlive && ("JmDNS" in it.name || "relayarr-127" in it.name) }
        val before = threads().size
        val tries = AtomicInteger()
        // Several side by side, as closing each takes JmDNS a few seconds.
        val sent = Semaphore(0)
        val all = List(6) {
            Advertise("Relayarr", ports, networks = { listOf(listOf(InetAddress.getLoopbackAddress())) }, announceOn = { address ->
                tries.incrementAndGet()
                val first = AtomicBoolean(true)
                Advertise.announce(address, "Relayarr", ports, Refused { if (first.getAndSet(false)) sent.release() })
            })
        }
        fun together(what: (Advertise) -> Unit) = all.map { thread { what(it) } }.forEach { it.join() }
        val counts = (1..5).map {
            together { it.look() }
            assertTrue(sent.tryAcquire(all.size, 20, TimeUnit.SECONDS), "nothing was sent")
            // What a closed one leaves ends by itself a moment after.
            Thread.sleep(200)
            threads().size - before
        }
        assertEquals(30, tries.get(), "each look finds the last one refused")
        assertTrue(counts.first() >= all.size, "the threads counted aren't JmDNS's: $counts")
        assertTrue(counts.max() <= counts.first(), "more and more threads: $counts")
        together { it.close() }
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (threads().size > before && System.nanoTime() < until) Thread.sleep(20)
        assertEquals(before, threads().size, "left after they're closed: ${threads()}")
    }

    /** The real JmDNS, which sends nothing, and can't answer a question. */
    private class CannotAnswer : Mdns(InetAddress.getLoopbackAddress()) {
        @Volatile var failed = false

        override fun transmit(out: DNSOutgoing) {
            // Its answers alone: what it announces, and says as it closes, it can send.
            if (Thread.currentThread().stackTrace.any { it.className.endsWith(".Responder") }) {
                failed = true
                throw IllegalArgumentException("a question it can't answer")
            }
        }

        /** One device's question, as it came from the network. */
        fun ask() {
            val name = Advertise.TYPE.trimEnd('.').split('.').flatMap { listOf(it.length.toByte()) + it.toByteArray().toList() }
            val question = byteArrayOf(0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0) + name.toByteArray() + byteArrayOf(0, 0, 12, 0, 1)
            startResponder(DNSIncoming(DatagramPacket(question, question.size, InetAddress.getLoopbackAddress(), 5353)), InetAddress.getLoopbackAddress(), 5353)
        }
    }

    @Test
    fun `closed by JmDNS itself over a question it can't answer, it's announced afresh, and leaves no thread behind`() {
        fun threads() = Thread.getAllStackTraces().keys.filter { it.isAlive && ("JmDNS" in it.name || "relayarr-127" in it.name) }.toSet()
        fun until(what: () -> Boolean): Boolean {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            while (!what()) if (System.nanoTime() > end) return false else Thread.sleep(20)
            return true
        }
        val before = threads()
        val made = mutableListOf<CannotAnswer>()
        val advertise = Advertise("Relayarr", mapOf(8789 to false), networks = { listOf(listOf(InetAddress.getLoopbackAddress())) }, announceOn = { address ->
            Advertise.announce(address, "Relayarr", mapOf(8789 to false), CannotAnswer().also { made += it })
        })
        advertise.look()
        assertTrue(until { made.single().isAnnounced })
        advertise.look()
        assertEquals(1, made.size)
        // Asked again until there's something to answer: what it offers is announced a little after itself.
        assertTrue(until { made.single().let { if (!it.failed) it.ask(); it.failed } }, "it was never asked, so this tests nothing")
        assertTrue(until { advertise.look(); made.size > 1 }, "it's never announced again")
        assertTrue(until { made.last().isAnnounced })
        advertise.close()
        assertTrue(until { (threads() - before).isEmpty() }, "left behind: ${threads() - before}")
    }
}
