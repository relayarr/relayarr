package relayarr.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/*
 * The Couchdog source protocol on the wire (`couchdog-source-protocol`, `SPEC.md`), named as its schemas name them.
 * Read leniently, as the spec says (§1): unknown fields ignored, `null` read as absent, absent lists empty and absent
 * booleans false. Written leaving out what there's nothing to say about (no `null`s), and with every boolean and list
 * the schemas require.
 */

/** How the protocol is read and written (spec §1). */
val ProtocolJson = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    explicitNulls = false
    encodeDefaults = true
}

/** The protocol's major versions this connector speaks (spec §3), under `/couchdog/v<n>/`. */
val SPOKEN_MAJORS = listOf(1)

/** The revision of the spec this connector was written to (spec §3). */
const val REVISION = 11

/** `handshake.json`: `GET /couchdog/source`. */
@Serializable
data class Handshake(
    val protocol: List<Int>,
    val revision: Int,
    val instance: String,
    val name: String,
    val sources: List<HandshakeSource>,
    /** What it does about its own updates (revision 4, spec §9): `reports` or `updates_itself`; absent, nothing. */
    val update: String? = null,
    /** Where its pairing code is shown (revision 5, spec §5). */
    val pairing: PairingPage? = null,
)

/**
 * `handshake.json`'s `pairing`: the [page]'s path, on the address Couchdog calls (no `port` or `tls`: Relayarr's page
 * is on the same port and scheme as its API), and [said], one sentence on getting the code.
 */
@Serializable
data class PairingPage(val page: String, val said: String)

@Serializable
data class HandshakeSource(
    val key: String,
    val kind: String,
    val name: String,
    val speed: String,
    val gives: String,
    val pieces: List<String> = emptyList(),
    val setup: List<SetupField> = emptyList(),
)

@Serializable
data class SetupField(val key: String, val label: String, val secret: Boolean = false, val optional: Boolean = false)

/** `types.json#/$defs/Description`. */
@Serializable
data class Description(
    val name: String,
    val year: Int? = null,
    val overview: String? = null,
    val rating: String? = null,
    val network: String? = null,
    val runtimeMinutes: Int? = null,
    val released: String? = null,
    val firstAired: String? = null,
    val genres: List<String> = emptyList(),
    val poster: String? = null,
    val backdrop: String? = null,
)

/** `types.json#/$defs/EpisodeDescription`. */
@Serializable
data class EpisodeDescription(
    val name: String? = null,
    val overview: String? = null,
    val still: String? = null,
    val airDate: String? = null,
    val runtimeMinutes: Int? = null,
)

/** `types.json#/$defs/Season`. */
@Serializable
data class Season(
    val number: Int,
    val wanted: Boolean,
    val files: Int,
    val aired: Int,
    val total: Int,
    val airsNext: Boolean = false,
)

@Serializable
data class Quality(val id: Int, val name: String)

/** `types.json#/$defs/Title`. [ids] holds every catalogue's id it knows, at least one (spec §4). */
@Serializable
data class Title(
    val id: Int,
    val kind: String,
    val ids: Map<String, String>,
    val path: String? = null,
    val file: String? = null,
    val fileAddedAt: String? = null,
    val wanted: Boolean,
    val hasFile: Boolean,
    val files: Int? = null,
    val aired: Int? = null,
    val ended: Boolean = false,
    val seasons: List<Season> = emptyList(),
    val addedAt: String? = null,
    val description: Description,
    val quality: Quality? = null,
    /** Whether it's following the seasons to come (revision 2): said only by a source with `follows_future`. */
    val future: Boolean? = null,
)

/** `types.json#/$defs/Episode`. */
@Serializable
data class Episode(
    val id: Int,
    val title: Int,
    val season: Int,
    val number: Int,
    val wanted: Boolean,
    val file: String? = null,
    val fileId: Int? = null,
    val fileAddedAt: String? = null,
    val ids: Map<String, String>? = null,
    val description: EpisodeDescription = EpisodeDescription(),
)

/** `types.json#/$defs/Import`. */
@Serializable
data class Import(
    val title: Int,
    val name: String? = null,
    val year: Int? = null,
    val ids: Map<String, String>? = null,
    val season: Int? = null,
    val number: Int? = null,
    val at: String,
)

/** `types.json#/$defs/Upcoming`. */
@Serializable
data class Upcoming(val title: Int, val season: Int? = null, val number: Int? = null, val name: String? = null, val at: String)

/** `types.json#/$defs/File`. */
@Serializable
data class FileOf(val id: Int, val path: String, val sizeBytes: Long, val season: Int? = null, val numbers: List<Int>? = null)

/** `types.json#/$defs/Said`. */
@Serializable
data class Said(val said: String, val details: kotlinx.serialization.json.JsonElement? = null)

