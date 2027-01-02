package relayarr

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import kotlin.test.assertTrue

class NewTitlesTest {
    private val old = "C:\\Media\\movies"
    private val new = "D:\\Movies"

    private val gb = 1_000_000_000L

    /** Radarr with [roots], on a big C: and a small D:, with [free] in each folder. It adds a folder asked for, unless it [refuses]. */
    private fun radarr(
        vararg roots: String,
        drives: String = """[{"path":"C:\\","freeSpace":${900 * gb},"totalSpace":${4000 * gb}},{"path":"D:\\","freeSpace":${7 * gb},"totalSpace":${500 * gb}}]""",
        free: (String) -> Long? = { if (it.startsWith("C")) 900 * gb else 7 * gb },
        refuses: Boolean = false,
    ): ApiClient {
        val has = roots.toMutableList()
        val engine = MockEngine { request ->
            if (request.method == HttpMethod.Post && request.url.encodedPath == "/api/v3/rootfolder") {
                if (refuses) return@MockEngine respond("""[{"errorMessage":"Path does not exist"}]""", HttpStatusCode.BadRequest)
                has += Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject.getValue("path").jsonPrimitive.content
            }
            val answer = when (request.url.encodedPath) {
                "/api/v3/rootfolder" -> has.joinToString(",", "[", "]") { """{"path":"${it.replace("\\", "\\\\")}","freeSpace":${free(it)}}""" }
                "/api/v3/diskspace" -> drives
                else -> error(request.url.encodedPath)
            }
            respond(answer, HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }
        return ApiClient(HttpClient(engine), "Radarr", "http://radarr", "k")
    }

    private fun playing(vararg folders: String): (String) -> List<String> = { folder -> if (folders.any { PathMap.isIn(folder, it) }) emptyList() else listOf("Couchdog") }
    private val connect = "In Couchdog, make sure D:\\Movies is under Plays from in This Couchdog. Then choose Disconnect on this page, and connect Couchdog again."
    private val check = "Check that the folder is there and its drive is connected."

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
            "New movies still go to C:\\Media\\movies, because Couchdog wasn't connected with D:\\Movies. $connect",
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
    fun `with nowhere Couchdog was connected with, they go to the folder chosen and it's said that Couchdog won't show them`() = runTest {
        val said = "Couchdog won't show new movies. They go to D:\\Movies, which it wasn't connected with. $connect"
        // The app's only folder, and beside another Couchdog wasn't connected with either.
        for (roots in listOf(arrayOf(new), arrayOf("E:\\Films", new))) {
            val titles = NewTitles(radarr(*roots), PathMap(), new, playing(old))
            assertEquals(new, titles.folder())
            assertEquals(said, titles.waiting()!!.said("movies"))
        }
    }

    @Test
    fun `a Couchdog that says when its folders change is never to be connected again`() = runTest {
        assertEquals(
            "New movies still go to C:\\Media\\movies, because Couchdog doesn't play from D:\\Movies yet. In Couchdog, add D:\\Movies under Plays from in This Couchdog. New movies then go there.",
            NewTitles(radarr(old, new), PathMap(), new, playing(old)) { true }.waiting()!!.said("movies"),
        )
        assertEquals(
            "Couchdog won't show new movies, because it doesn't play from D:\\Movies yet. In Couchdog, add it under Plays from in This Couchdog.",
            NewTitles(radarr(new), PathMap(), new, playing(old)) { true }.waiting()!!.said("movies"),
        )
    }

    @Test
    fun `two Couchdogs are told apart`() = runTest {
        val without = { folder: String -> if (PathMap.isIn(folder, old)) emptyList() else listOf("the Couchdog at http://192.0.2.1:8787", "the Couchdog at http://192.0.2.2:8787") }
        val both = "the Couchdog at http://192.0.2.1:8787 and the Couchdog at http://192.0.2.2:8787"
        assertEquals(
            "New movies still go to C:\\Media\\movies, because $both weren't connected with D:\\Movies. $connect",
            NewTitles(radarr(old, new), PathMap(), new, without).waiting()!!.said("movies"),
        )
        assertEquals(
            "T${both.drop(1)} won't show new movies. They go to D:\\Movies, which they weren't connected with. $connect",
            NewTitles(radarr(new), PathMap(), new, without).waiting()!!.said("movies"),
        )
    }

    @Test
    fun `with nothing left to show it's the same app, the old folder comes back before Couchdog is disconnected`() = runTest {
        val said = NewTitles(radarr(new), PathMap(), new, playing(old), lost = { if (it == listOf(new)) listOf(old) else emptyList() }).waiting()!!.said("movies")
        assertTrue("first add C:\\Media\\movies to Radarr again" in said && "Disconnect" !in said, said)
        val back = NewTitles(radarr(old, new), PathMap(), new, playing(old), lost = { emptyList() }).waiting()!!.said("movies")
        assertTrue("choose Disconnect" in back, back)
    }

    @Test
    fun `a folder chosen that the app doesn't have is added, or it's said that it can't be`() = runTest {
        val added = NewTitles(radarr(old), PathMap(), new)
        assertEquals(new, added.folder())
        assertNull(added.waiting())
        val refused = NewTitles(radarr(old, refuses = true), PathMap(), new, playing("C:\\Media", new))
        assertEquals(old, refused.folder())
        assertEquals("New movies go to C:\\Media\\movies, because Radarr can't use D:\\Movies. $check", refused.waiting()!!.said("movies"))
        assertEquals(
            "New movies go to C:\\Media\\movies, because Radarr can't use D:\\Movies. Couchdog won't show them there. $check",
            NewTitles(radarr(old, refuses = true), PathMap(), new, playing(new)).waiting()!!.said("movies"),
        )
        val none = NewTitles(radarr(refuses = true), PathMap(), new)
        assertNull(none.folder())
        assertEquals("Radarr can't use D:\\Movies, so it has no folder for new movies. $check", none.waiting()!!.said("movies"))
    }

    @Test
    fun `the household's own app keeps its first folder, unless another of its own is picked`() = runTest {
        val titles = NewTitles(radarr(old, new), PathMap(), without = playing(new))
        assertEquals(old, titles.folder())
        assertNull(titles.waiting())
        val picked = NewTitles(radarr(old, new), PathMap(), picked = "d:\\movies\\")
        assertEquals(new, picked.folder())
        assertEquals("D:\\", picked.drive()!!.path, "the drive being filled is that one")
        assertEquals(old, NewTitles(radarr(old), PathMap(), picked = new).folder(), "one it no longer has is never added to theirs")
    }

    @Test
    fun `the drive is the one being filled, not the biggest`() = runTest {
        val drive = NewTitles(radarr(old, new), PathMap(), new).drive()!!
        assertEquals("D:\\", drive.path)
        assertEquals(7 * gb, drive.disk.freeBytes)
        // The closest mount, in Couchdog's space.
        val mounts = """[{"path":"/","freeSpace":${5 * gb},"totalSpace":${9000 * gb}},{"path":"/tv","freeSpace":${20 * gb},"totalSpace":${90 * gb}},{"path":"/tv2","freeSpace":${30 * gb},"totalSpace":${90 * gb}}]"""
        val mounted = NewTitles(radarr("/tv/", drives = mounts, free = { 20 * gb }), PathMap.parse("/tv=/data/tv")).drive()!!
        assertEquals("/data/tv", mounted.path)
        assertEquals(20 * gb, mounted.disk.freeBytes)
        // None it says is that folder's: nothing said, rather than another drive's.
        assertNull(NewTitles(radarr("\\\\nas\\movies"), PathMap()).drive())
        // A drive of its own that the app leaves out: under "/", but not as full as it is.
        assertNull(NewTitles(radarr("/mnt/disk2/movies", drives = mounts, free = { 400 * gb }), PathMap()).drive())
        assertNull(NewTitles(radarr("/mnt/disk2/movies", drives = mounts, free = { null }), PathMap()).drive(), "a folder that's away")
        // Really on the main drive, which downloads fill between the two answers.
        assertEquals("/", NewTitles(radarr("/srv/movies", drives = mounts, free = { 5 * gb - 1_000_000 }), PathMap()).drive()!!.path)
    }

    @Test
    fun `the Couchdogs without a folder are those whose pairing of that source doesn't cover it`() {
        val dir = Files.createTempDirectory("relayarr-newtitles")
        val store = StateStore(dir)
        fun pairing(id: String, vararg sources: PairedSource) = Pairing(id, "http://$id", null, null, id, "t", "2026-01-01T00:00:00Z", PathSpace("library", listOf("C:\\Media", "D:\\")), sources.toList())
        fun paired(vararg pairings: Pairing): Pairings {
            store.save(store.load().copy(pairings = pairings.toList()))
            return Pairings(store, emptyList())
        }
        val films = PairedSource("films", "films", "films-1", listOf(old))
        val shows = PairedSource("shows", "shows", "shows-1", listOf("C:\\Media\\tv"))
        assertEquals(emptyList(), paired().without("films", new), "none paired")
        assertEquals(listOf("Couchdog"), paired(pairing("a", films, shows)).without("films", new), "in Couchdog's own folders, but not those it was paired with")
        assertEquals(emptyList(), paired(pairing("a", films, shows)).without("films", "c:\\media\\movies"))
        assertEquals(listOf("the Couchdog at http://b"), paired(pairing("a", films.copy(roots = listOf(old, new))), pairing("b", films)).without("films", new), "one of two")
        assertEquals(emptyList(), paired(pairing("a", films.copy(roots = listOf(old, new))), pairing("b", shows)).without("films", new))
    }
}
