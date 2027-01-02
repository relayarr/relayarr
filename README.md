<p align="center"><img src="assets/relayarr-icon.png" alt="Relayarr" width="160"></p>

# Relayarr

Relayarr brings Sonarr, Radarr, Prowlarr and SABnzbd to an app that speaks the
[Couchdog source protocol](https://github.com/couchdog-tv/couchdog-source-protocol), an open protocol for anything that
brings movies and shows to a household. It works with [Couchdog](https://couchdog.tv), as one implementation of that
protocol.

It's two things:

- **Upstream's apps, unmodified.** Sonarr, Radarr, Prowlarr and SABnzbd: Relayarr fetches upstream's own release
  builds (pinned with their sha256 in `src/main/resources/apps.json`, never rebuilt or patched) and runs them itself,
  in its one container; or it uses the ones you already run. It reaches them only through what they already offer
  (their environment, SABnzbd's settings file, their APIs).
- **The adapter**, a small Kotlin program in this repository, which sets them up from outside and speaks
  the protocol over them: a show source (Sonarr) and a movie source (Radarr), each offered only when its app is there.

How it's installed and set up, and what's still to come: [`docs/setup.md`](docs/setup.md).

## Running it

**Windows 10 or 11:** [download Relayarr Setup](https://github.com/relayarr/relayarr/releases/latest/download/Relayarr-Setup.exe)
and open it. It asks where your movies, shows and downloads go, finds the apps you
already run, and gives you the address to open. Relayarr and its apps then run in the background while you're signed in to
the PC. After a restart they're off until you sign in, so Setup also says how to have Windows sign you in automatically.
Windows uses Setup, not Docker: Relayarr in Docker beside a Couchdog on Windows isn't supported, as a container can't name
a Windows folder to it.
What Setup does is in [How the Windows Setup works](#how-the-windows-setup-works).

Setup isn't signed yet, so Windows stops it the first time you open it, with a blue window that says **Windows protected your
PC**. To install Relayarr:

1. Click **More info**.
2. Click **Run anyway**.

<img src="assets/windows-warning.png" alt="Windows' blue window, twice: first with More info marked 1, then with Run anyway marked 2" width="720">

If your PC has Smart App Control turned on, Windows may not let you install Relayarr yet.

**Mac** with Apple silicon (M1 or newer) and macOS 15 or newer: see [Installing it on a Mac](#installing-it-on-a-mac).

**Linux**, with [Docker](https://docs.docker.com/engine/install/) or Podman, and Compose. Paste this into a terminal:

```sh
curl -fsSL https://github.com/relayarr/relayarr/releases/latest/download/install-linux.sh | sh
```

It asks where your movies, shows and downloads go, and for your password only if Docker needs it. Relayarr's settings are
then in `~/relayarr/.env`; for changes to its compose file, add a `compose.override.yaml` there. A Couchdog on the same
computer, on its usual port, can pair with it as it is. Running the command again updates Relayarr and keeps its
settings. With `| sh -s -- link` at the end it shows the page's address again, with `| sh -s -- reset-password` it sets a
new password, and with `| sh -s -- uninstall` it removes Relayarr and keeps your data.

Or, in a copy of this repository: `./install.sh`. Everything below works for both; `docker compose` commands are run in
the folder Relayarr is in.

The installer only installs Relayarr. It looks for Sonarr, Radarr, Prowlarr and SABnzbd already running (in
containers, or installed on this machine at their usual ports and folders), reads each one's API key from its own
config where it can, records what it found in `.env`, starts Relayarr and prints the address to open. It downloads no
apps. (By hand instead: `cp .env.example .env`, set `MEDIA_DIR`, then `docker compose up -d`.)

The installer suggests a folder for your library that Couchdog finds by itself on this machine (`/srv/media`, or
`/mnt/media` or `/media/media` where one is already there), and, when none of your own apps were found (the apps
Relayarr runs itself see your library as `/data`) and Couchdog isn't in a container, writes what Relayarr needs to
tell Couchdog where that is on this machine. A mapping you set by hand is left alone. For a setup done by hand,
`RELAYARR_PATHS` is the override for that (see below).

Movies and shows can be on different drives. Downloads go in a folder of their own beside your movies, so finishing one is
only a move; shows on another drive are copied there. In `.env`, `MEDIA_DIR` is the folder your movies folder is in, and
`TV_DIR` and `DOWNLOADS_DIR` are only for what isn't in it: the container has them as `/data`, `/tv` and `/downloads`.

To change a folder, change `MEDIA_DIR` or `TV_DIR`, and the same folder in `RELAYARR_PATHS`, then run `docker compose up -d`
(or `podman compose up -d`) in the folder `.env` is in. Nothing is moved.

Then, in the browser:

1. **Create your sign-in**, from the link the installer prints: it carries a one-time setup code, so no one else on
   your network can make it first. Relayarr logs the same link at start until the sign-in exists
   (`docker compose logs relayarr`); opened without the code, the page asks for it.
2. **Apps.** Four apps find and download your movies and shows: Sonarr, Radarr, Prowlarr and SABnzbd. With none of them on
   this computer, Relayarr installs them all. Otherwise, for each app, choose **I have one** (already chosen where the
   installer found it, with its address and API key, and tested as you continue) or **Install it**. It can be changed any
   time from the home page.
3. **Usenet.** You need two accounts on other websites, and they usually cost money. A Usenet provider is where movies and
   shows download from. An indexer is how Relayarr finds them. Each has its own Test button. **Skip for now** skips this
   step. Relayarr can't download anything until you add a provider and an indexer. If you switch from your own SABnzbd or
   Prowlarr to Relayarr's, it offers to copy their provider and indexers, and you enter their passwords and API keys again.
4. **Couchdog.** The pairing code. In Couchdog, go to **You › This Couchdog › Sources**, choose **Add a source**, then Relayarr,
   and enter it. While you're still setting Couchdog up, enter it on its **Add content sources** page. Where Couchdog is on
   the same computer, **Open Couchdog** opens that page. The code changes every 10 minutes and once used; it's
   in the log too (`docker compose logs relayarr`). Relayarr's handshake tells Couchdog where it is (this page,
   `/connect`), so Couchdog can link to it while you pair.
5. **Quick settings**, then **Done**: the home page, with each app, Couchdog, the same settings and Relayarr's own.

A saved key or password is never shown again, and is kept, when its box is left blank, only for the address it was
saved with: change an app's or indexer's address (or the provider's server) and give its key again.

Forgot the password? On the machine Relayarr runs on: `docker compose exec relayarr relayarr reset-password`, or on
Windows, Start › Relayarr › Reset password, or on a Mac, as in [Installing it on a Mac](#installing-it-on-a-mac). Everyone signed
in is signed out.

An app chosen as **Install it** is fetched as you continue, once (Sonarr, Radarr and Prowlarr about 100 MB each; SABnzbd
5 MB, or with the Python it runs on about 60 MB on Windows and a Mac). SABnzbd unpacks RAR files with unrar where there's one for
it (RARLAB's on linux-x64, its own on a Mac), else with 7-Zip. Each download is checked against the sha256 it pins and
the tree hash of what it unpacks, its progress shown on the page. Then Relayarr runs it: started and stopped with it, started again after a crash, its output kept in its data folder
(`/relayarr/<app>/relayarr-run.log`, rotated at 10 MB with one older copy). Their pages listen in its container alone,
and open through Relayarr's page ([Opening the apps](#opening-the-apps)).

What each app runs from is read-only, and is checked against its pinned tree hash again before every start: one that
has changed isn't started, and is fetched afresh (its sources' health says so meanwhile). When a new Relayarr pins a
newer version, the version before goes on running while the new one is fetched, and the app is restarted into the
new one once it's fetched and checked. Relayarr keeps the highest version run on each app's data
(`/relayarr/<app>/relayarr-version`), and never starts an older one on it: an older Relayarr says so in its sources'
health instead.

The apps it runs get API keys it makes and keeps (`/relayarr/apps/keys.json`), given to each before its first start
(their environment wins over their own `config.xml`), and each requires signing in to its own page, from every
address: as `relayarr`, with a password Relayarr makes and keeps there too, owner-only and never logged.

Mixing them works too: your own Sonarr with Relayarr's SABnzbd, say. An app Relayarr runs that one of yours must reach
(SABnzbd and Prowlarr for your Sonarr or Radarr; Sonarr and Radarr for your Prowlarr) then also listens on the
container's own network, never published, its sign-in and API key guarding it; your apps are given it at `relayarr` (the compose
service's name; `RELAYARR_ADDRESS` to change it), so put your apps' containers on the same network. Your Sonarr and
Radarr reach Relayarr's webhooks there too, unless `RELAYARR_HOOKS_URL` says otherwise.

Relayarr and the apps run as `PUID`:`PGID` (1000 by default): the container starts as root only to give `/relayarr` to
them, then runs as them.

## Installing it on a Mac

You need a Mac with Apple silicon (M1 or newer) and macOS 15 or newer.

1. Open **Terminal**: press Command and Space together, type `Terminal`, and press Return.
2. Copy this line, paste it into Terminal, and press Return:

   ```sh
   curl -fsSL https://github.com/relayarr/relayarr/releases/latest/download/install-mac.sh | sh
   ```

   It never asks for your password.
3. Choose a folder for your movies, one for your TV shows, and one for downloads until they're finished. Press Return to use
   the one it suggests, or drag another from Finder into Terminal and press Return. They can be on different drives. What's
   already there stays as it is.
4. Your Mac may ask a question or two. Click **Allow** so Couchdog can find Relayarr and connect to it. If you chose a
   folder on another drive, allow that too.
5. Terminal says **Relayarr is running** and shows an address. Press Return, and your browser opens it.
6. In your browser, make a username and password, then choose which apps Relayarr installs for you. If you already run
   Sonarr, Radarr, Prowlarr or SABnzbd on this Mac, Relayarr offers to use them.
7. Add your Usenet accounts. A Usenet provider is where movies and shows download from, and an indexer is how Relayarr finds
   them. They usually cost money. You can choose **Skip for now** and add them later.
8. The **Couchdog** step shows a **pairing code**. In Couchdog, go to **You › This Couchdog › Sources**, choose
   **Add a source**, then Relayarr, and enter that code. While you're still setting Couchdog up, enter it on its **Add content
   sources** page. It changes every 10 minutes:
   the page always shows the current one.

To open Relayarr later, go to `http://localhost:8789` on that Mac.

**Already have Sonarr, Radarr, Prowlarr or SABnzbd?** If you let Relayarr install its own, yours and their settings stay as they
are. macOS keeps the apps Relayarr installs out of other apps' settings.

**To change a folder**, paste this into Terminal. It opens Relayarr's settings:

```sh
open -e "$HOME/Library/Application Support/Relayarr/relayarr.env"
```

On the line that starts with `RELAYARR_MOVIES_FOLDER=`, `RELAYARR_TV_FOLDER=` or `RELAYARR_DOWNLOADS_FOLDER=`, replace the
folder with the one you want, as a whole path such as `/Volumes/My Drive/Movies`. (Installed before there were three, it has
one line, `RELAYARR_MEDIA=`, for the folder they're all in.) Save, then run the install command again. Your movies and shows stay in the old folder: move them
yourself in Finder.

**After a restart**, Relayarr starts when you sign in to the Mac. To have it start with nobody there, turn on automatic
login: in **System Settings › Users & Groups**, next to **Automatically log in as**, choose your name. Anyone who can get to
the Mac can then use it without your password. A Mac with FileVault on can't do this, so sign in after each restart.
Relayarr keeps the Mac awake while it's plugged in. The screen still turns off.

**Updates** install automatically. Running the same command again also updates Relayarr, and keeps your settings.

**Forgot Relayarr's password?** Paste this into Terminal:

```sh
curl -fsSL https://github.com/relayarr/relayarr/releases/latest/download/install-mac.sh | sh -s -- reset-password
```

**To uninstall Relayarr**, paste this into Terminal. Your movies, shows and settings are kept:

```sh
curl -fsSL https://github.com/relayarr/relayarr/releases/latest/download/install-mac.sh | sh -s -- uninstall
```

To delete its settings and its apps' data too, add ` --data` to the end. Your movies and shows are still kept.

What it puts where, and how it runs, is in [docs/setup.md](docs/setup.md#on-a-mac).

## How the Windows Setup works

Setup (`Relayarr-Setup.exe`, in each release; `windows/build-installer.ps1` builds it) installs Relayarr for the
person who opens it, in `%LOCALAPPDATA%\Programs\Relayarr`, with its data in `%LOCALAPPDATA%\Relayarr`. It runs as them,
with no window, from when they sign in until they sign out, and starts again if it ends. Its icon in the system tray opens it,
and stops, starts or restarts it. If you stop it there, it stays stopped until you start it or next sign in to Windows. It isn't a Windows service, and
only one person's Relayarr runs on a PC.

Setup asks Windows for an administrator's permission once, to let other devices reach Relayarr through Windows Firewall. Just
before, it says why, and that Windows will name it "Network Command Shell". The
rule is for Relayarr's own Java alone, on every kind of network: Windows calls a home network Public unless someone changes
that, and other devices couldn't find Relayarr there otherwise. Other devices can see
that Relayarr is here and its version. Anything else needs a sign-in or a pairing.
Without the permission it works on that PC alone.

Its pages:

- **Movies and TV folders**, and where downloads go until they're finished: on any drives, downloads beside the movies unless
  you change it. One can't be inside another. An update leaves the folders you have as they are. A folder Setup makes is yours to change and the PC's other users' to read. One that's already there keeps its own
  permissions. On a whole drive, Relayarr uses a folder it makes there. A network share is, if your account can change it: a folder on
  a mapped drive is kept as the share's own address. Where an older Couchdog runs on the PC as a Windows service, it's let in
  too, as it reads and changes the same folder.
- **Ready to install**, with the apps it found on the PC: Sonarr, Radarr, Prowlarr and SABnzbd, by their Windows services,
  their config in `C:\ProgramData` or your profile, and their usual ports. It reads each one's key from its own config, and
  records what it found in `relayarr.env` in the data folder.
- The last, with the address to open and the setup code Relayarr made in it. Its one button opens Relayarr. Closing the
  window opens nothing.

Setup downloads no apps. One chosen as **Install it** is upstream's own Windows build, fetched by Relayarr and run as its
child, as on Linux. SABnzbd is its source, as on Linux, on python.org's embeddable Python with its requirements as pinned
wheels from PyPI, and par2, UnRAR and 7-Zip from its Windows release. They keep everything in Relayarr's data folder and
never read or change the settings of apps you installed yourself. One whose port another program on the PC has isn't started,
and its card says so. If Relayarr's process ends without stopping them, Windows ends them with it.

The Start menu has **Relayarr › Open**, **Restart**, **Show log** and **Reset password**. Uninstalling keeps the data and the
library, and its last words say where the data is.

### Another port

Relayarr's page is on port 8789, and Couchdog connects on port 8790. Relayarr can't start without them, and never moves them
by itself, as Couchdog looks for it there. If another program has one, Setup says which. Close that program, then choose
**Try again**. If Windows itself is holding the port, restart the PC. Relayarr starts by itself once the port is free.

To give Relayarr other ports:

1. Press Windows+R, paste `notepad %LOCALAPPDATA%\Relayarr\relayarr.env`, then press Enter.
2. Add two lines at the end, with any ports nothing else uses:

   ```
   RELAYARR_PORT=8820
   RELAYARR_HTTPS_PORT=8821
   ```
3. Save the file. In the Start menu, choose **Relayarr › Restart**.
4. If Couchdog was connected to Relayarr, connect it again at the new address, which Relayarr's Connect page shows.

Leave out 8785 to 8788, 8810 and 8811, which Couchdog and its other connectors use.

The pages of Sonarr, Radarr, Prowlarr and SABnzbd, opened from Relayarr's page, use ports 8791 to 8798. Where another program
has one, Relayarr uses others automatically.

### If Relayarr is a Windows service on your PC

It was, up to version 0.1.27. Download the newest Setup and run it on that PC, signed in as whoever will use it. Setup moves
Relayarr to run as you, with its settings, apps, download history, library folder and pairing with Couchdog. The service
runs on until the new one answers, and if that can't be done, it stays as it was and Setup says why.

- The old data stays in `C:\ProgramData\Relayarr`, for administrators alone to open. When everything looks right, you can
  delete that folder. Setup and Relayarr's page say so too.
- If you've uninstalled the service already, its data is still there, and Setup brings it over too. If it can't, its last page
  says where the data is and what to do. Do that before you create an account in the new Relayarr.
- Relayarr and its apps then run only while you're signed in. Downloads wait until you are.
- A service goes on updating itself, but can't make this move by itself, as Windows needs an administrator's permission for
  it. Its page and Couchdog say to run Setup.
- If Couchdog is on the same PC, either can be moved first. Until Relayarr is moved, a Couchdog that runs as you can play
  from a library folder Relayarr's Setup made, but not change what's in it.

## Updating

In its container, Relayarr updates itself, the way Couchdog's own server does (the source protocol's §9, and
relaunch's README, "The app's side"). The image's entrypoint is [relaunch](https://github.com/couchdog-tv/relaunch), a small launcher
(`launcher/relaunch.sh`, its release unchanged), which runs the newest good version of Relayarr it has: the image's
own, or one Relayarr updated itself to.
Each release publishes a signed app bundle (Relayarr's jar and its `bundle.info`) and `relayarr.json`, which names it.

Updating is two steps, and only the second restarts anything:

1. **Getting it ready.** Relayarr downloads the newest release's bundle in the background, into `/relayarr/launcher`
   (a download that stops is picked up where it left off, even after a restart; a failure of the network is tried
   again, at most an hour later), then checks its size, sha256, signature and version and keeps it ready. A download
   that isn't what its release says isn't tried again until there's another release.
2. **Switching to it.** Relayarr checks the ready version once more (still the newest, and right for this image),
   hands it to the launcher and stops; the launcher checks it again, runs it, and goes back to the version before if
   it doesn't answer within 3 minutes. A version it went back from isn't tried again until a newer one is out.

What runs is only ever what Relayarr's key signed (its public half is `launcher/update-key.pem`, in the image) or the
image itself. While a new version hasn't yet started well, it moves no app's data to a newer build (a new Relayarr that
pins a newer Sonarr waits until then to start it), so going back always leaves the apps running.

**When**: once Relayarr is paired, Couchdog decides, through `GET` and `POST /couchdog/v1/update` with its token from
pairing. The first time Couchdog asks (at night, or when its owner taps Update now), Relayarr starts getting the new
version; when Couchdog asks again and it's ready, Relayarr switches to it. Until it's paired, Relayarr does both by
itself at night, between 3 and 6 in its `TZ`, while looking for new releases is on. A release that needs more of the
image than this one has (a newer runtime) isn't taken: Couchdog says to run the Linux command again, or in a copy of
this repository `git pull` and then `./install.sh`, which keeps its data and settings.

In a copy of this repository, the image is built from its folder with the version code of the release with the same
commits (`install.sh` counts them, as the release workflow counts main's; building by hand, pass it:
`RELAYARR_CODE=$(git rev-list --count HEAD) docker compose up -d --build`). So an image built from newer source than a
version Relayarr updated itself to runs instead of it, and one built from older source doesn't take Relayarr back. A
shallow clone can't be counted: its image runs only until Relayarr has updated itself.

**On Windows**, Relayarr updates itself the same way, from the same signed bundles. Setup installs the runtime:
Relayarr's own Java, the starter (`windows/starter`, which runs it as you), the launcher and the key bundles are checked
with, in `%LOCALAPPDATA%\Programs\Relayarr`, with the Relayarr it came with in `app\`. The starter runs the launcher
(`relaunch.jar`: relaunch's Windows launcher, its release unchanged), which runs the
newest good version, keeps the versions Relayarr updated itself to in `%LOCALAPPDATA%\Relayarr\launcher` (as their
signed bundles, checked again and unpacked afresh at every start), and goes back from one that doesn't answer
`/health` with its own version within 5 minutes. Signing out asks Relayarr to stop through its input and
waits for it, so the apps finish what they're writing. Setup is needed again only for a release that needs a newer
Windows runtime (`windows/runtime.txt`: its Java and exactly its modules), which Relayarr's page and Couchdog say;
running it keeps the data, the settings and the versions kept. A Setup that was cut off, by a power cut say, is
put right as Relayarr next starts (`windows/update.ps1`).

**On a Mac**, it's the same as on Windows: the same signed bundles, and the same launcher, in
`~/Library/Application Support/Relayarr`. What the installer puts there is the runtime (`mac/runtime.txt`, its own
number): a release that needs a newer one says, on Relayarr's page and in Couchdog, to run the install command again.

**Releasing** (for its maintainers): run the `release` workflow on `main`. It tests and builds the bundle as version
`0.1.<count of main's commits>`, builds Windows' Setup from that bundle's own jar on a Windows runner
(`windows/build-installer.ps1`, with Temurin of `windows/runtime.txt`'s Java and Inno Setup 7), the Mac's package on a
Mac one (`mac/build-package.sh`), and Linux's (`linux/build-package.sh`). Each is then tried: Setup on Windows PCs of
GitHub's side by side, one for each thing that can happen (`windows/install-test.ps1`): new, moved from the service, cut off
at every step of that; the Mac's installed, updated and uninstalled on each macOS GitHub has (`mac/install-test.sh`); and
Linux's with Docker and with Podman (`linux/install-test.sh`). It checks that each file is the one its own job built, signs
the bundle, Setup and both packages with the `RELAYARR_UPDATE_KEY` secret of the `release` environment (only `main` may use
it), checks the signatures against `launcher/update-key.pem`, and publishes as release `v0.1.<n>` the bundle,
`relayarr.json`, `Relayarr-Setup-0.1.<n>.exe` with its `.sha256` (and the same file as `Relayarr-Setup.exe`, so its address
never changes), the Mac's package and `install-mac.sh`, and Linux's and `install-linux.sh`. Run on another branch, it only
builds and tests them (the run's `build`, `windows`, `mac` and `linux` artifacts), and publishes nothing.

Nothing is published unless every job passes, for any system: each release has all three installs, as their commands and links
take the latest one. The Mac's test downloads about 400 MB of apps from GitHub, PyPI and their makers, so it can fail because
of them. When a job fails, nothing was released, and there's nothing to undo:

- If it's someone else's outage, or a passing fault, choose **Re-run failed jobs** on the run within 7 days (the artifacts are
  kept that long). Only the failed jobs and `release` run again, with the same build, signed as it was built.
- If it's Relayarr, fix it on `main` and run the workflow again: that's a new version.
- Later than 7 days, run the workflow again.

The oldest macOS Relayarr installs on is the oldest that test passes on, and that the apps' .NET supports. When GitHub drops a
macOS, raise it in `mac/install-mac.sh`, `mac/build-package.sh`, here and in `docs/setup.md`.

The launchers are a relaunch release, pinned: `launcher/relaunch.sh`
and `launcher/relaunch.SHA256SUMS` are its files unchanged (`WindowsLauncherTest` checks them against the release), and the
build downloads its `relaunch.jar` and checks it against those sums. A newer relaunch is taken by replacing both files
and the release and sum in `WindowsLauncherTest`; a new launcher is part of the runtime, so it reaches installs with a
new image or Setup. When Setup's Windows runtime gains something a release needs, raise
`LAUNCHER_RUNTIME` in `windows/relayarr.xml` and `runtime` in `windows/runtime.txt` together: each bundle says
it as `minWindowsRuntime`, and `./gradlew checkWindowsRuntime` fails a Relayarr that needs a module the runtime hasn't. A Mac's is the same, with
`mac/io.github.relayarr.relayarr.plist`, `mac/runtime.txt`, `minMacRuntime` and `checkMacRuntime`. When the image gains something a release's bundle needs, raise `LAUNCHER_RUNTIME` in the
`Dockerfile` and `minRuntime` in `build.gradle.kts` together; never remove from the image what an older bundle uses.

## How it sets the apps up

Relayarr looks at the apps on every start, and every few minutes. The apps it installed are its own, and it sets them
up; yours it only checks:

- **Its own** (the apps chosen as "Install it"). Before they first start, Relayarr
  makes the folders for movies, shows, downloads and deleted files, and writes SABnzbd's own settings
  into its `sabnzbd.ini` (its keys, its folders, the `tv` and `movies` categories, the names it's reached by, and
  nothing reachable from outside its machine without the key), changing nothing else in it. Then, through their APIs:
  - Sonarr and Radarr: their root folder; hardlinks; a recycle bin on the same drive, kept 7 days; Relayarr's two
    profiles: "Relayarr HD-1080p", which takes the best copy there is (1080p first, else 720p, else DVD or SD; never
    cinema copies, disc images, remuxes or 4K) and upgrades until WEB 1080p, and "Relayarr 4K", the same with 2160p
    first, upgrading until WEB 2160p; in both, only the title's original language and prefer smaller files (x265)
    (below); SABnzbd as their download client.
  - Prowlarr: Sonarr and Radarr as its applications, so the indexer you enter once reaches both; and your indexer.
  - SABnzbd: your Usenet provider; failed downloads removed by themselves; no speed limit.

  That's done once, the first time each app is set up. After that, Relayarr never changes by itself what you change
  in the apps: it only adds what it has never set up there before (something a newer Relayarr adds, say), and sets
  again what you change on its own page or in `.env` (a Usenet provider, an indexer, a key). It keeps a note of what
  it has set up, `setup.json` in its data folder; an install from before that note has its apps kept as they are, and
  only Relayarr's 4K profile is added. What Relayarr needs to work (the apps' links to each other, to SABnzbd and to
  Relayarr, their library folder, your indexers and Usenet provider, SABnzbd's keys, folders and categories, the
  apps' sign-in), when it's been changed or removed in an app, is said on Relayarr's page ("Radarr lost its link to
  SABnzbd.") and in its health, and the app's **Repair** puts back that alone. The rest (quality profiles,
  formats and scores, hardlinks, the recycle bin, SABnzbd's schedule) stays as you set it.
- **Yours** (the apps chosen as "I have one"): Relayarr never changes them by itself. What it needs there and they
  lack (its link to Relayarr, a download client where there's none at all, a library folder where there's none at all,
  in Prowlarr Sonarr and Radarr where it has none of that kind) is said on its page ("Sonarr needs its link to
  Relayarr.") and in its health, and the app's **Add** adds that alone, each addition named Relayarr's, beside yours.
  Nothing of yours is edited, and no quality profile is added: what Relayarr adds gets one of yours (below). What an
  older Relayarr added to yours stays as it is. Your settings
  change only when you allow it, on its page: [Your apps' settings](#your-apps-settings).
  A "Relayarr Opus audio" custom format an older Relayarr added stays: Sonarr and Radarr list every custom format in
  every profile (at score 0 in yours), so removing it would change your profiles too.

**Quality profiles in your own Sonarr and Radarr.** The shows and movies Relayarr adds to yours get one of your own
profiles, never one of Relayarr's:

1. the one chosen on Relayarr's page (Your apps, the app's Quality profile), or by name in
   `RELAYARR_SONARR_PROFILE` / `RELAYARR_RADARR_PROFILE`. A choice changed on the page wins, its Automatic included;
   saving the page without changing it leaves the setting to apply. "Relayarr HD-1080p" is never one to choose: named,
   it's ignored, and the log says so;
2. else, Automatic: the profile most of your shows (in Sonarr) or movies (in Radarr) use, a tie going to the one the
   app lists first;
3. with no shows or movies yet, your "HD-1080p" (the profile Sonarr and Radarr start with), else the first profile
   the app lists.

A name the app doesn't have is said in the log, and Automatic is used. Automatic is worked out when Relayarr sets the
apps up, and again every few hours, or at once when that profile is gone: adding a title doesn't read your library. Everything else about adding stays as it was:
the folder picked on Relayarr's page where yours has several (its first, until you pick), only the seasons asked for (later ones aren't got by themselves), a movie wanted once it's
released.

**Folders for new titles in Relayarr's own Sonarr and Radarr.** New titles go in the folder chosen for them
(`RELAYARR_TV_FOLDER`, `RELAYARR_MOVIES_FOLDER`, or Setup's folder). Changing it moves nothing: titles you already have
stay where they are. Couchdog ignores files outside the folders it was connected with. Until it's connected with the new
folder, new titles go to one it was connected with, if there is one. Relayarr's page says so, and what to do.

**When a drive is missing.** Relayarr's page names it. Your titles and requests are kept, downloads for it wait, and nothing
is saved to another drive meanwhile. When the drive is back, Relayarr carries on by itself. Downloads that weren't finished
start again from the beginning. On Windows, a drive may come back with another letter: the page says how to give it the old
one. In a container:

- With Docker, Relayarr starts itself again every few minutes to look, as a running container can't see a drive that
  comes back.
- Podman won't start a container while a folder it's given is missing. Connect the drive, then start Relayarr again.
- A Linux desktop adds a drive in `/media/<you>` or `/run/media/<you>` when it's connected. The installer gives Relayarr
  that whole folder, so the drive is seen as soon as it's back; so are your other drives there. Relayarr installed before
  0.1.33, or from a copy of this repository, is given the drive itself, and then Docker makes an empty folder in its place
  when Relayarr starts without it. So there Relayarr doesn't start itself again to look: connect the drive, then restart
  Relayarr. If the drive comes back with another name (`Films1`), disconnect it, delete the empty folder with its
  name, and connect it again. Adding the drive to `/etc/fstab`, at a folder of its own such as `/mnt/films`, avoids all of it.

Before going back to Relayarr 0.1.32 or older, connect every drive, and wait until Relayarr's page has nothing to say about
them: while one is away, its Sonarr or Radarr is set not to import (**Completed Download Handling**), and an older Relayarr
doesn't turn that on again. An older one also can't be used with movies and TV on two drives.

**Quality profiles in Relayarr's own Sonarr and Radarr.** The titles Relayarr adds get the profile chosen for that
app: "Relayarr HD-1080p" (1080p) or "Relayarr 4K" (4K when there is one), or any profile you made in the app yourself.
Unchosen, or when the app no longer has the one chosen, they get "Relayarr HD-1080p".

**`RELAYARR_AVOID_OPUS=true`** adds the custom format "Relayarr Opus audio" (release titles with `OPUS`), scored
-10000 in Relayarr's own profiles, so releases with Opus audio are turned down. It applies only to the apps Relayarr
installed: your own Sonarr and Radarr keep your profiles as they are, so
turn Opus down in them yourself if you need to. Turn it on if a TV device you watch on can't play Opus: some
streaming sticks pass it through to a TV that can't decode it, and playback stops at once.

What couldn't be set up shows in each source's health, and so does what it still needs from you (your Usenet
provider and indexer, while they're not set). You give those in `.env` (and, soon, on Relayarr's own page); Couchdog
never asks for them.

## Your apps' settings

Relayarr's home page (**Quick settings**) has the settings people most often look for, for the apps it uses, yours or
its own. Each shows its value as read from the app now, and changes the app as soon as you change it: Relayarr never
changes one by itself. After applying, the page reads the app again to show what it has; an app that
refuses says why, in its own words. Your own apps' settings are locked until you press **Allow** for that app, once:
from then on, a change there overwrites what you set in the app. Which profile what Relayarr adds gets is never locked.

- **Sonarr and Radarr**:
  - **Quality profile for new shows / movies**: the profile the titles Relayarr adds to yours get (the same choice as on
    Your apps; in Relayarr's own apps, one of its two or one of yours there). The two settings below are scored in this
    profile.
  - **Only the title's original language**: turns down releases in any other language (a dubbed movie, say). It uses a
    custom format matching "language is not Original" (adding one, "Not original language", where there's none like
    it), scored -10000. Applied off, its score goes back to 0.
  - **Prefer smaller files (x265)**: a custom format for x265/HEVC release titles (adding one, "x265", where there's
    none like it), scored +50, so among releases otherwise alike the smaller x265 one wins. Off, 0.

  Formats are found by what they match, never by name, so one of yours that does the same is used rather than a
  second added beside it. Formats stay once added (Sonarr and Radarr list every format in every profile), so off is a
  score of 0.
- **SABnzbd** (through its API, `get_config` and `set_config`):
  - **Download speed limit**, in MB/s, with an optional window at full speed (at night, say). It's kept as the speed
    lines (`speedlimit`) of SABnzbd's own schedule, so it holds after a restart, and set at once for now; applying
    replaces the speed lines your schedule had, and leaves its other lines as they are.
  - **Remove failed downloads automatically**: a `remove_failed` line in its schedule, every night at 04:00, which
    removes failed downloads and their files, long after Sonarr and Radarr have seen them fail.

## Opening the apps

Each card on Your apps has **Open Sonarr** (and Radarr, Prowlarr, SABnzbd): the app's own pages, through Relayarr,
behind Relayarr's own sign-in. Each app opens on a port of its own (Sonarr on 8791, Radarr 8792, Prowlarr 8793,
SABnzbd 8794; over HTTPS 8795 to 8798, while HTTPS is on), so each is its own origin: an app's pages can't act on
Relayarr's, nor Relayarr's on an app's, and no app's URL base has to change. The pages work as they are, their live
updates too (Sonarr's and Radarr's SignalR, over WebSockets): Relayarr passes every request on, and only turns a
redirect to the app's own address into one through Relayarr.

- **Who gets in**: only a browser signed in to Relayarr, by its **Open** button. Browsers send cookies to every port
  of a host, so Relayarr's own cookie reaches the apps' ports too, and counts for nothing there: Open hands the app's
  port a one-time token, which gives that port a cookie of its own (`relayarr_sonarr`, and so on), good as long as the
  Relayarr session it came from. Opened any other way, an app's port sends the browser back to Relayarr's page.
  Signing out of Relayarr, its session ending, or 12 hours unused ends it. Another port of the same host (another
  app's, or Relayarr's page) may link to an app's port, but not fetch from it.
- **The apps Relayarr runs** open signed in: Relayarr signs in to them with the password it made, so their login is
  never seen.
- **Your own apps** keep their login. The first time you open one, Relayarr asks for that app's username and password
  on its own page, and signs in for you. Tick **Save password** and Relayarr keeps it like its other secrets (in
  `/relayarr/app-logins.json`, owner-only, never shown again, and kept only for that address) and signs in by itself
  from then on; unticked, it's for that session only, and for that address alone. If you change the app's password, the
  saved one stops working: Relayarr forgets it, asks again, and you enter the new one. Only the app saying the password
  is wrong does that: an app that's starting, updating or not answering is said to be so, and the password kept. **Forget saved password** on the app's card forgets it.
  Nobody gets in without both Relayarr's password and the app's.
- The app's own cookies stay with Relayarr, for that session and that app: they're never handed to the browser, and
  the browser's cookies (Relayarr's among them) never reach the app.
- **Ports**: `RELAYARR_APPS_PORT` and `RELAYARR_APPS_HTTPS_PORT` move them (the first app's; the rest follow), `off`
  for none. The compose file publishes `RELAYARR_PUBLISH_APPS` and `RELAYARR_PUBLISH_APPS_HTTPS` (`8791-8794:8791-8794`
  and `8795-8798:8795-8798`): compose can't work a range out from one port, so moving the ports means setting these to
  match. Open links to the ports as published there, and Relayarr warns at start where they don't match what it listens
  on. On Windows, Setup lets them through the firewall with the rest. Where another program has one and compose doesn't
  publish them (Windows, a Mac), all four of its kind move to the next free ports after 8798, looked for at each start.
- **Never a downgrade**: reached over HTTPS, Relayarr's page opens the apps over HTTPS only; with their HTTPS ports off,
  it says so rather than offer them over plain HTTP.

## Settings

The adapter reads its settings from its environment (`compose.yaml` passes them from `.env`):

| Setting | What it's for |
|---|---|
| `RELAYARR_RELEASE_CHECK` | `off` stops Relayarr looking for its own new releases (once a day, on GitHub, anonymously: it sends only `User-Agent: Relayarr/<version>`). A newer one shows on its page and in its sources' health, with its link. Off, Relayarr doesn't update itself at night either while unpaired; Couchdog asking it to update still reads its releases then. Its page's setting (Settings › New releases) wins. `RELAYARR_RELEASE_REPO` names another GitHub repository to look at (a fork's), `owner/name`. |
| `RELAYARR_RUN` | Where the apps Relayarr runs itself start, before they're chosen on its page: some of `sonarr`, `radarr`, `prowlarr`, `sabnzbd`, or `all`; unset, none. Its page's choice wins. |
| `RELAYARR_NAME` | Its name, as Couchdog shows it (at most 40 characters; "Relayarr" by default). Also set on its page, which wins. |
| `RELAYARR_MDNS` | `false` to stop it advertising itself on the network by mDNS (`_couchdog-source._tcp`, with its name), which it does by default, on the home networks the machine is on (never a VPN's), or with `RELAYARR_HOST` only at that address (so not for `127.0.0.1`). In a container it's heard beyond the machine only on the host's network. |
| `RELAYARR_ADDRESS` | Where your own apps reach Relayarr's apps, when you mix them: `relayarr`, its compose service's name, by default in a container; `127.0.0.1` run on the machine itself (the Windows and Mac installs). |
| `SONARR_URL`, `SONARR_API_KEY`, `SONARR_FOUND` | Your own Sonarr, as the installer found it (and how): its page presets "I have one" from these. With no Sonarr, there's no show source. |
| `RADARR_URL`, `RADARR_API_KEY` | Your own Radarr: the movie source. |
| `PROWLARR_URL`, `PROWLARR_API_KEY` | Your own Prowlarr, which pushes indexers to both. |
| `SABNZBD_URL`, `SABNZBD_API_KEY`, `SABNZBD_NZB_KEY` | Your own SABnzbd, Sonarr's and Radarr's download client. The apps reach each other at these same addresses. |
| `RELAYARR_PYTHON` | The Python SABnzbd runs on when Relayarr runs it (its image's own, with SABnzbd's requirements). |
| `RELAYARR_AVOID_OPUS` | `true` to turn down releases with Opus audio, in Relayarr's own profiles, so only in the apps Relayarr runs itself (off by default): see above. |
| `RELAYARR_SONARR_PROFILE`, `RELAYARR_RADARR_PROFILE` | The quality profile, by name, that the shows and movies Relayarr adds to your own Sonarr and Radarr get; unset, the one most of your titles use: see above. Its page's choice wins. |
| `RELAYARR_TV_FOLDER`, `RELAYARR_MOVIES_FOLDER`, `RELAYARR_RECYCLE_FOLDER`, `RELAYARR_USENET_FOLDER` | Where in the apps (`/data/tv`, `/data/movies`, `/data/recycle`, `/data/usenet`). |
| `RELAYARR_DOWNLOADS_FOLDER` | Downloads in a folder of their own, in place of `RELAYARR_USENET_FOLDER`. With it set, deleted files are kept in `Relayarr deleted files` beside the movies folder and beside the TV folder. |
| `RELAYARR_SONARR_FOLDER`, `RELAYARR_RADARR_FOLDER` | Which of your own Sonarr's and Radarr's folders new titles go in, as the app writes it; unset, its first. Its page's choice wins. |
| `RELAYARR_STARTS_AGAIN` | `true` where its container is started again whenever it ends, as the compose file has it: Relayarr then ends itself to look for a missing drive. The installer sets it to `false` where the library is on a drive a desktop adds as it's connected. |
| `MEDIA_MOUNT`, `TV_MOUNT`, `DOWNLOADS_MOUNT` | `rslave` where `MEDIA_DIR`, `TV_DIR` or `DOWNLOADS_DIR` is the folder a desktop adds drives in (`/media/<you>`): Relayarr then sees each come and go. |
| `USENET_HOST`, `USENET_PORT`, `USENET_SSL`, `USENET_USERNAME`, `USENET_PASSWORD`, `USENET_CONNECTIONS` | Your Usenet provider, before it's given on the page (which wins). |
| `INDEXER`, `INDEXER_API_KEY`, `INDEXER_URL` | One indexer, by its name in Prowlarr's list (or "Generic Newznab" with its address), before the page's (which win). |
| `RELAYARR_PORT` | Where it answers over plain HTTP (8789; in its container, inside it). Where it can't be opened, Relayarr doesn't start, and its log says which port. On Windows: [Another port](#another-port). |
| `RELAYARR_APPS_PORT`, `RELAYARR_APPS_HTTPS_PORT` | Where the apps' own pages open from its page, each on a port of its own: Sonarr, Radarr, Prowlarr and SABnzbd in turn from the port given (8791, and over HTTPS 8795 while HTTPS is on); `off` for none. See [Opening the apps](#opening-the-apps). |
| `RELAYARR_PUBLISH_APPS`, `RELAYARR_PUBLISH_APPS_HTTPS` | The ports the compose file publishes for them (`8791-8794:8791-8794` and `8795-8798:8795-8798`), and that Open links to: set to match when moving the ports. |
| `RELAYARR_PUBLISH`, `RELAYARR_PUBLISH_HTTPS` | The ports the compose file publishes on this machine: `8789:8789` (Relayarr's page, plain HTTP; a Couchdog on the same machine may pair here too, once its address is in `RELAYARR_COUCHDOG_ADDRESSES`: see [A Couchdog on the same machine](#a-couchdog-on-the-same-machine)) and `8790:8790` (HTTPS, for Couchdog on another machine). |
| `RELAYARR_HTTPS`, `RELAYARR_HTTPS_PORT` | Where Couchdog reaches it over HTTPS: on port `8790` by default (`RELAYARR_HTTPS=off` for none; compose publishes the same port unless `RELAYARR_PUBLISH_HTTPS` says otherwise; installed with `install-linux.sh`, set both), with a certificate of its own (RSA 3072, SHA-256), made once and kept, whose check the Connect page shows beside the code for you to compare with what Couchdog shows. Off, only a Couchdog on the same machine pairs with it (in a container, with its address in `RELAYARR_COUCHDOG_ADDRESSES`). mDNS advertises each port with its `tls=`. |
| `RELAYARR_PATHS` | An override, for setups done by hand: where Couchdog sees the apps' folders, when that differs: `/data/tv=/media/tv,/data/movies=/media/movies` (the apps' folder, then Couchdog's; both start with `/`). `install.sh` writes it itself, as `/data=<its folder>`, with `/tv` and `/downloads` where they're used, under a comment saying so, when it found none of your own apps and Couchdog isn't in a container (it replaces its own line later, never one you wrote). Pairing checks every folder Relayarr keeps titles in is one Couchdog plays from, and says to add it under Plays from in Couchdog's This Couchdog if it isn't. A value that isn't written like that is ignored, not a reason for Relayarr not to start: its home page says which value it ignored and why. |
| `RELAYARR_ADOPTS` | `shows=sonarr,films=radarr`: Couchdog ids its sources may take over when pairing, for a Couchdog that already used these same apps by those ids. |
| `RELAYARR_COUCHDOG_ADDRESSES` | Other Couchdog addresses a pairing may name, separated by commas: `http://192.0.2.10:8797,https://couchdog.example.com:8798`. None by default. Relayarr sends a pairing's events only back to the Couchdog that paired: the address a pairing names must be where its request came from (or a name that resolves to it, looked up once, its events then sent to that address), and a request from Relayarr's own machine may name any of the machine's addresses. An address named here may pair from anywhere (address translation, a pairing made from elsewhere), and a pairing that came through forwarding (`RELAYARR_BEHIND_FORWARDING`) is taken only for one: each a whole scheme, host and port (the port, when left out, is the scheme's own), never a host on any port, and compared with the address Couchdog gives exactly as written (a name stays a name). A pairing refused for it says what it named, where it came from, and points to [A Couchdog on the same machine](#a-couchdog-on-the-same-machine); it doesn't use the code up. Read at start. |
| `RELAYARR_BEHIND_FORWARDING` | Whether requests reach Relayarr through forwarding, so that where a request came from says nothing of who sent it: `on` behind a reverse proxy (every request), `off` for none. Unset, Relayarr tells by itself: in a container, a request from the container's default gateway is forwarded (a published port reached from its own machine, or a rootless container's port forwarding). A pairing that came through forwarding is taken only for an address `RELAYARR_COUCHDOG_ADDRESSES` names. Read at start. |
| `RELAYARR_HOOKS_URL` | Where your own Sonarr's and Radarr's webhooks reach it (its own reach it in its container). Beside apps Relayarr runs, it's `http://<RELAYARR_ADDRESS>:8789/hooks` by default; with only your own apps and no setting, it follows only their history, a minute behind. |
| `RELAYARR_APPS_DIR` | Where it fetches the apps' builds, when that folder is shared by several Relayarrs on one machine, each version downloaded once between them and none ever deleted there; unset, `apps/` in its data folder. See [docs/setup.md](docs/setup.md#unattended-install). |
| `RELAYARR_SETUP_CODE` | The one-time setup code making the first account needs, on the page or with `POST /setup.json` ([docs/setup.md](docs/setup.md#unattended-install)); unset, Relayarr makes one and logs it. |
| `RELAYARR_DATA` | Where it keeps its state (`/relayarr` in its image): its instance id, its pairings, its certificate, each stream's events, and the apps it runs, each with its own data. |
| `RELAYARR_MEDIA` | The library as it's mounted for it (`/data`, where the apps see it too). |

## A Couchdog on the same machine

Relayarr pairs only with a Couchdog it can be sure sent the request. When Relayarr is in a container and Couchdog is on
the same machine, it can't be: every request looks like it came from the container's gateway. So you tell Relayarr
Couchdog's address once. (The Linux command has done it, for a Couchdog on port 8787.) There is no place for it on
Relayarr's page: add the line below to `.env`, beside `compose.yaml`, then run `docker compose up -d` again (or `podman
compose up -d`) so Relayarr starts with it.

In the compose file's container, a Couchdog on the same machine reaches Relayarr through a published port, so its
requests come from the container's gateway: forwarding, which says nothing of who sent them. It pairs only at an
address `RELAYARR_COUCHDOG_ADDRESSES` names, the one it gives when it pairs, exactly as written. Couchdog names itself
as the container reaches it, by `host.docker.internal`, never by loopback (`127.0.0.1` or `localhost` in the container
is the container itself; Relayarr warns of such an entry at start). Docker Desktop and recent Podman give the
container that name by themselves; `install-linux.sh` sets it up for Docker; elsewhere, uncomment
`extra_hosts` in `compose.yaml`, which needs Docker 20.10 or later, or Podman 4.7 or later. Couchdog must listen on that address too, not only on loopback. With Couchdog on port
8797, in `.env`:

```sh
RELAYARR_COUCHDOG_ADDRESSES=http://host.docker.internal:8797
```

and Couchdog's own address, when it pairs, is `http://host.docker.internal:8797`. A pairing refused for it names the address to tell Relayarr about, and points here. A host firewall that drops traffic from the container's bridge to the host (ufw's default, for one)
stops the events too: allow Couchdog's port from the bridge.

## Behind a reverse proxy

Relayarr pairs only with a Couchdog it can be sure sent the request. Behind a reverse proxy it can't be, so you tell
Relayarr each Couchdog's address yourself. There is no place for it on Relayarr's page: add the lines below to `.env`,
beside `compose.yaml`, then run `docker compose up -d` again so Relayarr starts with them.

Behind a reverse proxy on Relayarr's machine, every request comes from the proxy, so Relayarr can't tell who sent a
pairing. Set `RELAYARR_BEHIND_FORWARDING=on`, and name each Couchdog that pairs in `RELAYARR_COUCHDOG_ADDRESSES`
(`https://couchdog.example.com:8798`): Relayarr then pairs with those addresses alone, and sends their events
nowhere else. Relayarr never reads `X-Forwarded-For` or the like. Its Connect page, with the pairing code, stays
behind Relayarr's own sign-in through the proxy too.

## On Podman

Relayarr fetches the apps from GitHub as it first starts, and they look up their catalogues: both need DNS. Rootless
Podman's DNS on a compose file's own network forwards to the machine's own resolver, which on a machine
running systemd-resolved (`127.0.0.53`) it can't reach: the apps then can't look anything up (Sonarr says SkyHook is
"temporarily unavailable"), though they still find each other by name. Give the network an upstream resolver, in
`compose.yaml`:

```yaml
networks:
  default:
    dns: [1.1.1.1]
```

Rootless Podman also starts containers at boot only with `podman-restart.service` enabled
(`systemctl --user enable podman-restart.service`).

## What it does so far

- The handshake (`GET /couchdog/source`, revision 11 of the protocol, naming its pairing page), pairing (`POST` and
  `DELETE /couchdog/pair`: codes in its log and on its page, tokens, the certificate's check over https, events only
  back to the Couchdog that paired) and every core read: titles a page at a time, a title, titles by
  any catalogue's id, a show's episodes, the show of an episode, a title's files, the disk, what's been imported, what's
  coming, its health.
- Its folders, as Couchdog asks: every one Couchdog doesn't play from named at once when pairing, those in use with its
  health, and its apps' downloads and recycle bin to skip. Couchdog says when its own folders change
  (`POST /couchdog/v1/folders`), with no new pairing.
- Setting up the apps it installed, once, and repairing what they need; adding what it needs to yours when you ask
  (above).
- Where downloads stand (the `downloads` piece): searching, queued, downloading, importing, on disk, stopped or gone,
  with progress from SABnzbd's own queue (one request to it, as often as Couchdog asks), what's wrong when one is
  stuck, and the queue items behind each, by which Couchdog fixes, pauses or resumes one.
- Events to each Couchdog it's paired with: from Sonarr's and Radarr's webhooks to it (a "Relayarr" connection it adds
  to each), and from their history for whatever a webhook missed, each import told once. Each stream's events are
  kept 7 days and sent in order until Couchdog has taken them, tried again within a minute while it can't.
- Getting and stopping titles, as Couchdog asks (the seasons asked for, or an episode alone; later seasons never got
  by themselves), and the pieces' actions: replacing a bad copy, searching again, deleting (to the recycle bin),
  changing quality, choosing episodes and seasons, looking titles up, sorting out a stuck download, renaming, pausing
  downloads, and following a show by TheTVDB's numbering. Each action is done once per key (`Idempotency-Key`), and
  asked again with the same key gets the same answer.
- The apps' most-asked-for settings on its page, each applied only when you press its Apply (above).
- The apps' own pages, opened through its page behind its sign-in, the app's login done by Relayarr (above).
- Running Sonarr, Radarr, Prowlarr and SABnzbd itself: upstream's own builds fetched and checked, supervised as its
  children.
- Updating itself in its container: getting the new version ready, then switching to it when Couchdog asks (`GET` and
  `POST /couchdog/v1/update`), or at night while unpaired (above).

## Building and testing

```sh
./gradlew test            # every answer checked against the protocol's own JSON Schemas
./gradlew buildFatJar     # build/libs/relayarr.jar; run it with java -jar
./gradlew bundle          # build/relayarr-<version>.tar.gz, the app bundle the launcher runs (-Prelayarr.code=<n> for a release's)
windows/build-installer.ps1 -Version 0.1.0   # on Windows, from that jar: build/windows/Relayarr-Setup-0.1.0.exe
windows/test-run.ps1      # on Windows: checks how Setup runs its commands and treats the library folder
windows/click-test.ps1    # on a Windows PC that's thrown away after: clicks through Setup, and keeps pictures of it
windows/starter-test.ps1  # on Windows: checks the starter's own parts (-EveryAddress on a GitHub runner, as Windows' firewall asks otherwise)
```

The protocol's schemas in `src/test/resources/protocol` are its tag `v1.r11`'s. Its conformance kit (the
[protocol's repository](https://github.com/couchdog-tv/couchdog-source-protocol)'s `kit/`, at the same tag) runs in CI
against `./gradlew kitTarget --args=8789`: Relayarr's protocol over two sources kept in memory, which prints its code:

```sh
java -jar couchdog-conformance.jar --address http://localhost:8789 --code <the code it printed>
```

`RELAYARR_LIVE_URL=http://host:8789 ./gradlew test --tests '*LiveCheckTest*'` pairs with a running connector as
Couchdog would and reads every call (`RELAYARR_LIVE_HTTPS=https://host:8790` over https too, checking the certificate's
check against its page).

## Licence

GPL-3.0 (`LICENSE`). The apps it runs are their authors', under their own licences: see `THIRD-PARTY.md`. Sonarr and
Radarr are their projects' names; Relayarr isn't made by them, and runs their releases as they ship them. When asking
their communities for help, say it's "an unmodified Sonarr (or Radarr), set up through its API by Relayarr".
