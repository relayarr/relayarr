# What Relayarr runs, and their licences

Relayarr fetches upstream's own release builds of the apps it runs itself, as they ship them, checked against the
sha256 it pins (`src/main/resources/apps.json`), into its data folder (`apps/<app>-<version>/`), where each one's own
licence file sits beside it. Relayarr distributes none of their code: each is downloaded from its project's own
release. Each app's source for the exact version is at its tag.

| App | Release fetched | Its licence (in its folder) | Its source |
|---|---|---|---|
| Sonarr 4.0.20.3014 | `Sonarr.main.4.0.20.3014.linux-<x64/arm64>.tar.gz` | GPL-3.0 (`Sonarr/LICENSE.md`) | https://github.com/Sonarr/Sonarr/tree/v4.0.20.3014 |
| Radarr 7.0.3.10918 | `Radarr.master.7.0.3.10918.linux-core-<x64/arm64>.tar.gz` | GPL-3.0 (`Radarr/LICENSE`) | https://github.com/Radarr/Radarr/tree/v7.0.3.10918 |
| Prowlarr 3.1.0.5799 | `Prowlarr.master.3.1.0.5799.linux-core-<x64/arm64>.tar.gz` | GPL-3.0 (`Prowlarr/LICENSE`) | https://github.com/Prowlarr/Prowlarr/tree/v3.1.0.5799 |
| SABnzbd 5.1.3 | `SABnzbd-5.1.3-src.tar.gz` | GPL-2.0-or-later (`SABnzbd-5.1.3/LICENSE.txt`) | https://github.com/sabnzbd/sabnzbd/tree/5.1.3 |
| On Windows, the same versions' Windows builds | `Sonarr.main.4.0.20.3014.win-x64.zip`, `Radarr.master.7.0.3.10918.windows-core-x64.zip`, `Prowlarr.master.3.1.0.5799.windows-core-x64.zip`, and SABnzbd's source as on Linux | as above | as above |
| On Windows, for SABnzbd's source | Python 3.14.6's embeddable package (`python-3.14.6-embed-amd64.zip`, https://www.python.org/ftp/python/3.14.6/); SABnzbd's requirements as PyPI's own binary wheels, each pinned in `src/main/resources/sabnzbd/windows-5.1.3.lock`, and sgmllib3k's one file from its sdist; and `win/` (par2, UnRAR, 7-Zip) from `SABnzbd-5.1.3-win64-bin.zip` | Python: PSF-2.0 (`LICENSE.txt` in its folder); each wheel under its own licence (MIT, BSD, Apache-2.0, LGPL, PSF, MPL-2.0 or PSF-based, in its `.dist-info`); par2: GPL-2.0; UnRAR: RARLAB's freeware licence; 7-Zip: LGPL-2.1 with the unRAR restriction | https://github.com/python/cpython/tree/v3.14.6; each wheel's project on PyPI; SABnzbd's at its tag |
| On a Mac, the same versions' Mac builds | `Sonarr.main.4.0.20.3014.osx-arm64.tar.gz`, `Radarr.master.7.0.3.10918.osx-core-arm64.tar.gz`, `Prowlarr.master.3.1.0.5799.osx-core-arm64.tar.gz`, and SABnzbd's source as on Linux | as above | as above |
| On a Mac, for SABnzbd's source | Python 3.14.11 (`cpython-3.14.11+20261215-aarch64-apple-darwin-install_only_stripped.tar.gz`, https://github.com/astral-sh/python-build-standalone); SABnzbd's requirements as PyPI's own wheels, each pinned in `src/main/resources/sabnzbd/macos-5.1.3.lock`, and sgmllib3k's one file from its sdist; and par2, UnRAR and 7-Zip from `macos/` in SABnzbd's repository at its tag | Python: PSF-2.0, and its libraries' own; each wheel under its own licence (in its `.dist-info`); par2: GPL-2.0; UnRAR: RARLAB's freeware licence (`license.txt` beside it); 7-Zip: LGPL-2.1 with the unRAR restriction (`License.txt` beside it) | https://github.com/python/cpython/tree/v3.14.11; each wheel's project on PyPI; SABnzbd's at its tag |
| unrar 7.30 (RARLAB), beside SABnzbd | `rarlinux-x64-730.tar.gz` from https://www.rarlab.com/rar/ (linux-x64 only) | RARLAB's own licence: the unRAR utility is freeware (`rar/license.txt`) | not open source |

Each is its current stable release. GPL-3.0's text is `LICENSE` in this repository.

unrar is fetched from RARLAB as RARLAB ships it, under its own licence, and only `unrar` is used (put first on
SABnzbd's PATH); the archive's trial `rar` is left unused. RARLAB builds no current Linux unrar for ARM, so on arm64
SABnzbd unpacks RAR with 7-Zip instead.

Relayarr's image (`Dockerfile`) is built on Eclipse Temurin's Java runtime (`docker.io/library/eclipse-temurin:21-jre`,
on Ubuntu; GPL-2.0 with the Classpath Exception: https://github.com/adoptium/temurin-build), with Ubuntu's own packages
of what the apps need to run: Python 3, ICU and SQLite (for Sonarr, Radarr and Prowlarr), par2 and 7-Zip (for
SABnzbd), and tini (the container's first process, MIT), each under its own licence. SABnzbd's Python requirements, as its `requirements.txt` for that version names
them, are installed from PyPI into the image, each under its own licence (MIT, BSD, Apache-2.0, LGPL or PSF). Nothing RAR-related is in the image: unrar is fetched,
as above.

On Windows, Setup (`Relayarr-Setup-<version>.exe`, made with Inno Setup, whose own licence lets it be used to make
installers of any software) installs, beside Relayarr's jar, a Java runtime made with `jlink` from Eclipse Temurin's
JDK (GPL-2.0 with the Classpath Exception) and WinSW 2.12.0 (https://github.com/winsw/winsw, MIT,
`licenses\WinSW.txt`), which runs Relayarr as a Windows service. Each is unchanged. The launcher the service runs
(`relaunch.jar`) is relaunch's (https://github.com/couchdog-tv/relaunch, MIT, `licenses\relaunch.txt`), its release
unchanged, with Kotlin's standard library (Apache-2.0) in its jar. The image's launcher, `relaunch.sh`, is the same
release's, unchanged (MIT, the same licence).

On a Mac, the package (`relayarr-mac-arm64-<version>.tar.gz`) has, beside Relayarr's jar, `Relayarr.app`: that same
`relaunch.jar` (`licenses/relaunch.txt`) on a Java runtime made with `jlink` from Eclipse Temurin's JDK (GPL-2.0 with the
Classpath Exception), started by `jpackage`'s own launcher from the same JDK.

The libraries in the adapter's own jar:

| Library | Licence |
|---|---|
| Kotlin's standard library, kotlinx.coroutines, kotlinx.serialization | Apache-2.0 |
| Ktor, and Netty under it | Apache-2.0 |
| OkHttp, and Okio under it | Apache-2.0 |
| SLF4J | MIT |
| FlatLaf (the Reset password window's look, on Windows) | Apache-2.0 |
| JNA (on Windows, the Job object that ends the apps with Relayarr) | offered under Apache-2.0 or LGPL-2.1; used here under Apache-2.0 |
| Logback | offered under EPL-1.0 or LGPL-2.1; used here under LGPL-2.1, as EPL-1.0 isn't compatible with GPL-3.0 |

Each of these is compatible with GPL-3.0 as used.
