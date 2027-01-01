package relayarr.update

import kotlinx.serialization.Serializable

/**
 * Relayarr's update list: `relayarr.json`, published with each release (`.github/workflows/release.yml`), naming that
 * release and its signed app bundle for the launcher ([linux], which Windows' and a Mac's launchers take too): its [Bundle.path] on
 * github.com, size, sha256, signature and the oldest runtime it runs on, the image's, Windows' and a Mac's. The shape of
 * Couchdog's own list (`PublishedReleasesDto`). Its `mac`, the package a Mac's installer fetches, is only that script's
 * (`mac/install-mac.sh`), as its `linuxInstall` is only the Linux one's (`linux/install-linux.sh`).
 */
@Serializable
data class UpdateList(
    val versionCode: Int,
    val versionName: String,
    /** Null: a release with no bundle for the launcher. */
    val linux: Bundle? = null,
) {
    @Serializable
    data class Bundle(
        val path: String,
        val size: Long,
        val sha256: String,
        val signature: String,
        val minRuntime: Int = 0,
        /**
         * The oldest Windows runtime (what Relayarr Setup installs) it runs on, its own number; null in a list from
         * before Windows updated itself, taken as needing a newer Setup.
         */
        val minWindowsRuntime: Int? = null,
        /** The same for a Mac's (what its installer puts there); null in a list from before Relayarr installed on one. */
        val minMacRuntime: Int? = null,
    )
}
