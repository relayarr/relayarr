#!/bin/bash
# Installs Relayarr on this Mac as install-mac.sh would, from the package given, sets it up with the apps it installs
# itself, updates it over itself and by itself, and uninstalls it, checking each. Everything it installs is in a home folder
# of its own, whose name has what a path may (a space, an &); only launchd's service has Relayarr's own name, so it refuses a
# Mac where that's running. The address the script downloads from and the key it checks with are the test's own, as the
# package isn't signed or published yet. It needs someone signed in at the Mac, as Relayarr does, and downloads the apps.
#
#   mac/install-test.sh <relayarr-mac-arm64-….tar.gz> <its version>
set -euo pipefail

package=$(cd "$(dirname "$1")" && pwd)/$(basename "$1") version=$2
here=$(cd "$(dirname "$0")" && pwd)
label=io.github.relayarr.relayarr
service=gui/$(id -u)/$label
page=http://127.0.0.1:8789
fail() { echo "FAILED: $1" >&2; exit 1; }
healthy() { curl -fsS --max-time 5 $page/health 2> /dev/null; }
# Whether $1 has $2 in it, whole output first: grep -q leaves a pipe early, which pipefail counts as a failure.
has() { [[ $1 == *"$2"* ]]; }
# Runs $2… every second until it's so, $1 times at most.
until_so() {
    local times=$1
    shift
    for _ in $(seq "$times"); do if "$@"; then return 0; fi; sleep 1; done
    return 1
}
step() { echo "== $1 (${SECONDS} s)"; }

if launchctl print "$service" > /dev/null 2>&1; then echo "Relayarr is on this Mac already" >&2; exit 2; fi

# Its whole path, as processes and launchd say it (/var is a link).
work=$(cd "$(mktemp -d)" && pwd -P)
export HOME="$work/a home & <more>"
mkdir "$HOME"
data="$HOME/Library/Application Support/Relayarr"
program="$data/program"
plist="$HOME/Library/LaunchAgents/$label.plist"
library="$work/the library"
export RELAYARR_MEDIA="$library"
# Relayarr's own process, never the launcher's, whose command line ends with Relayarr's.
relayarr_pid() { pgrep -f "^$program/Relayarr.app/Contents/runtime/Contents/Home/bin/java .*jar relayarr.jar\$"; }

served='' other=''
cleanup() {
    status=$?
    if [ $status -ne 0 ] && [ -d "$data/logs" ]; then
        echo "== What Relayarr ran, and logged"
        pgrep -lf "$data" | cut -c1-300 || true
        tail -n 60 "$data/logs/service.log" || true
        for app in sonarr radarr prowlarr sabnzbd; do
            [ ! -f "$data/$app/relayarr-run.log" ] || { echo "== $app"; tail -n 15 "$data/$app/relayarr-run.log"; }
        done
    fi
    for one in $served $other; do kill "$one" 2> /dev/null || true; done
    [ ! -x "$program/uninstall.sh" ] || "$program/uninstall.sh" --data || true
    chmod -R u+w "$work"
    rm -rf "$work"
}
trap cleanup EXIT

# A release of the test's own, signed with a key of its own, which the package it installs trusts too.
mkdir "$work/site" "$work/made"
openssl genrsa -out "$work/private.pem" 3072 2> /dev/null
openssl rsa -in "$work/private.pem" -pubout -out "$work/key.pem" 2> /dev/null
tar -xzf "$package" -C "$work/made"
cmp -s "$work/made/relayarr/update-key.pem" "$here/../launcher/update-key.pem" || fail "the package doesn't trust launcher/update-key.pem"
cp "$work/key.pem" "$work/made/relayarr/update-key.pem"
pack() { tar -czf "$work/site/package.tar.gz" -C "$1" relayarr; }
pack "$work/made"
sign() { openssl dgst -sha256 -sign "$work/private.pem" "$1" | openssl base64 -A; }
sum() { shasum -a 256 "$1" | cut -d' ' -f1; }
list() {
    mkdir -p "$work/site/relayarr/relayarr/releases/latest/download"
    printf '{"versionCode":1,"versionName":"%s","mac":{"path":"/package.tar.gz","sha256":"%s","signature":"%s"}}' \
        "$version" "$(sum "$work/site/package.tar.gz")" "$1" > "$work/site/relayarr/relayarr/releases/latest/download/relayarr.json"
}
python3 -m http.server 8799 --bind 127.0.0.1 --directory "$work/site" > /dev/null 2>&1 &
served=$!
awk -v key="$work/key.pem" '
    /^-----BEGIN PUBLIC KEY-----$/ { while ((getline line < key) > 0) print line; skipping = 1 }
    !skipping { print }
    /^-----END PUBLIC KEY-----$/ { skipping = 0 }
