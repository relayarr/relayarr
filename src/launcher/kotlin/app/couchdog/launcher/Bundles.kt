package app.couchdog.launcher

import com.sun.nio.file.ExtendedOpenOption
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.zip.GZIPInputStream

/** A version's `bundle.info` (docs/app-updates.md, "The app bundle"): `key=value` lines, the first of each key counting. */
class BundleInfo(private val values: Map<String, String>) {
    operator fun get(key: String): String? = values[key]

    /** Its `code`, when it's a number. */
    val code: Int? get() = values["code"]?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }?.toIntOrNull()

    val version: String get() = values["version"].orEmpty()

    companion object {
        /** DIR's `bundle.info`; empty when it has none. */
        fun of(dir: Path): BundleInfo = try {
            BundleInfo(parse(Files.readAllLines(dir.resolve("bundle.info"))))
        } catch (e: IOException) {
            BundleInfo(emptyMap())
        }

        fun parse(lines: List<String>): Map<String, String> = buildMap {
            for (line in lines) {
                val at = line.indexOf('=')
                if (at > 0) putIfAbsent(line.substring(0, at), line.substring(at + 1).trimEnd('\r'))
            }
        }
    }
}

/** What came of checking a bundle ([Bundles.check]). */
sealed interface Checked {
    /** It checks out: unpacked in [app], the copy that was checked kept as [bundle] and [signature] beside it. */
    data class Good(val app: Path, val bundle: Path, val signature: Path, val info: BundleInfo) : Checked

    /** It doesn't, and never will here: [why], in words. */
    data class Refused(val why: String) : Checked

    /** Genuine, for a newer runtime than this one: kept for when a newer one comes. */
    data class NewerRuntime(val why: String) : Checked

    /** It couldn't be checked just now (no room to unpack it, the key unreadable): said, and left as it is. */
    data class NotNow(val why: String) : Checked
}

/**
 * Checking a bundle as docs/app-updates.md says, "What the signature protects": the bundle and its signature are read
 * off the folder they're kept in once, into a copy of the launcher's own, the signature checked over the bytes as
 * they're read, and that same copy unpacked. So no writer to the kept folder can change what's run after it's checked.
 */
class Bundles(
    private val app: String,
    private val key: PublicKey?,
    private val runtime: Int,
    /** The key in `bundle.info` that names the oldest runtime of this kind a bundle runs on (`minRuntime`). */
    private val runtimeKey: String,
) {
    /**
     * Checks the bundle kept in [from] (`bundle.tar.gz`, `bundle.sig`), unpacking it into [into] (made afresh, empty),
     * and, when [code] is given, that it's that version.
     */
    fun check(from: Path, into: Path, code: Int? = null): Checked {
        val source = from.resolve(BUNDLE)
        val signatureFile = from.resolve(SIGNATURE)
        if (!Files.isRegularFile(source) || !Files.isRegularFile(signatureFile)) return Checked.Refused("it has no $BUNDLE and $SIGNATURE")
        if (key == null) return Checked.NotNow("the key it's checked with can't be read")
        val copy = into.resolve(BUNDLE)
        val signatureCopy = into.resolve(SIGNATURE)
        val signatureText = try {
            Files.createDirectories(into)
            Files.readString(signatureFile).trim().also { Files.writeString(signatureCopy, it) }
        } catch (e: IOException) {
            return Checked.NotNow("it can't be copied into ${into.parent}: ${e.message}")
        }
        val verifier = Signature.getInstance("SHA256withRSA").apply { initVerify(key) }
        val unpacked = into.resolve("app")
        // One handle on the copy, from writing it to unpacking it: the signature is checked over the bytes as they're
        // written, and the same handle, rewound, is what's unpacked. On Windows nothing else may write or delete the
        // file while it's open (no share-write, no share-delete); elsewhere the launcher's own folder is its alone.
        val channel = try {
            FileChannel.open(copy, OPEN_OPTIONS)
        } catch (e: IOException) {
            return Checked.NotNow("it can't be copied into ${into.parent}: ${e.message}")
        }
        channel.use {
            try {
                Files.newInputStream(source).use { input ->
                    val buffer = ByteArray(BUFFER)
                    while (true) {
                        val read = try {
                            input.read(buffer)
                        } catch (e: IOException) {
                            return Checked.Refused("it can't be read")
                        }
                        if (read == -1) break
                        verifier.update(buffer, 0, read)
                        val bytes = ByteBuffer.wrap(buffer, 0, read)
                        while (bytes.hasRemaining()) channel.write(bytes)
                    }
                }
            } catch (e: IOException) {
                return Checked.NotNow("it can't be copied into ${into.parent}: ${e.message}")
            }
            val signature = runCatching { Base64.getDecoder().decode(signatureText) }.getOrNull()
            if (signature == null || !runCatching { verifier.verify(signature) }.getOrDefault(false)) {
                return Checked.Refused("its signature isn't from the key this launcher trusts")
            }
            try {
                channel.position(0)
                Tar.unpack(Channels.newInputStream(channel), unpacked)
            } catch (e: Tar.Refused) {
                return Checked.Refused("it doesn't unpack: ${e.message}")
            } catch (e: IOException) {
                return Checked.NotNow("it can't be unpacked in ${into.parent}: ${e.message}")
            }
        }
        val info = BundleInfo.of(unpacked)
        val its = info.code
        val needs = info[runtimeKey]
        return when {
            info["name"] != app -> Checked.Refused("it's a bundle of ${info["name"]}, not $app")
            its == null -> Checked.Refused("its bundle.info has no code")
            code != null && its != code -> Checked.Refused("it's version code $its, kept as $code")
            needs == null || needs.toIntOrNull() == null -> Checked.Refused("its bundle.info doesn't say which runtime it needs ($runtimeKey)")
            needs.toInt() > runtime -> Checked.NewerRuntime("it needs runtime $needs, and this one is $runtime")
            else -> Checked.Good(unpacked, copy, signatureCopy, info)
        }
    }

    companion object {
        const val BUNDLE = "bundle.tar.gz"
        const val SIGNATURE = "bundle.sig"
        private const val BUFFER = 1024 * 1024

        private val OPEN_OPTIONS: Set<OpenOption> = buildSet {
            addAll(listOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE))
            if (System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)) {
                addAll(listOf(ExtendedOpenOption.NOSHARE_WRITE, ExtendedOpenOption.NOSHARE_DELETE))
            }
        }

        /** An RSA public key from its PEM (`-----BEGIN PUBLIC KEY-----`). */
        fun publicKey(pem: String): PublicKey {
            val body = pem.lines().filterNot { it.startsWith("-----") }.joinToString("").trim()
            return KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(body)))
        }
    }
}

