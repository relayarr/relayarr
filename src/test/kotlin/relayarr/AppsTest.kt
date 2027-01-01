package relayarr

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import relayarr.apps.AppBuild
import relayarr.apps.AppFetch
import relayarr.apps.Download
import relayarr.apps.Launch
import relayarr.apps.Manifest
import relayarr.apps.OwnApp
import relayarr.apps.Supervisor
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The apps Relayarr runs itself: the manifest, fetching a build, and keeping a process up. */
class AppsTest {
    @Test
    fun `the manifest pins every app, for each platform it's had on, from upstream's own releases`() {
        val apps = Manifest.apps
        assertEquals(setOf("sonarr", "radarr", "prowlarr", "sabnzbd", "unrar"), apps.keys)
        for ((name, app) in apps) {
            // unrar is RARLAB's own build, from RARLAB.
            val home = if (name == "unrar") "https://www.rarlab.com/" else "https://github.com/"
            assertTrue(app.source.startsWith(home), name)
            for ((platform, build) in app.builds) {
                assertTrue(build.urls.all { it.startsWith(home) && (name == "unrar" || "/releases/download/" in it) }, "$name $platform")
                assertTrue(Regex("^[0-9a-f]{64}$").matches(build.sha256), "$name $platform")
                assertTrue(Regex("^[0-9a-f]{64}$").matches(build.tree), "$name $platform: its tree hash pinned too")
                assertTrue(build.size > 0)
            }
        }
        assertTrue(apps.getValue("sonarr").forPlatform("linux-x64") != null && apps.getValue("sonarr").forPlatform("linux-arm64") != null)
        // SABnzbd's source runs anywhere Python does.
        assertTrue(apps.getValue("sabnzbd").forPlatform("anything") != null)
        assertEquals("linux-x64", Manifest.platformOf("Linux", "amd64"))
        assertEquals("linux-arm64", Manifest.platformOf("Linux", "aarch64"))
        assertEquals(null, Manifest.platformOf("Linux", "riscv64"))
        assertEquals(OwnApp.entries.toSet(), OwnApp.parse("all"))
        assertEquals(setOf(OwnApp.SONARR, OwnApp.SABNZBD), OwnApp.parse("sonarr, sabnzbd"))
        assertFailsWith<IllegalStateException> { OwnApp.parse("lidarr") }
    }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** What the fake archive unpacks to. */
    private fun fakeApp(into: java.nio.file.Path, run: String = "run me") {
        Files.createDirectories(into.resolve("App"))
        Files.writeString(into.resolve("App/App"), run)
        Files.writeString(into.resolve("App/LICENSE"), "GPL")
    }

    private fun treeOf(run: String = "run me"): String = Files.createTempDirectory("tree").let { fakeApp(it, run); relayarr.apps.TreeHash.of(it) }

    @Test
    fun `a build is fetched from the first place that has it whole, checked, and moved in once whole`() = runBlocking {
        val archive = "the archive".toByteArray()
        val asked = mutableListOf<String>()
        val http = HttpClient(MockEngine { request ->
            asked += request.url.host
            when (request.url.host) {
                "gone.example" -> respondError(HttpStatusCode.NotFound)
                "wrong.example" -> respond(ByteReadChannel("not it at all".toByteArray()), HttpStatusCode.OK)
                else -> respond(ByteReadChannel(archive), HttpStatusCode.OK)
            }
        })
        val build = AppBuild("1.0", "https://github.com/x/y", "App/LICENSE", "App/App",
            mapOf("linux-x64" to Download(listOf("https://gone.example/a", "https://wrong.example/a", "https://good.example/a"), sha(archive), archive.size.toLong(), treeOf())))
        val folder = Files.createTempDirectory("relayarr-apps")
        val fetch = AppFetch("app", build, "linux-x64", folder, http, unpack = { file, into ->
            assertEquals("the archive", Files.readString(file))
            fakeApp(into)
        })
        fetch.fetch()
        assertEquals(AppFetch.State.Ready, fetch.state)
        assertEquals("run me", Files.readString(fetch.run))
        assertFalse(Files.isWritable(fetch.run), "the install is read-only")
        assertEquals(null, fetch.verify())
        assertEquals(listOf("gone.example", "wrong.example", "good.example"), asked)
        assertEquals(listOf("app-1.0"), Files.list(folder).use { it.map { p -> p.fileName.toString() }.toList() }, "the archive gone once unpacked")
        // A restart: there already, nothing downloaded.
        asked.clear()
        AppFetch("app", build, "linux-x64", folder, http).fetch()
        assertTrue(asked.isEmpty())
    }

