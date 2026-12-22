package relayarr

import kotlinx.coroutines.runBlocking
import relayarr.pairing.CouchdogAddresses
import relayarr.pairing.Forwarding
import relayarr.protocol.Refusal
import java.net.InetAddress
import java.net.UnknownHostException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Events go back only to the Couchdog that paired (spec §5, revision 5): the address a pairing names is where its
 * request came from, or a name that resolves to it, or one the setting allows whole. Documentation's addresses only:
 * this machine is 198.51.100.7, the household's network 192.0.2.0/24.
 */
class CouchdogAddressesTest {
    private val names = mutableMapOf(
        "couchdog.example.com" to listOf("192.0.2.5"),
        "both.example.com" to listOf("192.0.2.9", "192.0.2.5"),
        "here.example.com" to listOf("198.51.100.7"),
    )
    private var lookups = 0

    private fun addresses(allowed: List<String> = emptyList(), forwarding: Forwarding = Forwarding(Forwarding.Mode.OFF)) = CouchdogAddresses(
        allowed,
        resolve = { name ->
            lookups++
            names[name]?.map { InetAddress.getByName(it) } ?: throw UnknownHostException(name)
        },
        own = { listOf(InetAddress.getByName("127.0.0.1"), InetAddress.getByName("::1"), InetAddress.getByName("198.51.100.7")) },
        forwarding = forwarding,
    )

    private fun refused(block: suspend () -> Unit): Refusal {
        val refusal = assertFailsWith<Refusal> { runBlocking { block() } }
        assertEquals("bad_request", refusal.error)
        assertEquals(400, refusal.status.value)
        return refusal
    }

    @Test
    fun `the address the request came from is taken as it is`() = runBlocking<Unit> {
        assertEquals("http://192.0.2.5:8797", addresses().check("http://192.0.2.5:8797", "192.0.2.5"))
        assertEquals("https://[2001:db8::5]:8797", addresses().check("https://[2001:db8::5]:8797", "2001:db8:0:0:0:0:0:5"))
        assertEquals(0, lookups, "an address is never looked up")
    }

    @Test
    fun `a name that resolves to where the request came from sends events to that address, never to the name again`() = runBlocking<Unit> {
        val checker = addresses()
        assertEquals("http://192.0.2.5:8797", checker.check("http://couchdog.example.com:8797", "192.0.2.5"))
        // Of a name's several addresses, the one the request came from.
        assertEquals("http://192.0.2.5:8797/base", checker.check("http://both.example.com:8797/base", "192.0.2.5"))
        assertEquals(2, lookups, "looked up once each, at pairing")
    }

    @Test
    fun `an address on another host is refused, saying what was named, where the request came from, and the setting`() {
        val elsewhere = refused { addresses().check("http://192.0.2.1:8797", "192.0.2.5") }
        assertTrue("http://192.0.2.1:8797" in elsewhere.said!!, elsewhere.said)
        assertTrue("came from 192.0.2.5" in elsewhere.said!!, elsewhere.said)
        assertTrue("tell Relayarr that http://192.0.2.1:8797 is Couchdog's" in elsewhere.said!! && "RELAYARR_" !in elsewhere.said!!, elsewhere.said)
        val name = refused { addresses().check("http://couchdog.example.com:8797", "192.0.2.6") }
        assertTrue("couchdog.example.com (192.0.2.5)" in name.said!!, name.said)
        val unknown = refused { addresses().check("http://nowhere.example.com:8797", "192.0.2.5") }
        assertTrue("can't be looked up" in unknown.said!! && "RELAYARR_" !in unknown.said!!, unknown.said)
    }

    @Test
    fun `an IPv4-mapped IPv6 address is its IPv4 address, either side`() = runBlocking<Unit> {
        assertEquals("http://192.0.2.5:8797", addresses().check("http://192.0.2.5:8797", "::ffff:192.0.2.5"))
        assertEquals("http://[::ffff:192.0.2.5]:8797", addresses().check("http://[::ffff:192.0.2.5]:8797", "192.0.2.5"))
        assertEquals("http://192.0.2.5:8797", addresses().check("http://couchdog.example.com:8797", "::ffff:192.0.2.5"))
        refused { addresses().check("http://[::ffff:192.0.2.1]:8797", "192.0.2.5") }
    }

    @Test
    fun `a request from this machine may name any of its own addresses, and only those`() = runBlocking<Unit> {
        assertEquals("http://198.51.100.7:8797", addresses().check("http://198.51.100.7:8797", "127.0.0.1"))
        assertEquals("http://127.0.0.1:8797", addresses().check("http://127.0.0.1:8797", "198.51.100.7"))
        assertEquals("http://[::1]:8797", addresses().check("http://[::1]:8797", "127.0.0.1"))
        assertEquals("http://198.51.100.7:8797", addresses().check("http://here.example.com:8797", "::1"))
        refused { addresses().check("http://192.0.2.5:8797", "127.0.0.1") }
        // From elsewhere, this machine's addresses are someone else's.
        refused { addresses().check("http://198.51.100.7:8797", "192.0.2.5") }
        refused { addresses().check("http://127.0.0.1:8797", "192.0.2.5") }
    }

