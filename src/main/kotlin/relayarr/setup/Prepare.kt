package relayarr.setup

import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions

/**
 * What's done before the apps start, by Relayarr as their user: the library's folders on its one disk, so imports are hardlinks, owned by the apps' user; and
 * SABnzbd's `sabnzbd.ini` ([SabnzbdFile]), as SABnzbd has no environment to set it by. Only for apps that are
 * Relayarr's own. The file is written in full when it isn't there yet; after that, as [record] has it, a setting is
 * written only when it never was, when Relayarr's value for it changed, or, when a repair asked for it, when it's one
 * Relayarr needs: what the household changed in it otherwise stays, as everything else in it does.
 */
class Prepare(
    /** The media folder as mounted here, and where it is in the apps ([appMedia], their `/data`). */
    private val media: Path,
    private val appMedia: String,
    /** The apps' folders, in the apps. */
    private val folders: List<String>,
    private val sabnzbdConfig: Path?,
    private val sabnzbd: SabnzbdFile?,
    /** The apps' user and group; null where they're whoever runs Relayarr (a Mac). */
    private val uid: Int?,
    private val gid: Int?,
    private val record: SetUpRecord? = null,
) {
    fun run() {
        for (folder in folders) {
            // Each folder relative to the apps' library folder ([appMedia]), made the same way under its mount ([media]):
            // `/data/tv` in the container, `C:\Media	v` on Windows (where the two are the same folder).
            val relative = runCatching { java.nio.file.Paths.get(appMedia).relativize(java.nio.file.Paths.get(folder)) }.getOrNull()
            require(relative != null && !relative.startsWith("..") && relative.toString().isNotEmpty()) { "$folder isn't in $appMedia, the media folder" }
            var path = media
            var inApps = java.nio.file.Paths.get(appMedia)
            for (part in relative) {
                path = path.resolve(part.toString())
                inApps = inApps.resolve(part.toString())
                // A link where a folder goes is left as it is (it may be the household's own layout), never followed.
                if (Files.isSymbolicLink(path)) break
                if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    Files.createDirectories(path)
                    own(path)
                    log.info("Made {}", inApps)
                }
            }
        }
        if (sabnzbdConfig != null && sabnzbd != null) {
            Files.createDirectories(sabnzbdConfig)
            val file = sabnzbdConfig.resolve("sabnzbd.ini")
            val before = if (Files.exists(file)) Files.readString(file) else ""
            val repairing = record?.takeRepair(APP) == true
            val ini = sabnzbd.applyTo(SabnzbdIni(before)) { setting ->
                before.isEmpty() || record == null || record.state(APP, setting.key, setting.value) != SetUpRecord.State.SET_UP ||
                    (repairing && setting.said != null)
            }
            val after = ini.toString()
            if (after != before) {
                // Written in a folder SABnzbd can write to: a file of its own, made new (never through a link
                // left there), readable by its owner alone (it holds the keys, and later the provider's password).
                val temp = sabnzbdConfig.resolve("sabnzbd.ini.relayarr")
                Files.deleteIfExists(temp)
                val ownerOnly = runCatching { PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")) }.getOrNull()
                if (ownerOnly == null || runCatching { Files.createFile(temp, ownerOnly) }.isFailure) Files.createFile(temp)
                Files.writeString(temp, after, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)
                own(temp)
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
                log.info("{} SABnzbd's settings in {}", if (before.isEmpty()) "Wrote" else "Set", file)
            }
            record?.record(APP, sabnzbd.settings.filter { it.matches(ini) }.associate { it.key to it.value })
        }
    }

    private var saidCantOwn = false

    /**
     * Gives [path] (itself, never a link's target) to the apps' user, where the file system has owners. Said once when
     * it can't (a mount without owners, NFS with root squashed): the apps then may not be able to write there.
     */
    private fun own(path: Path) {
        if (uid == null || gid == null) return
        try {
            Files.setAttribute(path, "unix:uid", uid, LinkOption.NOFOLLOW_LINKS)
            Files.setAttribute(path, "unix:gid", gid, LinkOption.NOFOLLOW_LINKS)
        } catch (e: UnsupportedOperationException) {
            // No owners here at all (a machine that isn't Linux): nothing to give.
        } catch (e: Exception) {
            if (!saidCantOwn) log.warn("Couldn't give {} to {}:{} ({}): the apps may not be able to write there", path, uid, gid, e.message)
            saidCantOwn = true
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(Prepare::class.java)

        /** SABnzbd's name in the record, as its recipe's ([SabnzbdRecipe.app]). */
        const val APP = "SABnzbd"
    }
}
