package app.couchdog.launcher

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * The launcher on Windows (docs/app-updates.md, "The launcher on Windows"): `java -jar couchdog-launcher.jar
 * <the app's command>`, with the settings below in its environment. Couchdog's service (couchdog-service.xml) runs it.
 *
 * Settings, as the shell launcher's, but for these:
 * - the app's command is the launcher's own arguments (not `LAUNCHER_COMMAND`), run in the version's folder;
 * - `LAUNCHER_HEALTH_URL` (not `LAUNCHER_HEALTH_CHECK`): healthy once a GET of it answers 2xx within 5 seconds.
 *   `${NAME:-default}` in it is the environment's NAME, else `LAUNCHER_ENV_FILE`'s (`NAME=value` lines: the settings
 *   file the app itself reads, where the port may be set), else the default. With `LAUNCHER_HEALTH_CODE_FIELD`
 *   (Couchdog's: `versionCode`), a version on trial is healthy only once the answer names its own code in that JSON
 *   field, so another program answering on the port (a server left from before, a second install) never proves it;
 * - `LAUNCHER_RUN` defaults to `run` in `LAUNCHER_HOME`;
 * - `LAUNCHER_RUNTIME_KEY`: the `bundle.info` key naming the runtime a bundle needs here (default `minRuntime`).
 */
fun main(args: Array<String>) {
    val env = System.getenv()
    val launcher = try {
        launcher(env, args.toList())
    } catch (e: IllegalArgumentException) {
        System.err.println("app-launcher: ${e.message}")
        exitProcess(2)
    }
    // Ctrl+C, or the service stopping: nothing more is started, and the app is asked to stop and waited for.
    Runtime.getRuntime().addShutdownHook(Thread(launcher::stop, "app-launcher-stop"))
    // On Windows, the service wrapper that started it gone (crashed, ended at once) is a stop too: a launcher left
    // behind would keep running its app with nothing to stop it, and hold the lock against the service's next start.
    if (System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)) {
        ProcessHandle.current().parent().ifPresent { wrapper ->
            wrapper.onExit().thenRun {
                System.err.println("app-launcher: the program that started it (process ${wrapper.pid()}) has ended: stopping")
                exitProcess(Launcher.STOPPED)
            }
        }
    }
    exitProcess(launcher.run())
}

fun launcher(env: Map<String, String>, command: List<String>): Launcher {
    fun needed(name: String) = env[name]?.trim()?.takeIf { it.isNotEmpty() } ?: throw IllegalArgumentException("$name isn't set")
    require(command.isNotEmpty()) { "no command to start the app with: pass it after the jar" }
    val home = Paths.get(needed("LAUNCHER_HOME"))
    val settings = Settings(
        app = needed("LAUNCHER_APP"),
        home = home,
        run = env["LAUNCHER_RUN"]?.trim()?.takeIf { it.isNotEmpty() }?.let { Paths.get(it) } ?: home.resolve("run"),
        bundled = Paths.get(needed("LAUNCHER_BUNDLED")),
        healthTimeoutSeconds = env["LAUNCHER_HEALTH_TIMEOUT"]?.trim()?.toLongOrNull() ?: 180,
        runtime = env["LAUNCHER_RUNTIME"]?.trim()?.toIntOrNull() ?: 0,
        runtimeKey = env["LAUNCHER_RUNTIME_KEY"]?.trim()?.takeIf { it.isNotEmpty() } ?: "minRuntime",
    )
    val keyFile = Paths.get(needed("LAUNCHER_PUBLIC_KEY"))
    val key = try {
        Bundles.publicKey(Files.readString(keyFile))
    } catch (e: Exception) {
        // Nothing kept can be checked, so only what it was installed with runs; nothing kept is removed for it.
        System.err.println("app-launcher: can't read the key in $keyFile (${e.message}): running what it was installed with")
        null
    }
    val url = needed("LAUNCHER_HEALTH_URL")
    val envFile = env["LAUNCHER_ENV_FILE"]?.trim()?.takeIf { it.isNotEmpty() }?.let { Paths.get(it) }
    return Launcher(
        settings,
        Bundles(settings.app, key, settings.runtime, settings.runtimeKey),
        Processes(command),
        UrlHealth(env["LAUNCHER_HEALTH_CODE_FIELD"]?.trim()?.takeIf { it.isNotEmpty() }) {
            expand(url, env, envFile?.let(::readEnvFile).orEmpty())
        },
    )
}

/**
 * Starts the app with [command], in the version's folder, its output the launcher's. Its standard input is a pipe from
 * the launcher, which the launcher closes to ask it to stop (`LAUNCHER_STOP=stdin`, below), and which closes by itself
 * if the launcher ends any other way: an app that stops cleanly when its input ends never outlives its launcher.
 */