' "$here/install-mac.sh" | sed -e 's|^\( *site\)=.*|\1=http://127.0.0.1:8799|' -e 's|"=https"|"=http"|' > "$work/install.sh"
grep -q '^ *site=http://127' "$work/install.sh" && ! cmp -s <(sed -n '/BEGIN PUBLIC/,/END PUBLIC/p' "$here/install-mac.sh") <(sed -n '/BEGIN PUBLIC/,/END PUBLIC/p' "$work/install.sh") ||
    fail "the test's copy of install-mac.sh isn't its own"
curl -fsS -o /dev/null --retry 20 --retry-delay 1 --retry-connrefused http://127.0.0.1:8799/ 2> /dev/null || fail "nothing serves the test's release on port 8799"

# Whoever installs it may have other programs by macOS's names first on their PATH (GNU's, from Homebrew), and a umask of
# their own.
mkdir "$work/bin"
for name in stat openssl tar shasum curl awk sed; do printf '#!/bin/sh\necho "%s of the test, not macOS'"'"'s" >&2\nexit 1\n' "$name" > "$work/bin/$name"; done
chmod +x "$work/bin/"*
as_whoever() { (umask 077 && PATH="$work/bin:$PATH" sh < "$work/install.sh"); }

step "One whose signature isn't the key's is refused, and nothing changes"
list "$(openssl rand -base64 384 | tr -d '\n')"
if sh "$work/install.sh"; then fail "installed one that isn't signed"; fi
[ ! -e "$data" ] && [ ! -e "$plist" ] || fail "changed the Mac for one that isn't signed"
has "$(sh "$work/install.sh" uninstall 2>&1 || true)" "isn't installed" || fail "uninstalling with none installed doesn't say so"

step "Refused where it can't go, saying why"
list "$(sign "$work/site/package.tar.gz")"
mkdir -p "$HOME/Library/LaunchAgents"
chmod 555 "$HOME/Library/LaunchAgents"
if said=$(as_whoever 2>&1); then fail "installed with nowhere to put its launch agent"; fi
has "$said" "Can't write in $HOME/Library/LaunchAgents." || fail "it doesn't say which folder it can't write in: $said"
chmod 755 "$HOME/Library/LaunchAgents"
# refused <library folder> <what it says>
refused() {
    if said=$(RELAYARR_MEDIA=$1 as_whoever 2>&1); then fail "installed with its library in $1"; fi
    has "$said" "$2" || fail "it doesn't say why not $1: $said"
}
refused /Volumes/Nowhere/Media "The drive Nowhere isn't connected."
refused /Volumes/Nowhere/ "not the whole drive"
refused "$HOME/movies" "The Mac's TV app keeps its own folder in Movies."
refused '~' "Choose a folder just for your library"
refused Media "Give the whole path"
mkdir "$work/port"
printf '{"app":"relayarr","versionCode":1}' > "$work/port/health"
python3 -m http.server 8789 --bind 127.0.0.1 --directory "$work/port" > /dev/null 2>&1 &
other=$!
curl -fsS -o /dev/null --retry 20 --retry-delay 1 --retry-connrefused $page/health 2> /dev/null || fail "nothing stands in for another Relayarr on port 8789"
if said=$(as_whoever 2>&1); then fail "installed beside another Relayarr"; fi
has "$said" "Another Relayarr is already running on this Mac." || fail "it doesn't say another Relayarr is running: $said"
rm "$work/port/health"
if said=$(as_whoever 2>&1); then fail "installed with its port taken"; fi
has "$said" "is using port 8789" || fail "it doesn't say its port is taken: $said"
kill "$other"
wait "$other" 2> /dev/null || true
other=''
[ ! -e "$program" ] && [ ! -e "$program.new" ] && [ ! -e "$plist" ] && [ ! -e "$data/relayarr.env" ] || fail "an install that was refused left something"

