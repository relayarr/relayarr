package relayarr.server

import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import relayarr.protocol.ProtocolJson
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Quick settings given before their app could take them (`POST /setup.json`), kept in `quick-waiting.json` in the data
 * folder until they're applied: by app key, then setting, then the fields its form takes
 * (`POST /settings/app/{app}/{setting}`).
 */
internal class QuickWaiting(private val folder: Path) {
    private val file = folder.resolve("quick-waiting.json")

    @Synchronized
    fun get(): Map<String, Map<String, Map<String, String>>> =
        if (!Files.exists(file)) emptyMap() else ProtocolJson.decodeFromString(SERIALIZER, Files.readString(file))

    @Synchronized
    fun add(app: String, settings: Map<String, Map<String, String>>) = save(get() + (app to (get()[app].orEmpty() + settings)))

    /** [app]'s settings now [left] waiting: none, and it's gone. */
    @Synchronized
    fun set(app: String, left: Map<String, Map<String, String>>) = save(if (left.isEmpty()) get() - app else get() + (app to left))

    private fun save(all: Map<String, Map<String, Map<String, String>>>) {
        if (all.isEmpty()) return Files.deleteIfExists(file).let { }
        Files.createDirectories(folder)
        val temp = folder.resolve("quick-waiting.json.new")
        Files.writeString(temp, ProtocolJson.encodeToString(SERIALIZER, all))
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
    }

    private companion object {
        val SERIALIZER = MapSerializer(String.serializer(), MapSerializer(String.serializer(), MapSerializer(String.serializer(), String.serializer())))
    }
}
