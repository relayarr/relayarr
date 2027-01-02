package relayarr.pairing

import kotlinx.serialization.Serializable
import relayarr.protocol.PathSpace
import relayarr.protocol.ProtocolJson
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/**
 * What the connector keeps between starts: its [instance] (made once, kept for good: installed again, it's a new one)
 * and its [pairings], one per Couchdog, and the sources of pairings that ended ([unpaired]), so the same Couchdog
 * pairing again can take their ids back.
 */
@Serializable
data class State(
    val instance: String,
    val pairings: List<Pairing> = emptyList(),
    val hookSecret: String? = null,
    val unpaired: List<UnpairedSource> = emptyList(),
)

/**
 * A source a Couchdog ([couchdog]: its instance) had under [sourceId] in a pairing that ended (unpaired, or left out of
 * its pairing again), pointed then at [app] with its titles in [roots], the app Relayarr's [own] or not (null: not known): the
 * source [key] may adopt that id again from that same Couchdog while it's the same app ([Pairings]). No tokens or streams: those
 * end with the pairing.
 */
@Serializable
data class UnpairedSource(
    val couchdog: String,
    val key: String,
    val sourceId: String,
    val app: String? = null,
    val roots: List<String> = emptyList(),
    val own: Boolean? = null,
)

/**
 * One Couchdog paired with ([couchdog]: its instance), at [address], its events sent to [sendTo]: the address checked
 * at pairing (spec §5, revision 5); absent for a pairing made before, which keeps its [address]. Pinned to its [certificate] (SHA-256, hex) when
 * https. Couchdog calls with a token whose SHA-256 is [tokenHash] (the token itself isn't kept); the connector sends
 * events with [eventsToken]. Its paths are in [space].
 */
@Serializable
data class Pairing(
    val couchdog: String,
    val address: String,
    val sendTo: String? = null,
    val certificate: String? = null,
    val tokenHash: String,
    val eventsToken: String,
    val pairedAt: String,
    val space: PathSpace,
    val sources: List<PairedSource>,
    /** Whether that Couchdog is on this computer; absent for a pairing made before it was kept. */
    val here: Boolean? = null,
    /** Whether it has said what its folders are since (revision 11): it does each time they change, with no new pairing. */
    val follows: Boolean = false,
) {
    /** Where its events go. */
    val eventsAddress: String get() = sendTo ?: address
}

/**
 * A source of a pairing: its [key], the [sourceId] Couchdog gave it, its event [stream], the [roots] it answered with,
 * the [app] it was pointed at, and whether that was Relayarr's [own] (each absent for a pairing made before it was kept).
 * [library]: every root folder its app had when Couchdog last said what its own are, where that's more than [roots].
 */
@Serializable
data class PairedSource(val key: String, val sourceId: String, val stream: String, val roots: List<String>, val app: String? = null, val own: Boolean? = null, val library: List<String>? = null) {
    /** Every root folder its app was last known to have. */
    val had: List<String> get() = library ?: roots
}

/**
 * [State] in `state.json` in [folder]: written whole beside the old one and moved into its place, readable by its owner
 * alone (it holds the events tokens). A file that's there but can't be read stops the connector, naming it, rather than
 * starting afresh as a new instance.
 */
class StateStore(private val folder: Path) {
    private val file = folder.resolve("state.json")

    fun load(): State {
        if (!Files.exists(file)) return State(instance = UUID.randomUUID().toString()).also(::save)
        return try {
            ProtocolJson.decodeFromString(State.serializer(), Files.readString(file))
        } catch (e: Exception) {
            throw IllegalStateException("$file can't be read (${e.message}): fix or remove it", e)
        }
    }

    @Synchronized
    fun save(state: State) {
        Files.createDirectories(folder)
        val temp = folder.resolve("state.json.new")
        Files.deleteIfExists(temp)
        val ownerOnly = runCatching { PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")) }.getOrNull()
        if (ownerOnly != null && runCatching { Files.createFile(temp, ownerOnly) }.isSuccess) Unit else Files.createFile(temp)
        Files.writeString(temp, ProtocolJson.encodeToString(State.serializer(), state), StandardOpenOption.TRUNCATE_EXISTING)
        try {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
