package relayarr.source

import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Which folders are on this computer, asked of its disks for no longer than [WITHIN_MS]: one on a network drive that has
 * gone away can take minutes to say, while Couchdog waits for an answer. What isn't known in time isn't here. A
 * network address is never opened: an app's answer could name anyone's.
 */
object FoldersHere {
    private val asking = ConcurrentHashMap<String, Future<Boolean>>()
    private val threads = Executors.newCachedThreadPool { work -> Thread(work, "folders-here").apply { isDaemon = true } }

    /** Whether [folder] is one, [look] at the disk. One still being looked for isn't asked for twice. */
    fun has(folder: String, look: (Path) -> Boolean = { Files.isDirectory(it) }): Boolean {
        val path = try {
            Path.of(folder)
        } catch (_: InvalidPathException) {
            return false // a path from a container, which can't be one of this computer's
        }
        if (onNetwork(path.toString())) return false
        // While one drive isn't answering, the others aren't given as long each.
        val within = if (asking.values.any { !it.isDone }) MEANWHILE_MS else WITHIN_MS
        val answer = asking.computeIfAbsent(folder) { threads.submit<Boolean> { look(path) } }
        return try {
            answer.get(within, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            false
        } catch (_: ExecutionException) {
            false
        } finally {
            if (answer.isDone) asking.remove(folder, answer)
        }
    }

    /** Whether Windows would look for [folder] on another computer, whichever slashes it's written with. */
    fun onNetwork(folder: String): Boolean = folder.replace('/', '\\').startsWith("\\\\")

    private const val MEANWHILE_MS = 50L
    private const val WITHIN_MS = 500L
}