    @Test
    fun `a fetch that fails says why and tries again by itself`() = runBlocking {
        var tries = 0
        val archive = "x".toByteArray()
        val http = HttpClient(MockEngine {
            if (++tries < 3) respondError(HttpStatusCode.ServiceUnavailable) else respond(ByteReadChannel(archive), HttpStatusCode.OK)
        })
        val build = AppBuild("1.0", "s", "App/LICENSE", "App/App", mapOf("any" to Download(listOf("https://a.example/a"), sha(archive), 1, treeOf())))
        val fetch = AppFetch("app", build, null, Files.createTempDirectory("relayarr-apps"), http, retryAfter = { 10.milliseconds }, unpack = { _, into -> fakeApp(into) })
        fetch.fetch()
        assertEquals(3, tries)
        assertEquals(AppFetch.State.Ready, fetch.state)
    }

    @Test
    fun `a refused Add keeps saying why, and what's needed, through the checks after it`() = runBlocking {
        val theirs = object : relayarr.setup.Recipe {
            override val app = "Radarr"
            override suspend fun steps() = listOf(relayarr.setup.Step("add SABnzbd as its download client", need = "its link to SABnzbd") {
                throw relayarr.arr.ApiException("Radarr", 400, "Category does not exist")
            })
        }
        val setup = relayarr.setup.Setup(listOf(theirs), retryEvery = kotlin.time.Duration.ZERO, attempts = 1)
        setup.run()
        assertTrue(setup.refusalsOf("Radarr").isEmpty())
        assertFalse(setup.repair("Radarr"))
        assertEquals(mapOf("add SABnzbd as its download client" to "Radarr: Category does not exist"), setup.refusalsOf("Radarr"))
        assertEquals(listOf("its link to SABnzbd"), setup.repairsOf("Radarr"), "still needed")
        setup.run()
        assertEquals(1, setup.refusalsOf("Radarr").size, "a check after it keeps why")
        assertNotNull(setup.detailsOf("Radarr"))
        assertEquals(listOf("its link to SABnzbd"), setup.repairsOf("Radarr"))
    }

    @Test
    fun `in an app Relayarr installed, a step changing the household's app waits for their Add`() = runBlocking {
        val made = mutableListOf<String>()
        val prowlarr = object : relayarr.setup.Recipe, relayarr.setup.Owned {
            override val app = "Prowlarr"
            override suspend fun steps() = listOfNotNull(
                relayarr.setup.Step("add Sonarr", need = "its connection to Sonarr", theirs = true) { made += "sonarr" }.takeIf { "sonarr" !in made },
                relayarr.setup.Step("add Radarr", need = "its connection to Radarr") { made += "radarr" }.takeIf { "radarr" !in made },
            )
        }
        val setup = relayarr.setup.Setup(listOf(prowlarr))
        setup.run()
        assertEquals(listOf("radarr"), made, "its own Radarr's connection made by itself, never the household's Sonarr's")
        assertEquals(listOf("its connection to Sonarr"), setup.repairsOf("Prowlarr"))
        assertEquals(listOf("its connection to Sonarr"), setup.asksOf("Prowlarr"))
        assertTrue(setup.repair("Prowlarr"))
        assertEquals(listOf("radarr", "sonarr"), made)
        assertTrue(setup.asksOf("Prowlarr").isEmpty())
    }

    @Test
    fun `a refused Repair of an app Relayarr installed keeps saying why through the checks after it`() = runBlocking {
        var removed = true
        val record = relayarr.setup.SetUpRecord()
        val radarr = object : relayarr.setup.Recipe, relayarr.setup.Owned {
            override val app = "Radarr"
            override fun managed() = mapOf("client" to "sab")
            override suspend fun steps() = if (!removed) emptyList() else listOf(relayarr.setup.Step("add SABnzbd as its download client", keys = setOf("client"), need = "its link to SABnzbd") {
                throw relayarr.arr.ApiException("Radarr", 400, "Category does not exist")
            })
        }
        record.record("Radarr", mapOf("client" to "sab"))
        val setup = relayarr.setup.Setup(listOf(radarr), retryEvery = kotlin.time.Duration.ZERO, attempts = 1, record = record)
        setup.run()
        assertEquals(listOf("its link to SABnzbd"), setup.repairsOf("Radarr"), "set up once, then removed: a repair")
        assertFalse(setup.repair("Radarr"))
        assertEquals(1, setup.refusalsOf("Radarr").size)
        setup.run()
        assertEquals(1, setup.refusalsOf("Radarr").size, "a check after it keeps why")
        assertNotNull(setup.detailsOf("Radarr"))
        removed = false
        setup.run()
        assertTrue(setup.refusalsOf("Radarr").isEmpty() && setup.detailsOf("Radarr") == null, "once it's there again, nothing to say")
    }

