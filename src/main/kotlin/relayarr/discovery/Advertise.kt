package relayarr.discovery

import org.slf4j.LoggerFactory
import java.io.Closeable
import java.net.InetAddress
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo

/**
 * Relayarr advertised on its network by mDNS/DNS-SD (spec §5, "Finding connectors"): `_couchdog-source._tcp`, once for
 * each port it listens on, with TXT `name=` (its name, as in its handshake) and `tls=0|1`. Clients offer one found on
 * another machine only over HTTPS. In a container on its own bridge network the announcements stay on that network:
 * the host's network (or none) is where a household's other machines hear them. Turned off with `RELAYARR_MDNS=false`.
 */
class Advertise(private val name: String, private val ports: Map<Int, Boolean>, private val address: InetAddress? = null) : Closeable {
    private var jmdns: JmDNS? = null

    fun start() {
        try {
            val dns = JmDNS.create(address ?: InetAddress.getLocalHost())
            for ((port, tls) in ports) {
                val instance = if (ports.size > 1) "$name (${if (tls) "https" else "http"})" else name
                dns.registerService(ServiceInfo.create(TYPE, instance, port, 0, 0, mapOf("name" to name, "tls" to if (tls) "1" else "0")))
            }
            jmdns = dns
            log.info("Advertised as {} on {} by mDNS", name, ports.keys.joinToString())
        } catch (e: Exception) {
            // Never in the way: a network without multicast simply doesn't hear it.
            log.info("Couldn't advertise by mDNS ({}): Couchdog finds Relayarr by its address", e.message)
        }
    }

    override fun close() {
        jmdns?.let { runCatching { it.unregisterAllServices(); it.close() } }
        jmdns = null
    }

    companion object {
        const val TYPE = "_couchdog-source._tcp.local."

        /** Each port it listens on, with whether it's HTTPS: plain HTTP ([relayarr.Config.port]) and HTTPS when on. */
        fun portsOf(config: relayarr.Config): Map<Int, Boolean> = buildMap {
            put(config.port, false)
            config.httpsPort?.let { put(it, true) }
        }
        private val log = LoggerFactory.getLogger(Advertise::class.java)
    }
}
