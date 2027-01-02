package relayarr.setup

import org.slf4j.LoggerFactory
import relayarr.protocol.ProtocolJson
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID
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
 * there would be on another drive. So each has a [MARK] in it with an id of its own, which [data] remembers ([FILE]): one
 * that isn't there with an id remembered for it, whatever else is in its place, is [Away] until it's back, or until someone
 * says to make it again ([makeAgain]).
 */
class Library(data: Path, private val patience: Duration = 20.seconds) {
    private val file = data.resolve(FILE)
    private val asking = ConcurrentHashMap<Path, Future<State>>()

    sealed interface State {
        /** There, and Relayarr's to use. */
        data object There : State

        /** Not there now: nothing is saved in its place. [driveGone]: its whole drive is missing, where that can be told. */
        data class Away(val driveGone: Boolean = false) : State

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
            return State.Away()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } finally {
            if (answer.isDone) asking.remove(folder, answer)
        }
    }

    private fun lookNow(folder: Path, make: () -> Unit): State {
        val known = known()[folder.toString()] != null
        val driveGone = driveGone(folder)
        // Never made on a drive that's missing, either: there's nowhere to make it now.
        if (driveGone || known && !isThere(folder)) return State.Away(driveGone)
        return try {
            make()
            val id = mark(folder)
            // There, but only to read: a Windows drive on a Mac, say.
            Files.delete(Files.createTempFile(folder, MARK, null))
            // The first of its ids comes back: a folder made later in its place, while it was away, isn't it any more.
            remember(folder) { ids -> if (id in ids) ids.take(ids.indexOf(id) + 1) else ids + id }
            State.There
        } catch (e: IOException) {
            // Gone between the two looks, or never to be written in.
            if (known && !isThere(folder)) State.Away(driveGone(folder)) else State.Unusable(e.toString())
        }
    }

    /** Whether the drive [folder] is on is missing: its letter on Windows, its name in /Volumes on a Mac. Elsewhere that can't be told. */
    private fun driveGone(folder: Path): Boolean {
        val drive = if (folder.startsWith(VOLUMES) && folder.nameCount > 1) folder.root.resolve(folder.subpath(0, 2)) else folder.root
        return drive != null && !Files.isDirectory(drive)
    }

    /** Whether the folder is one that was made. */
    private fun isThere(folder: Path): Boolean = idOf(folder).let { it != null && it in known()[folder.toString()].orEmpty() }

    /** The id in [folder]'s mark; null without one. Read, as Linux can go on listing what was on a drive that's been pulled out. */
    private fun idOf(folder: Path): String? = try {
        ID.find(Files.readString(folder.resolve(MARK)))?.value
    } catch (_: IOException) {
        null
    }

    /** The id of [folder], made and marked where it isn't yet. */
    private fun mark(folder: Path): String {
        Files.createDirectories(folder)
        idOf(folder)?.let { return it }
        val id = UUID.randomUUID().toString()
        val mark = folder.resolve(MARK)
        Files.deleteIfExists(mark)
        save(mark, "$MARK_SAYS$id\n")
        if (Files.getFileStore(folder).supportsFileAttributeView("dos")) runCatching { Files.setAttribute(mark, "dos:hidden", true) }
        return id
    }

    /** Whether [folder], as it was last made, is there now, making nothing: cheap enough to ask every few seconds. */
    fun isStillThere(folder: Path): Boolean {
        val answer = threads.submit<Boolean> { idOf(folder).let { it != null && it == known()[folder.toString()]?.last() } }
        return try {
            answer.get(patience.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            false
        }
    }

    /** [folder] is gone for good, or was emptied: what's in its place, or a new one there, is it from now on. Until the one before is back. */
    fun makeAgain(folder: Path) {
        val answer = threads.submit { mark(folder).let { id -> remember(folder) { it - id + id } } }
        try {
            answer.get(patience.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            log.warn("{} can't be made again: its drive doesn't answer", folder)
        } catch (e: ExecutionException) {
            log.warn("{} can't be made again: {}", folder, e.cause.toString())
        }
    }

    /** The ids each folder has had, in order. */
    private fun known(): Map<String, List<String>> = try {
        if (Files.exists(file)) ProtocolJson.decodeFromString<Map<String, List<String>>>(Files.readString(file)) else emptyMap()
    } catch (e: Exception) {
        log.warn("{} can't be read: {}", file, e.message)
        emptyMap()
    }

    @Synchronized
    private fun remember(folder: Path, change: (List<String>) -> List<String>) {
        val before = known()
        val ids = change(before[folder.toString()].orEmpty())
        if (ids == before[folder.toString()]) return
        Files.createDirectories(file.parent)
        val temp = file.resolveSibling("$FILE.new")
        Files.deleteIfExists(temp)
        save(temp, ProtocolJson.encodeToString(before + (folder.toString() to ids)))
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
    }

    /** On its disk before anything goes by it: a file just written is empty after its drive is pulled out. */
    private fun save(file: Path, text: String) = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use {
        it.write(ByteBuffer.wrap(text.toByteArray()))
        it.force(true)
    }

    companion object {
        private val log = LoggerFactory.getLogger(Library::class.java)
        private val threads = Executors.newCachedThreadPool { work -> Thread(work, "library").apply { isDaemon = true } }

        const val MARK = ".relayarr"
        private const val FILE = "folders.json"
        private val VOLUMES = Path.of("/Volumes")
        private val ID = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        private const val MARK_SAYS = "Relayarr saves movies and shows in this folder. This file is how it knows the folder's drive is connected.\n"
    }
}
