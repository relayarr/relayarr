package relayarr.apps

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest

/**
 * A build's tree hash: what's in an unpacked install, as one sha256. Each entry is a line, in the order of their paths:
 * a file's path, whether it's executable, and its own sha256; a link's path and where it points; a folder's path. So
 * any file changed, added, removed or made runnable changes it. Pinned beside the archive's sha256 in `apps.json`
 * (`relayarr tree <folder>` prints it, for a new pin), so a rewritten install can't rewrite its own record.
 */
object TreeHash {
    fun of(root: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val entries = Files.walk(root).use { paths -> paths.filter { it != root }.toList() }
            .map { root.relativize(it).joinToString("/") to it }
            .sortedBy { it.first }
        for ((name, path) in entries) {
            val line = when {
                Files.isSymbolicLink(path) -> "link $name ${Files.readSymbolicLink(path)}"
                Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) -> "dir $name"
                else -> "file $name ${if (executable(path)) "x" else "-"} ${fileSha(path)}"
            }
            digest.update((line + "\n").toByteArray())
        }
        return hex(digest.digest())
    }

    private fun executable(path: Path): Boolean = runCatching {
        Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS).contains(java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE)
    }.getOrDefault(false)

    private fun fileSha(path: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path).use { input ->
            val buffer = ByteArray(BUFFER)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return hex(digest.digest())
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    private const val BUFFER = 64 * 1024
}