step "Installed, over what one stopped half way left, beside a Prowlarr of their own"
mkdir -p "$program.new/app" "$HOME/.config/Prowlarr" "$work/theirs/prowl"
printf '<Config>\n  <Port>19696</Port>\n  <UrlBase>/prowl</UrlBase>\n  <ApiKey>0123456789abcdef</ApiKey>\n</Config>\n' > "$HOME/.config/Prowlarr/config.xml"
echo '<title>Prowlarr</title>' > "$work/theirs/prowl/index.html"
python3 -m http.server 19696 --bind 127.0.0.1 --directory "$work/theirs" > /dev/null 2>&1 &
other=$!
until_so 20 curl -fsS -o /dev/null http://127.0.0.1:19696/prowl/ 2> /dev/null || fail "nothing stands in for their Prowlarr"
said=$(as_whoever 2>&1) || fail "it didn't install: $said"
kill "$other"
wait "$other" 2> /dev/null || true
other=''
echo "$said"
has "$said" "Relayarr is running." || fail "the installer doesn't say it's running"
has "$said" "Found Prowlarr on this Mac." && ! has "$said" "Found Sonarr" || fail "it doesn't say which apps it found"
code=$(cat "$data/setup-code")
has "$said" "http://localhost:8789/welcome?code=$code" || fail "the installer doesn't give the address to set it up"
settings=$(cat "$data/relayarr.env")
for line in "RELAYARR_MEDIA=$library" PROWLARR_URL=http://localhost:19696/prowl PROWLARR_API_KEY=0123456789abcdef; do has "$settings" "$line" || fail "relayarr.env has no $line"; done
[ "$(stat -f '%Su %Lp' "$data")" = "$(id -un) 700" ] && [ "$(stat -f '%Lp' "$data/relayarr.env")" = 600 ] || fail "its data folder isn't theirs alone"
has "$(healthy)" "\"versionCode\":${version##*.}}" || fail "it isn't version $version: $(healthy)"
pid=$(relayarr_pid) || fail "Relayarr isn't running from $program"
[ ! -e "$program.new" ] || fail "what was left half way is still there"
has "$(launchctl print "$service")" "program = $program/Relayarr.app/Contents/MacOS/Relayarr" || fail "launchd doesn't run Relayarr.app itself"
has "$(curl -fsS "$page/welcome?code=$code")" 'name="password"' || fail "the address it gave doesn't open its setup"
pgrep -f "caffeinate -s -w $pid" > /dev/null || fail "it doesn't keep the Mac awake"

step "One that fails part way leaves the one there running"
cp -R "$work/made" "$work/broken"
rm "$work/broken/relayarr/uninstall.sh"
pack "$work/broken"
list "$(sign "$work/site/package.tar.gz")"
if sh "$work/install.sh" > /dev/null 2>&1; then fail "installed a package with a file missing"; fi
[ "$(relayarr_pid)" = "$pid" ] && healthy > /dev/null || fail "it isn't running after an install that failed"
[ ! -e "$program.new" ] && [ -x "$program/uninstall.sh" ] || fail "an install that failed changed the program"

step "One macOS won't start puts the one there back"
cp "$program/uninstall.sh" "$work/broken/relayarr/"
echo 'not a launch agent' > "$work/broken/relayarr/$label.plist"
pack "$work/broken"
list "$(sign "$work/site/package.tar.gz")"
if said=$(as_whoever 2>&1); then fail "installed one that can't start"; fi
has "$said" "Couldn't start Relayarr." || fail "it doesn't say it can't start: $said"
until_so 60 healthy > /dev/null || fail "the one there isn't running after one that couldn't start"
[ ! -e "$program.old" ] && [ ! -e "$program.new" ] && [ ! -e "$program/$label.plist" ] || fail "one that couldn't start left something"
rm -rf "$work/broken"