    @Test
    fun `setup says when an app's recipe ran with nothing failed, and not when it failed`() = runBlocking {
        val told = mutableListOf<String>()
        var fails = true
        val recipe = object : relayarr.setup.Recipe, relayarr.setup.Owned {
            override val app = "Sonarr"
            override suspend fun steps() = if (fails) throw java.io.IOException("not answering") else emptyList<relayarr.setup.Step>()
        }
        val setup = relayarr.setup.Setup(listOf(recipe), retryEvery = 1.milliseconds, attempts = 1, setUp = { told += it })
        setup.run()
        assertEquals(emptyList(), told)
        fails = false
        setup.run()
        assertEquals(listOf("Sonarr"), told)
    }

    @Test
    fun `the loop's checks start each app on its own, never waiting for one slow to answer`() = runBlocking {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var fast = 0
        val slow = object : relayarr.setup.Recipe {
            override val app = "Sonarr"
            override suspend fun steps(): List<relayarr.setup.Step> { gate.await(); return emptyList() }
        }
        val quick = object : relayarr.setup.Recipe {
            override val app = "Radarr"
            override suspend fun steps(): List<relayarr.setup.Step> { fast++; return emptyList() }
        }
        val setup = relayarr.setup.Setup(listOf(slow, quick))
        val loop = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        repeat(3) { round ->
            val started = setup.start(loop)
            assertEquals(if (round == 0) setOf("Sonarr", "Radarr") else setOf("Radarr"), started.keys)
            // Its whole run, not only its check: the next round leaves out an app whose last run hasn't ended.
            kotlinx.coroutines.withTimeout(30_000) { started.getValue("Radarr").join() }
        }
        assertEquals(3, fast, "Radarr checked each time while Sonarr's first check still waits")
        gate.complete(Unit)
        loop.cancel()
    }

    @Test
    fun `an app slow to answer never holds up the others' checks`() = runBlocking {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var fast = 0
        val slow = object : relayarr.setup.Recipe {
            override val app = "Sonarr"
            override suspend fun steps(): List<relayarr.setup.Step> { gate.await(); return emptyList() }
        }
        val quick = object : relayarr.setup.Recipe {
            override val app = "Radarr"
            override suspend fun steps(): List<relayarr.setup.Step> { fast++; return emptyList() }
        }
        val setup = relayarr.setup.Setup(listOf(slow, quick))
        val first = launch { setup.run() }
        kotlinx.coroutines.withTimeout(5_000) { while (fast < 1) kotlinx.coroutines.delay(5) }
        kotlinx.coroutines.withTimeout(5_000) { setup.run() }
        assertEquals(2, fast, "checked again while Sonarr's first check is still waiting")
        gate.complete(Unit)
        first.join()
    }

    @Test
    fun `an app Relayarr installed is set up by itself, the household's gets only what's needed, and only when asked`() = runBlocking {
        val done = mutableListOf<String>()
        fun recipe(name: String, owned: Boolean): relayarr.setup.Recipe {
            val left = mutableSetOf("link", "prefer")
            val steps = {
                listOfNotNull(
                    relayarr.setup.Step("add $name's link", need = "its link to Relayarr") { done += "$name link"; left -= "link" }.takeIf { "link" in left },
                    relayarr.setup.Step("set $name's preference") { done += "$name prefer"; left -= "prefer" }.takeIf { "prefer" in left },
                )
            }
            return if (owned) object : relayarr.setup.Recipe, relayarr.setup.Owned {
                override val app = name
                override suspend fun steps() = steps()
            } else object : relayarr.setup.Recipe {
                override val app = name
                override suspend fun steps() = steps()
            }
        }
        val setup = relayarr.setup.Setup(listOf(recipe("Sonarr", owned = true), recipe("Theirs", owned = false)))
        setup.run()
        assertEquals(listOf("Sonarr link", "Sonarr prefer"), done, "its own set up; the household's untouched")
        assertEquals(listOf("its link to Relayarr"), setup.repairsOf("Theirs"))
        assertTrue(setup.installed("Sonarr") && !setup.installed("Theirs"))
        done.clear()
        assertTrue(setup.repair("Theirs"))
        assertEquals(listOf("Theirs link"), done, "what's needed added when asked; its preference never")
        assertTrue(setup.repairsOf("Theirs").isEmpty())
    }

