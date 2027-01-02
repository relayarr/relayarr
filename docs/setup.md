# How Relayarr is set up

How Relayarr is installed and set up on Linux, Windows and a Mac, how it works with apps a household already runs, and how
Couchdog connects to it.

## One model on Linux, Windows and a Mac

- **Relayarr runs the apps itself.** It fetches upstream's own release builds of Sonarr, Radarr, Prowlarr and SABnzbd,
  pinned with their sha256 in a manifest that moves forward with Relayarr's releases, and runs them as child processes
  in its data folder: started and stopped with Relayarr, restarted on a crash, their logs kept. Never rebuilt or
  patched; their licences sit beside them and `THIRD-PARTY.md` points to their sources.
- **On Linux, one container**: Relayarr with the apps inside it (Python for SABnzbd in the image). No Docker socket.
- **On Windows, one program that runs as the person who installed it** (`Relayarr-Setup.exe`, as Couchdog's own Windows
  installer: Inno Setup, a task of theirs that starts it as they sign in, its own Java, its data in their profile, a
  firewall rule). No service, no Docker. The apps are upstream's own Windows builds, pinned in the same manifest.
- **On a Mac, one app run by a launch agent** ([below](#on-a-mac)), in the person's own Library. No Docker, no
  password. The apps are upstream's own Mac builds, pinned in the same manifest.
- The supervisor, the setup recipes, events and actions are the same code on all three; only finding apps and starting
  processes differ.

## Installing

- **The installer only installs Relayarr and records what's already there.** `install-linux.sh` or `install.sh` on
  Linux, the setup wizard on Windows, `install-mac.sh` on a Mac. It finds Sonarr, Radarr, Prowlarr and SABnzbd already
  running (Docker or Podman `inspect`, Windows services, the usual folders and ports) and reads each one's API key from
  its own config (`config.xml`, `sabnzbd.ini`). It downloads no apps.
- Its last lines are the link to open, with a one-time setup code in it (`http://<host>:8789/welcome?code=…`):
  everything else happens in the browser. Relayarr logs the same link at every start until the account exists.
  `.env` is made readable by its owner alone (it holds the keys read from the apps).

## First run, in the browser

1. **Create your sign-in.** Relayarr has none until then, so making it needs the setup code: opened from the installer's
   link, the page is just the form. Opened without it, it asks for the code first, which isn't one of the steps, and says
   where it is on that platform. The code is used once (gone with the sign-in) and has its own limit on wrong tries.
2. **Your apps.** With none found on this computer, it says Relayarr will install the four of them, with a small link for
   people who have them on another one. Otherwise, one row per app with what the installer found ("Found at sonarr:8989", or
   "Not found on this computer") and **I have one / Install it**, preset from that. "Install it" downloads that app there,
   with its progress, retried automatically. Changeable any time from the home page's Change; switching is instant. An app
   found without a readable key asks for it, saying where to copy it from.
3. **Usenet.** Only for the SABnzbd and Prowlarr that Relayarr installs; without either there's no such step, and the steps
   count one fewer. It says first that two accounts on other websites are needed, that they usually cost money, and what each
   is for, with neutral links to compare providers and indexers. Each box has its own **Test connection** or **Test indexer**
   button, its result inside the box. At the bottom, **Save and continue** (afterwards, **Save**) beside a quiet **Skip for
   now**. Going on without one of the two, either way, says what that leaves, and the home page goes on saying it. Switching
   to Relayarr's own apps offers to copy the provider and indexers from the old ones.
4. **Connect to Couchdog.** The pairing code, large, as `081-576` (the dash is only drawn: the code is the six digits, which is
   what its Copy button copies). It changes every 10 minutes, said only in the last two. A Couchdog on the same computer, at
   its usual port, is opened at its Sources by a button; the page always says where in Couchdog the code goes, first-time setup included. Under
   "Relayarr isn't listed?" is the one address to use, with the certificate's check where it's over HTTPS. Behind the
   sign-in: signed out, a browser is sent to sign in. The handshake names it as the pairing page (`/connect`, spec §5,
   revision 5), so Couchdog can link to it while pairing.
5. **Quick settings**, then the home page.

**Ports**: Relayarr's own page is plain HTTP on 8789; Couchdog pairs over HTTPS on 8790, on
by default, with a self-signed certificate whose check the Connect page shows beside the code and Couchdog shows when
it connects (spec §5: a client offers a connector on another machine only over HTTPS). The Connect page gives the
HTTPS address, at this computer's own on its network when the page is opened at `localhost`. In a container that can't be
told, so there it gives the plain one, for a Couchdog on the same machine (which, reaching the container through a
published port, pairs at an address `RELAYARR_COUCHDOG_ADDRESSES` names: README, "A Couchdog on the same machine"). mDNS advertises each port with its `tls=`. The
installer prints the page's link and the HTTPS address. `RELAYARR_HTTPS=off` turns HTTPS off. One setting, `RELAYARR_HTTPS_PORT`, names the port HTTPS listens on and (unless `RELAYARR_PUBLISH_HTTPS` says otherwise) where compose publishes it; Relayarr logs both ports and the Connect page's address at start, and warns where they don't match. The apps' own
pages open from Relayarr's page on ports of their own, 8791-8794 (and 8795-8798 over HTTPS), each its own origin; mDNS
doesn't advertise them, as only Relayarr's page links to them (README, "Opening the apps").

**Where events go**: back only to the Couchdog that paired (spec §5, revision 5). The address a pairing names must be
the one its request came from, or a name resolving to it (events then go to that address, never to the name looked up
again); from Relayarr's own machine, any of the machine's addresses. Relayarr reads where a request came from off its
connection, never from a header. A request through forwarding (`RELAYARR_BEHIND_FORWARDING`: on behind a reverse
proxy; unset, in a container, what comes from its default gateway) says nothing of who sent it, so a pairing from it
is taken only for an address whoever runs Relayarr names whole in `RELAYARR_COUCHDOG_ADDRESSES` (README, Settings).

Afterwards: **Sign in**, with "Forgot password?" pointing to `relayarr reset-password` (run in the container, or on
Windows from an Administrator's window).

## Unattended install

With no one at a browser (a script, a NAS package, configuration management, a test environment that starts a fresh
Relayarr many times a day), the first run is one request, `POST /setup.json`, which saves what the page's steps save
and counts the first run done: opening the page afterwards goes to the home page.

```bash
curl -fsS http://localhost:8789/setup.json -H 'Content-Type: application/json' -d @- <<'JSON'
{
  "code": "ABCD-EFGH-JKMN",
  "account": { "username": "admin", "password": "…" },
  "name": "Relayarr",
  "run": ["sonarr", "radarr", "prowlarr", "sabnzbd"],
  "usenet": { "host": "news.example.com", "port": 563, "ssl": true, "username": "…", "password": "…", "connections": 20 },
  "indexers": [ { "name": "NZBgeek", "apiKey": "…" }, { "name": "Generic Newznab", "url": "https://indexer.example.com", "apiKey": "…" } ],
  "quick": { "sabnzbd": { "removefailed": true, "speed": { "limit": 5, "scheduled": true, "fullFrom": 1, "fullUntil": 7 } },
             "sonarr": { "x265": true, "profile": "" } }
}
JSON
```

- **Only before the account exists, and only with the setup code** (`RELAYARR_SETUP_CODE`, or the one Relayarr logs):
  without it, or with a wrong one, 401, the wrong ones counted with the page's (ten an hour from one address, then
  429). Once an account exists, 409, but for the same body that made it (below).
- **Every part but `account` is optional.** `run` lists the apps Relayarr installs, `apps` the household's own it uses
  (`{"sonarr": {"url": "http://192.0.2.10:8989", "apiKey": "…"}}`), each tested as the page's Continue tests it; an
  app in neither is chosen as the page presets it (the household's, where the installer found one, else installed).
  `usenet` is only for a SABnzbd Relayarr installs, `indexers` only for a Prowlarr it installs.
- **`quick`** holds Quick settings, by app and setting, as `POST /settings/app/{app}/{setting}` names them: Sonarr's
  and Radarr's `profile` (a profile's name, `""` for Automatic), `language` and `x265` (`true` or `false`); SABnzbd's
  `removefailed` (`true` or `false`) and `speed` (`limit` in MB/s, left out for none; `scheduled` with `fullFrom` and
  `fullUntil`, the hours it downloads at full speed; `replace` to replace a speed schedule of its own). Each waits
  until its app can take it (one Relayarr installs, once it's fetched and set up; the household's, as soon as Relayarr
  uses it), and the log says how it went; one the app didn't answer for is tried again the next time. Giving one for the household's app is allowing Relayarr to change it, as
  Allow does on the page. Settings left out keep their defaults.
- **The answer says how each part went**: `{"account": "made", "apps": {"sonarr": "fetching", "radarr": "connected",
  …}, "usenet": {"ok": true, "said": "…"}, "indexers": [{"name": "NZBgeek", "tested": false, "said": "…"}, {"name":
  "Generic Newznab", "ok": false, "said": "Generic Newznab didn't accept the API key."}], "quick": {"sabnzbd":
  {"speed": "waiting"}}}`. An indexer without its own address is tested by Relayarr's Prowlarr once it runs, as on the
  page. Fetching goes on in the background, followed with `GET /apps/status` once signed in, as the page does.
- **A field that can't be used** is a 422 naming it, `{"field": "usenet.port", "said": "…"}`, and nothing is saved;
  so is one of the household's apps that doesn't answer. A body that isn't JSON is a 400.
- **Sending the same body again** is answered as the first time and changes nothing, so a script can retry after a
  timeout without knowing whether the first try landed. A retry sent while the first is still under way waits for it.
  A body naming the same username that isn't the same body is a 409, counted with wrong codes.
- Passwords and keys are never in the answer or the log.

**Fetched apps shared between installs**: with `RELAYARR_APPS_DIR` set, Relayarr fetches the apps' builds into that
folder rather than `apps/` in its data folder, and several Relayarrs on one machine, each with its own data folder,
may share it. An app already there is used once it passes its tree hash, checked before every start as always; one
that doesn't is moved aside (`<app>-<version>.bad-<n>`) and fetched again. One not there is fetched into it as usual,
holding its lock file there (`<app>-<version>.lock`) meanwhile, so a second Relayarr fetching the same version waits
and uses the first's copy. Nothing in it is deleted while another install may use it: pruning old versions is left to
whoever manages the folder. Builds fetched into the data folder's own `apps/` before it are let go at start. With
a shared folder, an app left running by an earlier Relayarr is ended at start only when its arguments name this
Relayarr's data folder; on Windows, where they can't be read, it isn't (there the apps end with Relayarr however it
ends). The Relayarrs sharing it run as the same user (`PUID` and `PGID`). In a container, mount
the folder too (a `compose.override.yaml` adding a volume at the path `RELAYARR_APPS_DIR` names); an empty one is given
to that user at start, as the media folder is.

## Using apps a household already runs

- Relayarr only adds what it needs beside theirs, each named Relayarr; it never edits their settings. What it would
  change is shown as a suggestion.
- Its default is to report, not change: the household applies the changes once it has seen them.

## Couchdog's side

- **Sources** lists each connection by the name it reports (its **Instance name**, "Relayarr" by default) with its
  address under it, and the sources it brings (Shows, Movies). States: Ready, Needs setup, Not responding, Connecting.
- **Add a source** shows connectors found on the network and a box for an address; connecting takes the code and, over
  HTTPS, the fingerprint check.
- Couchdog never asks for Usenet or indexer details, and never links to or recommends a connector.

## In detail

How each part works, and what isn't done yet:

- **The apps:** Relayarr fetches upstream's builds (`src/main/resources/apps.json`: each app's version, its source, its
  licence and what runs, and per platform its download's addresses, sha256, size and tree hash; SABnzbd's source runs
  anywhere its Python does; RARLAB's unrar beside it on linux-x64) into `apps/<app>-<version>/` in its data folder (or
  `RELAYARR_APPS_DIR`, shared: [Unattended install](#unattended-install)),
  checked, unpacked beside their place, made read-only and moved in once whole, a failed download tried again by
  itself; and runs them as supervised children, each with its own data in `<app>/` in the data folder (its output
  in `relayarr-run.log` there, rotated at 10 MB; the highest version run on it in `relayarr-version`), checked against
  its tree hash before every start, restarted after a crash with growing waits, reached in Relayarr's container alone
  (or also on the container's network, when one of the household's apps must reach it) with a key Relayarr made and a
  sign-in required from every address (`relayarr`, a password Relayarr made), set
  up as its own. On Linux, one container, started under tini as root only to give its data folder to PUID:PGID:
  Python with SABnzbd's own requirements in the image.
- **The installer, sign-in and page:** the installer (`install.sh`: Docker or Podman containers by their image, then the usual ports and
  folders on the machine; each key read from the app's own config, inside its container; recorded in `.env` as each
  app's `_URL`, `_API_KEY` and `_FOUND`, which preset the page's choice), the account and sign-in (any password that isn't empty;
  PBKDF2, sessions kept 30 days, signed out on a new password; `relayarr reset-password` on the machine it runs on), and the page's
  Your apps, Setup, Connect and Settings, kept in `settings.json` and taking effect at once (a choice saved starts or
  stops that app, and a download's progress shows on its card). Health speaks the household's words: the apps' own
  checks translated where they matter, kept in full on the page and in the log.
- **Not yet:** a found app that isn't published on the host's network is recorded by its container's name, and
  Relayarr's container must be put on its network by hand. Discovery of apps on other machines isn't tried.
- <a id="on-windows"></a>**On Windows** (`windows/`): `Relayarr-Setup-<version>.exe` (Inno Setup 7, light or dark as Windows
  is), for whoever opens it, with an administrator's permission for the firewall rule alone:
  - `%LOCALAPPDATA%\Programs\Relayarr`: a Java runtime of Relayarr's own (`jlink`), the launcher, the Relayarr it came with
    in `app\`, and **the starter** (`Relayarr.exe`, built from `windows/starter` by the C# compiler Windows comes with), which
    runs what `Relayarr.xml` beside it says. Running it and its icon are `windows/starter/shared`, the same files, byte for byte, in
    every program installed this way: they're changed in Couchdog first, then the folder is copied whole. Its `check.py`, run by
    the windows-setup workflow, fails where a file differs or this program lacks what they ask of it (`expects.md`).
  - `%LOCALAPPDATA%\Relayarr`: its data, theirs alone as the rest of their profile is, and `logs\relayarr.log`.
  - Two tasks of theirs: `Relayarr-<SID>` runs the starter as they sign in, and looks every five minutes that it runs;
    `Relayarr-Update-<SID>` runs `update.ps1`, only to put right a Setup that was cut off. Anyone on the PC can take those names
    first, so Setup makes both anew, for them and administrators alone to change, and says so where Windows refuses. The starter runs Relayarr again a
    few seconds after it ends, keeps what it prints, and at a sign-out or a shutdown has Windows wait while Relayarr stops its
    apps. Only one person's Relayarr runs on a PC: another's says so.
  - **Its icon** in the system tray opens it, says whether it's running and why it can't start, and stops, starts and restarts
    it. Stopped from there, it stays so until they start it or next sign in: a volatile key, `HKCU\Software\Relayarr-Stopped`,
    which `update.ps1` leaves it stopped for too. Uninstalling takes the key away.

  `find-apps.ps1` finds the apps already there (Windows services, `config.xml` or
  `sabnzbd.ini` in their usual folders, their ports) and writes `relayarr.env` in the data folder, which Relayarr
  reads at start (`EnvFile`; the process's own environment wins). The folders are those chosen on Setup's Movies and TV folders page
  (to start with, in a `Media` folder that exists on a local drive, else `C:\Media`, which Couchdog finds by itself;
  `RELAYARR_MOVIES_FOLDER`, `RELAYARR_TV_FOLDER` and `RELAYARR_DOWNLOADS_FOLDER` in `relayarr.env`, or `RELAYARR_MEDIA` alone in an
  older install, which stays as it is), given as Windows paths. A folder Setup makes
  gets its own permissions (they change it, the PC's users read it), and Couchdog's service is let change it where there is
  one (`library.iss`). The firewall rule is for Relayarr's `java.exe`, on every network profile, as Windows calls a home
  network Public unless told otherwise. The setup code is Relayarr's own (`setup-code` in the data
  folder), read by Setup for its link. Relayarr's process is in a kill-on-close Job object, so the apps end with it
  however it ends, and leftovers running from an app's own install are ended before it starts; an app whose port
  another program has is refused with that said. The arrs Relayarr runs are their Windows builds (zip, unpacked
  without leaving their folder). SABnzbd is its source, as on Linux: one build made of
  parts (`Download.parts`, `lock`, `files` in `apps.json`), each checked by its sha256 and the whole by its tree hash.
  (Its frozen Windows build would take a start by a Windows service for its own, and exit: a Relayarr that is a service still
  runs the same one.)
  The parts are python.org's embeddable Python (its `._pth` naming SABnzbd's folder), SABnzbd's requirements as binary
  wheels from PyPI pinned in `src/main/resources/sabnzbd/windows-<version>.lock` (made by
  `tools/lock-sabnzbd.py`, which pip can check with `--require-hashes`; feedparser's sgmllib3k, which has no
  wheel, is its one file of Python from its pinned sdist), and par2, UnRAR and 7-Zip from SABnzbd's own Windows zip,
  where SABnzbd looks for them (`win/` beside `SABnzbd.py`). `relayarr tree-of <app> <platform>` works out a new
  pin's tree hash. The apps are
  stopped through their own API (SABnzbd's shutdown, the arrs' `system/shutdown`) before being ended.

  The apps run beside any the person installed themselves, and leave those alone. Each is given its own data folder
  (`-data`, `--config-file`), and listens on this PC alone. SABnzbd on Windows also writes its address in the person's registry,
  and one that's starting hands over to the one it finds there and ends: Relayarr's is started by
  `src/main/resources/sabnzbd/run-windows.py`, which has it do neither, and it shows no icon by the clock and sends no
  notifications.
  Sonarr, Radarr and Prowlarr let everyone on the PC change their data folder at each start, keys included. So
  before one starts, Relayarr gives its data folder to Relayarr's account to change and no more, by `OWNER RIGHTS` even as its
  owner, and refuses that account the right to say who may have it, should it be an administrator with UAC off. That leaves the app unable to open it to anyone (`PrivateData.kt`).

  **Its ports**: Relayarr tries all ten before it starts anything (`Ports.kt`). Without its own two, its page's and
  Couchdog's over HTTPS, it ends, saying which one and the setting that moves it; they never move by themselves, as Couchdog looks for it
  there. The apps' pages' ports move to free ones, never onto Couchdog's or another connector's. Setup has the starter look at the
  same two (`port`, `alsoport` in the xml), and names the program that has one, or says Windows is holding it: a port can't
  be opened though nothing listens on it where Windows has set it aside (`netsh int ipv4 show excludedportrange tcp`). It has Try
  again, and otherwise ends saying why, with the starter left running: it tries again each minute, so Relayarr runs once the
  port is free. A port that was set is used as set, whatever its number. What ends each time it's started is known soon too (`AgainEvent`), so
  Setup never waits it out. `install-test.ps1` tries each kind of port taken, on a new install and on an update (`ports-new`,
  `ports-update`).

  Start menu: Open, Restart, Show log and Reset password (`relayarr reset-password --window`, a small window that sets a new
  password, which the running Relayarr takes at once; by the jar Setup installed, which keeps what a newer version has in
  `settings.json`). It updates itself
  as Couchdog's Windows install does: the starter runs relaunch's Windows launcher (`relaunch.jar`,
  https://github.com/couchdog-tv/relaunch, its release unchanged), which runs the newest good version from Relayarr's signed bundles (the same as
  Linux's), checks each again at every start, and goes back from one that doesn't become healthy (`/health` naming its
  own code). It asks Relayarr to stop by closing its input (`LAUNCHER_STOP=stdin`), and Relayarr also stops when its
  launcher is gone; one launcher per data folder. Setup is the runtime (its number in `relayarr.xml`,
  its Java and modules in `runtime.txt`), run again only for a release that needs a newer one: Relayarr is stopped, replaced
  and started.
- <a id="moving-from-the-service"></a>**Moving from the service** (`windows/starter/Mover.cs`). Up to 0.1.27 Setup installed a
  Windows service, `Relayarr`, in `C:\Program Files\Relayarr` with its data in `C:\ProgramData\Relayarr`. The newest Setup, run
  on that PC, puts the new program and its tasks in place, then asks for an administrator's permission for its own file, held
  so nothing can change it. That makes the move a task of Windows' own account, `Relayarr-Move`, which writes each step down in
  `HKLM\SOFTWARE\Relayarr\Move` first, so that one cut off anywhere, by a power cut too, is undone or finished:
  1. It checks that the move can be made: enough space, no links in the data, and that the person can use the library folder as
     the service can. A library folder Setup made names the service as the one that may change it, so the person is added there
     first, and Couchdog's service where there is one (`Library.cs`): each folder and file is opened once, never through a
     link, and changed by that alone. Otherwise nothing has changed yet.
  2. The service is stopped, and its data copied to the person's profile, written as them. What was there before is set aside.
  3. The new Relayarr is started on the copy. It has moved once that answers, and has taken the file `moved-to-sign-in` from its
     data.
  4. Then the service, its program, its Start menu and its firewall rules go. Its data stays, for administrators alone to read.

  If the new one doesn't answer, the service is started again, and what Setup put in place goes once the service answers. If
  neither does, both stay, and Setup says to restart the PC. Run as Windows' own account (a PC managed from elsewhere), Setup
  moves it for the person who installed it, if they're signed in, and otherwise leaves it as it is.

  Uninstalling the service by hand keeps its data in `C:\ProgramData\Relayarr`. A new Setup that finds it there, with no service
  and no Relayarr of the person's that's set up, brings it over the same way. If it can't, because Windows' question was
  answered No or for any reason above, Relayarr is installed new and Setup's last page says where that data is. Anyone on a PC can
  make a folder there, so one that another account owns is never taken: Setup installs as usual and names it. A move that was
  made writes down which folder it copied (`HKLM\SOFTWARE\Relayarr-Moved`, and `moved-from` in the new data), so that one isn't
  brought over again, and only that one is called an old copy on Relayarr's page.

  The service itself updates in place still, as its runtime is the same number (1), but can't make this move: it runs as an
  account that can't change what's installed. So its page, and its sources' health in Couchdog, say to run Setup
  (`WindowsInstall.kt`).
- **On Linux without a copy of the repository** (`linux/`): each release publishes `install-linux.sh`, which downloads
  that release's `relayarr-linux-<version>.tar.gz` (named in `relayarr.json`'s `linuxInstall`; `linux` is the bundle
  installs update themselves from), checks its sha256 and signature and runs the `linux/setup.sh` in it, as whoever runs
  it, never with sudo. It's what the image is built from, with the release's own jar: no git, no Gradle. All of it goes
  in `~/relayarr` (not a hidden folder, which a Docker installed as a snap can't read), and the data in the same volume
  a copy of the repository uses:
  - It uses Docker where that person may, else Podman, else Docker with `sudo`, and keeps to it (`RELAYARR_ENGINE` in
    `.env`). Rootless, Relayarr runs as the container's root, which is that person outside it.
  - `.env` and `compose.override.yaml` are never replaced. A changed `compose.yaml` stays until the release's own
    changes, and is then kept as `compose.yaml.before`. Moving HTTPS takes both `RELAYARR_HTTPS_PORT` and
    `RELAYARR_PUBLISH_HTTPS` there: podman-compose can't read a default inside a default.
  - It names each address a Couchdog on the same computer may give for itself, on port 8787, in
    `RELAYARR_COUCHDOG_ADDRESSES`, and gives Docker's container the name `host.docker.internal`. Each run writes the
    addresses the computer has then, unless `.env` has a line of someone's own for it, which is the one that counts.
  - A Relayarr that's there from a copy of the repository is left alone. A first install stops if a port it needs is
    taken.
  - An update gets its files ready and builds the new image in `.new`, then puts them in place: if it can't be built,
    the one there goes on as it was. Stopped at any point, running it again goes on from there. `.install-linux` marks
    the folder as this install's, as a copy of the repository has all else that's in it. Its image says how it
    was installed (`RELAYARR_INSTALLED_BY`), so Relayarr's page gives this command and not one for a copy of the
    repository.
  - `linux/install-test.sh` tries it with Docker or Podman, on a computer with no Relayarr: refusing, installing,
    pairing, updating, uninstalling, and being stopped or failing part way. Not the question at a terminal, `sudo`, a
    Docker installed as a snap, a rootless Docker or SELinux: those are for trying by hand.
- <a id="on-a-mac"></a>**On a Mac** (`mac/`), with Apple silicon and macOS 15 or newer, for whoever runs the install command, with
  no password: each release publishes `install-mac.sh`, which downloads that release's `relayarr-mac-arm64-<version>.tar.gz`,
  checks its sha256 and its signature (Relayarr's update key is in the script) and runs the `install.sh` in it. All of it
  is in `~/Library/Application Support/Relayarr`, theirs alone:
  - `program/`: `Relayarr.app` (relaunch's launcher, its release unchanged, on a Java runtime of Relayarr's own made with
    `jlink` and `jpackage`, signed ad hoc), and the Relayarr it came with in `app/`; `launcher/`, the versions it updated
    itself to;
  - `relayarr.env`, its settings: written on the first install, never changed by a later one. The folders
    chosen then are `RELAYARR_MOVIES_FOLDER`, `RELAYARR_TV_FOLDER` and `RELAYARR_DOWNLOADS_FOLDER` (in `~/Media` unless they
    say, there or in the command's environment; an older install has `RELAYARR_MEDIA` alone), and the
    apps found running on the Mac are in it as on Linux. To change one, edit it and run the install command again;
  - each app's data in `<app>/`, its program in `apps/`, and the log in `logs/service.log`.

  A launch agent (`~/Library/LaunchAgents/io.github.relayarr.relayarr.plist`) starts it when they sign in and again if it
  ends, and never as a daemon: macOS lets no background service use a drive that can be unplugged, while it asks whoever
  is at the Mac whether an app of theirs may. `/usr/bin/caffeinate` keeps the Mac awake while it's plugged in. If the
  library's drive isn't there, or macOS doesn't let Relayarr use it, Relayarr runs all the same, says so on its page and
  in its health, and looks again every 30 seconds.
  For Couchdog to find it by itself, whoever is at the Mac allows it to find devices on local networks, which macOS asks
  when it starts: until then it tries again every 15 seconds, and its log says so.

  The apps are upstream's own Mac builds, run as its children, an app whose port is taken refused as on Windows. They never
  touch the person's own copies of them: each has a home folder of its own (`<app>/home`), and macOS refuses it
  everything in the real home folder's `Library` and hidden folders but Relayarr's data and the library (`sandbox-exec`, by
  `<app>/relayarr.sb`, written at each start). So an app can't use a folder in those, such as one in iCloud Drive, unless it's in the
  library folder. Left to themselves, Radarr 7 and Prowlarr 3 move `~/.config/Radarr` and `~/.config/Prowlarr` into their
  data folder on their first start, and delete the originals. SABnzbd
  is its source, as on Linux, because its Mac app puts an icon in the menu bar and expects someone to click it: on a standalone Python
  (python-build-standalone), with its requirements as pinned wheels (`src/main/resources/sabnzbd/macos-<version>.lock`,
  made by `tools/lock-sabnzbd.py` on a Mac) and the par2, UnRAR and 7-Zip its own repository has for a Mac.
  `run-sabnzbd.py`, in `apps.json`, starts it without the icon.

  Updates are as on Windows, by the Mac runtime each bundle needs (`minMacRuntime`; `mac/runtime.txt`). Uninstalling
  (`install-mac.sh` with `uninstall`) removes the program, the launch agent and the apps' programs, and keeps the rest;
  with `--data`, all of it goes. The library folder is never touched: it can't be in Relayarr's data folder, and `--data` is
  refused if it is. An install over another keeps the old program until the new one answers (`/health`), and puts it back,
  running, if it doesn't within 5 minutes. One cut short before that (a power cut) leaves both: the next install
  keeps the new one if it answers, else puts the old one back first. While another program has its port, both stay. Until then the new one moves no app's data to a newer version, which the old one
  couldn't run. `mac/install-test.sh` tries all of that on a Mac
  with no Relayarr on it. It puts made-up settings where the apps look for theirs, so it refuses an account with real ones.