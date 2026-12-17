package relayarr.setup

import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import relayarr.protocol.ProtocolJson
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Which secret Relayarr last set where (an API key in a download client, a password for the Usenet provider), as an
 * HMAC-SHA256 of it under a random key of its own (`secrets.key`, owner-only), in `secrets.json` ([folder]; in memory
 * alone without one), so the file alone can't be used to try guesses at a secret. The apps answer a secret masked, so this is
 * how a key changed in `.env` is told from one that's still the same: set again only when it changed.
 */
class Secrets(private val folder: Path? = null) {
    private val file = folder?.resolve("secrets.json")
    private val serializer = MapSerializer(String.serializer(), String.serializer())
    private val key: ByteArray = loadKey()
    private val hashes: MutableMap<String, String> =
        if (file != null && Files.exists(file)) ProtocolJson.decodeFromString(serializer, Files.readString(file)).toMutableMap() else mutableMapOf()

    /** Whether [value] is the secret Relayarr last set at [key]. */
    @Synchronized
    fun isSet(key: String, value: String): Boolean = hashes[key]?.let { MessageDigest.isEqual(it.toByteArray(), hash(value).toByteArray()) } == true

    /** Notes that [value] was set at [key]. */
    @Synchronized
    fun set(key: String, value: String) {
        hashes[key] = hash(value)
        if (folder == null || file == null) return
        Files.createDirectories(folder)
        val temp = folder.resolve("secrets.json.new")
        Files.writeString(temp, ProtocolJson.encodeToString(serializer, hashes))
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
    }

    /** [value]'s HMAC under Relayarr's own key: what's kept in its place, here and in [SetUpRecord]. */
    fun fingerprint(value: String): String = hash(value)

    private fun hash(value: String): String {
        val mac = Mac.getInstance(HMAC)
        mac.init(SecretKeySpec(key, HMAC))
        return mac.doFinal(value.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun loadKey(): ByteArray {
        val made = ByteArray(KEY_BYTES).also(SecureRandom()::nextBytes)
        if (folder == null) return made
        val keyFile = folder.resolve("secrets.key")
        // A key cut short (a write that didn't finish) is no key: a new one, and every secret is set again once.
        val kept = if (Files.exists(keyFile)) Files.readAllBytes(keyFile) else null
        if (kept != null && kept.size == KEY_BYTES) return kept
        Files.createDirectories(folder)
        val temp = folder.resolve("secrets.key.new")
        Files.deleteIfExists(temp)
        val ownerOnly = runCatching { PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")) }.getOrNull()
        if (ownerOnly == null || runCatching { Files.createFile(temp, ownerOnly) }.isFailure) Files.createFile(temp)
        Files.write(temp, made)
        Files.move(temp, keyFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        // Hashes made under another key say nothing now.
        if (kept != null) file?.let { Files.deleteIfExists(it) }
        return made
    }

    private companion object {
        const val HMAC = "HmacSHA256"
        const val KEY_BYTES = 32
    }
}