    @Test
    fun `Prowlarr is set up once the Sonarr Relayarr runs answers, and the Radarr it doesn't run isn't waited for`() = kotlinx.coroutines.test.runTest {
        var pings = 0
        val http = HttpClient(MockEngine { request ->
            assertEquals("http://127.0.0.1:8989/ping", request.url.toString(), "only its own Sonarr is asked")
            pings++
            if (pings < 3) respondError(HttpStatusCode.ServiceUnavailable) else respond("""{"status":"OK"}""")
        })
        val data = Files.createTempDirectory("own")
        val scope = CoroutineScope(SupervisorJob())
        val own = relayarr.apps.OwnApps(setOf(OwnApp.SONARR, OwnApp.PROWLARR), data, http, Supervisor(scope), "python3")
        var setUp = false
        val prowlarr = own.once(OwnApp.PROWLARR, object : relayarr.setup.Recipe {
            override val app = "Prowlarr"
            override suspend fun steps(): List<relayarr.setup.Step> { setUp = true; return emptyList() }
        }, needs = listOf(OwnApp.SONARR, OwnApp.RADARR))
        own.started(OwnApp.SONARR)
        own.started(OwnApp.PROWLARR)
        prowlarr.steps()
        assertTrue(setUp)
        assertEquals(3, pings, "asked again until it answered")
        scope.cancel()
    }

    @Test
    fun `Relayarr's Sonarr is set up once its SABnzbd answers, as it tests SABnzbd while adding it as its download client`() = kotlinx.coroutines.test.runTest {
        val data = Files.createTempDirectory("own")
        val env = mapOf("RELAYARR_RUN" to "sonarr,sabnzbd", "RELAYARR_DATA" to data.toString())
        val scope = CoroutineScope(SupervisorJob())
        var sabPings = 0
        var readBeforeSab = false
        var read = false
        var host = """{"authenticationMethod":"forms","authenticationRequired":"enabled","username":""}"""
        val json = io.ktor.http.headersOf("Content-Type", "application/json")
        val http = HttpClient(MockEngine { request ->
            val path = request.url.encodedPath
            when {
                request.url.port == OwnApp.SABNZBD.port && path == "/" -> if (++sabPings < 3) respondError(HttpStatusCode.ServiceUnavailable) else respond("SABnzbd")
                request.url.port != OwnApp.SONARR.port -> respondError(HttpStatusCode.NotFound)
                path == "/ping" -> respond("""{"status":"OK"}""", HttpStatusCode.OK, json)
                // Its sign-in comes first, whatever it waits for.
                path.endsWith("/config/host") -> {
                    if (request.method == io.ktor.http.HttpMethod.Put) host = (request.body as io.ktor.http.content.TextContent).text
                    respond(host, HttpStatusCode.OK, json)
                }
                else -> { read = true; if (sabPings < 3) readBeforeSab = true; respondError(HttpStatusCode.NotFound) }
            }
        })
        // One fake for both: Relayarr waits on SABnzbd through its own client.
        val own = relayarr.apps.OwnApps(Config(env).run, data, http, Supervisor(scope), "python3")
        own.chosen.forEach(own::started)
        val config = Config(env + relayarr.ownSettings(env, own))
        val sonarr = relayarr.arr.ApiClient(http, "Sonarr", config.sonarr!!.url, config.sonarr!!.apiKey)
        val recipes = relayarr.recipes(config, http, sonarr, null, relayarr.Hooks(config, own, "hooksecret"), own).filter { it.app == "Sonarr" }
        relayarr.setup.Setup(recipes, retryEvery = kotlin.time.Duration.ZERO, attempts = 1).run()
        scope.cancel()
        assertEquals(3, sabPings, "SABnzbd asked until it answered")
        assertTrue(read, "then Sonarr was read")
        assertFalse(readBeforeSab, "nothing of Sonarr's but its sign-in before SABnzbd answered")
    }

