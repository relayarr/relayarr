package relayarr.downloads

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import relayarr.arr.ApiClient
import relayarr.arr.arr
import relayarr.arr.get
import relayarr.arr.str
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What Couchdog's `/hooks/sabnzbd` did, now Relayarr's own business: SABnzbd's history watched ([every]), and when a
 * job finishes (done or failed), Sonarr and Radarr told to look at their finished downloads at once
 * (`RefreshMonitoredDownloads`). They look by themselves only once a minute, so an import comes in seconds rather than
 * up to a minute. Its first look only notes what's there. It's given only the apps Relayarr may act on
 * (`Runtime.toldOfFinished`): in plan mode, none, and it isn't run.
 */
class FinishedWatch(
    private val sabnzbd: ApiClient,
    private val apiKey: String,
    private val apps: List<ApiClient>,
    private val every: Duration = 10.seconds,
) {
    private var known: Set<String>? = null
    private var failing = false

    suspend fun run() {
        while (true) {
            look()
            delay(every)
        }
    }

    /** One look: the apps told when a job has finished since the last. */
    suspend fun look() {
        val finished = try {
            sabnzbd.form("/api", "mode" to "history", "limit" to LIMIT, "output" to "json", "apikey" to apiKey)["history"]["slots"].arr()
                .filter { it["status"].str() in DONE }.mapNotNull { it["nzo_id"].str() }.toSet()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!failing) log.warn("SABnzbd's history can't be read ({}): trying again every {}", relayarr.setup.said(e), every)
            failing = true
            return
        }
        failing = false
        val before = known
        known = finished
        if (before == null || (finished - before).isEmpty()) return
        for (app in apps) {
            try {
                app.post("/api/v3/command", buildJsonObject { put("name", "RefreshMonitoredDownloads") })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("{} didn't take the finished-downloads check: {}", app.name, relayarr.setup.said(e))
            }
        }
    }

    private companion object {
        val log = LoggerFactory.getLogger(FinishedWatch::class.java)
        const val LIMIT = 20
        val DONE = setOf("Completed", "Failed")
    }
}