    @Test
    fun `the setting allows an address named whole, never its host on another port or scheme`() = runBlocking<Unit> {
        val checker = addresses(CouchdogAddresses.parse("http://203.0.113.4:8797, https://Couchdog.Example.com, http://[2001:DB8::4]:80"))
        assertEquals("http://203.0.113.4:8797", checker.check("http://203.0.113.4:8797", "192.0.2.5"))
        assertEquals("https://couchdog.example.com:443", checker.check("https://couchdog.example.com:443", "192.0.2.6"))
        assertEquals("http://[2001:db8::4]", checker.check("http://[2001:db8::4]", "192.0.2.6"))
        assertEquals(0, lookups, "an address the setting names isn't looked up")
        refused { checker.check("http://203.0.113.4:8798", "192.0.2.5") }
        refused { checker.check("https://203.0.113.4:8797", "192.0.2.5") }
        refused { checker.check("http://couchdog.example.com:443", "192.0.2.6") }
    }

    @Test
    fun `a setting that isn't a whole address is refused, naming it`() {
        for (bad in listOf("192.0.2.4:8797", "ftp://192.0.2.4:21", "http://192.0.2.4:8797/path", "http://user@192.0.2.4:8797")) {
            val e = assertFailsWith<IllegalArgumentException> { CouchdogAddresses(listOf(bad)) }
            assertTrue("RELAYARR_COUCHDOG_ADDRESSES" in e.message!! && bad in e.message!!, e.message)
        }
        assertFailsWith<IllegalArgumentException> { Config(mapOf("RELAYARR_COUCHDOG_ADDRESSES" to "192.0.2.4")) }
        assertEquals(listOf("http://192.0.2.4:8797", "https://[2001:db8::4]:8798"), Config(mapOf("RELAYARR_COUCHDOG_ADDRESSES" to "http://192.0.2.4:8797,https://[2001:db8::4]:8798")).couchdogAddresses)
        assertEquals(emptyList(), Config(emptyMap()).couchdogAddresses)
    }

    /** A container's routes, as `/proc/net/route` and `/proc/net/ipv6_route` write them: its gateways 192.0.2.1 and 2001:db8::1. */
    private fun routes(): Pair<java.nio.file.Path, java.nio.file.Path> {
        val dir = java.nio.file.Files.createTempDirectory("relayarr-routes")
        val route = dir.resolve("route")
        val route6 = dir.resolve("ipv6_route")
        java.nio.file.Files.write(route, javaClass.getResource("/routes/route")!!.readBytes())
        java.nio.file.Files.write(route6, javaClass.getResource("/routes/ipv6_route")!!.readBytes())
        return route to route6
    }

    @Test
    fun `a container's default gateways are read from its routes`() {
        val (route, route6) = routes()
        assertEquals(
            setOf(InetAddress.getByName("192.0.2.1"), InetAddress.getByName("2001:db8::1")),
            Forwarding(Forwarding.Mode.AUTO, inContainer = true, route = route, route6 = route6).gateways(),
        )
    }

    @Test
    fun `the forwarding refusal points to the README section for where Relayarr is`() = runBlocking<Unit> {
        val proxy = refused { addresses(forwarding = Forwarding(Forwarding.Mode.ON)).check("http://192.0.2.9:8797", "192.0.2.1") }
        assertTrue("\"Behind a reverse proxy\"" in proxy.said!!, proxy.said)
        val (route, route6) = routes()
        val container = refused { addresses(forwarding = Forwarding(Forwarding.Mode.AUTO, inContainer = true, route = route, route6 = route6)).check("http://192.0.2.1:9999", "192.0.2.1") }
        assertTrue("\"A Couchdog on the same machine\"" in container.said!!, container.said)
    }