    @Test
    fun `SABnzbd finds RARLAB's unrar first on its PATH, where RARLAB builds one, and does without it elsewhere`() {
        val data = Files.createTempDirectory("own")
        val scope = CoroutineScope(SupervisorJob())
        val http = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })
        val own = relayarr.apps.OwnApps(setOf(OwnApp.SABNZBD), data, http, Supervisor(scope), "python3", platform = "linux-x64")
        val unrar = assertNotNull(own.unrar, "fetched beside SABnzbd on linux-x64")
        assertEquals(emptyMap(), own.sabnzbdEnv(), "nothing to add before it's fetched")
        Files.createDirectories(unrar.run.parent)
        Files.write(unrar.run, byteArrayOf(1))
        val path = own.sabnzbdEnv().getValue("PATH").split(java.io.File.pathSeparator)
        // SABnzbd takes the first unrar on its PATH (newsunpack.find_programs): RARLAB's, ahead of any other.
        val found = path.map { java.nio.file.Path.of(it).resolve("unrar") }.first { Files.isRegularFile(it) }
        assertEquals(unrar.run, found)
        assertEquals(unrar.installed.resolve("rar/license.txt"), unrar.licence, "RARLAB's licence kept as it ships")
        assertEquals(null, relayarr.apps.OwnApps(setOf(OwnApp.SABNZBD), data, http, Supervisor(scope), "python3", platform = "linux-arm64").unrar, "RARLAB builds none for arm64")
        assertEquals(null, relayarr.apps.OwnApps(setOf(OwnApp.SONARR), data, http, Supervisor(scope), "python3", platform = "linux-x64").unrar, "only beside SABnzbd")
        scope.cancel()
    }

    @Test
    fun `an install that isn't the build pinned is caught before it runs, and fetched afresh`() = runBlocking {
        val archive = "the archive".toByteArray()
        var downloads = 0
        val http = HttpClient(MockEngine { downloads++; respond(ByteReadChannel(archive), HttpStatusCode.OK) })
        val build = AppBuild("1.0", "s", "App/LICENSE", "App/App", mapOf("any" to Download(listOf("https://a.example/a"), sha(archive), archive.size.toLong(), treeOf())))
        val folder = Files.createTempDirectory("relayarr-apps")
        val fetch = AppFetch("app", build, null, folder, http, unpack = { _, into -> fakeApp(into) })
        fetch.fetch()
        // Rewritten since: by an app, or anything running as their user.
        fetch.run.toFile().setWritable(true)
        Files.writeString(fetch.run, "something else")
        assertTrue(fetch.verify()!!.contains("aren't the build pinned"))
        fetch.fetch()
        assertEquals(2, downloads, "fetched afresh")
        assertEquals("run me", Files.readString(fetch.run))
        assertEquals(null, fetch.verify())
        // An archive whose files aren't what's pinned isn't moved in at all.
        val wrong = AppFetch("other", build, null, folder, http, retryAfter = { 10.milliseconds }, unpack = { _, into -> fakeApp(into, "not it") })
        val trying = kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch { wrong.fetch() }
        withTimeout(10.seconds) { while (wrong.state !is AppFetch.State.Failed) delay(10) }
        trying.cancel()
        assertTrue((wrong.state as AppFetch.State.Failed).why.contains("aren't the build pinned"))
        assertFalse(wrong.isReady())
    }

    @Test
    fun `Relayarrs sharing a folder of apps fetch each version once between them, and never let one go`() = runBlocking {
        val archive = "the archive".toByteArray()
        var downloads = 0
        val http = HttpClient(MockEngine { downloads++; respond(ByteReadChannel(archive), HttpStatusCode.OK) })
        val build = AppBuild("1.0", "s", "App/LICENSE", "App/App", mapOf("any" to Download(listOf("https://a.example/a"), sha(archive), archive.size.toLong(), treeOf())))
        val shared = Files.createTempDirectory("relayarr-shared")
        // An earlier version, there for another Relayarr still pinning it.
        Files.createDirectories(shared.resolve("app-0.9/App"))
        val fetching = kotlinx.coroutines.CompletableDeferred<Unit>()
        val secondAsked = kotlinx.coroutines.CompletableDeferred<Unit>()
        val first = AppFetch("app", build, null, shared, http, shared = true, unpack = { _, into ->
            fetching.complete(Unit)
            runBlocking { secondAsked.await() }
            fakeApp(into)
        })
        val second = AppFetch("app", build, null, shared, http, shared = true, unpack = { _, _ -> error("the second never unpacks") })
        val one = async(Dispatchers.IO) { first.fetch() }
        fetching.await()
        // The second asks while the first is still fetching.
        val two = async(Dispatchers.IO) { secondAsked.complete(Unit); second.fetch() }
        withTimeout(10.seconds) { one.await(); two.await() }
        assertEquals(1, downloads, "downloaded once between them")
        assertEquals(AppFetch.State.Ready, second.state)
        assertEquals(first.installed, second.installed)
        assertTrue(Files.isDirectory(shared.resolve("app-0.9")), "nothing in a shared folder is let go")
        // One whose files were changed isn't used: moved aside, as another may be running it, and fetched again.
        first.run.toFile().setWritable(true)
        Files.writeString(first.run, "something else")
        AppFetch("app", build, null, shared, http, shared = true, unpack = { _, into -> fakeApp(into) }).fetch()
        assertEquals(2, downloads)
        assertEquals(null, second.verify())
        assertEquals("something else", Files.readString(shared.resolve("app-1.0.bad-1/App/App")))
        // An OwnApps given the folder fetches there; its keys stay in its own data.
        val data = Files.createTempDirectory("relayarr-data")
        val scope = CoroutineScope(SupervisorJob())
        val own = relayarr.apps.OwnApps(setOf(OwnApp.SONARR), data, http, Supervisor(scope), "python3", sharedApps = shared)
        assertTrue(own.fetchOf(OwnApp.SONARR)!!.installed.startsWith(shared))
        own.key(OwnApp.SONARR)
        assertTrue(Files.exists(data.resolve("apps/keys.json")))
        // Builds fetched into its own apps/ before are let go at start; its keys stay.
        Files.createDirectories(data.resolve("apps/sonarr-4.0.0/Sonarr"))
        relayarr.apps.OwnApps(emptySet(), data, http, Supervisor(scope), "python3", sharedApps = shared).start()
        assertFalse(Files.exists(data.resolve("apps/sonarr-4.0.0")))
        assertTrue(Files.exists(data.resolve("apps/keys.json")))
        // Unless the shared folder is that very folder: then they're the shared builds.
        Files.createDirectories(data.resolve("apps/sonarr-4.0.0/Sonarr"))
        relayarr.apps.OwnApps(emptySet(), data, http, Supervisor(scope), "python3", sharedApps = data.resolve("./apps")).start()
        assertTrue(Files.exists(data.resolve("apps/sonarr-4.0.0")))
        val link = Files.createSymbolicLink(Files.createTempDirectory("relayarr-link").resolve("apps"), data.resolve("apps"))
        relayarr.apps.OwnApps(emptySet(), data, http, Supervisor(scope), "python3", sharedApps = link).start()
        assertTrue(Files.exists(data.resolve("apps/sonarr-4.0.0")), "nor through a link to it")
        scope.cancel()
    }

    @Test
    fun `a new pin is fetched while the previous one runs, and an older build never meets newer data`() = runBlocking {
        val archive = "new".toByteArray()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val http = HttpClient(MockEngine { release.await(); respond(ByteReadChannel(archive), HttpStatusCode.OK) })
        val data = Files.createTempDirectory("own")
        val old = AppBuild("4.0.1", "s", "App/LICENSE", "App/App", mapOf("linux-x64" to Download(listOf("https://a.example/old"), sha("old".toByteArray()), 3, treeOf("old"))))
        val new = AppBuild("4.1.0", "s", "App/LICENSE", "App/App", mapOf("linux-x64" to Download(listOf("https://a.example/new"), sha(archive), archive.size.toLong(), treeOf("new"))), previous = old)
        // The previous pin's install, there from before.
        fakeApp(data.resolve("apps/sonarr-4.0.1"), "old")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val own = relayarr.apps.OwnApps(setOf(OwnApp.SONARR), data, http, Supervisor(scope), "python3", manifest = mapOf("sonarr" to new), platform = "linux-x64", scope = scope)
        val first = own.readyBuild(OwnApp.SONARR)
        assertEquals("4.0.1", first.version, "the previous pin runs while the new one is fetched")
        assertEquals(null, own.versionCheck(OwnApp.SONARR, first))
        assertEquals("4.0.1", own.ranOn(OwnApp.SONARR))
        release.complete(Unit)
        // The fetch unpacks with tar: the test's archive isn't one, so it fails and is retried; what matters is the
        // choice, which goes to the new pin once it's there.
        fakeApp(data.resolve("apps/sonarr-4.1.0"), "new")
        assertEquals("4.1.0", own.readyBuild(OwnApp.SONARR).version, "the new pin, from the next start")
        assertEquals(null, own.versionCheck(OwnApp.SONARR, own.readyBuild(OwnApp.SONARR)))
        assertEquals("4.1.0", own.ranOn(OwnApp.SONARR))
        // Downgraded: the older pin is refused on data 4.1 has run on.
        val older = relayarr.apps.OwnApps(setOf(OwnApp.SONARR), data, http, Supervisor(scope), "python3", manifest = mapOf("sonarr" to old), platform = "linux-x64", scope = scope)
        val refused = older.versionCheck(OwnApp.SONARR, older.readyBuild(OwnApp.SONARR))
        assertEquals("its data is from Sonarr 4.1.0, and this Relayarr pins 4.0.1: a Relayarr at least as new runs it", refused)
        assertTrue(relayarr.apps.OwnApps.compareVersions("4.0.20.3014", "4.1") < 0)
        assertTrue(relayarr.apps.OwnApps.compareVersions("7.0.10", "7.0.9") > 0)
        scope.cancel()
    }

    @Test
    fun `a Relayarr on trial moves no app's data to a newer build until it has started well`() = runBlocking {
        val http = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })
        val data = Files.createTempDirectory("own")
        val build = AppBuild("4.1.0", "s", "App/LICENSE", "App/App", mapOf("linux-x64" to Download(listOf("https://a.example/new"), sha("new".toByteArray()), 3, treeOf("new"))))
        fakeApp(data.resolve("apps/sonarr-4.1.0"), "new")
        Files.createDirectories(data.resolve("sonarr"))
        Files.writeString(data.resolve("sonarr/relayarr-version"), "4.0.1\n")
        val proved = kotlinx.coroutines.CompletableDeferred<Unit>()
        val waitedFor = mutableListOf<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val own = relayarr.apps.OwnApps(setOf(OwnApp.SONARR), data, http, Supervisor(scope), "python3", manifest = mapOf("sonarr" to build), platform = "linux-x64", scope = scope,
            trusted = { what -> waitedFor += what; proved.await() })
        val starting = scope.async { own.startingBuild(OwnApp.SONARR) }
        delay(200)
        assertFalse(starting.isCompleted, "Sonarr 4.1.0 waits: the launcher may still go back to a Relayarr that pins 4.0.1")
        assertEquals(listOf("Sonarr 4.1.0"), waitedFor)
        proved.complete(Unit)
        assertEquals("4.1.0", withTimeout(5.seconds) { starting.await() }.version)
        // Once its data is 4.1.0's, a start waits for nothing.
        own.versionCheck(OwnApp.SONARR, starting.await())
        waitedFor.clear()
        val again = relayarr.apps.OwnApps(setOf(OwnApp.SONARR), data, http, Supervisor(scope), "python3", manifest = mapOf("sonarr" to build), platform = "linux-x64", scope = scope,
            trusted = { what -> waitedFor += what; kotlinx.coroutines.awaitCancellation() })
        assertEquals("4.1.0", withTimeout(5.seconds) { again.startingBuild(OwnApp.SONARR) }.version)
        assertTrue(waitedFor.isEmpty())
        scope.cancel()
    }

    @Test
    fun `an app whose check refuses it isn't started, and says why`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val refusals = mutableListOf<String>()
        val supervisor = Supervisor(scope, onRefused = { name, why -> refusals += "$name: $why" })
        val dir = Files.createTempDirectory("relayarr-run")
        supervisor.start("app", Launch(runsLong(), dir, emptyMap(), dir.resolve("app.log"), check = { "its data is newer" }))
        withTimeout(10.seconds) { while (supervisor.state("app") !is Supervisor.State.Refused) delay(10) }
        assertEquals(Supervisor.State.Refused("its data is newer"), supervisor.state("app"))
        assertEquals(listOf("app: its data is newer"), refusals)
        assertFalse(Files.exists(dir.resolve("app.log")), "never started")
        scope.cancel()
    }

    @Test
    fun `an app's log is rotated as it's written, keeping one older copy`() {
        val dir = Files.createTempDirectory("relayarr-log")
        val file = dir.resolve("relayarr-run.log")
        relayarr.apps.RotatingLog(file, 100).use { log ->
            repeat(25) { i -> "line $i\n".toByteArray().let { log.write(it, it.size) } }
        }
        val older = dir.resolve("relayarr-run.log.1")
        assertTrue(Files.size(file) <= 100 && Files.size(older) <= 100, "${Files.size(file)} ${Files.size(older)}")
        assertTrue(Files.readString(file).endsWith("line 24\n"))
        assertEquals(listOf("relayarr-run.log", "relayarr-run.log.1"), Files.list(dir).use { it.map { p -> p.fileName.toString() }.sorted().toList() })
    }

    private val windows = System.getProperty("os.name").startsWith("Windows")
    private fun exits(code: Int) = if (windows) listOf("cmd", "/c", "exit $code") else listOf("sh", "-c", "exit $code")
    private fun runsLong() = if (windows) listOf("ping", "-n", "60", "127.0.0.1") else listOf("sleep", "60")

    @Test
    fun `an app that stops is started again, after a while, and said so`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val starts = mutableListOf<Int>()
        val supervisor = Supervisor(scope, backoff = { attempt -> starts += attempt; 20.milliseconds })
        val dir = Files.createTempDirectory("relayarr-run")
        supervisor.start("app", Launch(exits(3), dir, emptyMap(), dir.resolve("app.log")))
        withTimeout(10.seconds) { while (starts.size < 3) delay(10) }
        val state = supervisor.state("app")
        assertTrue(state is Supervisor.State.Restarting || state is Supervisor.State.Running, "$state")
        assertEquals(listOf(0, 1, 2), starts.take(3), "waiting longer each time")
        supervisor.stop("app")
        assertEquals(Supervisor.State.Stopped, supervisor.state("app"))
        scope.cancel()
    }

    @Test
    fun `an app restarted for its new build starts again at once, from a fresh launch`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val starts = mutableListOf<Int>()
        val supervisor = Supervisor(scope, backoff = { attempt -> starts += attempt; 1.seconds })
        val dir = Files.createTempDirectory("relayarr-run")
        var launches = 0
        supervisor.start("app") { launches++; Launch(runsLong(), dir, emptyMap(), dir.resolve("app.log")) }
        withTimeout(10.seconds) { while (supervisor.state("app") !is Supervisor.State.Running) delay(10) }
        val first = supervisor.state("app")
        supervisor.restart("app", grace = 2.seconds)
        withTimeout(10.seconds) { while (launches < 2 || supervisor.state("app") == first || supervisor.state("app") !is Supervisor.State.Running) delay(10) }
        assertEquals(emptyList(), starts, "no crash's wait")
        supervisor.stop("app")
        scope.cancel()
    }

    @Test
    fun `the apps stopped with Relayarr end all at once, and their output is kept`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val supervisor = Supervisor(scope)
        val dir = Files.createTempDirectory("relayarr-run")
        val log = dir.resolve("app.log")
        // On Linux these ignore being asked, so each takes its whole grace: all at once, that's one grace, not three.
        val stubborn = if (windows) runsLong() else listOf("sh", "-c", "trap '' TERM; echo started; sleep 60")
        supervisor.start("app", Launch(stubborn, dir, mapOf("RELAYARR_TEST" to "1"), log))
        supervisor.start("two", Launch(stubborn, dir, emptyMap(), dir.resolve("two.log")))
        supervisor.start("three", Launch(stubborn, dir, emptyMap(), dir.resolve("three.log")))
        withTimeout(10.seconds) { while (listOf("app", "two", "three").any { supervisor.state(it) !is Supervisor.State.Running }) delay(10) }
        // Running means started, not yet past its trap: each is stopped only once it has said "started" (after its trap,
        // so it ignores being asked) and that has come through Relayarr into its log.
        if (!windows) {
            val logs = listOf(log, dir.resolve("two.log"), dir.resolve("three.log"))
            withTimeout(10.seconds) { while (logs.any { !Files.exists(it) || Files.readString(it).trim() != "started" }) delay(10) }
        }
        val took = kotlin.time.measureTime { withTimeout(10.seconds) { supervisor.stopAll(grace = 2.seconds) } }
        assertTrue(took < 5.seconds, "stopped together in $took")
        assertEquals(Supervisor.State.Stopped, supervisor.state("app"))
        if (!windows) assertEquals("started", Files.readString(log).trim(), "its output, through Relayarr")
        assertTrue(Files.exists(log))
        scope.cancel()
    }
}
