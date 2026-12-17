package relayarr.settings

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import relayarr.protocol.ProtocolJson
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions

/** A username and password one of the household's apps signs in with, saved for the app at [url] alone. */
@Serializable
data class AppLogin(val url: String, val username: String, val password: String)

/**
 * The household's apps' sign-ins that were saved on Relayarr's page ("Save password"), in `app-logins.json` in
 * [folder], owner-only, like its other secrets: never shown again, logged or sent anywhere but to that app, and given
 * back only for the address each was saved with ([get]). Apart from [Settings], so saving one doesn't set the apps up
 * again.
 */
class AppLogins(private val folder: Path) {
    private val file = folder.resolve("app-logins.json")
    private val serializer = MapSerializer(String.serializer(), AppLogin.serializer())

    /** [app]'s saved sign-in, if it was saved for [url] (however written: a trailing slash, case). */
    @Synchronized
    fun get(app: String, url: String?): AppLogin? = read()[app]?.takeIf { same(it.url, url) }

    @Synchronized
    fun save(app: String, login: AppLogin) = write(read() + (app to login))

    /** Forgets [app]'s saved sign-in; whether there was one. */
    @Synchronized
    fun forget(app: String): Boolean {
        val all = read()
        if (app !in all) return false
        write(all - app)
        return true
    }

    /** Keeps [app]'s sign-in for its new address [url], when it was saved for [from] (the app moved, nothing else). */
    @Synchronized
    fun moved(app: String, from: String?, url: String) {
        val login = get(app, from) ?: return
        write(read() + (app to login.copy(url = url)))
    }

    private fun read(): Map<String, AppLogin> = if (Files.exists(file)) ProtocolJson.decodeFromString(serializer, Files.readString(file)) else emptyMap()

    private fun write(all: Map<String, AppLogin>) {
        Files.createDirectories(folder)
        val temp = folder.resolve("app-logins.json.new")
        Files.deleteIfExists(temp)
        val ownerOnly = runCatching { PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")) }.getOrNull()
        if (ownerOnly == null || runCatching { Files.createFile(temp, ownerOnly) }.isFailure) Files.createFile(temp)
        Files.writeString(temp, ProtocolJson.encodeToString(serializer, all))
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
    }

    companion object {
        fun same(a: String?, b: String?): Boolean = a?.trim()?.trimEnd('/')?.lowercase().orEmpty() == b?.trim()?.trimEnd('/')?.lowercase().orEmpty()
    }
}
