package relayarr.source

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import org.slf4j.LoggerFactory
import relayarr.protocol.ProtocolJson
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Every folder Relayarr's apps have put downloads and deleted files in, in Couchdog's space, in `skip.json` in [folder]:
 * after the library folder changes, the ones before still hold what isn't a title, and Couchdog may still play from there.
 */
class EarlierFolders(folder: Path) {
    private val file = folder.resolve("skip.json")

    /** [now], then those of before; kept for next time. Never a reason for Relayarr not to start. */
    fun with(now: List<String>): List<String> {
        val before = try {
            if (Files.exists(file)) ProtocolJson.decodeFromString(serializer, Files.readString(file)) else emptyList()
        } catch (e: Exception) {
            log.warn("{} can't be read, so the folders Couchdog skips are only the ones used now: {}", file, e.message)
            emptyList()
        }
        val all = (now + before).distinct().take(AT_MOST)
        if (all.toSet() != before.toSet()) {
            try {
                Files.createDirectories(file.parent)
                val temp = file.resolveSibling("${file.fileName}.new")
                Files.writeString(temp, ProtocolJson.encodeToString(serializer, all))
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: Exception) {
                log.warn("{} can't be written: {}", file, e.message)
            }
        }
        return all
    }

    private companion object {
        val log = LoggerFactory.getLogger(EarlierFolders::class.java)
        val serializer = ListSerializer(String.serializer())
        const val AT_MOST = 100
    }
}