step "Installed again over itself, keeping its settings"
pack "$work/made"
list "$(sign "$work/site/package.tar.gz")"
# A test's Relayarr never announces itself, and looks for its own new releases at the test's own address.
printf 'RELAYARR_MDNS=false\nLAUNCHER_RELEASES=http://127.0.0.1:8799/next/relayarr.json\n' >> "$data/relayarr.env"
said=$(RELAYARR_MEDIA="$work/another" as_whoever 2>&1) || fail "it didn't install again: $said"
has "$(cat "$data/relayarr.env")" "RELAYARR_MEDIA=$library" && has "$said" "  $library" || fail "installing again changed its library folder"
[ "$(cat "$data/setup-code")" = "$code" ] || fail "installing again changed its setup code"

step "Set up, with all four apps of its own"
curl -fsS "$page/setup.json" -H 'Content-Type: application/json' \
    -d '{"code":"'"$code"'","account":{"username":"admin","password":"first password"},"run":["sonarr","radarr","prowlarr","sabnzbd"]}' || fail "it can't be set up"
echo
sign_in() { curl -fsS -o /dev/null -c "$work/cookies" --data-urlencode username=admin --data-urlencode "password=$1" -w '%{http_code}' "$page/sign-in" 2> /dev/null; }
[ "$(sign_in 'first password')" = 302 ] || fail "its account can't sign in"
all_running() { now=$(curl -fsS -b "$work/cookies" "$page/apps/status" 2> /dev/null) && [ "$(grep -o '"state":"running"' <<< "$now" | wc -l)" -eq 4 ]; }
until_so 240 all_running || fail "its apps aren't all running: $now"
step "They answer, each with the key Relayarr made"
key() { plutil -extract "$1" raw -o - "$data/apps/keys.json"; }
answers() { curl -fsS --max-time 10 "$@" 2> /dev/null; }
grep -o '"[a-zA-Z]*":' "$data/apps/keys.json" | tr '\n' ' '
echo
arr() { answers -H "X-Api-Key: $(key "$1")" "http://127.0.0.1:$2/api/$3/$4"; }
for one in "sonarr 8989 v3" "radarr 7878 v3" "prowlarr 9696 v1"; do
    # shellcheck disable=SC2086
    until_so 60 arr $one system/status > /dev/null || fail "$one doesn't answer"
done
sab() { answers "http://127.0.0.1:8080/api?output=json&apikey=$(key sabnzbd)&mode=$1"; }
until_so 60 sab version > /dev/null || fail "SABnzbd doesn't answer"
has "$(sab version)" 5.1.3 || fail "SABnzbd isn't 5.1.3"
linked() { has "$(arr sonarr 8989 v3 downloadclient)" SABnzbd && has "$(arr radarr 7878 v3 downloadclient)" SABnzbd && has "$(arr prowlarr 9696 v1 applications)" Radarr && has "$(arr sonarr 8989 v3 rootfolder)" "$library/tv" && has "$(arr radarr 7878 v3 rootfolder)" "$library/movies"; }
until_so 120 linked || fail "its apps aren't set up with each other: $(arr sonarr 8989 v3 downloadclient) $(arr sonarr 8989 v3 rootfolder) $(arr prowlarr 9696 v1 applications)"
for folder in tv movies usenet/complete; do [ -d "$library/$folder" ] || fail "its library has no $folder"; done
# What SABnzbd unpacks with is its own, found, and runs on this Mac.
sab_log=$(cat "$data/sabnzbd/relayarr-run.log" "$data/sabnzbd/logs/sabnzbd.log" 2> /dev/null || true)
grep -iE 'par2 binary|unrar binary|7za binary' <<< "$sab_log" | sort -u | head -n 6 || true
sab_folder=$(echo "$data/apps"/sabnzbd-*/SABnzbd-5.1.3/macos)
has "$("$sab_folder/par2/par2" -V)" par2 || fail "its par2 doesn't run"
has "$("$sab_folder/unrar/arm64/unrar" 2>&1 || true)" UNRAR || fail "its unrar doesn't run"
has "$("$sab_folder/7zip/7zz" 2>&1 || true)" 7-Zip || fail "its 7-Zip doesn't run"
! has "$(lsappinfo list 2> /dev/null || true)" python || fail "SABnzbd put itself in the menu bar or the Dock"