class Processes(private val command: List<String>, private val stopWithin: Long = STOP_WITHIN) : Apps {
    override fun start(dir: Path, env: Map<String, String>): RunningApp {
        val builder = ProcessBuilder(command).directory(dir.toFile())
            .redirectInput(ProcessBuilder.Redirect.PIPE)
            .redirectOutput(ProcessBuilder.Redirect.INHERIT)
            .redirectError(ProcessBuilder.Redirect.INHERIT)
        builder.environment().putAll(env + ("LAUNCHER_STOP" to "stdin"))
        return Running(builder.start(), stopWithin)
    }

    private class Running(private val process: Process, private val stopWithin: Long) : RunningApp {
        override val alive get() = process.isAlive
        override fun await(): Int = process.waitFor()
        override fun await(millis: Long): Boolean = process.waitFor(millis, TimeUnit.MILLISECONDS)

        override fun end() {
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
        }

        /**
         * Asks the app to stop and waits for it, so the launcher never ends before its app. On Windows, by closing its
         * input (Java can only end another program there at once, which would lose what it was saving), whatever the
         * service wrapper does with Ctrl+C; elsewhere, a TERM too. Ended at once only if it hasn't stopped in
         * [stopWithin] milliseconds, inside the service's own timeout.
         */
        override fun passStop() {
            runCatching { process.outputStream.close() }
            if (!WINDOWS) process.destroy()
            if (!process.waitFor(stopWithin, TimeUnit.MILLISECONDS)) end()
        }
    }

    companion object {
        private val WINDOWS = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

        /** Under WinSW's 30 s stop timeout (couchdog-service.xml), so the launcher is the one to end a stuck app. */
        const val STOP_WITHIN = 25_000L
    }
}

/**
 * Healthy once a GET of [url] answers 2xx, within 5 seconds; with [codeField], only once the answer's JSON names the
 * version code being checked in that field (`"versionCode":761`), so only the version on trial itself can prove it.
 */
class UrlHealth(private val codeField: String? = null, private val url: () -> String) : HealthCheck {
    override fun healthy(dir: Path, code: Int?): Boolean = try {
        val connection = URI(url()).toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = TIMEOUT
        connection.readTimeout = TIMEOUT
        try {
            connection.responseCode in 200..299 && (codeField == null || code == null || answersAs(connection, code))
        } finally {
            connection.disconnect()
        }
    } catch (e: IOException) {
        false
    } catch (e: IllegalArgumentException) {
        false
    }

    private fun answersAs(connection: HttpURLConnection, code: Int): Boolean {
        val body = connection.inputStream.use { String(it.readNBytes(MAX_BODY), Charsets.UTF_8) }
        val said = Regex("\"${Regex.escape(codeField!!)}\"\\s*:\\s*(\\d+)").find(body)?.groupValues?.get(1)
        return said == code.toString()
    }

    private companion object {
        const val TIMEOUT = 5_000
        const val MAX_BODY = 64 * 1024
    }
}

/** [text] with each `${NAME:-default}` (or `${NAME}`) as [env] says, else [file], else its default. */
fun expand(text: String, env: Map<String, String>, file: Map<String, String>): String =
    Regex("""\$\{([A-Za-z_][A-Za-z0-9_]*)(?::-([^}]*))?}""").replace(text) { match ->
        val name = match.groupValues[1]
        env[name]?.takeIf { it.isNotBlank() } ?: file[name]?.takeIf { it.isNotBlank() } ?: match.groupValues[2]
    }

/**
 * A settings file's `NAME=value` lines, read as Couchdog's server reads its `couchdog.env` (`Config.parseSettings`): a
 * byte order mark (Notepad's "UTF-8 with BOM", PowerShell 5.1's UTF8) taken off, comments and blank lines skipped, one
 * pair of matching quotes taken off. Empty when it can't be read.
 */
fun readEnvFile(file: Path): Map<String, String> = try {
    Files.readAllLines(file).mapNotNull { line ->
        val trimmed = line.trim().removePrefix("﻿")
        if (trimmed.isEmpty() || trimmed.startsWith("#") || '=' !in trimmed) return@mapNotNull null
        val value = trimmed.substringAfter('=').trim()
        val unquoted = if (value.length >= 2 && value.first() == value.last() && value.first() in "\"'") value.substring(1, value.length - 1) else value
        trimmed.substringBefore('=').trim() to unquoted
    }.toMap()
} catch (e: IOException) {
    emptyMap()
}
