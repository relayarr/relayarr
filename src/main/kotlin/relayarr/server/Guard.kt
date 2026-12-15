package relayarr.server

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Wrong tries, counted apart for each [key] (a client's address and the username it tried): past [max] within [within],
 * that key waits, and only that one, so a device guessing can't keep the household out.
 */
class TryLimit(private val max: Int, private val within: Duration, private val clock: Clock = Clock.systemUTC()) {
    private val tries = ConcurrentHashMap<String, ArrayDeque<Instant>>()

    fun blocked(key: String): Boolean {
        val list = tries[key] ?: return false
        synchronized(list) {
            drop(list)
            return list.size >= max
        }
    }

    /**
     * A wrong try for [key]. Every key whose window has emptied is let go meanwhile, so a client trying ever-new
     * usernames keeps only what's within the window.
     */
    fun failed(key: String) {
        tries.entries.removeIf { (_, list) -> synchronized(list) { drop(list); list.isEmpty() } }
        tries.compute(key) { _, list -> (list ?: ArrayDeque()).also { synchronized(it) { it.addLast(clock.instant()) } } }
    }

    /** How many keys it keeps now. */
    internal val keys: Int get() = tries.size

    private fun drop(list: ArrayDeque<Instant>) {
        val since = clock.instant().minus(within)
        while (list.isNotEmpty() && list.first().isBefore(since)) list.removeFirst()
    }
}

/**
 * The one-time setup code that creating the first account needs (like Jupyter's token): proof of being at the machine
 * Relayarr runs on, since until the account exists anyone on the network can reach its page. The installer makes it
 * and prints the link with it (`RELAYARR_SETUP_CODE`); otherwise Relayarr makes one and keeps it in [folder]. Relayarr
 * logs the link at start until the account exists. Used once: gone with the account ([used]).
 */
class SetupCode(private val folder: Path, given: String?) {
    private val file = folder.resolve("setup-code")

    /** The code now. */
    val code: String = given?.trim()?.takeIf { it.length >= MIN }?.uppercase() ?: kept() ?: made()

    fun matches(candidate: String?): Boolean {
        val c = candidate?.trim()?.uppercase()?.replace(" ", "")?.replace("-", "") ?: return false
        return MessageDigest.isEqual(c.toByteArray(), code.replace("-", "").toByteArray())
    }

    /** The account exists: the code is no use any more. */
    fun used() {
        Files.deleteIfExists(file)
    }

    private fun kept(): String? = if (Files.exists(file)) Files.readString(file).trim().ifEmpty { null } else null

    private fun made(): String {
        val random = SecureRandom()
        val code = (1..LENGTH).map { ALPHABET[random.nextInt(ALPHABET.length)] }.joinToString("").chunked(GROUP).joinToString("-")
        Files.createDirectories(folder)
        val temp = folder.resolve("setup-code.new")
        Files.deleteIfExists(temp)
        val ownerOnly = runCatching { PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")) }.getOrNull()
        if (ownerOnly == null || runCatching { Files.createFile(temp, ownerOnly) }.isFailure) Files.createFile(temp)
        Files.writeString(temp, code)
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
        return code
    }

    companion object {
        /** No 0, O, 1, I or L: read off a terminal and typed. */
        private const val ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
        private const val LENGTH = 12
        private const val GROUP = 4
        private const val MIN = 8
    }
}
