package relayarr

import relayarr.apps.OwnApp
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.channels.ServerSocketChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class PortsTest {
    private fun settled(vararg taken: Int, env: Map<String, String> = emptyMap()) = Config(Ports(Duration.ZERO) { _, port -> port !in taken }.settle(env))
    private fun refused(vararg taken: Int, env: Map<String, String> = emptyMap()) = assertFailsWith<CantListen> { settled(*taken, env = env) }.message!!

    @Test
    fun `with every port free nothing changes`() {
        val env = mapOf("RELAYARR_NAME" to "Ours")
        assertEquals(env, Ports(Duration.ZERO) { _, _ -> true }.settle(env))
    }

    @Test
    fun `its own two never move, and it says which one and what moves it`() {
        refused(8789).let { assertTrue("Port 8789 can't be opened" in it && "set RELAYARR_PORT to" in it, it) }
        refused(8790).let { assertTrue("Port 8790 can't be opened" in it && "set RELAYARR_HTTPS_PORT to" in it, it) }
        refused(8820, env = mapOf("RELAYARR_PORT" to "8820")).let { assertTrue("Port 8820" in it, it) }
        assertEquals(null, settled(8790, env = mapOf("RELAYARR_HTTPS" to "off")).httpsPort, "HTTPS off needs no port for it")
        refused(env = mapOf("RELAYARR_PORT" to "8790")).let { assertTrue("both 8790" in it, it) }
    }

    @Test
    fun `an app's port that's taken moves all four of its kind, and not the other kind`() {
        val plain = settled(8792)
        assertEquals(listOf(8799, 8800, 8801, 8802), plain.appPorts.values.toList())
        assertEquals(8795, plain.appHttpsPorts[OwnApp.SONARR])
        val https = settled(8797, 8799)
        assertEquals(8791, https.appPorts[OwnApp.SONARR])
        assertEquals(listOf(8800, 8801, 8802, 8803), https.appHttpsPorts.values.toList())
        // Ones that were set aren't moved onto, though they're free.
        val set = settled(8791, env = mapOf("RELAYARR_APPS_HTTPS_PORT" to "8800"))
        assertEquals(8804, set.appPorts[OwnApp.SONARR])
        assertEquals(8800, set.appHttpsPorts[OwnApp.SONARR])
        val both = settled(8791, 8798)
        assertEquals(8799, both.appPorts[OwnApp.SONARR])
        assertEquals(8803, both.appHttpsPorts[OwnApp.SONARR])
    }

    @Test
    fun `they never move onto Couchdog's ports, another connector's or Relayarr's own`() {
        // 8807-8809 is too short before 8810 and 8811, which are left alone though they're free.
        assertEquals(8812, settled(8791, 8799, 8803, 8806).appPorts[OwnApp.SONARR])
        assertEquals(8803, settled(8791, env = mapOf("RELAYARR_PORT" to "8802")).appPorts[OwnApp.SONARR])
        // Its page moved by hand onto an app's port: the apps' make way.
        assertEquals(8799, settled(env = mapOf("RELAYARR_PORT" to "8791")).appPorts[OwnApp.SONARR])
    }

    @Test
    fun `ports that were set are used as set, whatever their numbers`() {
        val set = mapOf("RELAYARR_APPS_PORT" to "8808")
        for (env in listOf(set, set + ("RELAYARR_PUBLISH_APPS" to "8808-8811:8808-8811"))) {
            assertEquals(env, Ports(Duration.ZERO) { _, _ -> true }.settle(env))
        }
        assertEquals(8787, settled(env = mapOf("RELAYARR_PORT" to "8787")).port)
        // One that's taken still moves them.
        assertEquals(8799, settled(8810, env = set).appPorts[OwnApp.SONARR])
    }

    @Test
    fun `set onto a port of Relayarr's own, it isn't blamed on another program`() {
        val said = refused(env = mapOf("RELAYARR_APPS_PORT" to "8787", "RELAYARR_PUBLISH_APPS" to "8787-8790:8787-8790"))
        assertEquals("Relayarr uses port 8789 itself. Set RELAYARR_APPS_PORT to another port.", said)
    }

    @Test
    fun `with nowhere to move to, Relayarr starts without the apps' pages`() {
        assertEquals(emptyMap(), settled(*(8791..9000).toList().toIntArray()).appPorts)
    }

    @Test
    fun `published by compose they stay, as it publishes the ports it was told`() {
        refused(8791, env = mapOf("RELAYARR_PUBLISH_APPS" to "8791-8794:8791-8794")).let { assertTrue("RELAYARR_APPS_PORT" in it, it) }
    }

    @Test
    fun `a port that's only being let go of is waited for`() {
        var asked = 0
        Ports(5.seconds) { _, port -> port != 8789 || ++asked > 1 }.settle(emptyMap())
        assertFailsWith<CantListen> { Ports(300.milliseconds) { _, port -> port != 8789 }.settle(emptyMap()) }
    }

    @Test
    fun `a port is open only where nothing has it, on this machine's own address too`() {
        for (at in listOf("0.0.0.0", "127.0.0.1")) {
            val port = ServerSocketChannel.open().use { other ->
                other.bind(InetSocketAddress(InetAddress.getByName(at), 0))
                val port = (other.localAddress as InetSocketAddress).port
                assertFalse(Ports.opens("0.0.0.0", port), "taken at $at")
                assertFalse(Ports.opens("127.0.0.1", port), "taken at $at")
                port
            }
            assertTrue(Ports.opens("0.0.0.0", port), "free again")
        }
    }

    @Test
    fun `an address that isn't this machine's is said, not blamed on a port`() {
        val said = assertFailsWith<CantListen> { Ports(Duration.ZERO).settle(mapOf("RELAYARR_HOST" to "192.0.2.1")) }.message!!
        assertTrue("RELAYARR_HOST is 192.0.2.1" in said, said)
    }
}
