package relayarr.setup

import kotlinx.serialization.json.JsonElement
import relayarr.arr.ApiClient
import relayarr.arr.arr
import relayarr.arr.bool
import relayarr.arr.get
import relayarr.arr.int
import relayarr.arr.str
import relayarr.apps.Manifest
import relayarr.popular.SabSettings

/**
 * SABnzbd's `sabnzbd.ini` (ConfigObj's format), changed line by line so everything else in it stays as it was:
 * sections are `[name]`, subsections `[[name]]`, values `key = value`. A section's own keys come before its
 * subsections.
 */
class SabnzbdIni(text: String) {
    private val lines = text.lines().dropLastWhile { it.isEmpty() }.toMutableList()

    override fun toString(): String = lines.joinToString("\n", postfix = "\n")

    /** Sets [key] in [section] (made at the end when it isn't there). */
    fun set(section: String, key: String, value: String) {
        val start = sectionStart(section) ?: run {
            lines += "[$section]"
            lines.size - 1
        }
        val end = (start + 1 until lines.size).firstOrNull { lines[it].trim().startsWith("[") } ?: lines.size
        setIn(start, end, key, value)
    }

    /** Sets [key] in [section]'s subsection [sub] (each made when it isn't there). */
    fun set(section: String, sub: String, key: String, value: String) {
        val start = sectionStart(section) ?: run {
            lines += "[$section]"
            lines.size - 1
        }
        val sectionEnd = (start + 1 until lines.size).firstOrNull { isSection(lines[it]) } ?: lines.size
        val subStart = (start + 1 until sectionEnd).firstOrNull { lines[it].trim() == "[[$sub]]" } ?: run {
            lines.add(sectionEnd, "[[$sub]]")
            sectionEnd
        }
        val subEnd = (subStart + 1 until lines.size).firstOrNull { lines[it].trim().startsWith("[") } ?: lines.size
        setIn(subStart, subEnd, key, value)
    }

    /** [key]'s value in [section], if it's set. */
    fun get(section: String, key: String): String? {
        val start = sectionStart(section) ?: return null
        val end = (start + 1 until lines.size).firstOrNull { lines[it].trim().startsWith("[") } ?: lines.size
        return (start + 1 until end).map { lines[it] }.firstOrNull { keyOf(it) == key }?.substringAfter('=')?.trim()
    }

    /** [key]'s value in [section]'s subsection [sub], if it's set. */
    fun get(section: String, sub: String, key: String): String? {
        val start = sectionStart(section) ?: return null
        val sectionEnd = (start + 1 until lines.size).firstOrNull { isSection(lines[it]) } ?: lines.size
        val subStart = (start + 1 until sectionEnd).firstOrNull { lines[it].trim() == "[[$sub]]" } ?: return null
        val subEnd = (subStart + 1 until lines.size).firstOrNull { lines[it].trim().startsWith("[") } ?: lines.size
        return (subStart + 1 until subEnd).map { lines[it] }.firstOrNull { keyOf(it) == key }?.substringAfter('=')?.trim()
    }

    private fun setIn(header: Int, end: Int, key: String, value: String) {
        val line = "$key = $value"
        val at = (header + 1 until end).firstOrNull { keyOf(lines[it]) == key }
        if (at != null) lines[at] = line else lines.add(header + 1, line)
    }

    private fun sectionStart(name: String): Int? = lines.indexOfFirst { it.trim() == "[$name]" }.takeIf { it >= 0 }

    private fun isSection(line: String) = line.trim().let { it.startsWith("[") && !it.startsWith("[[") }

    private fun keyOf(line: String): String? = line.takeIf { '=' in it && !line.trim().startsWith("#") }?.substringBefore('=')?.trim()
}

/**
 * One setting of SABnzbd's that Relayarr writes in `sabnzbd.ini`: [name] in [section] (or its subsection [sub]), its
 * [value], and its [key] in the record ([SetUpRecord]). One Relayarr needs to work has [said]: what it is, for a
 * banner about a repair ("its API key").
 */
data class IniSetting(val section: String, val sub: String?, val name: String, val value: String, val said: String? = null) {
    val key: String get() = "ini:" + listOfNotNull(section, sub, name).joinToString("/")

    /** Whether [ini] has it as Relayarr writes it, read as SABnzbd writes its own (quoted, lists spaced its way). */
    fun matches(ini: SabnzbdIni): Boolean {
        val have = (if (sub == null) ini.get(section, name) else ini.get(section, sub, name))?.let(::unquoted) ?: return false
        if (name == "host_whitelist") return items(have) == items(value)
        return decoded(have) == value
    }

