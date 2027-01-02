package relayarr

import relayarr.setup.Library
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class LibraryTest {
    private val work = Files.createTempDirectory("library")
    private val movies = work.resolve("drive/movies")
    private val library get() = Library(work.resolve("data"))

    @AfterTest
    fun tidy() {
        work.toFile().deleteRecursively()
    }

    private fun takeAway(): Path = Files.move(movies, work.resolve("elsewhere"))

    @Test
    fun `a folder is made the first time, and known again after a restart`() {
        assertEquals(Library.State.There, library.look(movies))
        assertTrue(Files.exists(movies.resolve(Library.MARK)))
        assertEquals(Library.State.There, library.look(movies))
    }

    @Test
    fun `one whose drive is away is never made again, and is there again once it's back`() {
        library.look(movies)
        val away = takeAway()
        var made = false
        assertEquals(Library.State.Away(), library.look(movies) { made = true })
        assertFalse(made || Files.exists(movies), "nothing is made where the drive was")
        Files.move(away, movies)
        assertEquals(Library.State.There, library.look(movies))
    }

    @Test
    fun `an empty folder where the drive was isn't the folder`() {
        library.look(movies)
        takeAway()
        Files.createDirectory(movies)
        assertFalse(library.isStillThere(movies))
        assertEquals(Library.State.Away(), library.look(movies))
        Files.list(movies).use { assertEquals(0, it.count()) }
    }

    @Test
    fun `what was left in a folder under the drive isn't the folder, until someone says so`() {
        library.look(movies)
        takeAway()
        Files.createDirectories(movies.resolve("usenet/incomplete"))
        assertFalse(library.isStillThere(movies))
        assertEquals(Library.State.Away(), library.look(movies))
        library.makeAgain(movies)
        assertEquals(Library.State.There, library.look(movies))
        assertTrue(Files.exists(movies.resolve("usenet/incomplete")), "what's in it stays")
    }

    @Test
    fun `a folder made again where a drive was isn't the drive, once that has been back`() {
        library.look(movies)
        val drive = takeAway()
        library.makeAgain(movies)
        assertEquals(Library.State.There, library.look(movies))
        val under = Files.move(movies, work.resolve("under"))
        Files.move(drive, movies)
        assertEquals(Library.State.There, library.look(movies))
        takeAway()
        Files.move(under, movies)
        assertFalse(library.isStillThere(movies))
        assertEquals(Library.State.Away(), library.look(movies))
    }

    @Test
    fun `another folder of Relayarr's isn't this one`() {
        library.look(movies)
        takeAway()
        Library(work.resolve("another")).look(movies)
        assertEquals(Library.State.Away(), library.look(movies))
    }

    @Test
    fun `one that's gone for good is made again when someone says so`() {
        library.look(movies)
        takeAway()
        library.makeAgain(movies)
        assertEquals(Library.State.There, library.look(movies))
    }

    @Test
    fun `a file in its way is said, and isn't a drive that's away`() {
        Files.createDirectories(movies.parent)
        Files.createFile(movies)
        assertIs<Library.State.Unusable>(library.look(movies))
    }

    @Test
    fun `a drive that doesn't answer is away, and nothing waits for it`() {
        val slow = Library(work.resolve("data"), patience = 50.milliseconds)
        val answered = java.util.concurrent.CountDownLatch(1)
        assertEquals(Library.State.Away(), slow.look(movies) { answered.await() })
        answered.countDown()
    }

    @Test
    fun `one that can only be read is said as that, as a Windows drive is on a Mac`() {
        if (relayarr.apps.Manifest.windows || System.getProperty("user.name") == "root") return
        library.look(movies)
        assertTrue(movies.toFile().setWritable(false, false))
        assertIs<Library.State.Unusable>(library.look(movies))
        assertTrue(movies.toFile().setWritable(true, true))
        assertEquals(Library.State.There, library.look(movies))
        Files.list(movies).use { assertEquals(listOf(Library.MARK), it.map { file -> file.fileName.toString() }.toList(), "nothing is left in it") }
    }

    @Test
    fun `folders made side by side are all remembered`() {
        val one = library
        val folders = List(8) { work.resolve("drive/$it") }
        folders.parallelStream().forEach { one.look(it) }
        folders.forEach { Files.delete(it.resolve(Library.MARK)) }
        assertEquals(List(8) { Library.State.Away() }, folders.map { library.look(it) })
    }
}