/** `types.json#/$defs/Error`. */
@Serializable
data class WireError(val error: String, val said: String? = null, val from: Long? = null, val folders: Folders? = null)

/**
 * `types.json#/$defs/Folders` (revision 11, spec §5): in a `path_mismatch`, every folder Couchdog doesn't have; in
 * health, every one the source uses. [skip]: those Relayarr's apps write to that hold no titles.
 */
@Serializable
data class Folders(val titles: List<Folder>, val skip: List<String> = emptyList(), val change: ChangeFolders? = null)

/** A folder titles are put or kept in. [unmapped]: its path is the app's own view, which may be another where Couchdog is. */
@Serializable
data class Folder(val kind: String, val path: String, val unmapped: Boolean? = null)

/** How someone changes the folders: a [page] of Relayarr's, or a sentence on where. */
@Serializable
data class ChangeFolders(val page: String? = null, val said: String? = null)

/** `calls.json#/$defs/FoldersRequest`: Couchdog's folders now, in place of those it paired with. */
@Serializable
data class FoldersRequest(val space: PathSpace)

/** `calls.json#/$defs/FoldersAnswer`: each paired source's root folders that Couchdog has. */
@Serializable
data class FoldersAnswer(val sources: List<SourceRoots>)

@Serializable
data class SourceRoots(val key: String, val roots: List<String>)

@Serializable
data class TitlePage(val titles: List<Title>, val next: Int? = null)

@Serializable
data class Titles(val titles: List<Title>)

@Serializable
data class Episodes(val episodes: List<Episode>)

@Serializable
data class ShowOf(val title: Int)

@Serializable
data class Disk(val freeBytes: Long, val totalBytes: Long)

@Serializable
data class Imports(val imports: List<Import>)

@Serializable
data class UpcomingList(val upcoming: List<Upcoming>)

@Serializable
data class Files(val files: List<FileOf>)

/** `calls.json#/$defs/Health`. */
@Serializable
data class Health(
    val state: String,
    val said: List<String> = emptyList(),
    val reachesCouchdog: Boolean,
    val eventsSent: Map<String, Long> = emptyMap(),
    /** The folders the source uses (revision 11). */
    val folders: Folders? = null,
)

/** `calls.json#/$defs/EventPage`, before events exist: never anything in it. */
@Serializable
data class EventPage(val events: List<kotlinx.serialization.json.JsonObject>, val next: Long? = null)

/** `pairing.json#/$defs/Request`. */
@Serializable
data class PairRequest(
    val code: String,
    val couchdog: PairingCouchdog,
    val eventsToken: String,
    val sources: List<PairedKey>,
    val space: PathSpace,
)

/** Couchdog as it introduces itself at pairing: [certificate] is its own certificate's SHA-256 (hex), when https. */
@Serializable
data class PairingCouchdog(val instance: String, val address: String, val certificate: String? = null)

@Serializable
data class PairedKey(val key: String, val sourceId: String, val adopt: Boolean = false)

/** The space every path is in (spec §5): `library` or `media_server`, and Couchdog's [roots] there. */
@Serializable
data class PathSpace(val kind: String, val roots: List<String>)

/** `pairing.json#/$defs/Answer`. */
@Serializable
data class PairAnswer(val token: String, val sources: List<PairedStream>, val pairedAt: String? = null)

@Serializable
data class PairedStream(val key: String, val stream: String, val roots: List<String>)

/** `types.json#/$defs/DownloadRef`: what a download card follows (a title, perhaps some seasons or episodes). */
@Serializable
data class DownloadRef(
    val title: Int,
    val seasons: List<Int> = emptyList(),
    val episodes: List<Int> = emptyList(),
    val name: String? = null,
    val poster: String? = null,
)

/** `types.json#/$defs/DownloadStatus`. [state]: searching, queued, downloading, importing, on_disk, gone, stopped. */
@Serializable
data class DownloadStatus(
    val ref: DownloadRef,
    val name: String,
    val state: String,
    val poster: String? = null,
    val sizeBytes: Long? = null,
    val leftBytes: Long? = null,
    val secondsLeft: Long? = null,
    val progress: Double? = null,
    val retrying: Boolean = false,
    val episodesOnDisk: Int? = null,
    val episodesTotal: Int? = null,
    val problem: String? = null,
    val lastSearchedAt: String? = null,
    val ids: Map<String, String>? = null,
    /** Its queue items (revision 7, spec §6.3): listed by a source with `fixes_stuck` or `controls_downloads`. */
    val items: List<QueueItem>? = null,
)

/**
 * `types.json#/$defs/QueueItem`: [id] is Sonarr's or Radarr's queue item id, the `item` that `POST queue/{item}/fix`
 * and `downloads/control` take.
 */
@Serializable
data class QueueItem(
    val id: Int,
    val name: String? = null,
    /** Absent when it isn't known (spec §6.3). */
    val episodes: List<EpisodeNumber>? = null,
    /** Paused by anyone; absent when it can't be told. */
    val paused: Boolean? = null,
    val problem: String? = null,
)