    private fun unquoted(text: String) = text.trim().removeSurrounding("\"")

    private fun items(text: String) = text.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    /** A password SABnzbd keeps hex-encoded (one with characters its file can't hold plainly), decoded. */
    private fun decoded(text: String): String = text.removePrefix(ENCODED).takeIf { text.startsWith(ENCODED) }
        ?.chunked(2)?.mapNotNull { it.toIntOrNull(16)?.toChar() }?.joinToString("") ?: text

    private companion object {
        const val ENCODED = "!!!encoded!!!"
    }
}

/**
 * SABnzbd's own settings, written into `sabnzbd.ini` before its first start; after that only what's never been written
 * there before is ([Prepare]), and what Relayarr needs is put back by a repair ([SabnzbdRecipe]).
 */
data class SabnzbdFile(
    val apiKey: String,
    val nzbKey: String,
    /** The names other containers reach it by: its DNS-rebinding check refuses any other without a login. */
    val hosts: List<String>,
    val incomplete: String,
    val complete: String,
    /** Its UI's sign-in, required from every address; the API goes on by key. */
    val username: String,
    val password: String,
    /** On Windows, where SABnzbd would show itself to whoever is signed in. */
    val atDesktop: Boolean = Manifest.windows,
) {
    /** Every setting Relayarr writes. */
    val settings: List<IniSetting> get() = buildList {
        add(IniSetting("misc", null, "api_key", apiKey, "its API key"))
        add(IniSetting("misc", null, "nzb_key", nzbKey, "its NZB key"))
        add(IniSetting("misc", null, "host_whitelist", hosts.joinToString(", ", postfix = ","), "the names it answers to"))
        add(IniSetting("misc", null, "download_dir", incomplete, "its download folders"))
        add(IniSetting("misc", null, "complete_dir", complete, "its download folders"))
        add(IniSetting("misc", null, "username", username, "its sign-in"))
        add(IniSetting("misc", null, "password", password, "its sign-in"))
        // Protected settings, which its API refuses to set: from outside its machine (the containers' network is
        // local to it), nothing without the key.
        add(IniSetting("misc", null, "inet_exposure", "0"))
        // Relayarr moves its version forward with its own releases: it never looks for new ones itself.
        add(IniSetting("misc", null, "check_new_rel", "0"))
        // No icon by the clock, and no notifications from Windows: Relayarr's page is where its apps are seen.
        if (atDesktop) {
            add(IniSetting("misc", null, "tray_icon", "0"))
            add(IniSetting("acenter", null, "acenter_enable", "0"))
        }
        // Named only: SABnzbd keeps their folders itself (each under complete_dir), and sets back any it's given.
        for (category in CATEGORIES) add(IniSetting("categories", category, "name", category, "its tv and movies categories"))
    }

    /** [ini] with these set (those [only] picks), everything else as it was. */
    fun applyTo(ini: SabnzbdIni, only: (IniSetting) -> Boolean = { true }): SabnzbdIni = ini.apply {
        for (setting in settings.filter(only)) {
            if (setting.sub == null) set(setting.section, setting.name, setting.value) else set(setting.section, setting.sub, setting.name, setting.value)
        }
    }

    companion object {
        /** Sonarr's category and Radarr's, each its own folder under [complete]. */
        val CATEGORIES = listOf("tv", "movies")
    }
}

/** The household's Usenet provider, asked of it, never signed up for. */
data class Usenet(
    val host: String,
    val port: Int = DEFAULT_PORT,
    val ssl: Boolean = true,
    val username: String? = null,
    val password: String? = null,
    val connections: Int = DEFAULT_CONNECTIONS,
) {
    companion object {
        const val DEFAULT_PORT = 563
        const val DEFAULT_CONNECTIONS = 8
    }
}

/**
 * Its settings file, when Relayarr runs SABnzbd: the file at [path] as SABnzbd keeps it, what Relayarr writes in it
 * ([file]), and how it's put back: SABnzbd started again, with the file written before it starts ([restart]).
 */
class SabnzbdSettingsFile(val path: java.nio.file.Path, val file: SabnzbdFile, val restart: suspend () -> Unit)

/**
 * SABnzbd's recipe through its API (its own settings are in `sabnzbd.ini`, [SabnzbdFile]): the household's Usenet
 * provider ([usenet]), when it's been given; removing failed downloads on, and no speed limit ([SabSettings]); and,
 * where Relayarr runs it ([settingsFile]), what it needs of its settings file, put back by a repair. Only for SABnzbd
 * that's Relayarr's own. SABnzbd answers errors with HTTP 200 and `{"status": false, "error": …}`.
 */
