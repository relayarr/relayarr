package relayarr

import com.networknt.schema.InputFormat
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SchemaLocation
import com.networknt.schema.SchemaValidatorsConfig
import com.networknt.schema.SpecVersion
import relayarr.protocol.Description
import relayarr.protocol.Disk
import relayarr.protocol.Episode
import relayarr.protocol.FileOf
import relayarr.protocol.Import
import relayarr.protocol.Title
import relayarr.protocol.Upcoming
import relayarr.source.Source
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.fail

/**
 * The protocol's own JSON Schemas (`src/test/resources/protocol`, copied from `couchdog-source-protocol` at its tag
 * `v1.r11`), formats checked too: every answer the tests read is checked against its schema.
 */
object Schemas {
    private const val BASE = "https://github.com/couchdog-tv/couchdog-source-protocol/schemas/v1/"
    private val factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012) { builder ->
        builder.schemaMappers { it.mapPrefix(BASE, "classpath:protocol/schemas/") }
    }
    private val config = SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build()

    /** Fails unless [json] is valid as [ref] (`calls.json#/$defs/TitlePage`, `handshake.json`). */
    fun check(ref: String, json: String) {
        val errors = factory.getSchema(SchemaLocation.of(BASE + ref), config).validate(json, InputFormat.JSON)
        if (errors.isNotEmpty()) fail("Not a valid $ref: ${errors.joinToString()}\n$json")
    }

    fun isValid(ref: String, json: String): Boolean =
        factory.getSchema(SchemaLocation.of(BASE + ref), config).validate(json, InputFormat.JSON).isEmpty()
}

/**
 * Where tests' Couchdogs are (spec §5's check of a pairing's address): the names the tests' requests give (`couchdog`,
 * `couchdog.lan`, `couchdog.invalid`) are this machine, as a test's requests come from; any other name is unknown.
 */
val TestAddresses = relayarr.pairing.CouchdogAddresses(
    resolve = { name ->
        if (name in setOf("couchdog", "couchdog.lan", "couchdog.invalid")) listOf(java.net.InetAddress.getByName("127.0.0.1"))
        else throw java.net.UnknownHostException(name)
    },
    forwarding = relayarr.pairing.Forwarding(relayarr.pairing.Forwarding.Mode.OFF),
)

/** A clock the test moves. */
class TestClock(var now: Instant = Instant.parse("2026-12-14T12:00:00Z")) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId?): Clock = this
    override fun instant(): Instant = now
    fun advance(duration: java.time.Duration) {
        now = now.plus(duration)
    }
}

/** A source kept in memory, for the protocol's routes. */
class FakeSource(
    override val key: String = "shows",
    override val kind: String = "show",
    var titles: List<Title> = (1..7).map { title(it) },
    var roots: List<String> = listOf("/data/tv"),
    var problems: List<String> = emptyList(),
    override var app: String? = "http://192.0.2.10:8989",
    override var own: Boolean = false,
    override var folderNotes: relayarr.source.FolderNotes = relayarr.source.FolderNotes(change = "Change them in the app."),
) : Source {
    override val name = "Fake ${kind}s"
    override val pieces: List<String> = emptyList()
    override suspend fun titles() = failing?.let { throw it } ?: titles
    override suspend fun title(id: Int) = titles.firstOrNull { it.id == id }
    override suspend fun titlesByIds(ids: Map<String, String>) = titles.filter { relayarr.arr.sameTitle(ids, it.ids) }

    /** Thrown by [titles] instead of answering, as an app that's down or not itself would. */
    var failing: Exception? = null
    override suspend fun episodes(titleId: Int, pictures: Boolean): List<Episode>? = title(titleId)?.let {
        listOf(Episode(id = titleId * 100 + 1, title = titleId, season = 1, number = 1, wanted = true))
    }
    override suspend fun showOf(episodeId: Int): Int? = titles.firstOrNull { it.id == episodeId / 100 }?.id
    override suspend fun disk() = Disk(freeBytes = 10, totalBytes = 100)
    override suspend fun importsSince(since: Instant) = listOf(Import(title = 1, name = "One", at = "2026-12-14T11:00:00Z"))
    override suspend fun problems() = problems
    override suspend fun upcoming(from: Instant, to: Instant) = listOf(Upcoming(title = 2, season = 1, number = 3, at = "2026-12-15T02:00:00Z"))
    override suspend fun files(titleId: Int): List<FileOf>? =
        title(titleId)?.let { listOf(FileOf(id = 9, path = "/data/tv/Title $titleId/a.mkv", sizeBytes = 5, season = 1, numbers = listOf(1))) }
    override suspend fun roots() = roots

    /** One chosen for new titles that isn't a root folder yet. */
    var next: String? = null
    override suspend fun folders(): List<String>? = roots + listOfNotNull(next)

    companion object {
        fun title(id: Int) = Title(
            id = id, kind = "show", ids = mapOf("tvdb" to "${1000 + id}", "tmdb" to "${2000 + id}"),
            path = "/data/tv/Title $id", wanted = true, hasFile = false, files = 0, aired = 0,
            description = Description(name = "Title $id"),
        )
    }
}