step "Its library gone, and back"
mv "$library" "$work/away"
echo 'in the way' > "$library"
gone() { has "$(curl -fsS -b "$work/cookies" "$page/")" "use your library folder"; }
back() { ! gone; }
until_so 60 gone || fail "it doesn't say its library can't be used"
rm "$library"
mv "$work/away" "$library"
until_so 60 back || fail "it still says its library can't be used"

step "Ended, it starts again, and its apps with it"
app_pids() { pgrep -f "^$data/apps/" | sort | tr '\n' ' '; }
pid=$(relayarr_pid) before=$(app_pids)
[ "$(wc -w <<< "$before")" -ge 4 ] || fail "its apps don't run from its data folder: $before"
kill -9 "$pid"
started_again() { now=$(relayarr_pid || true); [ -n "$now" ] && [ "$now" != "$pid" ] && healthy > /dev/null; }
until_so 90 started_again || fail "it didn't start again"
until_so 120 all_running || fail "its apps didn't start again: $now"
for one in $before; do if kill -0 "$one" 2> /dev/null; then fail "an app of the Relayarr that was ended is still running"; fi; done
[ "$(pgrep -f "^$data/apps/.*Sonarr" | wc -l)" -eq 1 ] || fail "there isn't one Sonarr: $(pgrep -lf "^$data/apps/")"

