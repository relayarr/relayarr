package relayarr.update

import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.zip.GZIPInputStream

/**
 * The checks a downloaded bundle passes before Relayarr keeps it ready, and again before it switches to it (the
 * README of relaunch, Relayarr's launcher, "The app's side"): the size and sha256 its list names, its signature with the
 * key the launcher trusts, and its `bundle.info`: Relayarr's, at the code the list names, newer than this one. A
 * signature alone says who built it, not which release it is: an older bundle, genuinely signed, offered as the
 * newest, is refused here. The launcher checks it again as it takes it.
 */
object BundleCheck {
    /** Why [file] isn't [bundle], release [code], newer than [current], signed with [key]; null when it is. */
    fun check(file: Path, bundle: UpdateList.Bundle, code: Int, current: Int?, key: PublicKey): String? {
        if (Files.size(file) != bundle.size) return "its size isn't the one its list says."
        if (sha256(file) != bundle.sha256.lowercase()) return "its sha256 isn't the one its list says."
        val signature = runCatching { Base64.getDecoder().decode(bundle.signature) }.getOrNull()
            ?: return "its signature doesn't read."
        val verified = runCatching {
            Signature.getInstance("SHA256withRSA").run {
                initVerify(key)
                Files.newInputStream(file).use { input -> input.feed(this) }
                verify(signature)
            }
        }.getOrDefault(false)
        if (!verified) return "its signature isn't Relayarr's."
        val info = Files.newInputStream(file).use { bundleInfo(it) } ?: return "it has no bundle.info."
        if (info["name"] != Launcher.APP) return "it's a bundle of ${info["name"]}, not Relayarr."
        val its = info["code"]?.toIntOrNull() ?: return "its bundle.info has no version."
        if (its != code) return "it's version code $its, not the $code its list says."
        if (current != null && its <= current) return "it's no newer than this Relayarr."
        return null
    }

    /** An RSA public key from its PEM (`-----BEGIN PUBLIC KEY-----`). */
    fun publicKey(pem: String): PublicKey {
        val body = pem.lines().filterNot { it.startsWith("-----") }.joinToString("").trim()
        return KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(body)))
    }

    /** `bundle.info` from a gzipped tar, as key=value lines; null when it has none. Reads only as far as it. */
    fun bundleInfo(gzipped: InputStream): Map<String, String>? {
        val tar = GZIPInputStream(gzipped)
        val header = ByteArray(BLOCK)
        while (true) {
            if (tar.readNBytes(header, 0, BLOCK) < BLOCK || header.all { it == 0.toByte() }) return null
            val name = text(header, 0, 100).removePrefix("./")
            val size = text(header, 124, 12).trim().ifEmpty { "0" }.toLongOrNull(8) ?: return null
            val type = header[156].toInt().toChar()
            if (name == "bundle.info" && (type == '0' || type == '\u0000')) {
                if (size > MAX_INFO) return null
                val content = String(tar.readNBytes(size.toInt()), Charsets.UTF_8)
                return content.lines().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
            }
            tar.skipNBytes((size + BLOCK - 1) / BLOCK * BLOCK)
        }
    }

    private fun text(bytes: ByteArray, at: Int, length: Int): String {
        val end = (at until at + length).firstOrNull { bytes[it] == 0.toByte() } ?: (at + length)
        return String(bytes, at, end - at, Charsets.US_ASCII)
    }

    private fun sha256(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).use { input ->
            val buffer = ByteArray(BUFFER)
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun InputStream.feed(signature: Signature) {
        val buffer = ByteArray(BUFFER)
        while (true) {
            val read = read(buffer)
            if (read == -1) break
            signature.update(buffer, 0, read)
        }
    }

    private const val BLOCK = 512
    private const val MAX_INFO = 64 * 1024
    private const val BUFFER = 1024 * 1024
}
