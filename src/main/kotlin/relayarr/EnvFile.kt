package relayarr

import java.nio.file.Files
import java.nio.file.Path

/**
 * `relayarr.env` in Relayarr's data folder (or at `RELAYARR_ENV_FILE`): settings as `KEY=value` lines, for where there's
 * no compose file to give them (Windows' Setup writes what it found there, as `install.sh` writes `.env`). Lines that
 * are blank or start with `#` are skipped, and a byte order mark. Windows' launcher reads it too, for the port its
 * health check asks (app-launcher.jar's `LAUNCHER_ENV_FILE`), the same way. The process's own environment wins over
 * the file.
 */
object EnvFile {
    fun withFile(env: Map<String, String>): Map<String, String> {
        val file = env["RELAYARR_ENV_FILE"]?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
            ?: Config(env).data.resolve("relayarr.env")
        return read(file) + env
    }

    fun read(file: Path): Map<String, String> {
        if (!Files.isRegularFile(file)) return emptyMap()
        // A byte order mark (Notepad's "UTF-8 with BOM", PowerShell 5.1's UTF8) is no part of the first key.
        return Files.readAllLines(file).map { it.trim().removePrefix("\uFEFF") }.filter { it.isNotEmpty() && !it.startsWith("#") && '=' in it }
            .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim().removeSurrounding("\"") }
    }
}
