package relayarr

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import relayarr.apps.OwnApps
import relayarr.apps.Supervisor
import relayarr.events.Delivery
import relayarr.events.EventLog
import relayarr.pairing.Pairings
import relayarr.pairing.StateStore
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What Relayarr runs for its settings: rebuilt as they change, one core at a time. */
class RuntimeTest {
    private fun runtime(scope: CoroutineScope): Runtime {
        val dir = Files.createTempDirectory("relayarr-runtime")
        val http = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })
        val own = OwnApps(emptySet(), dir, http, Supervisor(scope), "python3", scope = scope)
        lateinit var runtime: Runtime
        val pairings = Pairings(StateStore(dir), { runtime.core.sources })
        val log = EventLog(dir.resolve("events"))
        runtime = Runtime(http, own, { pairings }, log, Delivery(log, scope), dir.resolve("events"), scope)
        return runtime
    }

    private fun CoroutineScope.cores() = coroutineContext.job.children.filter { it.isActive }.toList()

    @Test
    fun `changes close together end with one core, a change that can't be applied leaves the one before, and try again ends with its core`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val runtime = runtime(scope)
        val env = mapOf("RELAYARR_DATA" to Files.createTempDirectory("relayarr-data").toString())
        runtime.build(env)
        runtime.start()
        // Many at once, as two saves (or a save beside reset-password) would: one core left.
        (1..8).map { scope.async { runtime.rebuild(env) } }.awaitAll()
        val after = scope.cores().filter { it !is kotlinx.coroutines.Deferred<*> }
        assertEquals(1, after.size, "$after")
        // A change that can't be built: said, and the core before carries on.
        val running = after.single()
        runtime.rebuild(env + ("RELAYARR_INDEXERS" to "not json"))
        assertTrue(runtime.lastFailure != null)
        assertTrue(running.isActive)
        // Try again runs in the core's work: the next change ends it with the rest.
        runtime.retry()
        assertTrue(running.children.any(), "a child of the core's job")
        runtime.rebuild(env)
        assertNull(runtime.lastFailure)
        withTimeout(5.seconds) { while (running.isActive) delay(10) }
        assertTrue(running.children.none { it.isActive })
        scope.cancel()
    }
}
