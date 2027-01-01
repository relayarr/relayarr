package relayarr.discovery

import org.slf4j.LoggerFactory
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.jmdns.ServiceInfo
import javax.jmdns.impl.DNSOutgoing
import javax.jmdns.impl.JmDNSImpl
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Relayarr advertised on its network by mDNS/DNS-SD (spec §5, "Finding connectors"): `_couchdog-source._tcp`, once for
 * each port it listens on, with TXT `name=` (its name, as in its handshake) and `tls=0|1`. Clients offer one found on
 * another machine only over HTTPS. In a container on its own bridge network the announcements stay on that network:
 * the host's network (or none) is where a household's other machines hear them. Turned off with `RELAYARR_MDNS=false`.
 *
 * On each home network this machine is on ([homeNetworks]), at one of its addresses there, never the one its own name gives:
 * on a Mac that can be 127.0.0.1, where nobody else hears it. And kept so, looking again every [every]: an address can come
 * after Relayarr starts, or change, and the network can refuse what's sent ([Announced.lost]), as a Mac does until whoever is
 * at it lets Relayarr find devices on local networks.
 */
class Advertise(
    private val name: String,
    private val ports: Map<Int, Boolean>,
    private val networks: () -> List<List<InetAddress>>,
    private val every: Duration = LOOK_EVERY,
    private val announceOn: (InetAddress) -> Announced = { announce(it, name, ports) },
) : Closeable {
    /** Relayarr announced on one address, until it's closed. */
    interface Announced : Closeable {
        /** The network has taken it: until then, or [lost], it isn't known. */
        val taken: Boolean

        /** The network refused it, or it ended by itself, and nothing more is sent. */
        val lost: Boolean

        /** It ended by itself, which says nothing of the network. */
        val ended: Boolean get() = false
    }

    private val announced = mutableMapOf<InetAddress, Announced>()
    private val stopped = CountDownLatch(1)

    /** What was last said in the log of each address, so it's said once. */
    private var said = emptyMap<InetAddress, String>()

    /** Starts advertising, on a thread of its own: each address takes a few seconds, to see that the name isn't taken. */
    fun start() {
        Thread({
            while (stopped.count > 0) {
                val next = System.nanoTime() + every.inWholeNanoseconds
                // Whatever goes wrong in one look, there's another.
                try {
                    look()
                } catch (e: Exception) {
                    log.info("Couldn't look at what's advertised by mDNS: {}", e.toString())
                }
                stopped.await(next - System.nanoTime(), TimeUnit.NANOSECONDS)
            }
        }, "advertise").apply { isDaemon = true }.start()
    }

    /**
     * Announces on each network there is now and isn't announced on, afresh where that was lost, and stops on each that's gone.
     * At one address of a network, the same while it lasts: two there would each take the other for another machine with its name.
     */
    internal fun look() {
        val now = try {
            networks()
        } catch (e: IOException) {
            log.info("Couldn't list this machine's addresses to advertise on by mDNS: {}", e.toString())
            return
        }
        val before = synchronized(announced) { announced.toMap() }
        val lost = before.filterValues { it.lost }.keys
        val kept = now.mapNotNull { network -> network.firstOrNull { it in before && it !in lost } }
        for ((address, one) in before) if (address !in kept) {
            synchronized(announced) { announced.remove(address) }
            runCatching { one.close() }
        }
        val saying = mutableMapOf<InetAddress, String>()
        for (address in kept) {
            if (before.getValue(address).taken) saying[address] = "Advertised as $name on ${address.hostAddress} (${ports.keys.joinToString()}) by mDNS"
        }
        for (network in now) {
            if (network.any { it in kept }) continue
            for (address in network) if (address in lost && !before.getValue(address).ended) saying[address] = refused(address, "the network refuses it")
            // The next one of its addresses there, when the last was refused.
            val last = network.indexOfFirst { it in lost }
            for (address in network.drop(last + 1) + network.take(last + 1)) {
                val one = try {
                    announceOn(address)
                } catch (e: Exception) {
                    // Never in the way: a network without multicast simply doesn't hear it.
                    saying[address] = refused(address, e.toString())
                    continue
                }
                // Closed meanwhile: close didn't see this one.
                val keep = synchronized(announced) { (stopped.count > 0).also { if (it) announced[address] = one } }
                if (!keep) return one.close()
                break
            }
        }
        for ((address, words) in saying) if (said[address] != words) log.info(words)
        // What isn't known yet says nothing, and forgets nothing.
        said = now.flatten().mapNotNull { address -> (saying[address] ?: said[address])?.let { address to it } }.toMap()
    }

    private fun refused(address: InetAddress, why: String) = "Couldn't advertise on ${address.hostAddress} by mDNS: $why, so Couchdog finds Relayarr " +
        "only by its address. On a Mac, allow Relayarr in System Settings › Privacy & Security › Local Network"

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

        /** Announced on [address], each of [ports], by [dns]. */
        internal fun announce(address: InetAddress, name: String, ports: Map<Int, Boolean>, dns: Mdns = Mdns(address)): Announced {
            try {
                for ((port, tls) in ports) {
                    val instance = if (ports.size > 1) "$name (${if (tls) "https" else "http"})" else name
                    dns.registerService(ServiceInfo.create(TYPE, instance, port, 0, 0, mapOf("name" to name, "tls" to if (tls) "1" else "0")))
                }
            } catch (e: Exception) {
                runCatching { dns.close() }
                throw e
            }
            return object : Announced {
                override val taken get() = !lost && dns.isAnnounced
                override val lost get() = dns.lost || dns.ended
                override val ended get() = dns.ended
                override fun close() = dns.close()
            }
        }

        private val log = LoggerFactory.getLogger(Advertise::class.java)
    }
}

/**
 * JmDNS on [address], which never tries to recover: one whose own recovery fails can't be closed, and leaves its threads
 * behind for good. The first thing the network refuses makes it [lost] instead. It sends nothing more, and takes
 * that for sent, so closing it ends it as it would any other, in a few seconds; [Advertise.look] then makes another.
 *
 * It also closes itself, over a question from some device that it can't answer, and tells nobody: then it has [ended]. It's
 * closed once, whoever does it, so it has ended only when that's done.
 *
 * Under a host name of its own: the machine's own may be announced already, by the system.
 */
internal open class Mdns(address: InetAddress) : JmDNSImpl(address, "relayarr-" + address.hostAddress.replace('.', '-')) {
    @Volatile
    var lost = false
        private set

    override fun send(out: DNSOutgoing) {
        if (lost) return
        try {
            transmit(out)
        } catch (_: IOException) {
            lost = true
        }
    }

    /** Sends [out] on the network. */
    protected open fun transmit(out: DNSOutgoing) = super.send(out)

    override fun recover() {
        lost = true
    }

    private val closing = AtomicBoolean()

    /** Closed, whoever did it, and done with that: another one meanwhile would take it for a machine with its name. */
    @Volatile
    var ended = false
        private set

    override fun close() {
        if (!closing.compareAndSet(false, true)) return
        try {
            super.close()
        } finally {
            ended = true
        }
    }
}
