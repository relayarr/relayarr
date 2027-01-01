package relayarr.setup

import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The library's folder on a Mac, which may not be there when Relayarr starts: its drive isn't connected, or macOS asks
 * whether Relayarr may use it, and holds the first look at it until someone answers. Or it's there and can't be written to, as on
 * a drive formatted for Windows (NTFS), which macOS only reads. Relayarr starts all the same, says
 * so ([problem]) on its page and in its sources' health, and tries again.
 */
class MacLibrary(private val patience: Duration = 20.seconds) {
    /** Why the library can't be used now, in words, or null. */
    @Volatile
    var problem: String? = null
        private set

    private var trying: Pair<Path, CompletableFuture<Unit>>? = null

    /**
     * Makes the library's [folders] in [media] with [make], and sees that each can be written to; waits [patience] at most,
     * and never has two goes at once.
     */
    @Synchronized
    fun prepare(media: Path, folders: List<Path> = listOf(media), make: () -> Unit) {
        val going = trying?.takeIf { it.first == media && !it.second.isDone }?.second ?: CompletableFuture<Unit>().also { future ->
            trying = media to future
            Thread({
                try {
                    try {
                        make()
                    } catch (e: IOException) {
                        // It can be read, so neither its drive nor macOS's permission is why.
                        if (runCatching { list(media) }.isSuccess && !canWrite(media)) throw CantWrite(e)
                        throw e
                    }
                    // Listed too: macOS lets a folder be seen, but not read, where it was told not to allow it.
                    list(media)
                    folders.firstOrNull { !canWrite(it) }?.let { throw CantWrite(IOException("can't write in $it")) }
                    future.complete(Unit)
                } catch (e: Throwable) {
                    future.completeExceptionally(e)
                }
            }, "library").apply { isDaemon = true }.start()
        }
        var cantWrite = false
        val why = try {
            going.get(patience.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            null
        } catch (e: TimeoutException) {
            "no answer"
        } catch (e: ExecutionException) {
            val cause = e.cause
            if (cause !is IOException && cause !is java.nio.file.DirectoryIteratorException) throw cause ?: e
            cantWrite = cause is CantWrite
            cause.toString()
        }
        if (why != null && problem == null) log.warn("The library folder {} can't be used ({}): trying again until it can", media, why)
        if (why == null && problem != null) log.info("The library folder {} can be used again", media)
        problem = why?.let { if (cantWrite) saidCantWrite(media) else said(media) }
    }

    private class CantWrite(cause: IOException) : IOException(cause.toString(), cause)

    companion object {
        private val log = LoggerFactory.getLogger(MacLibrary::class.java)

        private fun list(folder: Path) = Files.newDirectoryStream(folder).use { it.iterator().hasNext() }

        private fun canWrite(folder: Path): Boolean = try {
            Files.delete(Files.createTempFile(folder, ".relayarr", null))
            true
        } catch (e: IOException) {
            false
        }

        fun saidCantWrite(media: Path): String =
            "Relayarr can't write in your library folder, $media. If it's on a drive formatted for Windows (NTFS), a Mac can only read it: " +
                "choose a folder on another drive. Otherwise, check that the folder is yours."

        fun said(media: Path): String =
            "Relayarr can't use your library folder, $media. If it's on another drive, connect the drive. If it's connected, allow Relayarr " +
                "on the Mac it runs on, in System Settings › Privacy & Security › Files and Folders."
    }
}