/**
 * Unpacks a gzipped tar, as GNU tar and others write it (ustar, with GNU's long names and pax's paths): files and
 * folders only, each where its name says inside the folder it's unpacked into, never outside it. A link, a device or a
 * name that leads out is refused, as the bundles hold none.
 */
object Tar {
    class Refused(message: String) : IOException(message)

    fun unpack(gzipped: InputStream, into: Path) {
        Files.createDirectories(into)
        val root = into.toAbsolutePath().normalize()
        val tar = GZIPInputStream(gzipped, 64 * 1024)
        val header = ByteArray(BLOCK)
        var longName: String? = null
        var paxPath: String? = null
        while (true) {
            if (tar.readNBytes(header, 0, BLOCK) < BLOCK) throw Refused("it ends part way")
            if (header.all { it == 0.toByte() }) return
            val size = size(header)
            val type = header[156].toInt().toChar()
            when (type) {
                'L' -> {
                    longName = text(read(tar, size), 0, size.toInt())
                    continue
                }
                'x' -> {
                    paxPath = pax(read(tar, size))["path"] ?: paxPath
                    continue
                }
                'g' -> {
                    skip(tar, size)
                    continue
                }
            }
            val name = paxPath ?: longName ?: ustarName(header)
            longName = null
            paxPath = null
            val target = place(root, name)
            when (type) {
                '0', '\u0000', '7' -> {
                    if (target == null) throw Refused("its root isn't a file")
                    Files.createDirectories(target.parent)
                    Files.newOutputStream(target).use { out ->
                        var left = size
                        val buffer = ByteArray(64 * 1024)
                        while (left > 0) {
                            val read = tar.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                            if (read == -1) throw Refused("it ends part way")
                            out.write(buffer, 0, read)
                            left -= read
                        }
                    }
                    tar.skipNBytes(padding(size))
                }
                '5' -> {
                    if (target != null) Files.createDirectories(target)
                    skip(tar, size)
                }
                else -> throw Refused("$name isn't a file or a folder")
            }
        }
    }

    /** Where [name] goes in [root], or null for the root itself; refused when it'd go anywhere else. */
    private fun place(root: Path, name: String): Path? {
        val parts = name.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty()) return null
        if (parts.any { it == ".." || ':' in it }) throw Refused("$name leads out of it")
        val target = parts.fold(root) { path, part -> path.resolve(part) }.normalize()
        if (!target.startsWith(root) || target == root) throw Refused("$name leads out of it")
        return target
    }

    private fun ustarName(header: ByteArray): String {
        val name = text(header, 0, 100)
        val ustar = text(header, 257, 6).startsWith("ustar")
        val prefix = if (ustar) text(header, 345, 155) else ""
        return if (prefix.isEmpty()) name else "$prefix/$name"
    }

    private fun size(header: ByteArray): Long {
        val field = text(header, 124, 12).trim()
        if (field.isEmpty()) return 0
        return field.toLongOrNull(8)?.takeIf { it >= 0 } ?: throw Refused("an entry's size doesn't read")
    }

    private fun read(tar: InputStream, size: Long): ByteArray {
        if (size > MAX_HEADER) throw Refused("an entry's header is too long")
        val bytes = tar.readNBytes(size.toInt())
        if (bytes.size.toLong() != size) throw Refused("it ends part way")
        tar.skipNBytes(padding(size))
        return bytes
    }

    private fun skip(tar: InputStream, size: Long) = tar.skipNBytes(size + padding(size))

    private fun padding(size: Long) = (BLOCK - size % BLOCK) % BLOCK

    /** pax's records: "<length> <key>=<value>\n", in UTF-8. */
    private fun pax(bytes: ByteArray): Map<String, String> {
        val records = mutableMapOf<String, String>()
        var at = 0
        while (at < bytes.size) {
            val space = (at until bytes.size).firstOrNull { bytes[it] == ' '.code.toByte() } ?: break
            val length = String(bytes, at, space - at, Charsets.US_ASCII).toIntOrNull() ?: break
            if (length <= 0 || at + length > bytes.size) break
            val record = String(bytes, space + 1, at + length - space - 2, Charsets.UTF_8)
            records[record.substringBefore('=')] = record.substringAfter('=')
            at += length
        }
        return records
    }

    private fun text(bytes: ByteArray, at: Int, length: Int): String {
        val end = (at until at + length).firstOrNull { bytes[it] == 0.toByte() } ?: (at + length)
        return String(bytes, at, end - at, Charsets.UTF_8)
    }

    private const val BLOCK = 512
    private const val MAX_HEADER = 1024 * 1024L
}