step "Updated by itself, when Couchdog asks"
newer=$((${version##*.} + 1))
mkdir -p "$work/bundle" "$work/site/next"
cp "$program/app/relayarr.jar" "$work/bundle/"
python3 - "$work/bundle/relayarr.jar" "$newer" <<'PY'
import sys, zipfile, shutil
jar, code = sys.argv[1:]
with zipfile.ZipFile(jar) as old, zipfile.ZipFile(jar + ".new", "w", zipfile.ZIP_DEFLATED, compresslevel=1) as new:
    for entry in old.infolist():
        data = old.read(entry)
        if entry.filename == "relayarr.properties":
            data = f"version=0.1.{code}\ncode={code}\n".encode()
        new.writestr(entry, data)
shutil.move(jar + ".new", jar)
PY
sed -e "s/^code=.*/code=$newer/" -e "s/^version=.*/version=0.1.$newer/" "$program/app/bundle.info" > "$work/bundle/bundle.info"
COPYFILE_DISABLE=1 tar --no-xattrs --no-mac-metadata -czf "$work/site/next/bundle.tar.gz" -C "$work/bundle" bundle.info relayarr.jar
printf '{"versionCode":%s,"versionName":"0.1.%s","linux":{"path":"/next/bundle.tar.gz","size":%s,"sha256":"%s","signature":"%s","minRuntime":99,"minWindowsRuntime":99,"minMacRuntime":1}}' \
    "$newer" "$newer" "$(stat -f %z "$work/site/next/bundle.tar.gz")" "$(sum "$work/site/next/bundle.tar.gz")" "$(sign "$work/site/next/bundle.tar.gz")" > "$work/site/next/relayarr.json"
code=$(sed -n 's/.*Pairing code: \([0-9]*\)-\([0-9]*\).*/\1\2/p' "$data/logs/service.log" | tail -n 1)
paired=$(curl -sS "$page/couchdog/pair" -H 'Content-Type: application/json' -d '{"code":"'"$code"'","couchdog":{"instance":"install-test","address":"http://127.0.0.1:8787"},
    "eventsToken":"0123456789abcdef0123456789abcdef0123456789abcdef","sources":[{"key":"shows","sourceId":"1"}],"space":{"kind":"library","roots":["'"$library"'"]}}')
token=$(plutil -extract token raw -o - - <<< "$paired") || fail "Couchdog can't pair with it: $paired"
updating() { [ "$(curl -s -o "$work/update.json" -w '%{http_code}' -X POST -H "Authorization: Bearer $token" "$page/couchdog/v1/update")" = 202 ]; }
until_so 60 updating || fail "it doesn't update: $(cat "$work/update.json")"
updated() { has "$(healthy || true)" "\"versionCode\":$newer}"; }
until_so 90 updated || fail "it isn't the new version: $(healthy)"
until_so 120 all_running || fail "its apps aren't running after the update: $now"
good() { [ -f "$data/launcher/versions/$newer/.good" ]; }
until_so 60 good || fail "the launcher doesn't count the new version as good"

step "A new password, typed in Terminal"
/usr/bin/expect > "$work/expect.log" 2>&1 <<EXPECT || { cat "$work/expect.log"; fail "the password can't be reset"; }
set timeout 30
spawn sh -c "cat '$work/install.sh' | sh -s -- reset-password"
expect "Username" { send "\r" } timeout { exit 1 }
expect "New password:" { send "second password\r" } timeout { exit 1 }
expect "Confirm new password:" { send "second password\r" } timeout { exit 1 }
expect "Password changed" {} timeout { exit 1 }
expect eof
EXPECT
if grep -q 'second password' "$work/expect.log"; then fail "the password shows as it's typed"; fi
signs_in() { [ "$(sign_in 'second password')" = 302 ]; }
until_so 30 signs_in || fail "the new password doesn't sign in"
[ "$(sign_in 'first password')" = 401 ] || fail "the old password still signs in"

step "Uninstalled, keeping what it keeps"
sh "$work/install.sh" uninstall
if launchctl print "$service" > /dev/null 2>&1 || pgrep -f "$data" > /dev/null; then fail "it's still running: $(pgrep -lf "$data")"; fi
for path in "$program" "$plist" "$data/launcher" "$data"/apps/sonarr-*; do [ ! -e "$path" ] || fail "$path is still there"; done
for path in relayarr.env settings.json apps/keys.json sonarr/sonarr.db; do [ -f "$data/$path" ] || fail "uninstalling lost its $path"; done
has "$(sh "$work/install.sh" uninstall --data 2>&1 || true)" "rm -rf '$data'" || fail "uninstalling again doesn't say how to delete its data"

step "Installed over what it kept, then all of it deleted"
said=$(as_whoever 2>&1) || fail "it didn't install over its data: $said"
! has "$said" "welcome?code=" || fail "it asks to be set up again"
[ "$(sign_in 'second password')" = 302 ] || fail "installing over its data lost its account"
# As a power cut leaves it, between the program going and the new one coming.
mv "$program" "$program.old"
sh "$work/install.sh" uninstall --data
[ ! -e "$data" ] && [ ! -e "$plist" ] || fail "its data is still there"
[ -d "$library/movies" ] || fail "uninstalling touched the library"

step "Installed in Terminal, which asks for the library folder"
# A folder dragged from Finder comes with a backslash before each space, and a space after it.
/usr/bin/expect > "$work/expect.log" 2>&1 <<EXPECT || { cat "$work/expect.log"; fail "it doesn't install in Terminal"; }
set timeout 120
spawn env -u RELAYARR_MEDIA sh -c "cat '$work/install.sh' | sh"
expect "Folder: " { send "/Volumes\r" } timeout { exit 1 }
expect "Choose a folder just for your library" {} timeout { exit 1 }
expect "Folder: " { send -- {$work/the\ library }; send "\r" } timeout { exit 1 }
expect "Press Return to set up Relayarr in your browser." {} timeout { exit 1 }
close
EXPECT
has "$(cat "$data/relayarr.env")" "RELAYARR_MEDIA=$library" || fail "the folder chosen isn't its library: $(cat "$data/relayarr.env")"
sh "$work/install.sh" uninstall --data
echo "PASSED (${SECONDS} s)"
