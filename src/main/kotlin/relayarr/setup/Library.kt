package relayarr.setup

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import org.slf4j.LoggerFactory
import relayarr.protocol.ProtocolJson
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The folders Relayarr's own apps save in, each of which may be on a drive that isn't there now. One is made the first
 * time it's used, and never again: a drive that's away can leave an empty folder where it was (Linux), and what's saved
 * there would be on another drive. So each has a [MARK] in it, and [data] remembers which were made ([FILE]): one
 * remembered that's gone, or is empty without its mark, is [Away] until it's back, or until someone says to make it again
 * ([forget]).
 */
class Library(data: Path, private val patience: Duration = 20.seconds) {
    private val file = data.resolve(FILE)
    private val asking = ConcurrentHashMap<Path, Future<State>>()

    sealed interface State {
        /** There, and Relayarr's to use. */
        data object There : State

        /** Made before, and not there now: nothing is saved in its place. */
        data object Away : State

        /** There, but it can't be used, as [why] says (for the log). */
        data class Unusable(val why: String) : State
    }

    /**
     * How [folder] is now, [make] making it (with what goes in it) where it never was. Asked of a drive for [patience] at
     * most, and never twice at once: one that doesn't answer is away.
     */
    fun look(folder: Path, make: () -> Unit = {}): State {
        val answer = asking.computeIfAbsent(folder) { threads.submit<State> { lookNow(folder, make) } }
        return try {
            answer.get(patience.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            return State.Away
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } finally {
            if (answer.isDone) asking.remove(folder, answer)
        }
    }

    private fun lookNow(folder: Path, make: () -> Unit): State {
        val known = folder.toString() in known()
        if (known && !isThere(folder)) return State.Away
        // Its whole drive is missing: never made there before, and nowhere to make it now.
        if (!known && folder.root?.let { Files.isDirectory(it) } == false) return State.Away
        return try {
            make()
            Files.createDirectories(folder)
            val mark = folder.resolve(MARK)
            if (!Files.exists(mark)) {
                Files.writeString(mark, MARK_SAYS)
                if (Files.getFileStore(folder).supportsFileAttributeView("dos")) runCatching { Files.setAttribute(mark, "dos:hidden", true) }
            }
            if (!known) remember(known() + folder.toString())
            State.There
        } catch (e: IOException) {
            // Gone between the two looks, or never to be written in.
            if (known && !isThere(folder)) State.Away else State.Unusable(e.toString())
        }
    }

    /** Whether the folder is the one that was made: marked, or with something in it (the mark may have been deleted). */
    private fun isThere(folder: Path): Boolean = try {
        Files.exists(folder.resolve(MARK)) || Files.newDirectoryStream(folder).use { it.iterator().hasNext() }
    } catch (_: IOException) {
        false
    } catch (_: java.nio.file.DirectoryIteratorException) {
        false
    }

    /** Whether [folder], made before, is there now, making nothing: cheap enough to ask every few seconds. */
    fun isStillThere(folder: Path): Boolean {
        val answer = threads.submit<Boolean> { isThere(folder) }
        return try {
            answer.get(patience.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            false
        }
    }

    /** [folder] is gone for good, or was emptied: made again the next time it's looked at. */
    @Synchronized
    fun forget(folder: Path) = remember(known() - folder.toString())

    private fun known(): Set<String> = try {
        if (Files.exists(file)) ProtocolJson.decodeFromString(serializer, Files.readString(file)).toSet() else emptySet()
    } catch (e: Exception) {
        log.warn("{} can't be read: {}", file, e.message)
        emptySet()
    }

    @Synchronized
    private fun remember(folders: Set<String>) {
        Files.createDirectories(file.parent)
        val temp = file.resolveSibling("$FILE.new")
        Files.writeString(temp, ProtocolJson.encodeToString(serializer, folders.toList()))
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
    }

    companion object {
        private val log = LoggerFactory.getLogger(Library::class.java)
        private val serializer = ListSerializer(String.serializer())
        private val threads = Executors.newCachedThreadPool { work -> Thread(work, "library").apply { isDaemon = true } }

        const val MARK = ".relayarr"
        private const val FILE = "folders.json"
        private const val MARK_SAYS = "Relayarr saves movies and shows in this folder. This file is how it knows the folder's drive is connected.\n"
    }
}
