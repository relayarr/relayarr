package relayarr.discovery

import org.slf4j.LoggerFactory
import java.io.Closeable
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo
import javax.jmdns.impl.JmDNSImpl
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Relayarr advertised on its network by mDNS/DNS-SD (spec §5, "Finding connectors"): `_couchdog-source._tcp`, once for
 * each port it listens on, with TXT `name=` (its name, as in its handshake) and `tls=0|1`. Clients offer one found on
 * another machine only over HTTPS. In a container on its own bridge network the announcements stay on that network:
 * the host's network (or none) is where a household's other machines hear them. Turned off with `RELAYARR_MDNS=false`.
 *
 * On each address a home network could reach this machine at ([homeAddresses]), never the one its own name gives: on a Mac
 * that can be 127.0.0.1, where nobody else hears it. And kept so, looking again every [every]: an address can come after
 * Relayarr starts, or change, and the network can refuse what's sent ([Announced.lost]), as a Mac does until whoever is at it
 * lets Relayarr find devices on local networks.
 */
class Advertise(
    private val name: String,
    private val ports: Map<Int, Boolean>,
    private val addresses: () -> List<InetAddress> = ::homeAddresses,
    private val every: Duration = LOOK_EVERY,
    private val announceOn: (InetAddress) -> Announced = { announce(it, name, ports) },
) : Closeable {
    /** Relayarr announced on one address, until it's closed. */
    interface Announced : Closeable {
        /** The network has taken it: until then, or [lost], it isn't known. */
        val taken: Boolean

        /** The network refused it, and nothing more is sent. */
        val lost: Boolean
    }

    private val announced = mutableMapOf<InetAddress, Announced>()
    private val stopped = CountDownLatch(1)

    /** What was last said in the log of each address, so it's said once. */
    private var said = emptyMap<InetAddress, String>()

    /** Starts advertising, on a thread of its own: each address takes a few seconds, to see that the name isn't taken. */
    fun start() {
        Thread({
            while (stopped.count > 0) {
                look()
                stopped.await(every.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            }
        }, "advertise").apply { isDaemon = true }.start()
    }

    /** Announces on each address there is now and isn't announced on, afresh where that was lost, and stops on each that's gone. */
    internal fun look() {
        val now = try {
            addresses()
        } catch (e: IOException) {
            log.info("Couldn't list this machine's addresses to advertise on by mDNS: {}", e.message)
            return
        }
        val before = synchronized(announced) { announced.toMap() }
        val lost = before.filterValues { it.lost }.keys
        for ((address, one) in before) if (address !in now || address in lost) {
            synchronized(announced) { announced.remove(address) }
            runCatching { one.close() }
        }
        val saying = mutableMapOf<InetAddress, String>()
        for (address in now) {
            if (address in before && address !in lost) {
                if (before.getValue(address).taken) saying[address] = "Advertised as $name on ${address.hostAddress} (${ports.keys.joinToString()}) by mDNS"
                continue
            }
            if (address in lost) saying[address] = "Couldn't advertise on ${address.hostAddress} by mDNS: the network refuses it, so Couchdog finds Relayarr " +
                "only by its address. On a Mac, allow Relayarr in System Settings › Privacy & Security › Local Network"
            val one = try {
                announceOn(address)
            } catch (e: IOException) {
                // Never in the way: a network without multicast simply doesn't hear it.
                saying[address] = "Couldn't advertise on ${address.hostAddress} by mDNS ($e): Couchdog finds Relayarr by its address"
                continue
            }
            // Closed meanwhile: close didn't see this one.
            val kept = synchronized(announced) { (stopped.count > 0).also { if (it) announced[address] = one } }
            if (!kept) return one.close()
        }
        for ((address, words) in saying) if (said[address] != words) log.info(words)
        // What isn't known yet says nothing, and forgets nothing.
        said = now.mapNotNull { address -> (saying[address] ?: said[address])?.let { address to it } }.toMap()
    }

    override fun close() {
        val all = synchronized(announced) {
            stopped.countDown()
            announced.values.toList().also { announced.clear() }
        }
        all.forEach { runCatching { it.close() } }
    }

    companion object {
        const val TYPE = "_couchdog-source._tcp.local."
        private val LOOK_EVERY = 15.seconds

        /** Each port it listens on, with whether it's HTTPS: plain HTTP ([relayarr.Config.port]) and HTTPS when on. */
        fun portsOf(config: relayarr.Config): Map<Int, Boolean> = buildMap {
            put(config.port, false)
            config.httpsPort?.let { put(it, true) }
        }

        private fun announce(address: InetAddress, name: String, ports: Map<Int, Boolean>): Announced {
            val lost = AtomicBoolean()
            // A host name of its own: the machine's own may be announced already, by the system.
            val dns = JmDNS.create(address, "relayarr-" + address.hostAddress.replace('.', '-'))
            dns.setDelegate { _, _ -> lost.set(true) }
            try {
                for ((port, tls) in ports) {
                    val instance = if (ports.size > 1) "$name (${if (tls) "https" else "http"})" else name
                    dns.registerService(ServiceInfo.create(TYPE, instance, port, 0, 0, mapOf("name" to name, "tls" to if (tls) "1" else "0")))
                }
            } catch (e: IOException) {
                dns.close()
                throw e
            }
            return object : Announced {
                override val taken get() = !lost.get() && (dns as? JmDNSImpl)?.isAnnounced != false
                override val lost get() = lost.get()
                override fun close() {
                    dns.unregisterAllServices()
                    dns.close()
                }
            }
        }

        private val log = LoggerFactory.getLogger(Advertise::class.java)
    }
}

/** What [homeAddresses] looks at of a network interface. */
internal data class Interface(val name: String, val up: Boolean, val loopback: Boolean, val multicast: Boolean, val addresses: List<InetAddress>)

/** [homeAddressesOf] this machine's network interfaces now. */
fun homeAddresses(): List<InetAddress> = homeAddressesOf(
    NetworkInterface.networkInterfaces().toList().map { Interface(it.name, it.isUp, it.isLoopback, it.supportsMulticast(), it.inetAddresses.toList()) },
)

/**
 * The addresses a home network could reach this machine at: the private IPv4 ones (10/8, 172.16/12, 192.168/16) of
 * interfaces that are up and take multicast. Not a bridge to this machine's own containers, where only they'd hear it.
 */
internal fun homeAddressesOf(interfaces: List<Interface>): List<InetAddress> = interfaces
    .filter { it.up && !it.loopback && it.multicast && !CONTAINERS.containsMatchIn(it.name) }
    .flatMap { it.addresses }
    .filter { it is Inet4Address && it.isSiteLocalAddress }
    .distinct()

private val CONTAINERS = Regex("^(docker|br-|veth|podman|cni)")