class SabnzbdRecipe(
    private val client: ApiClient,
    private val apiKey: String,
    private val usenet: Usenet?,
    private val secrets: Secrets = Secrets(),
    private val settingsFile: SabnzbdSettingsFile? = null,
) : Recipe {
    override val app: String get() = client.name

    override fun managed(): Map<String, String> = buildMap {
        usenet?.let { put(usenetKey(it), listOf(it.host, it.port, it.ssl, it.username.orEmpty(), it.password.orEmpty(), it.connections).joinToString(" ")) }
        put(REMOVE_FAILED_KEY, "on")
        put(SPEED_KEY, "none")
        settingsFile?.file?.settings?.forEach { put(it.key, it.value) }
    }

    override suspend fun steps(): List<Step> = buildList {
        val file = settingsFile?.let { fileStep(it) }
        file?.let(::add)
        if (file?.blocking == true) return@buildList
        usenetStep()?.let(::add)
        // Each read afresh as it's made: both change its one schedule.
        val settings = SabSettings(client, apiKey)
        if (settings.removeFailedChanges(true).isNotEmpty()) {
            add(Step("remove failed downloads by itself", keys = setOf(REMOVE_FAILED_KEY)) { settings.removeFailedChanges(true).forEach { it.run() } })
        }
        if (settings.speedChanges(null, null, null).isNotEmpty()) {
            add(Step("take off the download speed limit", keys = setOf(SPEED_KEY)) { settings.speedChanges(null, null, null).forEach { it.run() } })
        }
    }

    /** What Relayarr needs of its settings file that isn't as Relayarr wrote it: one step, as it's put back in one start. */
    private fun fileStep(settingsFile: SabnzbdSettingsFile): Step? {
        if (!java.nio.file.Files.exists(settingsFile.path)) return null
        val ini = SabnzbdIni(java.nio.file.Files.readString(settingsFile.path))
        val off = settingsFile.file.settings.filter { it.said != null && !it.matches(ini) }
        if (off.isEmpty()) return null
        val said = off.distinctBy { it.said }
        val words = said.joinToString(" and ") { it.said!! }
        // With a key that isn't the one Relayarr has, its API answers nothing else.
        val blocking = off.any { it.name == "api_key" }
        return Step("put back ${off.joinToString { it.name }} in its settings file", keys = off.map { it.key }.toSet(), need = words, blocking = blocking) {
            settingsFile.restart()
        }
    }

    private suspend fun usenetStep(): Step? {
        val usenet = usenet ?: return null
        val servers = call("mode" to "get_config", "section" to "servers")["config"]["servers"].arr()
        val ours = servers.firstOrNull { it["name"].str() == usenet.host }
        val same = ours != null && ours["host"].str() == usenet.host && ours["port"].int() == usenet.port &&
            (ours["ssl"].int() == 1 || ours["ssl"].bool() == true) == usenet.ssl &&
            ours["username"].str().orEmpty() == usenet.username.orEmpty() && ours["connections"].int() == usenet.connections &&
            (ours["enable"].int() == 1 || ours["enable"].bool() == true) &&
            // SABnzbd answers the password masked: set again when it isn't the one Relayarr last set.
            secrets.isSet(SECRET, usenet.password.orEmpty())
        if (same) return null
        return Step(if (ours == null) "add the Usenet provider ${usenet.host}" else "set the Usenet provider ${usenet.host}", keys = setOf(usenetKey(usenet)), need = "your Usenet provider ${usenet.host}") {
            call(
                "mode" to "set_config", "section" to "servers", "keyword" to usenet.host,
                "name" to usenet.host, "displayname" to usenet.host, "host" to usenet.host, "port" to usenet.port,
                "ssl" to if (usenet.ssl) 1 else 0, "username" to usenet.username.orEmpty(), "password" to usenet.password.orEmpty(),
                "connections" to usenet.connections, "enable" to 1,
            )
            secrets.set(SECRET, usenet.password.orEmpty())
        }
    }

    /** A call to its API, sent as a form so its key and a password never sit in an address. */
    private suspend fun call(vararg params: Pair<String, Any?>): JsonElement {
        val answer = client.form("/api", *params, "output" to "json", "apikey" to apiKey)
        if (answer["status"].bool() == false) error(answer["error"].str() ?: "SABnzbd refused it")
        return answer
    }

    private fun usenetKey(usenet: Usenet) = "usenet:${usenet.host.lowercase()}"

    private companion object {
        const val SECRET = "SABnzbd:usenet:password"
        const val REMOVE_FAILED_KEY = "default:remove-failed"
        const val SPEED_KEY = "default:speed"
    }
}
