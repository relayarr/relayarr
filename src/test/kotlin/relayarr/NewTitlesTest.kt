package relayarr

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import relayarr.arr.ApiClient
import relayarr.arr.NewTitles
import relayarr.pairing.PairedSource
import relayarr.pairing.Pairing
import relayarr.pairing.Pairings
import relayarr.pairing.StateStore
import relayarr.protocol.PathSpace
import relayarr.source.PathMap
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NewTitlesTest {
    private val old = "C:\\Media\\movies"
    private val new = "D:\\Movies"

    /** Radarr with [roots], on a big C: and a small D:. */
    private fun radarr(vararg roots: String, drives: String = """[{"path":"C:\\","freeSpace":900,"totalSpace":4000},{"path":"D:\\","freeSpace":7,"totalSpace":500}]"""): ApiClient {
        val engine = MockEngine { request ->
            val answer = when (request.url.encodedPath) {
                "/api/v3/rootfolder" -> roots.joinToString(",", "[", "]") { """{"path":"${it.replace("\\", "\\\\")}"}""" }
                "/api/v3/diskspace" -> drives
                else -> error(request.url.encodedPath)
            }
            respond(answer, HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }
        return ApiClient(HttpClient(engine), "Radarr", "http://radarr", "k")
    }

    private fun playing(vararg folders: String): (String) -> Boolean = { folder -> folders.any { PathMap.isIn(folder, it) } }

    @Test
    fun `new titles go to the folder chosen, not the first listed`() = runTest {
        val titles = NewTitles(radarr(old, "d:\\movies\\"), PathMap(), new)
        assertEquals("d:\\movies\\", titles.folder())
        assertNull(titles.waiting())
    }

    @Test
    fun `a folder Couchdog doesn't play from waits, and the old one stays in use`() = runTest {
        val titles = NewTitles(radarr(old, new), PathMap(), new, playing("C:\\Media"))
        assertEquals(old, titles.folder())
        assertEquals(
            "New movies still go to C:\\Media\\movies, because Couchdog doesn't play from D:\\Movies yet. " +
                "In Couchdog, add D:\\Movies under Plays from in This Couchdog. Then connect Couchdog to Relayarr again.",
            titles.waiting()!!.said("movies"),
        )
        // The one still played, wherever it's listed.
        assertEquals(old, NewTitles(radarr(new, old), PathMap(), new, playing(old)).folder())
        // Played from: no longer waiting.
        val added = NewTitles(radarr(old, new), PathMap(), new, playing(old, new))
        assertEquals(new, added.folder())
        assertNull(added.waiting())
    }

    @Test
    fun `the household's own app keeps its first folder`() = runTest {
        val titles = NewTitles(radarr(old, new), PathMap(), plays = playing(new))
        assertEquals(old, titles.folder())
        assertNull(titles.waiting())
    }

    @Test
    fun `the drive is the one being filled, not the biggest`() = runTest {
        val drive = NewTitles(radarr(old, new), PathMap(), new).drive()!!
        assertEquals("D:\\", drive.path)
        assertEquals(7, drive.disk.freeBytes)
        // The closest mount, in Couchdog's space.
        val mounts = """[{"path":"/","freeSpace":1,"totalSpace":9000},{"path":"/tv","freeSpace":2,"totalSpace":10},{"path":"/tv2","freeSpace":3,"totalSpace":20}]"""
        val mounted = NewTitles(radarr("/tv/", drives = mounts), PathMap.parse("/tv=/data/tv")).drive()!!
        assertEquals("/data/tv", mounted.path)
        assertEquals(2, mounted.disk.freeBytes)
        // None it says is that folder's: nothing said, rather than another drive's.
        assertNull(NewTitles(radarr("\\\\nas\\movies"), PathMap()).drive())
    }

    @Test
    fun `a folder is played from when every pairing of that source covers it`() {
        val dir = Files.createTempDirectory("relayarr-newtitles")
        val store = StateStore(dir)
        fun pairing(id: String, vararg sources: PairedSource) = Pairing(id, "http://$id", null, null, id, "t", "2026-01-01T00:00:00Z", PathSpace("library", listOf("C:\\Media", "D:\\")), sources.toList())
        fun paired(vararg pairings: Pairing): Pairings {
            store.save(store.load().copy(pairings = pairings.toList()))
            return Pairings(store, emptyList())
        }
        val films = PairedSource("films", "films", "films-1", listOf(old))
        val shows = PairedSource("shows", "shows", "shows-1", listOf("C:\\Media\\tv"))
        assertEquals(true, paired().playedFrom("films", new), "none paired")
        assertEquals(false, paired(pairing("a", films, shows)).playedFrom("films", new), "in Couchdog's own folders, but not those it was paired with")
        assertEquals(true, paired(pairing("a", films, shows)).playedFrom("films", "c:\\media\\movies"))
        assertEquals(false, paired(pairing("a", films.copy(roots = listOf(old, new))), pairing("b", films)).playedFrom("films", new), "one of two doesn't")
        assertEquals(true, paired(pairing("a", films.copy(roots = listOf(old, new))), pairing("b", shows)).playedFrom("films", new))
    }
}