/** `types.json#/$defs/EpisodeNumber`. */
@Serializable
data class EpisodeNumber(val season: Int, val number: Int, val id: Int? = null)

@Serializable
data class Refs(val refs: List<DownloadRef>)

@Serializable
data class Ref(val ref: DownloadRef)

@Serializable
data class Statuses(val statuses: List<DownloadStatus>)

@Serializable
data class Card(val name: String, val poster: String? = null)

/** `calls.json#/$defs/GetRequest`: the title by [ids]; the [seasons] asked for; with [episode], that episode of the one season. */
@Serializable
data class GetRequest(
    val ids: Map<String, String>,
    val seasons: AskedSeasons = AskedSeasons(),
    val future: Boolean = false,
    val episode: Int? = null,
    val shown: EpisodeDescription? = null,
)

/** What a `get` added: [seasons] newly wanted, and whether everything asked for was [alreadyHere] or [alreadyWanted]. */
@Serializable
data class Claim(val seasons: List<Int>, val alreadyHere: Boolean, val alreadyWanted: Boolean)

@Serializable
data class GetAnswer(val title: Int, val episodes: List<Int>, val claim: Claim, val said: String? = null)

@Serializable
data class StopRequest(val ids: Map<String, String>, val season: Int? = null)

@Serializable
data class Replace(val episodeFiles: List<Int> = emptyList())

@Serializable
data class Search(val season: Int? = null, val episodes: List<Int> = emptyList())

@Serializable
data class RecycleBin(val keeps: Boolean, val days: Int? = null)

@Serializable
data class DeleteFiles(val episodeFiles: List<Int>, val searchForReplacements: Boolean = false)

@Serializable
data class Qualities(val qualities: List<Quality>)

@Serializable
data class SetQuality(val quality: String, val search: Boolean = false)

@Serializable
data class ChooseEpisodes(val episodes: List<Int>, val wanted: Boolean, val search: Boolean = false)

@Serializable
data class ChooseSeason(val wanted: Boolean, val search: Boolean = false)

/**
 * `types.json#/$defs/Found`: a title a catalogue knows; [released] (a film) or [firstAired] (a show) when it came out
 * (revision 10, spec §6.2); [title] the source's own id when it keeps it.
 */
@Serializable
data class Found(
    val ids: Map<String, String>,
    val kind: String,
    val name: String,
    val year: Int? = null,
    val released: String? = null,
    val firstAired: String? = null,
    val overview: String? = null,
    val poster: String? = null,
    val title: Int? = null,
)

@Serializable
data class FoundList(val titles: List<Found>)

@Serializable
data class Fix(val action: String)

@Serializable
data class Rename(val apply: Boolean = false)

@Serializable
data class Control(val action: String, val item: Int? = null)

@Serializable
data class Follow(val ids: Map<String, String>, val seasons: AskedSeasons = AskedSeasons(), val future: Boolean = false)

/**
 * `get`'s and `follow`'s `seasons` (spec §6.1): a list of season numbers, or (revision 2) `"all"`, every regular season
 * aired now. Absent, none.
 */
@Serializable(with = AskedSeasons.Serializer::class)
data class AskedSeasons(val all: Boolean = false, val numbers: List<Int> = emptyList()) {
    constructor(vararg numbers: Int) : this(false, numbers.toList())

    object Serializer : kotlinx.serialization.KSerializer<AskedSeasons> {
        override val descriptor = kotlinx.serialization.json.JsonElement.serializer().descriptor

        override fun deserialize(decoder: kotlinx.serialization.encoding.Decoder): AskedSeasons {
            val json = (decoder as kotlinx.serialization.json.JsonDecoder).decodeJsonElement()
            return when {
                json is kotlinx.serialization.json.JsonNull -> AskedSeasons()
                json is kotlinx.serialization.json.JsonPrimitive && json.isString && json.content == ALL -> AskedSeasons(all = true)
                json is kotlinx.serialization.json.JsonArray -> AskedSeasons(numbers = json.map {
                    (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull()?.takeIf { n -> n >= 0 } ?: throw kotlinx.serialization.SerializationException("a season isn't a number")
                })
                else -> throw kotlinx.serialization.SerializationException("seasons is a list or \"all\"")
            }
        }

        override fun serialize(encoder: kotlinx.serialization.encoding.Encoder, value: AskedSeasons) {
            val json = if (value.all) kotlinx.serialization.json.JsonPrimitive(ALL) else kotlinx.serialization.json.JsonArray(value.numbers.map { kotlinx.serialization.json.JsonPrimitive(it) })
            (encoder as kotlinx.serialization.json.JsonEncoder).encodeJsonElement(json)
        }

        private const val ALL = "all"
    }
}
