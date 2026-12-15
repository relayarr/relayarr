package relayarr.setup

import kotlinx.serialization.json.JsonElement
import relayarr.arr.ApiClient
import relayarr.arr.arr
import relayarr.arr.bool
import relayarr.arr.get
import relayarr.arr.int
import relayarr.arr.str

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

    private fun setIn(header: Int, end: Int, key: String, value: String) {
        val line = "$key = $value"
        val at = (header + 1 until end).firstOrNull { keyOf(lines[it]) == key }
        if (at != null) lines[at] = line else lines.add(header + 1, line)
    }

    private fun sectionStart(name: String): Int? = lines.indexOfFirst { it.trim() == "[$name]" }.takeIf { it >= 0 }

    private fun isSection(line: String) = line.trim().let { it.startsWith("[") && !it.startsWith("[[") }

    private fun keyOf(line: String): String? = line.takeIf { '=' in it && !line.trim().startsWith("#") }?.substringBefore('=')?.trim()
}

/** SABnzbd's own settings, written into `sabnzbd.ini` before its first start (and on every start after). */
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
) {
    /** [ini] with these set, everything else as it was. */
    fun applyTo(ini: SabnzbdIni): SabnzbdIni = ini.apply {
        set("misc", "api_key", apiKey)
        set("misc", "nzb_key", nzbKey)
        set("misc", "host_whitelist", hosts.joinToString(", ", postfix = ","))
        set("misc", "download_dir", incomplete)
        set("misc", "complete_dir", complete)
        set("misc", "username", username)
        set("misc", "password", password)
        // Protected settings, which its API refuses to set: from outside its machine (the containers' network is
        // local to it), nothing without the key.
        set("misc", "inet_exposure", "0")
        // Relayarr moves its version forward with its own releases: it never looks for new ones itself.
        set("misc", "check_new_rel", "0")
        // Named only: SABnzbd keeps their folders itself (each under complete_dir), and sets back any it's given.
        for (category in CATEGORIES) set("categories", category, "name", category)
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
 * SABnzbd's recipe through its API (its own settings are in `sabnzbd.ini`, [SabnzbdFile]): the household's Usenet
 * provider ([usenet]), when it's been given. Only for SABnzbd that's Relayarr's own. SABnzbd answers errors with
 * HTTP 200 and `{"status": false, "error": …}`.
 */
class SabnzbdRecipe(
    private val client: ApiClient,
    private val apiKey: String,
    private val usenet: Usenet?,
    private val secrets: Secrets = Secrets(),
) : Recipe {
    override val app: String get() = client.name

    override suspend fun steps(): List<Step> {
        val usenet = usenet ?: return emptyList()
        val servers = call("mode" to "get_config", "section" to "servers")["config"]["servers"].arr()
        val ours = servers.firstOrNull { it["name"].str() == usenet.host }
        val same = ours != null && ours["host"].str() == usenet.host && ours["port"].int() == usenet.port &&
            (ours["ssl"].int() == 1 || ours["ssl"].bool() == true) == usenet.ssl &&
            ours["username"].str().orEmpty() == usenet.username.orEmpty() && ours["connections"].int() == usenet.connections &&
            (ours["enable"].int() == 1 || ours["enable"].bool() == true) &&
            // SABnzbd answers the password masked: set again when it isn't the one Relayarr last set.
            secrets.isSet(SECRET, usenet.password.orEmpty())
        if (same) return emptyList()
        return listOf(Step(if (ours == null) "add the Usenet provider ${usenet.host}" else "set the Usenet provider ${usenet.host}") {
            call(
                "mode" to "set_config", "section" to "servers", "keyword" to usenet.host,
                "name" to usenet.host, "displayname" to usenet.host, "host" to usenet.host, "port" to usenet.port,
                "ssl" to if (usenet.ssl) 1 else 0, "username" to usenet.username.orEmpty(), "password" to usenet.password.orEmpty(),
                "connections" to usenet.connections, "enable" to 1,
            )
            secrets.set(SECRET, usenet.password.orEmpty())
        })
    }

    /** A call to its API, sent as a form so its key and a password never sit in an address. */
    private suspend fun call(vararg params: Pair<String, Any?>): JsonElement {
        val answer = client.form("/api", *params, "output" to "json", "apikey" to apiKey)
        if (answer["status"].bool() == false) error(answer["error"].str() ?: "SABnzbd refused it")
        return answer
    }

    private companion object {
        const val SECRET = "SABnzbd:usenet:password"
    }
}
