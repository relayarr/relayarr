package relayarr

import org.slf4j.LoggerFactory
import relayarr.apps.Manifest
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.channels.ServerSocketChannel
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** A port Relayarr can't run without doesn't open: said as it is, and Relayarr ends. */
internal class CantListen(message: String) : Exception(message)

/**
 * The ports Relayarr opens, tried before anything else starts. Its own two, its page's and Couchdog's over HTTPS, never
 * move by themselves, as people and Couchdog look for it there: when one doesn't open, Relayarr ends and says which. The
 * apps' pages are only opened from Relayarr's page, so theirs move to others that are free, all four together.
 */
internal class Ports(private val wait: Duration = LETTING_GO, private val opens: (host: String, port: Int) -> Boolean = ::opens) {
    /** [env] with the apps' ports as they'll be. Throws [CantListen] where one of Relayarr's own doesn't open. */
    fun settle(env: Map<String, String>): Map<String, String> {
        val config = Config(env)
        if (config.port == config.httpsPort) throw CantListen("RELAYARR_PORT and RELAYARR_HTTPS_PORT are both ${config.port}. Give each a port of its own.")
        val its = listOfNotNull(config.port to "RELAYARR_PORT", config.httpsPort?.let { it to "RELAYARR_HTTPS_PORT" })
        val apps = listOf(
            Apps("RELAYARR_APPS_PORT", config.appPorts.values.toList(), published = config.publishApps != null),
            Apps("RELAYARR_APPS_HTTPS_PORT", config.appHttpsPorts.values.toList(), published = config.publishAppsHttps != null),
        ).filter { it.ports.isNotEmpty() }
        fun open(port: Int) = opens(config.host, port)

        // A Relayarr that has only just ended may still be letting go of them.
        val began = TimeSource.Monotonic.markNow()
        while ((its.map { it.first } + apps.flatMap { it.ports }).any { !open(it) } && began.elapsedNow() < wait) Thread.sleep(LOOK_AGAIN)

        its.firstOrNull { !open(it.first) }?.let { (port, setting) -> throw CantListen(whyNot(config.host, port, setting)) }
        // What's set is used as set: only Relayarr's own ports, and the other kind's, are in its way.
        val used = its.map { it.first }.toMutableSet()
        val moved = mutableMapOf<String, String>()
        for (app in apps) {
            val taken = app.ports.firstOrNull { it in used || !open(it) }
            val why = if (taken in used) "Relayarr uses port $taken itself" else "Port $taken can't be opened"
            if (taken == null) {
                used += app.ports
                continue
            }
            // Published by compose at ports of their own, they can't move alone.
            if (app.published) throw CantListen(if (taken in used) "$why. Set ${app.setting} to another port." else whyNot(config.host, taken, app.setting))
            val others = NEVER + used + (apps - app).flatMap { it.ports }
            val first = FREE.firstOrNull { first -> (first until first + app.ports.size).all { it !in others && open(it) } }
            moved[app.setting] = first?.toString() ?: "off"
            first?.let { used += it until it + app.ports.size }
            log.warn(
                "{}, so the apps' pages {}", why,
                first?.let { "open on ports $it-${it + app.ports.size - 1}, not ${app.ports.first()}-${app.ports.last()}" } ?: "can't be opened from Relayarr's page",
            )
        }
        return env + moved
    }

    private class Apps(val setting: String, val ports: List<Int>, val published: Boolean)

    private fun whyNot(host: String, port: Int, setting: String): String =
        if (!opens(host, 0)) {
            "RELAYARR_HOST is $host, which isn't an address of this machine."
        } else {
            "Port $port can't be opened. Another program is using it${if (Manifest.windows) ", or Windows is holding it" else ""}. " +
                "Close that program${if (Manifest.windows) " or restart this PC" else ""}, or set $setting to another port."
        }

    companion object {
        private val log = LoggerFactory.getLogger(Ports::class.java)
        private val LETTING_GO = 5.seconds
        private const val LOOK_AGAIN = 250L

        /** Couchdog's own, and the ports other connectors for it have: never moved to, though nothing may have them yet. */
        private val NEVER = setOf(8785, 8786, 8787, 8788, 8810, 8811)

        /** Where the apps' pages may move to: after Relayarr's usual ports, and short of Sonarr's. */
        private val FREE = 8799..8980

        /**
         * Whether Relayarr could listen on [port] of [host], as its server does, and on this machine's own address too:
         * Windows lets a program have a port there beside one that has it for every address, and it then answers instead.
         */
        fun opens(host: String, port: Int): Boolean {
            val address = InetAddress.getByName(host)
            if (!binds(address, port)) return false
            if (!address.isAnyLocalAddress || port == 0) return true
            return LOCAL.all { binds(it, port) }
        }

        private val LOCAL by lazy { listOf("127.0.0.1", "::1").map(InetAddress::getByName).filter { binds(it, 0) } }

        private fun binds(address: InetAddress, port: Int): Boolean = try {
            ServerSocketChannel.open().use { it.bind(InetSocketAddress(address, port)) }
            true
        } catch (e: IOException) {
            false
        } catch (e: java.nio.channels.UnsupportedAddressTypeException) {
            false // no IPv6 here
        }
    }
}
