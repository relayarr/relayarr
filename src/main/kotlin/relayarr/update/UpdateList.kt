package relayarr.update

import kotlinx.serialization.Serializable

/**
 * Relayarr's update list: `relayarr.json`, published with each release (`.github/workflows/release.yml`), naming that
 * release and its signed app bundle for the launcher ([linux], which Windows' launcher takes too): its [Bundle.path] on
 * github.com, size, sha256, signature and the oldest runtime it runs on, the image's and Windows'. The shape of
 * Couchdog's own list (`PublishedReleasesDto`).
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
    )
}
