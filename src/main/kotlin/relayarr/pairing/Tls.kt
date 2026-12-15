package relayarr.pairing

import io.ktor.network.tls.certificates.buildKeyStore
import io.ktor.network.tls.certificates.saveToFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import io.ktor.network.tls.extensions.HashAlgorithm
import io.ktor.network.tls.extensions.SignatureAlgorithm
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Base64

/**
 * The connector's own certificate, for https across a LAN (spec §5): self-signed, made once and kept in [folder]
 * (`tls.p12`, its password beside it), so its check stays what Couchdog pinned. The pin is what's checked, never the
 * name it was made for.
 */
class Tls(private val folder: Path) {
    val keyStore: KeyStore
    val password: CharArray

    init {
        Files.createDirectories(folder)
        val file = folder.resolve("tls.p12")
        val passwordFile = folder.resolve("tls.password")
        if (!Files.exists(file) || !Files.exists(passwordFile)) {
            // Both written beside their places, readable by the owner alone, then moved in: the password first, so a
            // start that finds the key store finds its password too (and one that finds either missing makes both).
            val made = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(PASSWORD_BYTES).also(SecureRandom()::nextBytes))
            val newPassword = ownerOnly(folder.resolve("tls.password.new"))
            val newStore = ownerOnly(folder.resolve("tls.p12.new"))
            Files.writeString(newPassword, made)
            buildKeyStore {
                certificate(ALIAS) {
                    password = made
                    domains = listOf("localhost", "relayarr")
                    daysValid = DAYS_VALID
                    // Chosen here, never the library's defaults (RSA 1024 with SHA-1): the key is pinned for good.
                    keySizeInBits = KEY_BITS
                    hash = HashAlgorithm.SHA256
                    sign = SignatureAlgorithm.RSA
                }
            }.saveToFile(newStore.toFile(), made)
            Files.deleteIfExists(file)
            Files.move(newPassword, passwordFile, StandardCopyOption.REPLACE_EXISTING)
            Files.move(newStore, file, StandardCopyOption.REPLACE_EXISTING)
        }
        password = Files.readString(passwordFile).trim().toCharArray()
        keyStore = KeyStore.getInstance("PKCS12").apply { Files.newInputStream(file).use { load(it, password) } }
    }

    val certificate: X509Certificate get() = keyStore.getCertificate(ALIAS) as X509Certificate

    /** What the person compares with what Couchdog shows before pairing. */
    val check: String get() = certificateCheck(certificate.encoded)

    companion object {
        const val ALIAS = "relayarr"
        private const val PASSWORD_BYTES = 24
        const val KEY_BITS = 3072

        /** Long: Couchdog pins this certificate, and a new one means pairing again. */
        private const val DAYS_VALID = 36500L
    }
}

/** [path], made empty and readable by its owner alone where the file system has owners (on Windows, as it comes). */
private fun ownerOnly(path: Path): Path {
    Files.deleteIfExists(path)
    val attribute = runCatching { PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")) }.getOrNull()
    if (attribute == null || runCatching { Files.createFile(path, attribute) }.isFailure) Files.createFile(path)
    return path
}

/**
 * A certificate's check (spec §5): the first 8 characters of its SHA-256 in base32 (RFC 4648's alphabet, upper case),
 * as Couchdog shows it, to compare by eye with what the connector shows beside its code.
 */
fun certificateCheck(der: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(der)
    val out = StringBuilder()
    var buffer = 0
    var bits = 0
    for (byte in digest) {
        buffer = (buffer shl Byte.SIZE_BITS) or (byte.toInt() and BYTE_MASK)
        bits += Byte.SIZE_BITS
        while (bits >= BASE32_BITS && out.length < CHECK_LENGTH) {
            out.append(BASE32[(buffer shr (bits - BASE32_BITS)) and BASE32_MASK])
            bits -= BASE32_BITS
        }
        if (out.length == CHECK_LENGTH) break
    }
    return out.toString()
}

private const val BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
private const val BASE32_BITS = 5
private const val BASE32_MASK = 0x1f
private const val BYTE_MASK = 0xff
private const val CHECK_LENGTH = 8