    @Test
    fun `in a container, a pairing from its gateway is taken only for an address the setting names`() = runBlocking<Unit> {
        val (route, route6) = routes()
        val auto = Forwarding(Forwarding.Mode.AUTO, inContainer = true, route = route, route6 = route6)
        // From the gateway, naming the gateway itself on any port: forwarded, so refused.
        val refused = refused { addresses(forwarding = auto).check("http://192.0.2.1:9999", "192.0.2.1") }
        assertTrue("came through forwarding" in refused.said!! && "tell Relayarr that http://192.0.2.1:9999 is Couchdog's" in refused.said!!, refused.said)
        refused { addresses(forwarding = auto).check("http://[2001:db8::1]:9999", "2001:db8::1") }
        refused { addresses(forwarding = auto).check("http://[::ffff:192.0.2.1]:9999", "::ffff:192.0.2.1") }
        // Named by the setting, it pairs; from anywhere but the gateway, the rule as ever.
        val allowed = listOf("http://host.docker.internal:8797")
        assertEquals("http://host.docker.internal:8797", addresses(allowed, auto).check("http://host.docker.internal:8797", "192.0.2.1"))
        assertEquals("http://192.0.2.5:8797", addresses(forwarding = auto).check("http://192.0.2.5:8797", "192.0.2.5"))
        // Outside a container, or with the setting off, the gateway's address is any other.
        assertEquals("http://192.0.2.1:9999", addresses(forwarding = Forwarding(Forwarding.Mode.AUTO, inContainer = false, route = route, route6 = route6)).check("http://192.0.2.1:9999", "192.0.2.1"))
        assertEquals("http://192.0.2.1:9999", addresses(forwarding = Forwarding(Forwarding.Mode.OFF, inContainer = true, route = route, route6 = route6)).check("http://192.0.2.1:9999", "192.0.2.1"))
    }

    @Test
    fun `behind forwarding that's on, every pairing is taken only for an address the setting names`() = runBlocking<Unit> {
        val on = Forwarding(Forwarding.Mode.ON)
        refused { addresses(forwarding = on).check("http://127.0.0.1:9999", "127.0.0.1") }
        refused { addresses(forwarding = on).check("http://192.0.2.5:8797", "192.0.2.5") }
        assertEquals("http://127.0.0.1:9999", addresses(listOf("http://127.0.0.1:9999"), on).check("http://127.0.0.1:9999", "127.0.0.1"))
    }

    @Test
    fun `the forwarding setting is on, off or unset`() {
        assertEquals(Forwarding.Mode.AUTO, Config(emptyMap()).behindForwarding)
        assertEquals(Forwarding.Mode.ON, Config(mapOf("RELAYARR_BEHIND_FORWARDING" to "on")).behindForwarding)
        assertEquals(Forwarding.Mode.OFF, Config(mapOf("RELAYARR_BEHIND_FORWARDING" to "OFF")).behindForwarding)
        val e = assertFailsWith<IllegalArgumentException> { Config(mapOf("RELAYARR_BEHIND_FORWARDING" to "sometimes")) }
        assertTrue("RELAYARR_BEHIND_FORWARDING" in e.message!!, e.message)
    }

    @Test
    fun `in a container, a forwarded pairing naming loopback is told to name the machine by host_docker_internal, never to add loopback`() = runBlocking<Unit> {
        val (route, route6) = routes()
        val auto = Forwarding(Forwarding.Mode.AUTO, inContainer = true, route = route, route6 = route6)
        for ((named, machine) in listOf(
            "http://127.0.0.1:8787" to "http://host.docker.internal:8787",
            "http://localhost:8787" to "http://host.docker.internal:8787",
            "https://[::1]:8788" to "https://host.docker.internal:8788",
        )) {
            val said = refused { addresses(forwarding = auto).check(named, "192.0.2.1") }.said!!
            assertTrue("tell Relayarr that $machine is Couchdog's" in said && "RELAYARR_" !in said, said)
            assertTrue("tell Relayarr that $named" !in said && "that http://127.0.0.1" !in said && "that http://localhost" !in said, said)
        }
        // Behind a reverse proxy outside a container, loopback is the machine itself, and may be added.
        val said = refused { addresses(forwarding = Forwarding(Forwarding.Mode.ON, inContainer = false)).check("http://127.0.0.1:8787", "127.0.0.1") }.said!!
        assertTrue("tell Relayarr that http://127.0.0.1:8787 is Couchdog's" in said, said)
    }

    @Test
    fun `in a container, a loopback address in the setting is warned of at start, and still taken`() = runBlocking<Unit> {
        val setting = listOf("http://127.0.0.1:8787", "http://localhost:8788", "http://[::1]:8789", "http://127.0.0.2:8790", "http://192.0.2.4:8797")
        val inContainer = CouchdogAddresses(setting, forwarding = Forwarding(Forwarding.Mode.AUTO, inContainer = true))
        assertEquals(4, inContainer.warnings.size, inContainer.warnings.joinToString(" | "))
        assertTrue(inContainer.warnings.all { "container itself" in it && "host.docker.internal" in it })
        assertTrue("(http://host.docker.internal:8787)" in inContainer.warnings.first(), inContainer.warnings.first())
        assertEquals("http://127.0.0.1:8787", inContainer.check("http://127.0.0.1:8787", "192.0.2.1"), "a warning, never a refusal")
        assertEquals(emptyList(), CouchdogAddresses(setting, forwarding = Forwarding(Forwarding.Mode.AUTO, inContainer = false)).warnings)
    }
}
