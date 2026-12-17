package relayarr.setup

import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.slf4j.LoggerFactory
import relayarr.protocol.ProtocolJson
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * What Relayarr has set up in each app whose setup it owns ([SetupMode.owns]): each thing by its stable key (a
 * [Step.keys] and [Recipe.managed] name), with a fingerprint of the values it was set up with ([Secrets.fingerprint], so
 * the file holds no secret), in `setup.json` in [folder] (in memory alone without one).
 *
 * - A thing never recorded is new: it's set up.
 * - One recorded with other values than Relayarr wants now is set again: the values changed on Relayarr's side (a
 *   setting saved on its page, or in its environment).
 * - One recorded with the same values was set up, then changed in the app: never set again by itself, only by a repair.
 *
 * An install from before the record (no `setup.json`, but the `secrets.json` an earlier setup wrote) has its apps
 * recorded as they are, all but what's new since ([Recipe.migrated]), changing nothing ([migrate]).
 */
class SetUpRecord(private val folder: Path? = null, private val secrets: Secrets = Secrets(folder)) {
    enum class State { NEW, WANT_CHANGED, SET_UP }

    private val file = folder?.resolve(FILE)
    private val serializer = MapSerializer(String.serializer(), MapSerializer(String.serializer(), String.serializer()))
    private val existed = file != null && Files.exists(file)
    private val done: MutableMap<String, MutableMap<String, String>> =
        if (existed) ProtocolJson.decodeFromString(serializer, Files.readString(file)).mapValues { it.value.toMutableMap() }.toMutableMap() else mutableMapOf()
    private var migrated = existed

    /** Apps whose settings file is put back the next time they start (SABnzbd's, written before it starts). */
    private val repairsAsked = ConcurrentHashMap.newKeySet<String>()

    /** How the thing [key] in [app] stands, for the values Relayarr wants for it now ([want]). */
    @Synchronized
    fun state(app: String, key: String, want: String): State {
        val kept = done[app]?.get(key) ?: return State.NEW
        return if (MessageDigest.isEqual(kept.toByteArray(), secrets.fingerprint(want).toByteArray())) State.SET_UP else State.WANT_CHANGED
    }

    /** Notes that each of [values]' keys in [app] is set up with its values. */
    @Synchronized
    fun record(app: String, values: Map<String, String>) {
        if (values.isEmpty()) return
        val kept = done.getOrPut(app) { mutableMapOf() }
        val before = kept.toMap()
        values.forEach { (key, want) -> kept[key] = secrets.fingerprint(want) }
        if (kept != before) save()
    }

    /**
     * Once, before anything's set up: with no record yet on an install that set its apps up before, each of [recipes]
     * recorded as it is; either way the record is written, so a first setup cut short is never taken for an older install.
     */
    @Synchronized
    fun migrate(recipes: List<Recipe>) {
        if (migrated) return
        migrated = true
        val legacy = folder != null && Files.exists(folder.resolve(LEGACY))
        if (legacy) {
            for (recipe in recipes) {
                val managed = recipe.managed()
                val kept = done.getOrPut(recipe.app) { mutableMapOf() }
                recipe.migrated().forEach { key -> managed[key]?.let { kept[key] = secrets.fingerprint(it) } }
                log.info("{}: set up by an earlier Relayarr, kept as it is", recipe.app)
            }
        }
        save()
    }

    /** Asks for [app]'s settings file to be put back as it starts next. */
    fun askRepair(app: String) {
        repairsAsked += app
    }

    /** Whether [app]'s settings file is to be put back now: once per ask. */
    fun takeRepair(app: String): Boolean = repairsAsked.remove(app)

    private fun save() {
        if (folder == null || file == null) return
        Files.createDirectories(folder)
        val temp = folder.resolve("$FILE.new")
        Files.writeString(temp, ProtocolJson.encodeToString(serializer, done))
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
    }

    companion object {
        private val log = LoggerFactory.getLogger(SetUpRecord::class.java)
        private const val FILE = "setup.json"

        /** Written by every Relayarr that set an app up, before the record. */
        private const val LEGACY = "secrets.json"

        private val kept = ConcurrentHashMap<Path, SetUpRecord>()

        /** The one record for the data folder [folder], shared by every setup and by what's written before an app starts. */
        fun of(folder: Path): SetUpRecord = kept.computeIfAbsent(folder.toAbsolutePath().normalize()) { SetUpRecord(folder, Secrets(folder)) }
    }
}
