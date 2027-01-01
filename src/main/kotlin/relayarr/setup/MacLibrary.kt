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
 * whether Relayarr may use it, and holds the first look at it until someone answers. Relayarr starts all the same, says
 * so ([problem]) on its page and in its sources' health, and tries again.
 */
class MacLibrary(private val patience: Duration = 20.seconds) {
    /** Why the library can't be used now, in words, or null. */
    @Volatile
    var problem: String? = null
        private set

    private var trying: Pair<Path, CompletableFuture<Unit>>? = null

    /** Makes the library's folders in [media] with [make]; waits [patience] at most, and never has two goes at once. */
    @Synchronized
    fun prepare(media: Path, make: () -> Unit) {
        val going = trying?.takeIf { it.first == media && !it.second.isDone }?.second ?: CompletableFuture<Unit>().also { future ->
            trying = media to future
            Thread({
                try {
                    make()
                    // Listed too: macOS lets a folder be seen, but not read, where it was told not to allow it.
                    Files.newDirectoryStream(media).use { it.iterator().hasNext() }
                    future.complete(Unit)
                } catch (e: Throwable) {
                    future.completeExceptionally(e)
                }
            }, "library").apply { isDaemon = true }.start()
        }
        val why = try {
            going.get(patience.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            null
        } catch (e: TimeoutException) {
            "no answer"
        } catch (e: ExecutionException) {
            val cause = e.cause
            if (cause !is IOException && cause !is java.nio.file.DirectoryIteratorException) throw cause ?: e
            cause.toString()
        }
        if (why != null && problem == null) log.warn("The library folder {} can't be used ({}): trying again until it can", media, why)
        if (why == null && problem != null) log.info("The library folder {} can be used again", media)
        problem = why?.let { said(media) }
    }

    companion object {
        private val log = LoggerFactory.getLogger(MacLibrary::class.java)

        fun said(media: Path): String =
            "Relayarr can't use your library folder, $media. If it's on another drive, connect the drive. If it's connected, allow Relayarr " +
                "on the Mac it runs on, in System Settings › Privacy & Security › Files and Folders."
    }
}
